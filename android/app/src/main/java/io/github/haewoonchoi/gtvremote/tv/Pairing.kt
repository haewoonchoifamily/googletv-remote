package io.github.haewoonchoi.gtvremote.tv

import java.io.Closeable
import java.io.IOException
import java.math.BigInteger
import java.net.InetSocketAddress
import java.security.MessageDigest
import java.security.cert.X509Certificate
import java.security.interfaces.RSAPublicKey
import javax.net.ssl.SSLSocket

/**
 * 페어링 프로토콜 (polo). start() 하면 TV 화면에 6자리 코드가 뜨고, finish(code)로 완료합니다.
 */
class PairingSession(
    private val host: String,
    private val certs: CertStore,
    private val clientName: String,
    private val port: Int = PAIR_PORT,
) : Closeable {
    private var socket: SSLSocket? = null
    private lateinit var serverCert: X509Certificate

    /** 페어링 중인 TV의 고유 ID (TV 인증서 지문). start() 이후 사용 가능. */
    val tvId: String get() = TvInfo.idFromCert(serverCert)

    fun start() {
        val s = try {
            (certs.sslContext().socketFactory.createSocket() as SSLSocket).also {
                it.connect(InetSocketAddress(host, port), 5000)
                it.soTimeout = 10_000
                it.startHandshake()
            }
        } catch (e: IOException) {
            throw CannotConnectException("TV($host)에 연결할 수 없습니다", e)
        }
        socket = s
        serverCert = s.session.peerCertificates[0] as X509Certificate

        send { msg(10) { string(1, "atvremote"); string(2, clientName) } }
        expect(11)
        send {
            msg(20) {
                msg(1) { uint(1, ENCODING_HEX); uint(2, 6) }
                uint(3, ROLE_INPUT)
            }
        }
        expect(20)
        send {
            msg(30) {
                msg(1) { uint(1, ENCODING_HEX); uint(2, 6) }
                uint(2, ROLE_INPUT)
            }
        }
        expect(31)
    }

    fun finish(rawCode: String) {
        val code = rawCode.trim().uppercase()
        if (!Regex("^[0-9A-F]{6}$").matches(code)) throw InvalidCodeException("6자리 코드(0-9, A-F)를 입력하세요")
        val secret = computeSecret(certs.certificate, serverCert, code)
        if ((secret[0].toInt() and 0xFF) != code.substring(0, 2).toInt(16)) {
            throw InvalidCodeException("코드가 틀렸습니다. TV 화면의 코드를 다시 확인하세요")
        }
        send { msg(40) { bytes(1, secret) } }
        expect(41)
        close()
    }

    private fun send(block: ProtoWriter.() -> Unit) {
        val w = ProtoWriter().uint(1, 2).uint(2, STATUS_OK)
        w.block()
        Framing.write(socket!!.outputStream, w.toByteArray())
    }

    private fun expect(field: Int): ProtoMsg {
        val m = try {
            Framing.read(socket!!.inputStream)
        } catch (e: IOException) {
            throw TvException("TV가 페어링을 취소했습니다. 다시 시도하세요", e)
        }
        val status = m.int(2, STATUS_OK)
        if (status == STATUS_BAD_SECRET) throw InvalidCodeException("코드가 틀렸습니다")
        if (status != STATUS_OK) throw TvException("페어링 실패 (status $status)")
        if (!m.has(field)) throw TvException("예상치 못한 응답: $m")
        return m
    }

    override fun close() {
        try { socket?.close() } catch (_: IOException) {}
        socket = null
    }

    companion object {
        const val PAIR_PORT = 6467
        private const val STATUS_OK = 200
        private const val STATUS_BAD_SECRET = 402
        private const val ENCODING_HEX = 3
        private const val ROLE_INPUT = 1

        private fun unsigned(n: BigInteger): ByteArray {
            val b = n.toByteArray()
            var i = 0
            while (i < b.size - 1 && b[i] == 0.toByte()) i++
            return b.copyOfRange(i, b.size)
        }

        /** SHA-256(클라이언트 modulus, exponent, 서버 modulus, exponent, 코드 뒤 4자리). */
        fun computeSecret(client: X509Certificate, server: X509Certificate, code: String): ByteArray {
            val c = client.publicKey as RSAPublicKey
            val s = server.publicKey as RSAPublicKey
            val md = MessageDigest.getInstance("SHA-256")
            md.update(unsigned(c.modulus))
            md.update(unsigned(c.publicExponent))
            md.update(unsigned(s.modulus))
            md.update(unsigned(s.publicExponent))
            md.update(code.substring(2).chunked(2).map { it.toInt(16).toByte() }.toByteArray())
            return md.digest()
        }
    }
}

/** TV 인증서의 subject에서 기기 이름을 꺼냅니다 (페어링 전에도 가능). */
object TvInfo {
    /** TV 인증서 SHA-256 지문 앞 16자리. IP가 바뀌어도 같은 TV를 알아보는 데 씁니다. */
    fun idFromCert(cert: X509Certificate): String =
        MessageDigest.getInstance("SHA-256").digest(cert.encoded)
            .joinToString("") { "%02x".format(it) }.take(16)

    fun nameFromCert(cert: X509Certificate): String? {
        val dn = cert.subjectX500Principal.getName("RFC2253")
        val rdns = splitRdn(dn)
        val cn = rdns["CN"] ?: ""
        val dnq = rdns["2.5.4.46"] ?: rdns["DNQ"] ?: ""
        val name = when {
            dnq.isNotEmpty() -> dnq.split("/").last()
            cn.split("/").size > 1 -> cn.split("/").let { it[it.size - 2] }
            else -> cn
        }
        return name.ifBlank { null }
    }

    private fun splitRdn(dn: String): Map<String, String> {
        val out = HashMap<String, String>()
        var i = 0
        val sb = StringBuilder()
        val parts = mutableListOf<String>()
        while (i < dn.length) {
            val ch = dn[i]
            if (ch == '\\' && i + 1 < dn.length) { sb.append(ch).append(dn[i + 1]); i += 2; continue }
            if (ch == ',') { parts += sb.toString(); sb.clear() } else sb.append(ch)
            i++
        }
        parts += sb.toString()
        for (p in parts) {
            val eq = p.indexOf('=')
            if (eq > 0) out[p.substring(0, eq).trim().uppercase()] = unescape(p.substring(eq + 1))
        }
        return out
    }

    private fun unescape(v: String): String {
        if (v.startsWith("#")) return v
        val bytes = java.io.ByteArrayOutputStream()
        var i = 0
        while (i < v.length) {
            val ch = v[i]
            if (ch == '\\' && i + 1 < v.length) {
                val hex = v.substring(i + 1, minOf(i + 3, v.length))
                if (hex.length == 2 && hex.all { it.isDigit() || it.uppercaseChar() in 'A'..'F' }) {
                    bytes.write(hex.toInt(16)); i += 3; continue
                }
                bytes.write(v[i + 1].toString().toByteArray(Charsets.UTF_8)); i += 2; continue
            }
            bytes.write(ch.toString().toByteArray(Charsets.UTF_8)); i++
        }
        return bytes.toString("UTF-8")
    }
}
