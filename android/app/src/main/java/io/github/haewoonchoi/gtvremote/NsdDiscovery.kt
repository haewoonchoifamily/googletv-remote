package io.github.haewoonchoi.gtvremote

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import java.net.Inet4Address
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** mDNS로 찾은 후보. remote=true면 TV 리모컨 서비스 자체, false면 캐스트 기기(리모컨 포트 확인 필요). */
data class NsdCandidate(val host: String, val name: String, val remote: Boolean)

/**
 * Google TV가 mDNS로 알리는 서비스를 찾습니다.
 * - _androidtvremote2._tcp : 리모컨 서비스
 * - _googlecast._tcp       : 모든 Google TV/Chromecast가 알림 (이름은 TXT의 fn)
 */
class NsdDiscovery(private val context: Context) {

    @Suppress("DEPRECATION")
    fun discover(durationMs: Long = 4000): List<NsdCandidate> {
        val nsd = context.getSystemService(Context.NSD_SERVICE) as NsdManager
        val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        val lock = wifi.createMulticastLock("gtvremote-mdns").apply { setReferenceCounted(false); acquire() }
        val found = ConcurrentHashMap<String, NsdCandidate>()
        val toResolve = LinkedBlockingQueue<NsdServiceInfo>()
        val listeners = SERVICES.map { type ->
            object : NsdManager.DiscoveryListener {
                override fun onDiscoveryStarted(serviceType: String) {}
                override fun onDiscoveryStopped(serviceType: String) {}
                override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {}
                override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
                override fun onServiceLost(serviceInfo: NsdServiceInfo) {}
                override fun onServiceFound(serviceInfo: NsdServiceInfo) { toResolve.offer(serviceInfo) }
            }.also { l -> runCatching { nsd.discoverServices(type, NsdManager.PROTOCOL_DNS_SD, l) } }
        }
        try {
            val deadline = System.currentTimeMillis() + durationMs
            // resolveService는 동시에 하나만 가능하므로 순서대로 처리
            while (true) {
                val left = deadline - System.currentTimeMillis()
                if (left <= 0) break
                val info = toResolve.poll(left, TimeUnit.MILLISECONDS) ?: break
                val c = resolve(nsd, info) ?: continue
                val prev = found[c.host]
                // 리모컨 서비스 정보가 있으면 우선, 이름은 캐스트의 친근한 이름(fn)이 있으면 그걸 사용
                found[c.host] = when {
                    prev == null -> c
                    c.remote && !prev.remote -> NsdCandidate(c.host, prev.name, true)
                    else -> prev
                }
            }
        } catch (_: Exception) {
        } finally {
            listeners.forEach { l -> runCatching { nsd.stopServiceDiscovery(l) } }
            runCatching { lock.release() }
        }
        return found.values.toList()
    }

    @Suppress("DEPRECATION")
    private fun resolve(nsd: NsdManager, info: NsdServiceInfo): NsdCandidate? {
        val result = LinkedBlockingQueue<Any>()
        try {
            nsd.resolveService(info, object : NsdManager.ResolveListener {
                override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) { result.offer(Unit) }
                override fun onServiceResolved(serviceInfo: NsdServiceInfo) { result.offer(serviceInfo) }
            })
        } catch (_: Exception) { return null }
        val r = result.poll(2, TimeUnit.SECONDS) as? NsdServiceInfo ?: return null
        val addr = r.host as? Inet4Address ?: return null
        val remote = r.serviceType.contains("androidtvremote2")
        val fn = r.attributes["fn"]?.toString(Charsets.UTF_8)?.takeIf { it.isNotBlank() }
        return NsdCandidate(addr.hostAddress!!, fn ?: r.serviceName, remote)
    }

    companion object {
        // 끝에 점(.)을 붙이면 일부 Android 버전에서 검색 시작이 실패합니다.
        private val SERVICES = listOf("_androidtvremote2._tcp", "_googlecast._tcp")
    }
}
