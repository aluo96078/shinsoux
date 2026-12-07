package dev.shinsou.kmp.plugin.server

import dev.shinsou.kmp.network.SelfHostedAddress
import dev.shinsou.kmp.network.SelfHostedAddressPolicy
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/*
 * ADR-0014: a self-hosted server the user added (OPDS catalogue, Komga, Kavita, Suwayomi). It shows
 * up as an extension source but runs as host code: no repository, no signature, no sandbox, and the
 * server only ever supplies data. This file holds the non-secret configuration and the identity
 * rules; [ServerSourceStore] keeps it with the secrets in one encrypted record.
 */

@Serializable
public enum class ServerKind(public val wireName: String) {
    @SerialName("opds") OPDS("opds"),
    @SerialName("komga") KOMGA("komga"),
    @SerialName("kavita") KAVITA("kavita"),
    @SerialName("suwayomi") SUWAYOMI("suwayomi"),
}

@Serializable
public enum class ServerAuthMode {
    @SerialName("none") NONE,
    @SerialName("basic") BASIC,
    @SerialName("api_key") API_KEY,
}

/**
 * How a saved server of this kind, signed in with [current] now, may sign in again: Komga with a
 * user name and password or an API key, Kavita with its API key only, Suwayomi with a user name
 * and password only (it takes no key), and an OPDS catalogue the way it was added (a key in its
 * start feed URL, or a user name and password).
 */
public fun ServerKind.signInModes(current: ServerAuthMode): Set<ServerAuthMode> = when (this) {
    ServerKind.KOMGA -> setOf(ServerAuthMode.BASIC, ServerAuthMode.API_KEY)
    ServerKind.KAVITA -> setOf(ServerAuthMode.API_KEY)
    ServerKind.SUWAYOMI -> setOf(ServerAuthMode.BASIC)
    ServerKind.OPDS -> setOf(if (current == ServerAuthMode.API_KEY) ServerAuthMode.API_KEY else ServerAuthMode.BASIC)
}

/** Whether [secret] is one of [signInModes]; an OPDS URL key must also be one a URL can carry. */
public fun ServerKind.accepts(secret: ServerSecret, current: ServerAuthMode): Boolean = when (secret) {
    is ServerSecret.Basic -> ServerAuthMode.BASIC in signInModes(current)
    is ServerSecret.ApiKey -> ServerAuthMode.API_KEY in signInModes(current) &&
        (this != ServerKind.OPDS || ServerUrlCredentials.isUrlSafeKey(secret.key))
}

/**
 * A sign-in the server cannot tell apart from no sign-in: an OPDS catalogue that serves its start
 * feed without credentials accepts any. The stored credentials are kept.
 */
public class ServerSignInUnverifiableException(
    message: String,
    /** True when the server was seen to open without signing in; false when it only did not ask for one. */
    public val opensWithoutSignIn: Boolean = true,
) : IllegalStateException(message)

/**
 * A sign-in the server's certificate stopped: it is no longer the pinned one (rotated, or another
 * server answers). The certificate is shown on the server's row to be confirmed; nothing was stored.
 */
public class ServerSignInCertificateException(message: String) : IllegalStateException(message)

/**
 * A sign-in for a server that is no longer stored as the dialog showed it (another process or
 * device changed its address, pin or sign-in mode, or removed it). Nothing was stored; the list
 * shows the server as stored now, so the dialog can be opened again for it.
 */
public class ServerSignInStaleException(message: String) : IllegalArgumentException(message)

/** Non-secret configuration of one server; safe for backups and sync (ADR-0014 §8). */
@Serializable
public data class ServerSourceConfig(
    /** Random UUID chosen when the server was added; never changes (ADR-0014 §4). */
    val instanceId: String,
    val kind: ServerKind,
    val displayName: String,
    /**
     * Normalised by [SelfHostedAddressPolicy]; editing it keeps [instanceId] and library bindings.
     * Credentials are scoped to it: REST servers by origin and base path, OPDS by origin only,
     * because catalogue links point across the server's paths (Codex `/opds/v1.2/` -> `/opds/bin/`).
     */
    val baseUrl: String,
    /**
     * OPDS only: the start feed, as a path (with query) on [baseUrl]'s origin. A key the server puts
     * in its URLs (Kavita's `/api/opds/<key>`) is stored as [ServerUrlCredentials.PLACEHOLDER];
     * the key itself is the server's API-key secret.
     */
    val catalogPath: String? = null,
    val authMode: ServerAuthMode,
    /** Login name shown in settings; the password or key itself is a secret. */
    val username: String? = null,
    /** Lower-case hex SHA-256 of the leaf certificate the user confirmed (ADR-0014 §5.4). */
    val pinnedCertSha256: String? = null,
    /** OPDS: merge books of one series into one publication (ADR-0014 §6.2.2). */
    val groupSeries: Boolean = true,
    /** Server list mapped to read-only favourites (ADR-0014 §6.7); null hides the tab. */
    val favoritesListId: String? = null,
    val enabled: Boolean = true,
    val createdAtEpochMillis: Long = 0,
) {
    init {
        require(UUID.matches(instanceId)) { "Server instance id must be a lower-case UUID" }
        require(
            displayName.isNotBlank() && displayName.length <= MAX_DISPLAY_NAME && displayName.none(Char::isISOControl) &&
                displayName.isWellFormedText(),
        ) {
            "Server display name must be 1..$MAX_DISPLAY_NAME printable characters"
        }
        require(SelfHostedAddressPolicy.parse(baseUrl).baseUrl == baseUrl) { "Server base URL must be normalised" }
        require(isAsciiServerHost(SelfHostedAddressPolicy.parse(baseUrl).host)) { "Server host must be ASCII (its xn-- form)" }
        require(username == null || (username.length <= MAX_USERNAME && username.none(Char::isISOControl))) {
            "Server user name is invalid"
        }
        require(pinnedCertSha256 == null || SHA256_HEX.matches(pinnedCertSha256)) { "Pinned certificate must be SHA-256 hex" }
        require(favoritesListId == null || favoritesListId.length in 1..MAX_LIST_ID) { "Favourites list id is invalid" }
        require(authMode != ServerAuthMode.BASIC || !username.isNullOrEmpty()) { "Basic authentication needs a user name" }
        if (kind == ServerKind.OPDS) {
            require(SelfHostedAddressPolicy.parse(baseUrl).path.isEmpty()) { "An OPDS server is configured by its origin" }
            require(
                catalogPath != null && catalogPath.startsWith("/") && catalogPath.length <= MAX_CATALOG_PATH &&
                    catalogPath.none { it.isWhitespace() || it.isISOControl() || it == '#' },
            ) { "OPDS start feed path is invalid" }
            // The form the add-server flow probed and split the key out of; nothing else is stored.
            require(ServerUrlCredentials.normalizedPathAndQuery(catalogPath) == catalogPath) {
                "OPDS start feed path must be resolved"
            }
            // A key in the start feed is a secret: only its placeholder is ever stored (ADR-0014 §8).
            require(!ServerUrlCredentials.carriesKey(catalogPath)) { "OPDS start feed path must not carry its key" }
            require((authMode == ServerAuthMode.API_KEY) == ServerUrlCredentials.containsPlaceholder(catalogPath)) {
                "An OPDS key travels in the start feed URL, as its placeholder"
            }
        } else {
            require(catalogPath == null) { "Only OPDS servers have a start feed path" }
        }
    }

    /** The OPDS start feed URL; null for REST servers. */
    val catalogUrl: String? get() = catalogPath?.let { baseUrl + it }

    val address: SelfHostedAddress get() = SelfHostedAddressPolicy.parse(baseUrl)

    public companion object {
        public const val MAX_DISPLAY_NAME: Int = 80
        public const val MAX_USERNAME: Int = 256
        public const val MAX_LIST_ID: Int = 128
        public const val MAX_CATALOG_PATH: Int = 2_048
        internal val UUID = Regex("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")
        private val SHA256_HEX = Regex("^[0-9a-f]{64}$")
    }
}

/**
 * The source identity of a server (ADR-0014 §4): `packageId = host.server.<kind>.<instanceId>`,
 * `sourceId = catalog`. Derived from the instance id only, never from the URL, so neither the
 * address nor a later change of it reaches library rows or sync records.
 */
public object ServerSourceIdentity {
    /** Reserved for the host; repository admission refuses package ids under it. */
    public const val HOST_PACKAGE_PREFIX: String = "host."
    public const val SERVER_PACKAGE_PREFIX: String = "host.server."
    public const val SOURCE_ID: String = "catalog"

    public fun packageId(kind: ServerKind, instanceId: String): String {
        require(ServerSourceConfig.UUID.matches(instanceId)) { "Server instance id must be a lower-case UUID" }
        return "$SERVER_PACKAGE_PREFIX${kind.wireName}.$instanceId"
    }

    public fun packageId(config: ServerSourceConfig): String = packageId(config.kind, config.instanceId)

    /** Parses a server package id back to its kind and instance id, or null for any other id. */
    @Suppress("ReturnCount") // any other id is answered as soon as it is known
    public fun parse(packageId: String): Pair<ServerKind, String>? {
        if (!packageId.startsWith(SERVER_PACKAGE_PREFIX)) return null
        val rest = packageId.removePrefix(SERVER_PACKAGE_PREFIX)
        val kind = ServerKind.entries.firstOrNull { rest.startsWith(it.wireName + ".") } ?: return null
        val instanceId = rest.removePrefix(kind.wireName + ".")
        return if (ServerSourceConfig.UUID.matches(instanceId)) kind to instanceId else null
    }

    /** Whether [packageId] lies in the host-reserved namespace a repository package may not use. */
    public fun isHostReserved(packageId: String): Boolean = packageId.lowercase().startsWith(HOST_PACKAGE_PREFIX)
}

/** A server credential. [toString] never prints the secret. */
public sealed interface ServerSecret {
    public data class Basic(val username: String, val password: String) : ServerSecret {
        /**
         * Whether HTTP Basic can carry this username: the server splits `user:password` at its
         * first colon, so a username with one would sign in as someone else (RFC 7617 §2).
         */
        val usernameFitsBasic: Boolean get() = ':' !in username

        override fun toString(): String = "Basic(username=$username, password=***)"
    }

    public data class ApiKey(val key: String) : ServerSecret {
        override fun toString(): String = "ApiKey(***)"
    }

    /** The values a log line or error message must never contain. */
    public val secretValues: Set<String>
        get() = when (this) {
            is Basic -> setOf(password)
            is ApiKey -> setOf(key)
        }
}

/**
 * At most [count] characters, holding no half of a character written as two (an emoji): not the
 * one the cut leaves, nor any the text held before. Storage that encodes the text would replace
 * such a half, and read back another text.
 */
internal fun String.takeWhole(count: Int): String = take(count).let { cut -> cut.filterIndexed { index, _ -> cut.isWholeAt(index) } }

/** [this] without any half of a character written as two whose other half is missing. */
internal fun String.withoutLoneHalves(): String = filterIndexed { index, _ -> isWholeAt(index) }

/** Whether every half of a character written as two has its other half. */
internal fun String.isWellFormedText(): Boolean = indices.all(::isWholeAt)

/** Whether the character at [index] is whole: no half, or a half next to its other half. */
private fun String.isWholeAt(index: Int): Boolean {
    val char = this[index]
    return when {
        char.isHighSurrogate() -> index + 1 < length && this[index + 1].isLowSurrogate()
        char.isLowSurrogate() -> index > 0 && this[index - 1].isHighSurrogate()
        else -> true
    }
}
