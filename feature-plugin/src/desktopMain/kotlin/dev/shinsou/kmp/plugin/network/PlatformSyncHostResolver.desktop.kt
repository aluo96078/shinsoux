package dev.shinsou.kmp.plugin.network

import java.net.InetAddress
import java.util.concurrent.Executors
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext

/**
 * The resolver of the sync's address gate on the desktop (docs/architecture/0017 section 9.21). The JDK's `getAllByName` asks for both
 * families and does not pass `AI_ADDRCONFIG` (its native lookup uses only `AI_CANONNAME`), so no answer is dropped because of what
 * the machine has configured. The one case where it does hide AAAA answers is an IPv4-only stack, which the JDK is told to use with
 * `-Djava.net.preferIPv4Stack=true`: the lookup then fails (the name is undecided) instead of answering with half of the records.
 * An answer with no address text also fails the lookup.
 */
internal actual fun createPlatformSyncHostResolver(): PluginHostResolver = desktopSyncHostResolver()

internal fun desktopSyncHostResolver(
    ioDispatcher: CoroutineDispatcher = syncLookupDispatcher,
    ipv4OnlyStack: () -> Boolean = { System.getProperty("java.net.preferIPv4Stack").equals("true", ignoreCase = true) },
    lookup: (String) -> List<String> = ::lookupAllAddresses,
): PluginHostResolver = PluginHostResolver { host ->
    check(!ipv4OnlyStack()) { "The JVM is set to an IPv4-only stack: the AAAA answers of $host cannot be seen" }
    withContext(ioDispatcher) { lookup(host) }
}

private fun lookupAllAddresses(host: String): List<String> =
    InetAddress.getAllByName(host).map { checkNotNull(it.hostAddress) { "A DNS answer has no address text" } }.distinct()

/**
 * `getAllByName` blocks its thread until the system answers and cannot be interrupted: the sync's lookups run on four threads of their own,
 * so names that do not answer can never take a thread of the shared IO pool or of the default one (docs/architecture/0017 section 9.25).
 * Only these four can be stuck; the gate does not ask for more names than it has room for.
 */
internal val syncLookupDispatcher: CoroutineDispatcher by lazy {
    Executors.newFixedThreadPool(SYNC_LOOKUP_THREADS) { task -> Thread(task, "sync-dns").apply { isDaemon = true } }.asCoroutineDispatcher()
}

internal const val SYNC_LOOKUP_THREADS = 4
