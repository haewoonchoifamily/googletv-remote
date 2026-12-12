package io.github.haewoonchoi.gtvremote.tv

import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

interface Prefs {
    var host: String?
    var name: String?
    /** 마지막으로 연결한 TV의 ID (인증서 지문). IP가 바뀌어도 같은 TV를 다시 찾는 데 씁니다. */
    var tvId: String?
    /** 한 번이라도 페어링/연결에 성공한 TV ID 목록. 이 TV들은 다시 코드를 묻지 않습니다. */
    var pairedIds: Set<String>
}

/**
 * TV 한 대와의 연결/페어링/자동 재연결을 관리합니다. UI는 state()를 읽고 onChange로 갱신을 받습니다.
 *
 * 페어링은 TV마다 한 번만: 이미 연결에 성공한 적 있는 TV는 일시적으로 연결이 끊겨도
 * 코드를 다시 묻지 않고 조용히 재연결합니다. TV가 인증서를 명확히 거부할 때만 다시 페어링합니다.
 */
class TvController(
    private val certs: CertStore,
    private val prefs: Prefs,
    private val clientName: String,
    private val onChange: () -> Unit,
    private val apiPort: Int = RemoteSession.API_PORT,
    private val pairPort: Int = PairingSession.PAIR_PORT,
    /** IP가 바뀐 TV를 다시 찾을 때 쓰는 검색 함수 (앱: mDNS + 스캔). */
    private val rediscover: () -> List<FoundTv> = { SubnetScanner.scan(certs, port = pairPort) },
) {
    @Volatile var host: String? = null; private set
    @Volatile var name: String? = null; private set
    @Volatile var connected = false; private set
    @Volatile var pairing = false; private set
    @Volatile private var tvId: String? = null

    private var session: RemoteSession? = null
    private var pairingSession: PairingSession? = null
    private val scheduler = Executors.newSingleThreadScheduledExecutor()
    private var reconnectTask: ScheduledFuture<*>? = null
    private var reconnectDelay = 1L
    private var failures = 0

    val savedHost: String? get() = prefs.host

    fun isPaired(id: String?) = id != null && id in prefs.pairedIds

    fun state(): Map<String, Any?> {
        val s = session
        return mapOf(
            "type" to "state", "host" to host, "name" to name,
            "connected" to connected, "pairing" to pairing,
            "paired" to isPaired(tvId),
            "is_on" to if (connected) s?.isOn else null,
            "current_app" to if (connected) s?.currentApp else null,
            "volume" to if (connected) s?.volume?.let { mapOf("level" to it.level, "max" to it.max, "muted" to it.muted) } else null,
        )
    }

    /**
     * 연결. 반환값: "connected" | "pairing"(TV에 코드 표시됨) | "reconnecting"(이미 페어링된 TV, 재시도 중).
     * forcePair=true면 무조건 새로 페어링합니다 (TV에서 기기를 지웠을 때).
     */
    @Synchronized
    fun connect(host: String, forcePair: Boolean = false): String {
        disconnect(notify = false)
        this.host = host
        val info = SubnetScanner.readInfo(certs, host, pairPort)
        tvId = info?.id ?: if (prefs.host == host) prefs.tvId else null
        name = info?.name ?: if (prefs.host == host) prefs.name else null
        onChange()
        if (forcePair) return startPairing()
        return try {
            openSession()
            "connected"
        } catch (e: NeedsPairingException) {
            if (isPaired(tvId) && !e.definite) {
                // 이미 페어링된 TV: 코드를 다시 묻지 않고 잠시 후 재연결
                connected = false; onChange()
                scheduleReconnect()
                "reconnecting"
            } else {
                startPairing()
            }
        } catch (e: CannotConnectException) {
            if (isPaired(tvId)) { connected = false; onChange(); scheduleReconnect(); "reconnecting" }
            else { resetAfterFailure(); throw e }
        } catch (e: Exception) {
            resetAfterFailure(); throw e
        }
    }

    private fun startPairing(): String {
        val h = host ?: throw TvException("TV가 선택되지 않았습니다")
        try {
            val p = PairingSession(h, certs, clientName, pairPort)
            p.start()
            pairingSession = p
            tvId = p.tvId
            pairing = true
            onChange()
            return "pairing"
        } catch (e: Exception) {
            resetAfterFailure(); throw e
        }
    }

    @Synchronized
    fun finishPairing(code: String) {
        val p = pairingSession ?: throw TvException("진행 중인 페어링이 없습니다")
        try {
            p.finish(code)
        } catch (e: InvalidCodeException) {
            throw e // 같은 세션으로 다시 입력 가능
        } catch (e: Exception) {
            p.close(); pairingSession = null; pairing = false; onChange(); throw e
        }
        pairingSession = null
        pairing = false
        markPaired()
        openSession()
    }

    private fun markPaired() {
        tvId?.let { prefs.pairedIds = prefs.pairedIds + it }
    }

    private fun resetAfterFailure() {
        host = null; name = null; tvId = null; connected = false; pairing = false
        onChange()
    }

    private fun openSession() {
        val h = host ?: return
        val s = RemoteSession(h, certs, object : RemoteListener {
            override fun onStateChanged() = onChange()
            override fun onDisconnected(error: Throwable?) {
                connected = false
                onChange()
                scheduleReconnect()
            }
        }, apiPort)
        s.connect()
        session = s
        connected = true
        reconnectDelay = 1
        failures = 0
        markPaired() // 연결 성공 = TV가 이 휴대폰을 기억하고 있음
        prefs.host = h
        prefs.name = name
        prefs.tvId = tvId
        onChange()
    }

    private fun scheduleReconnect(delay: Long = reconnectDelay) {
        reconnectTask?.cancel(false)
        reconnectTask = scheduler.schedule({ tryReconnect() }, delay, TimeUnit.SECONDS)
    }

    private fun tryReconnect() {
        synchronized(this) {
            if (host == null || connected || pairing) return
            try {
                openSession()
                return
            } catch (e: NeedsPairingException) {
                if (e.definite) {
                    // TV가 이 휴대폰을 지웠음 → 이때만 다시 페어링 (코드 표시)
                    tvId?.let { prefs.pairedIds = prefs.pairedIds - it }
                    runCatching { startPairing() }
                    return
                }
            } catch (_: Exception) {
            }
            failures++
            // 몇 번 실패하면 TV IP가 바뀌었을 수 있으니 같은 TV(ID)를 다시 찾아봅니다
            if (failures % 3 == 0) relocate()
            reconnectDelay = minOf(reconnectDelay * 2, 15)
            scheduleReconnect()
        }
    }

    /** 같은 TV ID를 가진 기기를 네트워크에서 찾아 IP를 갱신합니다. */
    private fun relocate(): Boolean {
        val id = tvId ?: return false
        val found = runCatching { rediscover() }.getOrDefault(emptyList()).firstOrNull { it.id == id } ?: return false
        if (found.host != host) {
            host = found.host
            prefs.host = found.host
            onChange()
        }
        return true
    }

    /** 앱이 다시 화면에 나왔을 때: 끊겨 있으면 즉시 재연결, 처음 실행이면 저장된 TV에 자동 연결. */
    fun resume() {
        if (host != null && !connected && !pairing) {
            scheduleReconnect(0)
            return
        }
        if (host != null) return
        val saved = prefs.host ?: return
        // 페어링된 TV면 connect가 실패해도 "reconnecting"으로 남아 재시도하고, IP가 바뀌었으면 다시 찾아냅니다.
        scheduler.execute { runCatching { connect(saved) } }
    }

    @Synchronized
    fun disconnect(notify: Boolean = true) {
        reconnectTask?.cancel(false)
        session?.close(); session = null
        pairingSession?.close(); pairingSession = null
        connected = false; pairing = false
        if (notify) { host = null; name = null; tvId = null; onChange() }
    }

    private fun require(): RemoteSession =
        session.takeIf { connected } ?: throw TvException("TV에 연결되어 있지 않습니다")

    fun key(key: String, direction: String = "SHORT") = require().sendKey(key, direction)
    fun text(text: String) = require().sendText(text)
    fun launch(link: String) = require().launchApp(link)
}
