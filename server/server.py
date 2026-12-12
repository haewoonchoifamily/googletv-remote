"""Google TV Wi-Fi 리모컨 서버 (PC/라즈베리파이용).

같은 Wi-Fi에 있는 Google TV / Android TV에 Android TV Remote 프로토콜(v2)로 접속하고,
휴대폰·PC 브라우저에서 쓸 수 있는 리모컨 웹 UI(../web/index.html)를 제공합니다.

실행:  python server.py            (기본 포트 8080)
      python server.py --port 9000
"""

from __future__ import annotations

import argparse
import asyncio
import json
import logging
import socket
import time
from pathlib import Path

from aiohttp import WSMsgType, web
from androidtvremote2 import AndroidTVRemote, CannotConnect, ConnectionClosed, InvalidAuth
from zeroconf import ServiceStateChange
from zeroconf.asyncio import AsyncServiceBrowser, AsyncServiceInfo, AsyncZeroconf

BASE = Path(__file__).resolve().parent
WEB = BASE.parent / "web"
DATA = BASE / "data"
CERT = DATA / "cert.pem"
KEY = DATA / "key.pem"
CONFIG = DATA / "config.json"
CLIENT_NAME = "Wi-Fi Remote"
SERVICE = "_androidtvremote2._tcp.local."
PAIR_PORT = 6467  # androidtvremote2 기준: 6467=페어링, 6466=명령

log = logging.getLogger("gtv")


class TVController:
    """TV 한 대와의 연결 상태를 관리하고, 상태 변화를 웹소켓 클라이언트에 방송합니다."""

    def __init__(self) -> None:
        self.remote: AndroidTVRemote | None = None
        self.host: str | None = None
        self.name: str | None = None
        self.connected = False
        self.pairing = False
        self.clients: set[web.WebSocketResponse] = set()
        self.sleep_at = 0  # 취침 타이머: TV를 끌 시각 (epoch ms), 0이면 없음
        self._sleep_task: asyncio.Task | None = None

    # ---------- 상태 ----------
    def state(self) -> dict:
        r = self.remote
        return {
            "type": "state",
            "host": self.host,
            "name": self.name,
            "connected": self.connected,
            "pairing": self.pairing,
            "is_on": r.is_on if r and self.connected else None,
            "current_app": r.current_app if r and self.connected else None,
            "volume": r.volume_info if r and self.connected else None,
            "device": r.device_info if r and self.connected else None,
            "sleep_at": self.sleep_at,
        }

    async def broadcast(self) -> None:
        msg = json.dumps(self.state())
        for ws in list(self.clients):
            try:
                await ws.send_str(msg)
            except Exception:  # noqa: BLE001
                self.clients.discard(ws)

    def _schedule_broadcast(self, *_args) -> None:
        asyncio.get_running_loop().create_task(self.broadcast())

    # ---------- 연결 / 페어링 ----------
    async def _make_remote(self, host: str) -> AndroidTVRemote:
        DATA.mkdir(exist_ok=True)
        remote = AndroidTVRemote(CLIENT_NAME, str(CERT), str(KEY), host)
        await remote.async_generate_cert_if_missing()
        return remote

    async def connect(self, host: str, force_pair: bool = False) -> dict:
        """TV에 연결. 인증서가 등록되지 않았으면 페어링을 시작해 TV 화면에 코드를 띄웁니다.
        인증서(data/cert.pem)는 계속 재사용하므로 페어링은 TV마다 한 번만 하면 됩니다."""
        await self.disconnect(broadcast=False)
        self.host = host
        self.remote = await self._make_remote(host)
        try:
            self.name, _mac = await self.remote.async_get_name_and_mac()
        except CannotConnect as e:
            self.remote = self.host = None
            raise web.HTTPBadGateway(text=f"TV({host})에 연결할 수 없습니다. IP와 TV 전원을 확인하세요. {e}") from e

        if force_pair:
            await self.remote.async_start_pairing()
            self.pairing = True
            await self.broadcast()
            return {"status": "pairing", "name": self.name}

        try:
            await self.remote.async_connect()
        except InvalidAuth:
            # 아직 페어링되지 않음 → 페어링 시작 (TV에 6자리 코드 표시)
            await self.remote.async_start_pairing()
            self.pairing = True
            await self.broadcast()
            return {"status": "pairing", "name": self.name}
        except (CannotConnect, ConnectionClosed) as e:
            self.remote = self.host = None
            raise web.HTTPBadGateway(text=f"연결 실패: {e}") from e

        await self._on_connected()
        return {"status": "connected", "name": self.name}

    async def finish_pairing(self, code: str) -> dict:
        if not self.remote or not self.pairing:
            raise web.HTTPBadRequest(text="진행 중인 페어링이 없습니다.")
        try:
            await self.remote.async_finish_pairing(code.strip().upper())
        except InvalidAuth as e:
            raise web.HTTPUnauthorized(text="코드가 틀렸습니다. 다시 시도해 주세요.") from e
        except ConnectionClosed as e:
            self.pairing = False
            await self.broadcast()
            raise web.HTTPBadGateway(text="TV가 페어링을 취소했습니다. 다시 연결해 주세요.") from e
        self.pairing = False
        await self.remote.async_connect()
        await self._on_connected()
        return {"status": "connected", "name": self.name}

    async def _on_connected(self) -> None:
        r = self.remote
        assert r is not None
        self.connected = True
        r.add_is_on_updated_callback(self._schedule_broadcast)
        r.add_current_app_updated_callback(self._schedule_broadcast)
        r.add_volume_info_updated_callback(self._schedule_broadcast)
        r.add_is_available_updated_callback(self._on_available)
        r.keep_reconnecting()  # 연결이 끊기면 자동 재연결
        CONFIG.write_text(json.dumps({"host": self.host, "name": self.name}))
        log.info("Connected to %s (%s)", self.name, self.host)
        await self.broadcast()

    def _on_available(self, available: bool) -> None:
        self.connected = available
        self._schedule_broadcast()

    async def disconnect(self, broadcast: bool = True) -> None:
        if self.remote:
            self.remote.disconnect()
        self.remote = None
        self.connected = False
        self.pairing = False
        if broadcast:
            await self.broadcast()

    # ---------- 취침 타이머 ----------
    def set_sleep(self, minutes: int) -> int:
        if self._sleep_task:
            self._sleep_task.cancel()
            self._sleep_task = None
        self.sleep_at = 0
        if minutes > 0:
            self.sleep_at = int(time.time() * 1000) + minutes * 60_000
            self._sleep_task = asyncio.get_running_loop().create_task(self._sleep_then_off(minutes * 60))
        return self.sleep_at

    async def _sleep_then_off(self, seconds: float) -> None:
        await asyncio.sleep(seconds)
        self.sleep_at = 0
        self._sleep_task = None
        # 켜져 있을 때만 전원 키 (이미 꺼져 있으면 아무것도 안 함)
        for _ in range(3):
            if self.remote and self.connected:
                if self.remote.is_on is not False:
                    self.remote.send_key_command("POWER")
                    log.info("Sleep timer: TV turned off")
                break
            await asyncio.sleep(5)
        await self.broadcast()

    # ---------- 명령 ----------
    def _require(self) -> AndroidTVRemote:
        if not self.remote or not self.connected:
            raise web.HTTPConflict(text="TV에 연결되어 있지 않습니다.")
        return self.remote

    def key(self, key: str, direction: str = "SHORT") -> None:
        try:
            self._require().send_key_command(key, direction)
        except ValueError as e:
            raise web.HTTPBadRequest(text=f"알 수 없는 키: {key}") from e
        except ConnectionClosed as e:
            raise web.HTTPConflict(text="연결이 끊어졌습니다.") from e

    def text(self, text: str) -> None:
        self._require().send_text(text)

    def launch(self, link: str) -> None:
        self._require().send_launch_app_command(link)


# ---------- TV 검색 (mDNS + 네트워크 스캔) ----------
async def discover_mdns(timeout: float = 3.0) -> dict[str, dict]:
    """Google TV가 광고하는 _androidtvremote2._tcp 서비스를 mDNS로 찾습니다. {ip: info}"""
    found: dict[str, dict] = {}
    pending: list[asyncio.Task] = []
    azc = AsyncZeroconf()

    async def resolve(zc, type_, name):
        info = AsyncServiceInfo(type_, name)
        if await info.async_request(zc, 2000):
            ipv4 = [a for a in info.parsed_addresses() if ":" not in a]
            if ipv4:
                found[ipv4[0]] = {"name": name.removesuffix("." + type_), "host": ipv4[0]}

    def on_change(zeroconf, service_type, name, state_change):
        if state_change is ServiceStateChange.Added:
            pending.append(asyncio.ensure_future(resolve(zeroconf, service_type, name)))

    try:
        browser = AsyncServiceBrowser(azc.zeroconf, [SERVICE], handlers=[on_change])
        await asyncio.sleep(timeout)
        if pending:
            await asyncio.gather(*pending, return_exceptions=True)
        await browser.async_cancel()
    finally:
        await azc.async_close()
    return found


async def _port_open(ip: str, port: int, timeout: float) -> bool:
    try:
        _r, w = await asyncio.wait_for(asyncio.open_connection(ip, port), timeout)
    except (OSError, asyncio.TimeoutError):
        return False
    w.close()
    try:
        await w.wait_closed()
    except OSError:
        pass
    return True


async def discover_scan(timeout: float = 0.8) -> list[str]:
    """mDNS가 막힌 공유기용: 내 IP 기준 /24 대역에서 TV 리모컨 포트가 열린 기기를 찾습니다."""
    me = local_ip()
    if me.startswith("127."):
        return []
    prefix = me.rsplit(".", 1)[0]
    ips = [f"{prefix}.{i}" for i in range(1, 255) if f"{prefix}.{i}" != me]
    sem = asyncio.Semaphore(128)

    async def probe(ip):
        async with sem:
            return ip if await _port_open(ip, PAIR_PORT, timeout) else None

    return [ip for ip in await asyncio.gather(*(probe(ip) for ip in ips)) if ip]


async def _tv_name(ip: str) -> str | None:
    """TV 인증서에서 기기 이름을 읽습니다 (페어링 불필요)."""
    try:
        DATA.mkdir(exist_ok=True)
        r = AndroidTVRemote(CLIENT_NAME, str(CERT), str(KEY), ip)
        await r.async_generate_cert_if_missing()
        name, _mac = await asyncio.wait_for(r.async_get_name_and_mac(), 3)
        return name
    except Exception:  # noqa: BLE001
        return None


async def discover() -> list[dict]:
    mdns, scanned = await asyncio.gather(discover_mdns(), discover_scan())
    found = dict(mdns)
    extra = [ip for ip in scanned if ip not in found]
    names = await asyncio.gather(*(_tv_name(ip) for ip in extra))
    for ip, name in zip(extra, names):
        found[ip] = {"name": name or f"Android TV ({ip})", "host": ip}
    saved = json.loads(CONFIG.read_text()).get("host") if CONFIG.exists() else None
    for d in found.values():
        d["connected"] = tv.connected and tv.host == d["host"]
        d["saved"] = d["host"] == saved
    return sorted(found.values(), key=lambda d: (not d["connected"], not d["saved"], d["name"]))


# ---------- HTTP 핸들러 ----------
tv = TVController()
routes = web.RouteTableDef()


@routes.get("/")
async def index(_req):
    return web.FileResponse(WEB / "index.html")


@routes.get("/api/state")
async def api_state(_req):
    st = tv.state()
    if CONFIG.exists():
        st["saved"] = json.loads(CONFIG.read_text())
    return web.json_response(st)


@routes.get("/api/discover")
async def api_discover(_req):
    return web.json_response(await discover())


@routes.post("/api/connect")
async def api_connect(req):
    body = await req.json()
    host = (body.get("host") or "").strip()
    if not host:
        raise web.HTTPBadRequest(text="TV IP 주소가 필요합니다.")
    return web.json_response(await tv.connect(host, bool(body.get("force_pair"))))


@routes.post("/api/pair")
async def api_pair(req):
    body = await req.json()
    return web.json_response(await tv.finish_pairing(body.get("code", "")))


@routes.post("/api/disconnect")
async def api_disconnect(_req):
    await tv.disconnect()
    return web.json_response({"ok": True})


@routes.post("/api/key")
async def api_key(req):
    body = await req.json()
    tv.key(body["key"], body.get("direction", "SHORT"))
    return web.json_response({"ok": True})


@routes.post("/api/text")
async def api_text(req):
    body = await req.json()
    tv.text(body.get("text", ""))
    return web.json_response({"ok": True})


@routes.post("/api/launch")
async def api_launch(req):
    body = await req.json()
    tv.launch(body["link"])
    return web.json_response({"ok": True})


@routes.post("/api/sleep")
async def api_sleep(req):
    body = await req.json()
    at = tv.set_sleep(int(body.get("minutes", 0)))
    await tv.broadcast()
    return web.json_response({"sleep_at": at})


@routes.get("/ws")
async def ws_handler(req):
    """상태 푸시 + 지연이 적은 키 전송용 웹소켓."""
    ws = web.WebSocketResponse(heartbeat=20)
    await ws.prepare(req)
    tv.clients.add(ws)
    await ws.send_str(json.dumps(tv.state()))
    try:
        async for msg in ws:
            if msg.type != WSMsgType.TEXT:
                continue
            try:
                data = json.loads(msg.data)
                if data.get("type") == "key":
                    tv.key(data["key"], data.get("direction", "SHORT"))
                elif data.get("type") == "text":
                    tv.text(data["text"])
                elif data.get("type") == "launch":
                    tv.launch(data["link"])
            except web.HTTPException as e:
                await ws.send_str(json.dumps({"type": "error", "message": e.text}))
            except Exception as e:  # noqa: BLE001
                await ws.send_str(json.dumps({"type": "error", "message": str(e)}))
    finally:
        tv.clients.discard(ws)
    return ws


@web.middleware
async def errors(req, handler):
    try:
        return await handler(req)
    except web.HTTPException as e:
        if req.path.startswith("/api/") and e.status >= 400:
            return web.json_response({"error": e.text}, status=e.status)
        raise


async def on_startup(_app):
    """이전에 연결했던 TV가 있으면 자동으로 다시 연결."""
    if CONFIG.exists() and CERT.exists():
        host = json.loads(CONFIG.read_text()).get("host")
        if host:
            async def auto():
                try:
                    res = await tv.connect(host)
                    log.info("Auto-connect %s: %s", host, res["status"])
                except Exception as e:  # noqa: BLE001
                    log.warning("Auto-connect to %s failed: %s", host, e)
            asyncio.get_running_loop().create_task(auto())


async def on_cleanup(_app):
    await tv.disconnect(broadcast=False)


def local_ip() -> str:
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        s.connect(("10.255.255.255", 1))
        return s.getsockname()[0]
    except OSError:
        return "127.0.0.1"
    finally:
        s.close()


def main() -> None:
    p = argparse.ArgumentParser(description="Google TV Wi-Fi 리모컨")
    p.add_argument("--port", type=int, default=8080)
    p.add_argument("--host", default="0.0.0.0")
    p.add_argument("-v", "--verbose", action="store_true")
    a = p.parse_args()
    logging.basicConfig(level=logging.DEBUG if a.verbose else logging.INFO,
                        format="%(asctime)s %(levelname)s %(message)s")
    app = web.Application(middlewares=[errors])
    app.add_routes(routes)
    app.router.add_static("/static", WEB)
    app.on_startup.append(on_startup)
    app.on_cleanup.append(on_cleanup)
    print(f"\n  📺 리모컨 열기:  http://{local_ip()}:{a.port}  (같은 Wi-Fi의 휴대폰 브라우저)\n")
    web.run_app(app, host=a.host, port=a.port, print=None)


if __name__ == "__main__":
    main()
