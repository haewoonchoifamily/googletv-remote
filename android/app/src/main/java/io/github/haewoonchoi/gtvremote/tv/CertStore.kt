package io.github.haewoonchoi.gtvremote.tv

import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.asn1.x509.BasicConstraints
import org.bouncycastle.asn1.x509.Extension
import org.bouncycastle.asn1.x509.GeneralName
import org.bouncycastle.asn1.x509.GeneralNames
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.jce.provider.BouncyCastleProvider
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.io.File
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.Date
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/**
 * TV에 제시할 클라이언트 인증서(자체 서명, RSA 2048)를 만들고 보관합니다.
 * 페어링이 끝나면 TV는 이 인증서를 기억하므로, 앱을 지우기 전까지 다시 페어링할 필요가 없습니다.
 */
class CertStore(private val dir: File) {
    private val file = File(dir, "client.p12")
    private val password = "gtvremote".toCharArray()
    private var keyStore: KeyStore? = null

    @Synchronized
    fun load(): KeyStore {
        keyStore?.let { return it }
        val ks = KeyStore.getInstance("PKCS12")
        if (file.exists()) {
            try {
                file.inputStream().use { ks.load(it, password) }
                keyStore = ks
                return ks
            } catch (e: Exception) {
                file.delete()
            }
        }
        ks.load(null, null)
        val kpg = KeyPairGenerator.getInstance("RSA")
        kpg.initialize(2048, SecureRandom())
        val kp = kpg.generateKeyPair()
        // 인증서마다 고유한 이름: TV가 같은 이름의 인증서끼리 헷갈려 기존 페어링을 덮어쓰지 않도록
        val name = X500Name("CN=atvremote-" + java.util.UUID.randomUUID().toString().take(8))
        val now = System.currentTimeMillis()
        val bc = BouncyCastleProvider()
        val builder = JcaX509v3CertificateBuilder(
            name, BigInteger.valueOf(now), Date(now - 86_400_000L),
            Date(now + 10L * 365 * 86_400_000L), name, kp.public,
        )
            .addExtension(Extension.basicConstraints, false, BasicConstraints(0))
            .addExtension(Extension.subjectAlternativeName, false,
                GeneralNames(GeneralName(GeneralName.dNSName, "atvremote")))
        val signer = JcaContentSignerBuilder("SHA256withRSA").setProvider(bc).build(kp.private)
        val cert = JcaX509CertificateConverter().setProvider(bc).getCertificate(builder.build(signer))
        ks.setKeyEntry(ALIAS, kp.private, password, arrayOf(cert))
        dir.mkdirs()
        file.outputStream().use { ks.store(it, password) }
        keyStore = ks
        return ks
    }

    /**
     * 앱에 함께 들어 있는 가족 공용 인증서로 바꿉니다. 모든 휴대폰이 같은 인증서를 쓰므로
     * TV는 한 번 페어링하면 모든 휴대폰을 같은 기기로 인식합니다.
     * @return 실제로 바뀌었으면 true (이 휴대폰의 기존 페어링 기록은 더 이상 유효하지 않음)
     */
    @Synchronized
    fun adoptShared(bytes: ByteArray): Boolean {
        if (file.exists() && file.readBytes().contentEquals(bytes)) return false
        val ks = KeyStore.getInstance("PKCS12")
        bytes.inputStream().use { ks.load(it, password) } // 형식 확인
        dir.mkdirs()
        file.writeBytes(bytes)
        keyStore = ks
        return true
    }

    val certificate: X509Certificate get() = load().getCertificate(ALIAS) as X509Certificate
    val privateKey: PrivateKey get() = load().getKey(ALIAS, password) as PrivateKey

    fun sslContext(): SSLContext {
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        kmf.init(load(), password)
        val ctx = SSLContext.getInstance("TLS")
        ctx.init(kmf.keyManagers, arrayOf<TrustManager>(TrustAll), SecureRandom())
        return ctx
    }

    /** TV는 자체 서명 인증서를 쓰므로 서버 인증서는 검증하지 않습니다 (공식 앱과 동일한 방식). */
    private object TrustAll : X509TrustManager {
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
        override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf()
    }

    companion object {
        private const val ALIAS = "client"
    }
}
