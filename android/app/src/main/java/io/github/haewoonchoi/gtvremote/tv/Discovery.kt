package io.github.haewoonchoi.gtvremote.tv

import java.io.IOException
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.security.cert.X509Certificate
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLSocket

data class FoundTv(val host: String, val name: String, val id: String? = null)
data class TvIdentity(val name: String?, val id: String)

/** 휴대폰의 IPv4 주소와 네트워크 접두사 길이 (예: 192.168.0.12/24). */
data class LocalNet(val ip: String, val prefix: Int) {
    override fun toString() = "$ip/$prefix"

    /** 스캔할 주소 목록. 너무 넓은 망은 내 주소 주변 /22(최대 1022곳)로 제한합니다. */
    fun hosts(): List<String> {
        val p = prefix.coerceIn(22, 30)
        val me = ip.split('.').map { it.toInt() }.fold(0L) { a, b -> (a shl 8) or b.toLong() }
        val mask = (0xFFFFFFFFL shl (32 - p)) and 0xFFFFFFFFL
        val net = me and mask
        val count = 1L shl (32 - p)
        return (1 until count - 1).map { net + it }.filter { it != me }.map { v ->
            "${(v shr 24) and 255}.${(v shr 16) and 255}.${(v shr 8) and 255}.${v and 255}"
        }
    }
}

data class ScanReport(val tvs: List<FoundTv>, val scanned: Int, val responded: Int)

/** mDNS가 막힌 공유기용: 같은 대역에서 TV 리모컨 포트(6466/6467)가 열린 기기를 찾습니다. */
object SubnetScanner {
    fun localNets(): List<LocalNet> = NetworkInterface.getNetworkInterfaces().toList()
        .filter { runCatching { it.isUp && !it.isLoopback && !it.isVirtual }.getOrDefault(false) }
        .flatMap { it.interfaceAddresses.toList() }
        .filter { it.address is Inet4Address && it.address.isSiteLocalAddress }
        .map { LocalNet(it.address.hostAddress!!, it.networkPrefixLength.toInt().takeIf { p -> p in 1..32 } ?: 24) }
        .distinctBy { it.ip }

    fun scan(certs: CertStore, nets: List<LocalNet> = localNets(), port: Int = PairingSession.PAIR_PORT): List<FoundTv> =
        scanReport(certs, nets, listOf(port)).tvs

    fun scanReport(
        certs: CertStore,
        nets: List<LocalNet> = localNets(),
        ports: List<Int> = listOf(PairingSession.PAIR_PORT, RemoteSession.API_PORT),
        timeoutMs: Int = 1200,
    ): ScanReport {
        val targets = nets.flatMap { it.hosts() }.distinct()
        if (targets.isEmpty()) return ScanReport(emptyList(), 0, 0)
        val pool = Executors.newFixedThreadPool(128)
        try {
            val open = pool.invokeAll(targets.map { ip ->
                // 느린 기기를 위해 한 번 더 시도
                Callable { if (ports.any { p -> portOpen(ip, p, timeoutMs) || portOpen(ip, p, timeoutMs) }) ip else null }
            }).mapNotNull { runCatching { it.get() }.getOrNull() }
            val tvs = pool.invokeAll(open.map { ip ->
                Callable { readInfo(certs, ip, ports.first()).let { FoundTv(ip, it?.name ?: "Android TV ($ip)", it?.id) } }
            }, 15, TimeUnit.SECONDS).mapNotNull { runCatching { it.get() }.getOrNull() }
            return ScanReport(tvs, targets.size, open.size)
        } finally {
            pool.shutdownNow()
        }
    }

    fun portOpen(ip: String, port: Int, timeoutMs: Int): Boolean = try {
        Socket().use { it.connect(InetSocketAddress(ip, port), timeoutMs); true }
    } catch (_: IOException) { false }

    /** TLS 핸드셰이크만 해서 TV 인증서의 기기 이름과 ID를 읽습니다 (페어링 불필요). */
    fun readInfo(certs: CertStore, ip: String, port: Int = PairingSession.PAIR_PORT): TvIdentity? = try {
        (certs.sslContext().socketFactory.createSocket() as SSLSocket).use { s ->
            s.connect(InetSocketAddress(ip, port), 2000)
            s.soTimeout = 3000
            s.startHandshake()
            val cert = s.session.peerCertificates[0] as X509Certificate
            TvIdentity(TvInfo.nameFromCert(cert), TvInfo.idFromCert(cert))
        }
    } catch (_: Exception) { null }

    fun readName(certs: CertStore, ip: String, port: Int = PairingSession.PAIR_PORT): String? = readInfo(certs, ip, port)?.name
}
