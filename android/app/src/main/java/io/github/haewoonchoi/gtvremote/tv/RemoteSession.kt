package io.github.haewoonchoi.gtvremote.tv

import java.io.Closeable
import java.io.IOException
import java.net.InetSocketAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException
import javax.net.ssl.SSLSocket

data class VolumeInfo(val level: Int, val max: Int, val muted: Boolean)
data class DeviceInfo(val manufacturer: String, val model: String, val swVersion: String)

interface RemoteListener {
    fun onStateChanged()
    fun onDisconnected(error: Throwable?)
}

/**
 * 명령 채널 (포트 6466). TV가 보내는 설정/핑/상태 메시지에 응답하고, 키·텍스트·앱 실행을 보냅니다.
 */
class RemoteSession(
    val host: String,
    private val certs: CertStore,
    private val listener: RemoteListener,
    private val port: Int = API_PORT,
) : Closeable {
    @Volatile var isOn: Boolean? = null; private set
    @Volatile var currentApp: String? = null; private set
    @Volatile var volume: VolumeInfo? = null; private set
    @Volatile var device: DeviceInfo? = null; private set

    private var socket: SSLSocket? = null
    private val writer = Executors.newSingleThreadExecutor()
    private var imeCounter = 0
    private var imeFieldCounter = 0
    private var activeFeatures = FEATURES
    @Volatile private var closedByUser = false

    /** 연결하고 TV가 remote_start를 보낼 때까지 기다립니다. */
    fun connect() {
        val s = try {
            (certs.sslContext().socketFactory.createSocket() as SSLSocket).also {
                it.connect(InetSocketAddress(host, port), 5000)
                it.soTimeout = IDLE_TIMEOUT_MS
                it.startHandshake()
            }
        } catch (e: SSLException) {
            throw NeedsPairingException(e, definite = isCertRejection(e))
        } catch (e: IOException) {
            throw CannotConnectException("TV($host)에 연결할 수 없습니다", e)
        }
        socket = s
        val started = CountDownLatch(1)
        var earlyError: Throwable? = null
        var gotMessage = false
        Thread({
            var error: Throwable? = null
            try {
                while (true) { val m = Framing.read(s.inputStream); gotMessage = true; handle(m, started) }
            } catch (e: Throwable) {
                error = e
            }
            if (started.count > 0) { earlyError = error; started.countDown(); return@Thread }
            shutdown()
            if (!closedByUser) listener.onDisconnected(error)
        }, "tv-remote-reader").apply { isDaemon = true }.start()

        if (!started.await(10, TimeUnit.SECONDS)) {
            close(); throw TvException("TV 응답이 없습니다")
        }
        earlyError?.let { e ->
            close()
            // TLS 1.3에서는 미등록 인증서 거부가 핸드셰이크 직후 첫 읽기에서 드러납니다.
            // 메시지를 하나도 받기 전에 끊기면 TV가 인증서를 거부한 것으로 봅니다.
            if (e is SSLException) throw NeedsPairingException(e, definite = isCertRejection(e))
            if (e is java.io.EOFException && !gotMessage) throw NeedsPairingException(e, definite = false)
            throw TvException("연결이 끊어졌습니다", e)
        }
    }

    private fun handle(m: ProtoMsg, started: CountDownLatch) {
        when {
            m.has(1) -> {
                val cfg = m.msg(1)!!
                cfg.msg(2)?.let { d ->
                    device = DeviceInfo(d.string(2) ?: "", d.string(1) ?: "", d.string(6) ?: "")
                }
                activeFeatures = FEATURES and cfg.int(1)
                send {
                    msg(1) {
                        uint(1, activeFeatures)
                        msg(2) { uint(3, 1); string(4, "1"); string(5, "atvremote"); string(6, "1.0.0") }
                    }
                }
            }
            m.has(2) -> send { msg(2) { uint(1, activeFeatures) } }
            m.has(8) -> send { msg(9) { uint(1, m.msg(8)!!.long(1)) } }
            m.has(20) -> {
                currentApp = m.msg(20)!!.msg(1)?.string(12)?.ifEmpty { null } ?: currentApp
                listener.onStateChanged()
            }
            m.has(21) -> {
                val b = m.msg(21)!!
                imeCounter = b.int(1); imeFieldCounter = b.int(2)
            }
            m.has(40) -> {
                isOn = m.msg(40)!!.bool(1)
                started.countDown()
                listener.onStateChanged()
            }
            m.has(50) -> {
                val v = m.msg(50)!!
                volume = VolumeInfo(v.int(7), v.int(6), v.bool(8))
                listener.onStateChanged()
            }
        }
    }

    private fun send(block: ProtoWriter.() -> Unit) {
        val bytes = ProtoWriter().apply(block).toByteArray()
        val s = socket ?: throw TvException("TV에 연결되어 있지 않습니다")
        try {
            writer.execute {
                try { Framing.write(s.outputStream, bytes) } catch (_: IOException) { /* 리더 스레드가 처리 */ }
            }
        } catch (e: java.util.concurrent.RejectedExecutionException) {
            throw TvException("연결이 끊어졌습니다", e)
        }
    }

    fun sendKey(key: String, direction: String = "SHORT") {
        val code = Keys.code(key) ?: throw IllegalArgumentException("알 수 없는 키: $key")
        val dir = when (direction.uppercase()) { "START_LONG" -> 1; "END_LONG" -> 2; else -> 3 }
        send { msg(10) { uint(1, code); uint(2, dir) } }
    }

    fun sendText(text: String) {
        if (text.isEmpty()) return
        val pos = text.length - 1
        send {
            msg(21) {
                uint(1, imeCounter); uint(2, imeFieldCounter)
                msg(3) { uint(1, 1); msg(2) { uint(1, pos); uint(2, pos); string(3, text) } }
            }
        }
    }

    fun launchApp(linkOrPackage: String) {
        val link = if (Regex("^[a-zA-Z][a-zA-Z0-9+.-]*:").containsMatchIn(linkOrPackage)) linkOrPackage
                   else "market://launch?id=$linkOrPackage"
        send { msg(90) { string(1, link) } }
    }

    private fun shutdown() {
        try { socket?.close() } catch (_: IOException) {}
        writer.shutdown()
    }

    /** 사용자가 직접 끊을 때: onDisconnected 콜백을 부르지 않습니다. */
    override fun close() {
        closedByUser = true
        shutdown()
    }

    companion object {
        const val API_PORT = 6466

        /** TV가 인증서를 명확히 거부한 경우만 true. Android(Conscrypt)는 일반 I/O 오류도 SSLException으로 감쌉니다. */
        fun isCertRejection(e: Throwable): Boolean {
            var t: Throwable? = e
            while (t != null) {
                val m = (t.message ?: "").lowercase()
                if ("certificate" in m || "unknown_ca" in m || "fatal alert" in m || "handshake_failure" in m) return true
                t = t.cause
            }
            return false
        }
        private const val IDLE_TIMEOUT_MS = 16_000 // TV는 5초마다 ping을 보냄
        // PING | KEY | IME | POWER | VOLUME | APP_LINK
        private const val FEATURES = 1 or 2 or 4 or 32 or 64 or 512
    }
}

object Keys {
    private val map = mapOf(
        "POWER" to 26, "TV_INPUT" to 178, "SETTINGS" to 176,
        "DPAD_UP" to 19, "DPAD_DOWN" to 20, "DPAD_LEFT" to 21, "DPAD_RIGHT" to 22, "DPAD_CENTER" to 23,
        "BACK" to 4, "HOME" to 3, "ASSIST" to 219, "SEARCH" to 84, "MENU" to 82,
        "VOLUME_UP" to 24, "VOLUME_DOWN" to 25, "VOLUME_MUTE" to 164,
        "MEDIA_PLAY_PAUSE" to 85, "MEDIA_PREVIOUS" to 88, "MEDIA_NEXT" to 87,
        "MEDIA_REWIND" to 89, "MEDIA_FAST_FORWARD" to 90, "MEDIA_STOP" to 86,
        "CHANNEL_UP" to 166, "CHANNEL_DOWN" to 167, "TV" to 170,
        "TV_TERRESTRIAL_ANALOG" to 235, "TV_TERRESTRIAL_DIGITAL" to 236, "TV_ANTENNA_CABLE" to 242,
        "TV_INPUT_HDMI_1" to 243, "TV_INPUT_HDMI_2" to 244, "TV_INPUT_HDMI_3" to 245, "TV_INPUT_HDMI_4" to 246,
        "ENTER" to 66, "DEL" to 67,
        "0" to 7, "1" to 8, "2" to 9, "3" to 10, "4" to 11, "5" to 12, "6" to 13, "7" to 14, "8" to 15, "9" to 16,
    )

    fun code(name: String): Int? = map[name.uppercase().removePrefix("KEYCODE_")] ?: name.toIntOrNull()
}
