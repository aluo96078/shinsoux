@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package dev.shinsou.kmp.plugin.server

import dev.shinsou.kmp.crypto.Sha256
import io.ktor.client.HttpClient
import io.ktor.client.engine.darwin.Darwin
import io.ktor.client.engine.ClientEngineClosedException
import io.ktor.client.engine.darwin.DarwinClientEngineConfig
import io.ktor.client.engine.darwin.DarwinHttpRequestException
import io.ktor.client.engine.darwin.KtorNSURLSessionDelegate
import io.ktor.client.plugins.HttpTimeout
import kotlinx.cinterop.COpaquePointerVar
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.readBytes
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.set
import kotlin.concurrent.AtomicInt
import kotlin.time.Clock
import kotlinx.coroutines.Job
import platform.CoreFoundation.CFArrayCreate
import platform.CoreFoundation.CFArrayGetCount
import platform.CoreFoundation.CFArrayGetValueAtIndex
import platform.CoreFoundation.CFDataGetBytePtr
import platform.CoreFoundation.CFDataGetLength
import platform.CoreFoundation.CFRelease
import platform.CoreFoundation.CFStringRef
import platform.CoreFoundation.kCFTypeArrayCallBacks
import platform.Foundation.CFBridgingRelease
import platform.Foundation.NSData
import platform.Foundation.NSError
import platform.Foundation.NSHTTPURLResponse
import platform.Foundation.NSURLAuthenticationChallenge
import platform.Foundation.NSNumber
import platform.Foundation.NSURLProtocol
import platform.Foundation.NSURLRequest
import platform.Foundation.numberWithLongLong
import platform.Foundation.setValue
import platform.Foundation.valueForHTTPHeaderField
import platform.Foundation.NSURLSessionDataDelegateProtocol
import platform.Foundation.NSURLSessionDataTask
import platform.Foundation.NSURLSessionTask
import platform.Foundation.NSURLAuthenticationMethodServerTrust
import platform.Foundation.NSURLCredential
import platform.Foundation.NSURLSessionAuthChallengeCancelAuthenticationChallenge
import platform.Foundation.NSURLSession
import platform.Foundation.NSURLSessionAuthChallengeDisposition
import platform.Foundation.NSURLSessionAuthChallengePerformDefaultHandling
import platform.Foundation.NSURLSessionAuthChallengeRejectProtectionSpace
import platform.Foundation.NSURLSessionAuthChallengeUseCredential
import platform.Foundation.NSURLSessionConfiguration
import platform.Foundation.credentialForTrust
import platform.Foundation.serverTrust
import platform.Foundation.length
import platform.Security.SecCertificateCopyData
import platform.darwin.NSObject
import platform.Security.SecCertificateCopySubjectSummary
import platform.Security.SecCertificateRef
import platform.Security.SecPolicyCreateBasicX509
import platform.Security.SecPolicyCreateSSL
import platform.Security.SecTrustCopyCertificateChain
import platform.Security.SecTrustEvaluateWithError
import platform.Security.SecTrustRef
import platform.Security.SecTrustSetAnchorCertificates
import platform.Security.SecTrustSetAnchorCertificatesOnly
import platform.Security.SecTrustSetPolicies

/**
 * NSURLSession resolves names itself, so [policy] cannot be applied to the answers it connects
 * to; [ServerHttpClient] checks them just before each request instead (ADR-0014 §5.2, known gap).
 * It never uses the system's proxy: an empty proxy dictionary connects directly, as the JVM
 * client's NO_PROXY does, so a credential or a URL key never passes through a proxy.
 *
 * The session is created here rather than by the engine: Ktor 3.2.3's Darwin engine never
 * invalidates a session it made, so every closed client would leave one behind. It keeps no
 * cookies, credentials or cache of its own: credentials are only ever sent as the headers
 * [ServerHttpClient] writes (so a challenge for anything but the server's certificate is refused
 * rather than answered from the system's store), and nothing sent with them is kept on disk.
 * Its delegate queue is Foundation's own serial one, so a response's data and completion arrive
 * in order.
 *
 * The session is invalidated once the client is closed and every native task it was given has
 * completed, never before: a task created on an invalidated session is a crash. A task is counted
 * from the engine's last step before it creates the task ([DarwinClientEngineConfig.configureRequest]
 * runs just then, on the same thread) to the session's own report that it completed, so a caller
 * that stops waiting (a cancellation) never ends the count while the engine may still create it.
 */
@Suppress("TooGenericExceptionCaught") // whatever fails, the session made for the client is invalidated and the error rethrown unchanged
internal actual fun createServerPlatformHttpClient(policy: ServerConnectionPolicy, trust: ServerTlsTrust): HttpClient {
    val delegate = KtorNSURLSessionDelegate { _, _, challenge, completionHandler -> answer(challenge, policy, trust, completionHandler) }
    val configuration = NSURLSessionConfiguration.defaultSessionConfiguration().apply {
        setHTTPCookieStorage(null)
        setURLCredentialStorage(null)
        setURLCache(null)
        // Empty, not null: null means the system's proxy settings, empty means none.
        setConnectionProxyDictionary(emptyMap<Any?, Any?>())
    }
    val lifetime = SessionLifetime()
    val session = NSURLSession.sessionWithConfiguration(
        configuration,
        CappedSessionDelegate(delegate, taskCompleted = lifetime::release),
        delegateQueue = null,
    )
    lifetime.attach(session)
    val client = try {
        HttpClient(Darwin) {
            expectSuccess = false
            followRedirects = false
            install(HttpTimeout) {
                connectTimeoutMillis = 20_000
                socketTimeoutMillis = 45_000
            }
            engine {
                usePreconfiguredSession(session, delegate)
                // The engine creates the request's task right after this, with nothing in between.
                configureRequest {
                    // The request's own cap travels as a property of the request, never as a header sent.
                    valueForHTTPHeaderField(SERVER_REQUEST_CAP_HEADER)?.let { cap ->
                        setValue(null, forHTTPHeaderField = SERVER_REQUEST_CAP_HEADER)
                        cap.toLongOrNull()?.let { NSURLProtocol.setProperty(NSNumber.numberWithLongLong(it), SERVER_REQUEST_CAP_HEADER, this) }
                    }
                    if (!lifetime.admit()) throw ClientEngineClosedException()
                }
            }
        }
    } catch (failure: Throwable) {
        session.invalidateAndCancel()
        throw failure
    }
    val engineJob = client.engine.coroutineContext[Job]
    if (engineJob == null) lifetime.close() else engineJob.invokeOnCompletion { lifetime.close() }
    return client
}

/**
 * Hands every callback to Ktor's [ktor] delegate, but ends a task once its body passes its
 * request's own cap ([serverRequestCapHeader], at most [ServerHttpClient.MAX_BODY_BYTES]): Ktor queues the chunks it receives without a bound, so a
 * response no request may keep never piles up in memory however fast it arrives. Ktor is told the
 * task failed with [SERVER_BODY_CAP_ERROR_DOMAIN] (so the read fails as too large, not as a
 * transport error) before the task is cancelled; the cancellation's own report then finds no
 * request in Ktor's hands. Smaller caps are [ServerHttpClient]'s, which cancels the call (and
 * with it the task) as soon as one is passed. [taskCompleted] runs once for every task, when the
 * session reports it complete. Callbacks arrive on the session's serial queue, so [received] and
 * [overflowed] need no lock.
 */
private class CappedSessionDelegate(
    private val ktor: KtorNSURLSessionDelegate,
    private val taskCompleted: () -> Unit,
) : NSObject(), NSURLSessionDataDelegateProtocol {
    private val received = mutableMapOf<NSURLSessionTask, Long>()
    private val overflowed = mutableSetOf<NSURLSessionTask>()

    override fun URLSession(session: NSURLSession, dataTask: NSURLSessionDataTask, didReceiveData: NSData) {
        if (dataTask in overflowed) return
        val total = (received[dataTask] ?: 0L) + didReceiveData.length.toLong()
        if (total > capOf(dataTask)) {
            received.remove(dataTask)
            overflowed += dataTask
            // The status the response came with, as the error's code: a refusal too large to read is still one.
            val status = (dataTask.response as? NSHTTPURLResponse)?.statusCode ?: 0L
            ktor.URLSession(session, dataTask, NSError.errorWithDomain(SERVER_BODY_CAP_ERROR_DOMAIN, code = status, userInfo = null))
            dataTask.cancel()
            return
        }
        received[dataTask] = total
        ktor.URLSession(session, dataTask, didReceiveData)
    }

    /** The request's own cap ([serverRequestCapHeader]), never above [ServerHttpClient.MAX_BODY_BYTES]. */
    private fun capOf(task: NSURLSessionTask): Long {
        val request = task.originalRequest ?: return ServerHttpClient.MAX_BODY_BYTES.toLong()
        val cap = (NSURLProtocol.propertyForKey(SERVER_REQUEST_CAP_HEADER, request) as? NSNumber)?.longLongValue
        return minOf(cap ?: Long.MAX_VALUE, ServerHttpClient.MAX_BODY_BYTES.toLong())
    }

    override fun URLSession(session: NSURLSession, task: NSURLSessionTask, didCompleteWithError: NSError?) {
        received.remove(task)
        try {
            // Ktor already has the failure of a task over the cap.
            if (!overflowed.remove(task)) ktor.URLSession(session, task, didCompleteWithError)
        } finally {
            taskCompleted()
        }
    }

    override fun URLSession(
        session: NSURLSession,
        task: NSURLSessionTask,
        willPerformHTTPRedirection: NSHTTPURLResponse,
        newRequest: NSURLRequest,
        completionHandler: (NSURLRequest?) -> Unit,
    ) {
        ktor.URLSession(session, task, willPerformHTTPRedirection, newRequest, completionHandler)
    }

    override fun URLSession(
        session: NSURLSession,
        task: NSURLSessionTask,
        didReceiveChallenge: NSURLAuthenticationChallenge,
        completionHandler: (NSURLSessionAuthChallengeDisposition, NSURLCredential?) -> Unit,
    ) {
        ktor.URLSession(session, task, didReceiveChallenge, completionHandler)
    }
}

/** Counts the tasks admitted to the session; the session is invalidated once closed and none is left. */
private class SessionLifetime {
    /** Admitted tasks not yet complete, plus [CLOSED] once the client is closed. */
    private val state = AtomicInt(0)
    private val invalidated = AtomicInt(0)
    /** Set once, before the client exists, so before any task is admitted or the client closed. */
    private var session: NSURLSession? = null

    fun attach(session: NSURLSession) {
        this.session = session
    }

    fun admit(): Boolean {
        while (true) {
            val now = state.value
            if (now and CLOSED != 0) return false
            if (state.compareAndSet(now, now + 1)) return true
        }
    }

    fun release() {
        if (state.addAndGet(-1) == CLOSED) invalidate()
    }

    fun close() {
        while (true) {
            val now = state.value
            if (now and CLOSED != 0) return
            if (state.compareAndSet(now, now or CLOSED)) {
                if (now == 0) invalidate()
                return
            }
        }
    }

    private fun invalidate() {
        if (invalidated.compareAndSet(0, 1)) session?.finishTasksAndInvalidate()
    }

    private companion object {
        const val CLOSED = 1 shl 30
    }
}

/** The error domain a task over [ServerHttpClient.MAX_BODY_BYTES] fails with ([isServerBodyCapError]). */
private const val SERVER_BODY_CAP_ERROR_DOMAIN = "dev.shinsou.server.body-cap"
private const val SERVER_REQUEST_CAP_HEADER = "X-Shinsou-Body-Cap"

internal actual val serverRequestCapHeader: String? = SERVER_REQUEST_CAP_HEADER

internal actual fun isServerBodyCapError(error: Throwable): Boolean = capError(error) != null

internal actual fun serverBodyCapStatus(error: Throwable): Int? =
    capError(error)?.origin?.code?.toInt()?.takeIf { it in HTTP_STATUSES }

private fun capError(error: Throwable): DarwinHttpRequestException? =
    generateSequence(error) { it.cause }.filterIsInstance<DarwinHttpRequestException>().firstOrNull { it.origin.domain == SERVER_BODY_CAP_ERROR_DOMAIN }

private val HTTP_STATUSES = 100..599

private fun answer(
    challenge: NSURLAuthenticationChallenge,
    policy: ServerConnectionPolicy,
    trust: ServerTlsTrust,
    completionHandler: (NSURLSessionAuthChallengeDisposition, NSURLCredential?) -> Unit,
) {
    val space = challenge.protectionSpace
    val serverTrust = space.serverTrust
    if (space.authenticationMethod != NSURLAuthenticationMethodServerTrust || serverTrust == null) {
        // HTTP authentication, client certificates and single sign-on are never answered by the
        // system; the request goes on without them and its 401 reaches [ServerHttpClient].
        completionHandler(NSURLSessionAuthChallengeRejectProtectionSpace, null)
        return
    }
    // Another host (a public link or redirect) gets the system's verdict, never the pin. The
    // configured origin's own client reaches only the configured host, so the pin always applies there.
    if (!policy.forConfiguredOrigin && !trust.isConfiguredHost(space.host)) {
        completionHandler(NSURLSessionAuthChallengePerformDefaultHandling, null)
        return
    }
    if (evaluate(serverTrust, space.host, trust)) {
        completionHandler(NSURLSessionAuthChallengeUseCredential, NSURLCredential.credentialForTrust(serverTrust))
    } else {
        completionHandler(NSURLSessionAuthChallengeCancelAuthenticationChallenge, null)
    }
}

/**
 * [ServerTlsTrust] for the configured host. Without a pin the system decides; with one the leaf
 * must be the pinned certificate (even when the system would trust another), inside its validity
 * period, and pass a re-evaluation that uses it as the only anchor, so the name is still checked
 * unless [host] is an IP literal (ADR-0014 §5.4). A refused leaf is recorded for confirmation.
 */
@Suppress("ReturnCount") // every trust rule refuses as soon as it fails
private fun evaluate(serverTrust: SecTrustRef, host: String, trust: ServerTlsTrust): Boolean {
    // The chain owns the leaf; it stays alive until the leaf is no longer used.
    val chain = SecTrustCopyCertificateChain(serverTrust) ?: return false
    try {
        @Suppress("UNCHECKED_CAST") // CFArray holds untyped pointers; the chain's elements are SecCertificateRef.
        val leaf = (if (CFArrayGetCount(chain) < 1) null else CFArrayGetValueAtIndex(chain, 0) as SecCertificateRef?) ?: return false
        val der = certificateBytes(leaf) ?: return false
        val sha256 = Sha256.hex(der)
        if (trust.pinnedSha256 == null) {
            if (SecTrustEvaluateWithError(serverTrust, null)) return true
            trust.recordRejected(describe(leaf, der, sha256))
            return false
        }
        if (!trust.matchesPin(sha256)) {
            trust.recordRejected(describe(leaf, der, sha256))
            return false
        }
        // An anchor's dates are not always enforced by the evaluation below.
        if (!X509Validity.isValidAt(der, Clock.System.now().toEpochMilliseconds())) return false
        return evaluateWithLeafAsAnchor(serverTrust, leaf, host)
    } finally {
        CFRelease(chain)
    }
}

private fun evaluateWithLeafAsAnchor(serverTrust: SecTrustRef, leaf: SecCertificateRef, host: String): Boolean {
    val ipLiteral = ':' in host || host.split('.').let { parts -> parts.size == 4 && parts.all { it.toIntOrNull() in 0..255 } }
    val policy = if (ipLiteral) {
        SecPolicyCreateBasicX509()
    } else {
        val cfHost = retainedCfString(host)
        try {
            SecPolicyCreateSSL(true, cfHost)
        } finally {
            cfHost?.let(::CFRelease)
        }
    }
    return memScoped {
        val anchors = allocArray<COpaquePointerVar>(1)
        anchors[0] = leaf
        val anchorArray = CFArrayCreate(null, anchors, 1, kCFTypeArrayCallBacks.ptr)
        try {
            SecTrustSetPolicies(serverTrust, policy) == 0 &&
                SecTrustSetAnchorCertificates(serverTrust, anchorArray) == 0 &&
                SecTrustSetAnchorCertificatesOnly(serverTrust, true) == 0 &&
                SecTrustEvaluateWithError(serverTrust, null)
        } finally {
            anchorArray?.let(::CFRelease)
            policy?.let(::CFRelease)
        }
    }
}

private fun describe(leaf: SecCertificateRef, der: ByteArray, sha256: String): ServerCertificate {
    val validity = X509Validity.parse(der)
    return ServerCertificate(
        sha256 = sha256,
        subject = subjectSummary(leaf).orEmpty(),
        issuer = X509Validity.issuer(der).orEmpty(),
        notBeforeEpochMillis = validity?.first,
        notAfterEpochMillis = validity?.second,
    )
}

private fun certificateBytes(certificate: SecCertificateRef): ByteArray? {
    val data = SecCertificateCopyData(certificate) ?: return null
    return try {
        val length = CFDataGetLength(data).toInt()
        CFDataGetBytePtr(data)?.readBytes(length)
    } finally {
        CFRelease(data)
    }
}

private fun subjectSummary(certificate: SecCertificateRef): String? =
    SecCertificateCopySubjectSummary(certificate)?.let { CFBridgingRelease(it) as? String }

@Suppress("CAST_NEVER_SUCCEEDS")
private fun retainedCfString(value: String): CFStringRef? =
    platform.Foundation.CFBridgingRetain(value as platform.Foundation.NSString)?.reinterpret()
