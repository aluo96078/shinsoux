package dev.shinsou.kmp.plugin.network

import android.net.DnsResolver
import android.os.CancellationSignal
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.util.concurrent.Executor
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.suspendCancellableCoroutine

/**
 * The resolver of the sync's address gate (docs/architecture/0017 section 9.21). `InetAddress.getAllByName` goes through libcore's
 * `getaddrinfo`, which carries `AI_ADDRCONFIG` on Android: on a device with no IPv6 address of its own it drops the AAAA answers,
 * and a name whose AAAA points into a private range would look public. [DnsResolver] (API 29, the app's minimum) asks for the
 * two record types one by one, on the default network, with no filtering by what the device has configured.
 *
 * A type that has no answer (NXDOMAIN, or NOERROR with nothing in it) is a certain "none" and gives an empty list; a query that fails
 * (SERVFAIL, REFUSED, a timeout, a parse error) fails the whole lookup, so the gate calls the name undecided. A name with neither
 * type is an empty answer, which the gate refuses as it always did.
 */
internal actual fun createPlatformSyncHostResolver(): PluginHostResolver = PluginHostResolver { host ->
    coroutineScope {
        val v4 = async { queryType(host, DnsResolver.TYPE_A) }
        val v6 = async { queryType(host, DnsResolver.TYPE_AAAA, mappedFromAaaa = true) }
        (v4.await() + v6.await()).distinct()
    }
}

private const val RCODE_NO_ERROR = 0
private const val RCODE_NX_DOMAIN = 3

private val directExecutor = Executor { it.run() }

/**
 * The text of an answer. `InetAddress.getByAddress` turns the 16 bytes of an IPv4-mapped address into an `Inet4Address`, so the family of
 * an answer says nothing about the record it came from; but the query does: an `Inet4Address` in the answer to the AAAA query is a mapped
 * address, and is given back as `::ffff:a.b.c.d`, which the sync's address rule refuses whole (docs/architecture/0017 section 9.30).
 */
private fun answerText(address: InetAddress, mappedFromAaaa: Boolean): String {
    val text = checkNotNull(address.hostAddress) { "A DNS answer has no address text" }
    return if (mappedFromAaaa && address is Inet4Address) "::ffff:$text" else text
}

private suspend fun queryType(host: String, type: Int, mappedFromAaaa: Boolean = false): List<String> = suspendCancellableCoroutine { continuation ->
    val signal = CancellationSignal()
    continuation.invokeOnCancellation { signal.cancel() }
    DnsResolver.getInstance().query(
        null,
        host,
        type,
        DnsResolver.FLAG_EMPTY,
        directExecutor,
        signal,
        object : DnsResolver.Callback<List<InetAddress>> {
            override fun onAnswer(answer: List<InetAddress>, rcode: Int) {
                when (rcode) {
                    RCODE_NO_ERROR, RCODE_NX_DOMAIN -> continuation.resume(
                        answer.map { answerText(it, mappedFromAaaa) },
                    )
                    else -> continuation.resumeWithException(IOException("DNS answered rcode $rcode for the record type $type"))
                }
            }

            override fun onError(error: DnsResolver.DnsException) {
                continuation.resumeWithException(error)
            }
        },
    )
}
