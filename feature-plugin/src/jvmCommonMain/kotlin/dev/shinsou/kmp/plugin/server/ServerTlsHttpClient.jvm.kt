package dev.shinsou.kmp.plugin.server

import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.internal.tls.OkHostnameVerifier
import java.net.InetAddress
import java.net.Proxy
import java.net.Socket
import java.net.UnknownHostException
import java.security.KeyStore
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.time.Duration
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLSession
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509ExtendedTrustManager
import javax.net.ssl.X509TrustManager

/** OkHttp hands every byte to [ServerHttpClient]'s bounded read, which reports a body over the cap itself. */
internal actual fun isServerBodyCapError(error: Throwable): Boolean = false

internal actual fun serverBodyCapStatus(error: Throwable): Int? = null

internal actual val serverRequestCapHeader: String? = null

internal actual fun createServerPlatformHttpClient(policy: ServerConnectionPolicy, trust: ServerTlsTrust): HttpClient {
    val trustManager = PinningTrustManager(systemTrustManager(), trust, policy.forConfiguredOrigin)
    val sslContext = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trustManager), null) }
    val okHttp = OkHttpClient.Builder()
        // A proxy would resolve the name itself, out of reach of [PolicyDns].
        .proxy(Proxy.NO_PROXY)
        .dns(PolicyDns(policy))
        .sslSocketFactory(sslContext.socketFactory, trustManager)
        .hostnameVerifier(PinningHostnameVerifier(trust, policy.forConfiguredOrigin))
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(Duration.ofSeconds(20))
        .readTimeout(Duration.ofSeconds(45))
        .callTimeout(Duration.ofMinutes(10))
        .build()
    // OkHttp negotiates and decodes gzip itself.
    return HttpClient(OkHttp) {
        expectSuccess = false
        followRedirects = false
        install(HttpTimeout) {
            connectTimeoutMillis = 20_000
            socketTimeoutMillis = 45_000
        }
        engine { preconfigured = okHttp }
    }
}

/**
 * The lookup the socket connects with, checked by [ServerConnectionPolicy] (ADR-0014 §5.2): the
 * answers judged are the answers used, so DNS rebinding between the check and the connection is
 * not possible. A refused lookup is an [UnknownHostException], which OkHttp reports as a failed call.
 */
internal class PolicyDns(
    private val policy: ServerConnectionPolicy,
    private val system: (String) -> List<InetAddress> = { host -> InetAddress.getAllByName(host).toList() },
) : Dns {
    override fun lookup(hostname: String): List<InetAddress> {
        val answers = system(hostname)
        val literals = answers.mapNotNull { address -> InetAddress.getByAddress(address.address).hostAddress }
        try {
            policy.checkAnswers(hostname, literals)
        } catch (refused: ServerHttpException) {
            throw UnknownHostException("$hostname: ${refused.message}").apply { initCause(refused) }
        }
        return answers
    }
}

private fun systemTrustManager(): X509ExtendedTrustManager {
    val factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
    factory.init(null as KeyStore?)
    return factory.trustManagers.filterIsInstance<X509ExtendedTrustManager>().first()
}

internal fun sha256Hex(bytes: ByteArray): String = hexOf(MessageDigest.getInstance("SHA-256").digest(bytes))

private fun X509Certificate.toServerCertificate(): ServerCertificate = ServerCertificate(
    sha256 = sha256Hex(encoded),
    subject = subjectX500Principal.name,
    issuer = issuerX500Principal.name,
    notBeforeEpochMillis = notBefore?.time,
    notAfterEpochMillis = notAfter?.time,
)

/**
 * [ServerTlsTrust] on the JVM. The pin and the recording of refused certificates apply to the
 * configured host only; every other host gets the system's verdict unchanged. On the configured
 * origin's own client ([originClient]) every peer is the configured host, whatever spelling the
 * handshake reports; on the other client the peer host from the handshake decides.
 */
internal class PinningTrustManager(
    private val system: X509ExtendedTrustManager,
    private val trust: ServerTlsTrust,
    private val originClient: Boolean = false,
) : X509ExtendedTrustManager() {
    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?): Unit = refuseClient()

    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?): Unit = refuseClient()

    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?): Unit = refuseClient()

    // Without a socket the peer is unknown; it is never treated as the configured host.
    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
        check(chain, null) { system.checkServerTrusted(chain, authType) }
    }

    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) {
        check(chain, (socket as? SSLSocket)?.handshakeSession?.peerHost) { system.checkServerTrusted(chain, authType, socket) }
    }

    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?) {
        check(chain, engine?.peerHost) { system.checkServerTrusted(chain, authType, engine) }
    }

    override fun getAcceptedIssuers(): Array<X509Certificate> = system.acceptedIssuers

    @Suppress("ThrowsCount") // one refusal per trust rule
    private fun check(chain: Array<out X509Certificate>?, peerHost: String?, systemCheck: () -> Unit) {
        val leaf = chain?.firstOrNull() ?: throw CertificateException("Server sent no certificate")
        if (!originClient && !trust.isConfiguredHost(peerHost)) {
            systemCheck()
            return
        }
        if (trust.pinnedSha256 != null) {
            // A pinned server must present exactly the confirmed leaf, even if the system would
            // trust another one: a changed certificate is confirmed again (ADR-0014 §5.4-3).
            if (!trust.matchesPin(sha256Hex(leaf.encoded))) {
                trust.recordRejected(leaf.toServerCertificate())
                throw CertificateException("The server certificate changed")
            }
            leaf.checkValidity()
            return
        }
        try {
            systemCheck()
        } catch (systemFailure: CertificateException) {
            trust.recordRejected(leaf.toServerCertificate())
            throw systemFailure
        }
    }

    private fun refuseClient(): Nothing = throw CertificateException("Client certificates are not accepted")
}

/**
 * The normal name check, plus the pin: for the configured host with a confirmed fingerprint the
 * leaf must match it here too, so the pin holds even if the trust manager saw the peer under a
 * spelling it did not recognise. On the origin's own client the pin always applies. A pinned leaf may stand in for the name check only when the URL
 * host is the configured IP literal and the certificate does not list it (a LAN server reached by address).
 */
internal class PinningHostnameVerifier(
    private val trust: ServerTlsTrust,
    /** The configured origin's own client: every host it reaches is the configured one. */
    private val originClient: Boolean = false,
) : HostnameVerifier {
    @Suppress("ReturnCount") // the pin, the name check and the IP-literal case answer in turn
    override fun verify(hostname: String, session: SSLSession): Boolean {
        val configured = originClient || trust.isConfiguredHost(hostname)
        val pinned = configured && trust.pinnedSha256 != null
        if (pinned) {
            val leaf = session.peerCertificates.firstOrNull() as? X509Certificate ?: return false
            if (!trust.matchesPin(sha256Hex(leaf.encoded))) {
                trust.recordRejected(leaf.toServerCertificate())
                return false
            }
        }
        if (OkHostnameVerifier.verify(hostname, session)) return true
        if (configured && !pinned && isIpLiteral(hostname)) {
            // Reached by its address with a certificate that names only DNS names (a trusted chain
            // the name check refuses): refused now, but offered for confirmation as an unknown one is,
            // so the pin that lets the address stand in for the name can be given.
            (session.peerCertificates.firstOrNull() as? X509Certificate)?.let { trust.recordRejected(it.toServerCertificate()) }
        }
        return pinned && isIpLiteral(hostname)
    }

    private fun isIpLiteral(host: String): Boolean =
        host.contains(':') || host.split('.').let { parts -> parts.size == 4 && parts.all { it.toIntOrNull() in 0..255 } }
}
