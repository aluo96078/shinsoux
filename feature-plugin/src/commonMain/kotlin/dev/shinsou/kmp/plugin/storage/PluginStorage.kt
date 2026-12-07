package dev.shinsou.kmp.plugin.storage

import dev.shinsou.kmp.concurrent.runCatchingCancellable
import dev.shinsou.kmp.domain.model.SourceKey
import dev.shinsou.kmp.files.KeyValueStore
import dev.shinsou.kmp.files.TransactionLock
import dev.shinsou.kmp.files.TransactionalKeyValueStore
import dev.shinsou.kmp.files.isWholeText
import io.ktor.http.Url
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.random.Random
import dev.shinsou.kmp.plugin.model.PluginRuntimePermission
import dev.shinsou.kmp.plugin.model.pluginJsonArrayCountsAtMost
import dev.shinsou.kmp.plugin.model.pluginUtf8ByteCountAtMost
import dev.shinsou.kmp.plugin.network.normalizePluginUserAgent
import dev.shinsou.kmp.plugin.trust.PluginVerifier

@Serializable
public data class PluginCookie(
    val name: String,
    val value: String,
    val domain: String,
    val path: String = "/",
    val expiresAtEpochMillis: Long? = null,
    val secure: Boolean = false,
    val httpOnly: Boolean = false,
    /** Whether [domain] is an exact host rather than a subdomain-matching Domain attribute. */
    val hostOnly: Boolean = !domain.startsWith('.'),
) {
    public fun matches(url: Url, nowEpochMillis: Long): Boolean {
        if (expiresAtEpochMillis != null && expiresAtEpochMillis <= nowEpochMillis) return false
        if (secure && url.protocol.name != "https") return false
        val requestHost = url.host.lowercase()
        val cookieDomain = domain.trimStart('.').lowercase()
        if (cookieDomain.isEmpty()) return false
        if (hostOnly) {
            if (requestHost != cookieDomain) return false
        } else if (requestHost != cookieDomain && !requestHost.endsWith(".$cookieDomain")) {
            return false
        }
        val requestPath = url.encodedPath.ifEmpty { "/" }
        val cookiePath = path.takeIf { it.startsWith('/') } ?: "/"
        return requestPath == cookiePath ||
            requestPath.startsWith(cookiePath) &&
            (cookiePath.endsWith('/') || requestPath.getOrNull(cookiePath.length) == '/')
    }
}

public data class PluginCredential(val username: String, val password: String)

private fun PluginCredential.validated(): PluginCredential = also {
    require(username.isWholeText() && password.isWholeText()) { "Plugin credential holds half of a character" }
    require(pluginUtf8ByteCountAtMost(username, MAX_PLUGIN_CREDENTIAL_USERNAME_BYTES) != null) {
        "Plugin credential username is too large"
    }
    require(pluginUtf8ByteCountAtMost(password, MAX_PLUGIN_CREDENTIAL_PASSWORD_BYTES) != null) {
        "Plugin credential password is too large"
    }
}

/**
 * Preferences share a physical key-value store with credentials, cookies, and browser state.
 * Keep untrusted preference names bounded and prevent legacy numeric scopes from addressing those
 * host-owned records by choosing a colliding name such as `credential.password` or `cookies`.
 */
private fun requirePluginPreferenceShape(key: String, value: String? = null) {
    require(key.isNotBlank() && key.none(Char::isISOControl)) { "Invalid plugin preference key" }
    // Checked before any quota or owner record is written: no store keeps half of a character,
    // so such a value would fail only after its reservation had been counted.
    require(key.isWholeText() && value?.isWholeText() != false) { "Plugin preference holds half of a character" }
    require(pluginUtf8ByteCountAtMost(key, MAX_PLUGIN_PREFERENCE_KEY_BYTES) != null) {
        "Plugin preference key is too large"
    }
    value?.let {
        require(pluginUtf8ByteCountAtMost(it, MAX_PLUGIN_PREFERENCE_VALUE_BYTES) != null) {
            "Plugin preference value is too large"
        }
    }
}

private fun requireLegacyPreferenceNameNotReserved(key: String) {
    require(!isLegacyPreferenceNameReserved(key)) { "Plugin preference key collides with host-owned source state" }
}

private fun isLegacyPreferenceNameReserved(key: String): Boolean {
    val normalized = key.lowercase()
    return normalized in LEGACY_RESERVED_PREFERENCE_NAMES ||
        normalized == LEGACY_PREFERENCE_NAMESPACE ||
        normalized.startsWith("$LEGACY_PREFERENCE_NAMESPACE.")
}

/**
 * The one place a legacy preference's raw key is built: `source.<id>.<key>`, the scope host-owned
 * state shares. A name the host keeps its own records under (credential, cookies, owner, Browse
 * state, migration markers) has no legacy key, so a preference of that name never reads, moves or
 * deletes the host's record. The numeric scope refuses reserved names before this
 * ([requireLegacyPreferenceNameNotReserved]); an exact scope keeps them in its own namespace.
 */
private fun legacyRawPreferenceKey(sourceId: Long, key: String): String? {
    val hostOwned = isLegacyPreferenceNameReserved(key) ||
        key in LEGACY_HOST_SOURCE_KEYS ||
        LEGACY_HOST_SOURCE_PREFIXES.any(key::startsWith)
    return if (hostOwned) null else "source.$sourceId.$key"
}

private fun validateStoredPluginPreference(value: String?): String? = value?.also {
    require(pluginUtf8ByteCountAtMost(it, MAX_PLUGIN_PREFERENCE_VALUE_BYTES) != null) {
        "Stored plugin preference value is too large"
    }
}

/** Per-source state consumed by the JavaScript bridge and source-settings UI. */
public interface PluginStorage {
    public suspend fun getPreference(sourceId: Long, key: String): String?
    public suspend fun setPreference(sourceId: Long, key: String, value: String)
    /** Restores true absence; callers must not emulate deletion with an empty sentinel value. */
    public suspend fun removePreference(sourceId: Long, key: String)

    public suspend fun getCredential(sourceId: Long): PluginCredential?

    /**
     * The credential last verified: a staged one ([stageCredentialInCookieSession]) reads as the
     * credential it would be put back to, so what the signed-in mark follows is never an attempt
     * still in progress (another instance's included).
     */
    public suspend fun getVerifiedCredential(sourceId: Long): PluginCredential? = getCredential(sourceId)
    public suspend fun setCredential(sourceId: Long, credential: PluginCredential)
    public suspend fun clearCredential(sourceId: Long)

    public suspend fun getCookies(sourceId: Long): List<PluginCookie>
    public suspend fun setCookie(sourceId: Long, cookie: PluginCookie)
    public suspend fun deleteCookie(sourceId: Long, name: String, domain: String)
    /** Removes only one RFC cookie identity without deleting same-name cookies on other paths. */
    public suspend fun deleteCookieExact(sourceId: Long, name: String, domain: String, path: String) {
        deleteCookie(sourceId, name, domain)
    }
    /** Empties the jar and starts a new [cookieSession], so no response to an earlier request can refill it. */
    public suspend fun clearCookies(sourceId: Long)

    /**
     * The cookie session of [sourceId] now: an opaque marker [clearCookies] replaces. A request
     * takes it before it reads the jar, and its response changes the jar only through
     * [setCookieInSession] and [deleteCookieExactInSession], so a response that arrives after a
     * sign-out never brings the cleared session back. Every store answers this itself (no
     * default): a wrapper that did not pass it on would let such a response through.
     */
    public suspend fun cookieSession(sourceId: Long): String

    /**
     * Starts a new [cookieSession] and keeps the jar: a sign-in (perhaps as another account)
     * begins, so no request begun before it sends what that sign-in stores, and no response to
     * one changes the jar. Returns the new session, read in the same step, never another's started
     * just after it. No default either, for the reason [cookieSession] gives.
     */
    public suspend fun renewCookieSession(sourceId: Long): String

    /**
     * [renewCookieSession] and [deleteCookie] as one step: a cookie removed by hand is gone in the
     * same step the session moves on, so no request reads it between the two and no response to
     * one begun before writes it back. Returns the new session. No default, as [cookieSession].
     */
    public suspend fun renewCookieSessionDeleting(sourceId: Long, name: String, domain: String): String

    /**
     * Writes [cookies] into the jar, [preferences] (a null value removes that one) and the
     * web-challenge [userAgent] (null clears it), then starts a new cookie session: one step, and
     * only while the session is still [session]. Returns the new session; null, with nothing
     * written, once another session is the source's (a sign-out or sign-in meanwhile, another
     * instance's included): none of it is ever left half written for a newer session. No default,
     * as [cookieSession].
     */
    public suspend fun commitInCookieSession(
        sourceId: Long,
        session: String,
        preferences: Map<String, String?>,
        userAgent: String?,
        cookies: List<PluginCookie> = emptyList(),
    ): String?

    /**
     * [clearCookies], only while the cookie session is still [session], in the same step. Returns
     * the session clearing started; null, with nothing cleared, otherwise. No default either.
     */
    public suspend fun clearCookiesInSession(sourceId: Long, session: String): String?

    /**
     * [renewCookieSession], only while the session is still [session], in the same step: a step
     * that lost its session never moves a newer one on. Returns the new session; null otherwise.
     * No default either.
     */
    public suspend fun renewCookieSessionIf(sourceId: Long, session: String): String?

    /**
     * [setCredential] ([credential]) or [clearCredential] (null), only while the cookie session is
     * still [session], in the same step: a sign-in that lost its session (a newer one, another
     * instance's, began) never writes or rolls back the credential the newer one stored. False,
     * with nothing written, otherwise. No default either.
     */
    public suspend fun setCredentialInCookieSession(sourceId: Long, session: String, credential: PluginCredential?): Boolean

    /**
     * [credential] stored before it is verified (a v2 sign-in hands it to the source by reference),
     * only while the cookie session is still [session], in the same step. The credential last
     * verified (stored by [setCredentialInCookieSession], [setCredential] or [clearCredential])
     * stays with it, never another attempt's staged one, and [unstageCredentialInCookieSession]
     * puts it back. False, with nothing written, otherwise. No default either.
     */
    public suspend fun stageCredentialInCookieSession(sourceId: Long, session: String, credential: PluginCredential): Boolean

    /**
     * The credential last verified put back over the one staged in [session]
     * ([stageCredentialInCookieSession]), in the same step, even once the session moved on (a
     * cookie-only change renews it too): a credential that is not staged by this attempt (none, one
     * verified since, or a newer attempt's staged one) stays. True only when a credential was put back
     * (what the signed-in mark is then reconciled with); false when nothing was. No default either.
     */
    public suspend fun unstageCredentialInCookieSession(sourceId: Long, session: String): Boolean

    /**
     * [clearWebChallengeUserAgent], only while the cookie session is still [session], in the same
     * step, without moving it on: a sign-in clearing its own browser session. False otherwise. No
     * default either.
     */
    public suspend fun clearWebChallengeUserAgentInSession(sourceId: Long, session: String): Boolean

    /**
     * [setPreference], only while the cookie session is still [session], in the same step, without
     * moving it on: a sign-in's or sign-out's script writing what it keeps. False, with nothing
     * written, otherwise. No default either.
     */
    public suspend fun setPreferenceInSession(sourceId: Long, session: String, key: String, value: String): Boolean

    /** [setCookie], only while the cookie session is still [session]; false (nothing stored) otherwise. */
    public suspend fun setCookieInSession(sourceId: Long, session: String, cookie: PluginCookie): Boolean

    /** [deleteCookieExact], only while the cookie session is still [session]; false otherwise. */
    public suspend fun deleteCookieExactInSession(
        sourceId: Long,
        session: String,
        name: String,
        domain: String,
        path: String,
    ): Boolean

    /**
     * Drops the cookies that expired before [nowEpochMillis], as one step: a cookie another
     * response refreshed in the meantime is checked at its current expiry and kept. Stores
     * without a jar of their own have nothing to drop.
     */
    public suspend fun deleteExpiredCookies(sourceId: Long, nowEpochMillis: Long) {}

    /**
     * [deleteExpiredCookies], only while the cookie session is still [session]; false (nothing
     * dropped) otherwise. Like the other session steps every store answers it itself.
     */
    public suspend fun deleteExpiredCookiesInSession(sourceId: Long, session: String, nowEpochMillis: Long): Boolean

    /** UA captured with browser-bound anti-bot cookies; never shared across source scopes. */
    public suspend fun getWebChallengeUserAgent(sourceId: Long): String? = null
    public suspend fun setWebChallengeUserAgent(sourceId: Long, userAgent: String): Unit = Unit
    public suspend fun clearWebChallengeUserAgent(sourceId: Long): Unit = Unit
}

/** A store whose numeric scope takes a whole cookie jar in one write ([MigratingPluginStorage]). */
internal interface CookieJarCopyingPluginStorage {
    /**
     * One transaction of the store, the one its [PluginStorage.clearCookies] takes too: unless
     * [migrated] says so already, a [targetId] jar with no cookies takes [legacyId]'s jar in one
     * write once [check] has accepted it, and [markMigrated] runs last. A target holding a jar of
     * its own keeps it, [check] sees that one, and the legacy jar is never read; so does a target
     * whose cookies were cleared before, however that clear was reached. A check or write that
     * fails leaves no marker.
     */
    suspend fun migrateCookieJar(
        targetId: Long,
        legacyId: Long,
        migrated: suspend () -> Boolean,
        markMigrated: suspend () -> Unit,
        check: (List<PluginCookie>) -> Unit,
    )

    /**
     * One transaction of the store, as [migrateCookieJar]: unless [migrated] says so already, a
     * [targetId] with no credential record of its own takes [legacyId]'s, and [markMigrated] runs
     * last. A target holding one (a cleared one too, or a sign-in's staged one) keeps it.
     */
    suspend fun migrateCredential(
        targetId: Long,
        legacyId: Long,
        migrated: suspend () -> Boolean,
        markMigrated: suspend () -> Unit,
    )

    /**
     * One transaction of the store, as [migrateCookieJar]: unless [migrated] says so already, a
     * [targetId] with no web-challenge User-Agent takes [legacyId]'s, and [markMigrated] runs last.
     * A copy read before another instance migrated and cleared it never lands after that clear.
     */
    suspend fun migrateUserAgent(
        targetId: Long,
        legacyId: Long,
        migrated: suspend () -> Boolean,
        markMigrated: suspend () -> Unit,
    )
}

/** Internal capability implemented by stores which can address state by an exact V2 source key. */
internal fun interface SourceKeyPluginStorage {
    fun bindSource(sourceKey: SourceKey, allowLegacyMigration: Boolean): PluginStorage
}

/**
 * Runtime-facing storage which ignores no part of extension identity.
 *
 * The numeric argument remains in [PluginStorage] for UI/legacy compatibility, but a runtime can
 * only use the Long assigned by its host-owned [sourceKey]. The backing store receives the full
 * key and decides whether verified pre-V2 state may be migrated.
 */
internal class BoundPluginStorage(
    delegate: PluginStorage,
    public val sourceKey: SourceKey,
    allowLegacyMigration: Boolean = false,
) : PluginStorage {
    init {
        requireExactStorageSourceKey(sourceKey)
    }

    private val legacySourceId: Long = requireNotNull(sourceKey.legacyLongId) {
        "A legacy runtime storage binding requires its host-assigned Long"
    }
    private val scoped: PluginStorage = (delegate as? SourceKeyPluginStorage)
        ?.bindSource(sourceKey, allowLegacyMigration)
        ?: throw IllegalArgumentException("Plugin storage does not support SourceKey binding")

    private fun requireBound(sourceId: Long) {
        require(sourceId == legacySourceId) { "Plugin storage source does not match its runtime binding" }
    }

    override suspend fun getPreference(sourceId: Long, key: String): String? {
        requireBound(sourceId)
        return scoped.getPreference(legacySourceId, key)
    }

    override suspend fun setPreference(sourceId: Long, key: String, value: String) {
        requireBound(sourceId)
        scoped.setPreference(legacySourceId, key, value)
    }

    override suspend fun removePreference(sourceId: Long, key: String) {
        requireBound(sourceId)
        scoped.removePreference(legacySourceId, key)
    }

    override suspend fun getCredential(sourceId: Long): PluginCredential? {
        requireBound(sourceId)
        return scoped.getCredential(legacySourceId)
    }

    override suspend fun getVerifiedCredential(sourceId: Long): PluginCredential? {
        requireBound(sourceId)
        return scoped.getVerifiedCredential(legacySourceId)
    }

    override suspend fun setCredential(sourceId: Long, credential: PluginCredential) {
        requireBound(sourceId)
        scoped.setCredential(legacySourceId, credential)
    }

    override suspend fun clearCredential(sourceId: Long) {
        requireBound(sourceId)
        scoped.clearCredential(legacySourceId)
    }

    override suspend fun getCookies(sourceId: Long): List<PluginCookie> {
        requireBound(sourceId)
        return scoped.getCookies(legacySourceId)
    }

    override suspend fun setCookie(sourceId: Long, cookie: PluginCookie) {
        requireBound(sourceId)
        scoped.setCookie(legacySourceId, cookie)
    }

    override suspend fun deleteCookie(sourceId: Long, name: String, domain: String) {
        requireBound(sourceId)
        scoped.deleteCookie(legacySourceId, name, domain)
    }

    override suspend fun deleteCookieExact(sourceId: Long, name: String, domain: String, path: String) {
        requireBound(sourceId)
        scoped.deleteCookieExact(legacySourceId, name, domain, path)
    }

    override suspend fun deleteExpiredCookies(sourceId: Long, nowEpochMillis: Long) {
        requireBound(sourceId)
        scoped.deleteExpiredCookies(legacySourceId, nowEpochMillis)
    }

    override suspend fun deleteExpiredCookiesInSession(sourceId: Long, session: String, nowEpochMillis: Long): Boolean {
        requireBound(sourceId)
        return scoped.deleteExpiredCookiesInSession(legacySourceId, session, nowEpochMillis)
    }

    override suspend fun clearCookies(sourceId: Long) {
        requireBound(sourceId)
        scoped.clearCookies(legacySourceId)
    }

    override suspend fun cookieSession(sourceId: Long): String {
        requireBound(sourceId)
        return scoped.cookieSession(legacySourceId)
    }

    override suspend fun renewCookieSession(sourceId: Long): String {
        requireBound(sourceId)
        return scoped.renewCookieSession(legacySourceId)
    }

    override suspend fun renewCookieSessionDeleting(sourceId: Long, name: String, domain: String): String {
        requireBound(sourceId)
        return scoped.renewCookieSessionDeleting(legacySourceId, name, domain)
    }

    override suspend fun commitInCookieSession(
        sourceId: Long,
        session: String,
        preferences: Map<String, String?>,
        userAgent: String?,
        cookies: List<PluginCookie>,
    ): String? {
        requireBound(sourceId)
        return scoped.commitInCookieSession(legacySourceId, session, preferences, userAgent, cookies)
    }

    override suspend fun clearCookiesInSession(sourceId: Long, session: String): String? {
        requireBound(sourceId)
        return scoped.clearCookiesInSession(legacySourceId, session)
    }

    override suspend fun renewCookieSessionIf(sourceId: Long, session: String): String? {
        requireBound(sourceId)
        return scoped.renewCookieSessionIf(legacySourceId, session)
    }

    override suspend fun setCredentialInCookieSession(sourceId: Long, session: String, credential: PluginCredential?): Boolean {
        requireBound(sourceId)
        return scoped.setCredentialInCookieSession(legacySourceId, session, credential)
    }

    override suspend fun stageCredentialInCookieSession(sourceId: Long, session: String, credential: PluginCredential): Boolean {
        requireBound(sourceId)
        return scoped.stageCredentialInCookieSession(legacySourceId, session, credential)
    }

    override suspend fun unstageCredentialInCookieSession(sourceId: Long, session: String): Boolean {
        requireBound(sourceId)
        return scoped.unstageCredentialInCookieSession(legacySourceId, session)
    }

    override suspend fun setCookieInSession(sourceId: Long, session: String, cookie: PluginCookie): Boolean {
        requireBound(sourceId)
        return scoped.setCookieInSession(legacySourceId, session, cookie)
    }

    override suspend fun clearWebChallengeUserAgentInSession(sourceId: Long, session: String): Boolean {
        requireBound(sourceId)
        return scoped.clearWebChallengeUserAgentInSession(legacySourceId, session)
    }

    override suspend fun setPreferenceInSession(sourceId: Long, session: String, key: String, value: String): Boolean {
        requireBound(sourceId)
        return scoped.setPreferenceInSession(legacySourceId, session, key, value)
    }

    override suspend fun deleteCookieExactInSession(
        sourceId: Long,
        session: String,
        name: String,
        domain: String,
        path: String,
    ): Boolean {
        requireBound(sourceId)
        return scoped.deleteCookieExactInSession(legacySourceId, session, name, domain, path)
    }

    override suspend fun getWebChallengeUserAgent(sourceId: Long): String? {
        requireBound(sourceId)
        return scoped.getWebChallengeUserAgent(legacySourceId)
    }

    override suspend fun setWebChallengeUserAgent(sourceId: Long, userAgent: String) {
        requireBound(sourceId)
        scoped.setWebChallengeUserAgent(legacySourceId, userAgent)
    }

    override suspend fun clearWebChallengeUserAgent(sourceId: Long) {
        requireBound(sourceId)
        scoped.clearWebChallengeUserAgent(legacySourceId)
    }
}

/** Fail-closed view of sensitive storage ports for one admitted runtime artifact. */
internal class PermissionFilteredPluginStorage(
    private val delegate: PluginStorage,
    permissions: Set<PluginRuntimePermission>,
) : PluginStorage {
    private val credentialsAllowed = PluginRuntimePermission.CREDENTIAL_ACCESS in permissions
    internal val cookiesAllowedForNetwork = PluginRuntimePermission.COOKIE_STORAGE in permissions

    /** The host's own session check: the marker never reaches the plugin, so no permission gates it. */
    internal suspend fun unfilteredCookieSession(sourceId: Long): String = delegate.hostCookieSession(sourceId)

    override suspend fun getPreference(sourceId: Long, key: String): String? =
        delegate.getPreference(sourceId, key)

    override suspend fun setPreference(sourceId: Long, key: String, value: String) =
        delegate.setPreference(sourceId, key, value)

    override suspend fun removePreference(sourceId: Long, key: String) =
        delegate.removePreference(sourceId, key)

    override suspend fun getCredential(sourceId: Long): PluginCredential? {
        if (!credentialsAllowed) return null
        return delegate.getCredential(sourceId)
    }

    override suspend fun getVerifiedCredential(sourceId: Long): PluginCredential? {
        if (!credentialsAllowed) return null
        return delegate.getVerifiedCredential(sourceId)
    }

    override suspend fun setCredential(sourceId: Long, credential: PluginCredential) {
        require(credentialsAllowed) { "Plugin runtime lacks CREDENTIAL_ACCESS permission" }
        delegate.setCredential(sourceId, credential)
    }

    override suspend fun clearCredential(sourceId: Long) {
        require(credentialsAllowed) { "Plugin runtime lacks CREDENTIAL_ACCESS permission" }
        delegate.clearCredential(sourceId)
    }

    override suspend fun getCookies(sourceId: Long): List<PluginCookie> {
        if (!cookiesAllowedForNetwork) return emptyList()
        return delegate.getCookies(sourceId)
    }

    override suspend fun setCookie(sourceId: Long, cookie: PluginCookie) {
        require(cookiesAllowedForNetwork) { "Plugin runtime lacks COOKIE_STORAGE permission" }
        delegate.setCookie(sourceId, cookie)
    }

    override suspend fun deleteCookie(sourceId: Long, name: String, domain: String) {
        require(cookiesAllowedForNetwork) { "Plugin runtime lacks COOKIE_STORAGE permission" }
        delegate.deleteCookie(sourceId, name, domain)
    }

    override suspend fun deleteCookieExact(sourceId: Long, name: String, domain: String, path: String) {
        require(cookiesAllowedForNetwork) { "Plugin runtime lacks COOKIE_STORAGE permission" }
        delegate.deleteCookieExact(sourceId, name, domain, path)
    }

    override suspend fun deleteExpiredCookies(sourceId: Long, nowEpochMillis: Long) {
        require(cookiesAllowedForNetwork) { "Plugin runtime lacks COOKIE_STORAGE permission" }
        delegate.deleteExpiredCookies(sourceId, nowEpochMillis)
    }

    override suspend fun deleteExpiredCookiesInSession(sourceId: Long, session: String, nowEpochMillis: Long): Boolean {
        require(cookiesAllowedForNetwork) { "Plugin runtime lacks COOKIE_STORAGE permission" }
        return delegate.deleteExpiredCookiesInSession(sourceId, session, nowEpochMillis)
    }

    override suspend fun clearCookies(sourceId: Long) {
        require(cookiesAllowedForNetwork) { "Plugin runtime lacks COOKIE_STORAGE permission" }
        delegate.clearCookies(sourceId)
    }

    override suspend fun cookieSession(sourceId: Long): String {
        require(cookiesAllowedForNetwork) { "Plugin runtime lacks COOKIE_STORAGE permission" }
        return delegate.cookieSession(sourceId)
    }

    override suspend fun renewCookieSession(sourceId: Long): String {
        require(cookiesAllowedForNetwork) { "Plugin runtime lacks COOKIE_STORAGE permission" }
        return delegate.renewCookieSession(sourceId)
    }

    override suspend fun renewCookieSessionDeleting(sourceId: Long, name: String, domain: String): String {
        require(cookiesAllowedForNetwork) { "Plugin runtime lacks COOKIE_STORAGE permission" }
        return delegate.renewCookieSessionDeleting(sourceId, name, domain)
    }

    override suspend fun commitInCookieSession(
        sourceId: Long,
        session: String,
        preferences: Map<String, String?>,
        userAgent: String?,
        cookies: List<PluginCookie>,
    ): String? {
        require(cookiesAllowedForNetwork) { "Plugin runtime lacks COOKIE_STORAGE permission" }
        return delegate.commitInCookieSession(sourceId, session, preferences, userAgent, cookies)
    }

    override suspend fun clearCookiesInSession(sourceId: Long, session: String): String? {
        require(cookiesAllowedForNetwork) { "Plugin runtime lacks COOKIE_STORAGE permission" }
        return delegate.clearCookiesInSession(sourceId, session)
    }

    override suspend fun renewCookieSessionIf(sourceId: Long, session: String): String? {
        require(cookiesAllowedForNetwork) { "Plugin runtime lacks COOKIE_STORAGE permission" }
        return delegate.renewCookieSessionIf(sourceId, session)
    }

    override suspend fun setCredentialInCookieSession(sourceId: Long, session: String, credential: PluginCredential?): Boolean {
        require(credentialsAllowed) { "Plugin runtime lacks CREDENTIAL_ACCESS permission" }
        return delegate.setCredentialInCookieSession(sourceId, session, credential)
    }

    override suspend fun stageCredentialInCookieSession(sourceId: Long, session: String, credential: PluginCredential): Boolean {
        require(credentialsAllowed) { "Plugin runtime lacks CREDENTIAL_ACCESS permission" }
        return delegate.stageCredentialInCookieSession(sourceId, session, credential)
    }

    override suspend fun unstageCredentialInCookieSession(sourceId: Long, session: String): Boolean {
        require(credentialsAllowed) { "Plugin runtime lacks CREDENTIAL_ACCESS permission" }
        return delegate.unstageCredentialInCookieSession(sourceId, session)
    }

    override suspend fun setCookieInSession(sourceId: Long, session: String, cookie: PluginCookie): Boolean {
        require(cookiesAllowedForNetwork) { "Plugin runtime lacks COOKIE_STORAGE permission" }
        return delegate.setCookieInSession(sourceId, session, cookie)
    }

    override suspend fun clearWebChallengeUserAgentInSession(sourceId: Long, session: String): Boolean {
        require(cookiesAllowedForNetwork) { "Plugin runtime lacks COOKIE_STORAGE permission" }
        return delegate.clearWebChallengeUserAgentInSession(sourceId, session)
    }

    // Preferences need no permission (as setPreference); the session is the host's own check.
    override suspend fun setPreferenceInSession(sourceId: Long, session: String, key: String, value: String): Boolean =
        delegate.setPreferenceInSession(sourceId, session, key, value)

    override suspend fun deleteCookieExactInSession(
        sourceId: Long,
        session: String,
        name: String,
        domain: String,
        path: String,
    ): Boolean {
        require(cookiesAllowedForNetwork) { "Plugin runtime lacks COOKIE_STORAGE permission" }
        return delegate.deleteCookieExactInSession(sourceId, session, name, domain, path)
    }

    override suspend fun getWebChallengeUserAgent(sourceId: Long): String? {
        if (!cookiesAllowedForNetwork) return null
        return delegate.getWebChallengeUserAgent(sourceId)
    }

    override suspend fun setWebChallengeUserAgent(sourceId: Long, userAgent: String) {
        require(cookiesAllowedForNetwork) { "Plugin runtime lacks COOKIE_STORAGE permission" }
        delegate.setWebChallengeUserAgent(sourceId, userAgent)
    }

    override suspend fun clearWebChallengeUserAgent(sourceId: Long) {
        require(cookiesAllowedForNetwork) { "Plugin runtime lacks COOKIE_STORAGE permission" }
        delegate.clearWebChallengeUserAgent(sourceId)
    }
}

/**
 * Shared routing rule so cookies and credentials receive platform protected storage everywhere.
 * R5-1: public for the platform key-value stores of the app module.
 */
public fun isSensitivePluginKey(key: String): Boolean {
    val normalized = key.lowercase()
    return SENSITIVE_PLUGIN_KEY_MARKERS.any(normalized::contains)
}

/**
 * Moves every legacy sensitive value out of one plain-state snapshot.
 *
 * A pre-existing secure value is authoritative. For a missing secure value, the write is read back
 * before the caller is allowed to persist [remainingPlainValues]. If any secure operation fails,
 * this function throws and the caller must leave the original plain snapshot untouched.
 */
public fun migrateLegacySensitivePluginValues(
    plainValues: Map<String, String>,
    readSecure: (String) -> String?,
    writeSecure: (String, String) -> Unit,
): Map<String, String> {
    val remainingPlainValues = plainValues.toMutableMap()
    plainValues.forEach { (key, legacyValue) ->
        if (!isSensitivePluginKey(key)) return@forEach

        if (readSecure(key) == null) {
            writeSecure(key, legacyValue)
            check(readSecure(key) == legacyValue) {
                "Secure plugin-value migration could not verify $key"
            }
        }
        remainingPlainValues.remove(key)
    }
    return remainingPlainValues
}

private val SENSITIVE_PLUGIN_KEY_MARKERS = listOf(
    "credential",
    "password",
    "token",
    "oauth",
    "secret",
    "cookie",
)

/**
 * Values held in memory by this instance. [exclusive] holds its [TransactionLock], which every
 * single read or write takes too, so no write falls between an exclusive change's read and write;
 * [mutex] keeps each single one whole when coroutines that change started run at once.
 */
public class InMemoryPluginKeyValueStore : TransactionalKeyValueStore {
    private val values = mutableMapOf<String, String>()
    private val lock = TransactionLock()
    private val mutex = Mutex()

    override suspend fun getString(key: String): String? = single { values[key] }
    override suspend fun putString(key: String, value: String): Unit = single { values[key] = value }
    override suspend fun remove(key: String): Unit = single { values.remove(key) }
    override suspend fun contains(key: String): Boolean = single { key in values }
    override suspend fun <T> exclusive(block: suspend () -> T): T = lock.withLock(block)

    private suspend fun <T> single(block: () -> T): T = lock.withLock { mutex.withLock(action = block) }
}

/** JSON-backed implementation preserving the original `source.<id>.*` key namespace. */
public class KeyValuePluginStorage(
    private val keyValueStore: KeyValueStore,
    private val json: Json = PluginJson,
) : PluginStorage, SourceKeyPluginStorage, CookieJarCopyingPluginStorage {
    private val mutex = Mutex()
    /** The jar last decoded per scope (numeric and exact), with the stored text it came from. */
    private val cookieCache = mutableMapOf<String, Pair<String, List<PluginCookie>>>()

    override fun bindSource(sourceKey: SourceKey, allowLegacyMigration: Boolean): PluginStorage {
        requireExactStorageSourceKey(sourceKey)
        return ExactSourceStorage(sourceKey, allowLegacyMigration)
    }

    override suspend fun getPreference(sourceId: Long, key: String): String? {
        requirePluginPreferenceShape(key)
        requireLegacyPreferenceNameNotReserved(key)
        return mutex.withLock {
            readPreferenceLocked(
                namespace = legacyPreferenceNamespace(sourceId),
                key = key,
                legacyKeys = listOfNotNull(legacyRawPreferenceKey(sourceId, key)),
            )
        }
    }

    override suspend fun setPreference(sourceId: Long, key: String, value: String) {
        requirePluginPreferenceShape(key, value)
        requireLegacyPreferenceNameNotReserved(key)
        mutex.withLock {
            setPreferenceLocked(
                namespace = legacyPreferenceNamespace(sourceId),
                key = key,
                value = value,
                obsoleteKeys = listOfNotNull(legacyRawPreferenceKey(sourceId, key)),
            )
        }
    }

    override suspend fun removePreference(sourceId: Long, key: String) {
        requirePluginPreferenceShape(key)
        requireLegacyPreferenceNameNotReserved(key)
        mutex.withLock {
            removePreferenceLocked(
                namespace = legacyPreferenceNamespace(sourceId),
                key = key,
                legacyKeys = listOfNotNull(legacyRawPreferenceKey(sourceId, key)),
            )
        }
    }

    // The store's own transaction too: split fields read for migration are never written back over
    // a sign-out another process stored between the read and the write.
    override suspend fun getCredential(sourceId: Long): PluginCredential? = locked {
        readOrMigrateCredentialLocked("source.$sourceId")?.credentialOrNull()
    }

    override suspend fun getVerifiedCredential(sourceId: Long): PluginCredential? = locked {
        readOrMigrateCredentialLocked("source.$sourceId")?.lastVerified()?.credentialOrNull()
    }

    override suspend fun setCredential(sourceId: Long, credential: PluginCredential) {
        locked {
            writeCredentialLocked("source.$sourceId", StoredPluginCredential.present(credential))
        }
    }

    override suspend fun clearCredential(sourceId: Long) {
        locked {
            writeCredentialLocked("source.$sourceId", StoredPluginCredential.cleared())
        }
    }

    override suspend fun getCookies(sourceId: Long): List<PluginCookie> = locked {
        cachedCookies(sourceId).toList()
    }

    override suspend fun deleteExpiredCookies(sourceId: Long, nowEpochMillis: Long): Unit = locked {
        dropExpiredCookies(sourceId, nowEpochMillis)
    }

    override suspend fun deleteExpiredCookiesInSession(sourceId: Long, session: String, nowEpochMillis: Long): Boolean = locked {
        val current = readCookieSession(cookieSessionKey(sourceId)) == session
        if (current) dropExpiredCookies(sourceId, nowEpochMillis)
        current
    }

    private suspend fun dropExpiredCookies(sourceId: Long, nowEpochMillis: Long) {
        val cookies = cachedCookies(sourceId)
        val live = cookies.withoutExpired(nowEpochMillis)
        if (live.size != cookies.size) writeCookies(sourceId, live)
    }

    override suspend fun setCookie(sourceId: Long, cookie: PluginCookie) {
        val normalized = requireNotNull(normalizedPluginCookieOrNull(cookie)) { "Invalid cookie" }
        locked { writeCookies(sourceId, cachedCookies(sourceId).withPluginCookie(normalized)) }
    }

    override suspend fun migrateCookieJar(
        targetId: Long,
        legacyId: Long,
        migrated: suspend () -> Boolean,
        markMigrated: suspend () -> Unit,
        check: (List<PluginCookie>) -> Unit,
    ): Unit = locked {
        if (migrated()) return@locked
        val current = cachedCookies(targetId)
        // A target cleared before (its session moved on), by this wrapper or not, stays cleared.
        val cleared = readCookieSession(cookieSessionKey(targetId)).isNotEmpty()
        val legacy = if (current.isEmpty() && !cleared) cachedCookies(legacyId) else emptyList()
        val jar = if (legacy.isEmpty()) current else legacy.fold(emptyList()) { merged, cookie -> merged.withPluginCookie(cookie) }
        check(jar)
        if (legacy.isNotEmpty()) writeCookies(targetId, jar)
        markMigrated()
    }

    override suspend fun cookieSession(sourceId: Long): String = locked { readCookieSession(cookieSessionKey(sourceId)) }

    override suspend fun renewCookieSession(sourceId: Long): String = locked { startCookieSession(cookieSessionKey(sourceId)) }

    override suspend fun renewCookieSessionDeleting(sourceId: Long, name: String, domain: String): String = locked {
        startCookieSession(cookieSessionKey(sourceId)).also {
            writeCookies(sourceId, cachedCookies(sourceId).withoutCookieNamed(name, domain))
        }
    }

    override suspend fun commitInCookieSession(
        sourceId: Long,
        session: String,
        preferences: Map<String, String?>,
        userAgent: String?,
        cookies: List<PluginCookie>,
    ): String? {
        preferences.forEach { (key, value) ->
            requirePluginPreferenceShape(key, value)
            requireLegacyPreferenceNameNotReserved(key)
        }
        val normalized = userAgent?.let { requireNotNull(normalizePluginUserAgent(it)) { "Invalid web challenge User-Agent" } }
        val jarCookies = cookies.map { requireNotNull(normalizedPluginCookieOrNull(it)) { "Invalid cookie" } }
        return locked {
            if (readCookieSession(cookieSessionKey(sourceId)) != session) return@locked null
            // The jar is built (and a jar over its limit refused) before anything is written, and written
            // last, after every preference: a step that fails never leaves the imported cookies behind
            // for a session that begins once the lock is let go.
            val jar = jarCookies.takeIf { it.isNotEmpty() }?.fold(cachedCookies(sourceId)) { jar, cookie -> jar.withPluginCookie(cookie) }
                ?.also(::encodeCookieJar)
            val namespace = legacyPreferenceNamespace(sourceId)
            preferences.forEach { (key, value) ->
                val legacyKeys = listOfNotNull(legacyRawPreferenceKey(sourceId, key))
                if (value == null) removePreferenceLocked(namespace, key, legacyKeys)
                else setPreferenceLocked(namespace, key, value, legacyKeys)
            }
            if (normalized == null) keyValueStore.remove(webChallengeUserAgentKey(sourceId))
            else keyValueStore.putString(webChallengeUserAgentKey(sourceId), normalized)
            // The new session first, the jar last: when either write fails (storage gone), the imported
            // cookies were never written, so no session (this one or a later sign-in's) keeps them.
            startCookieSession(cookieSessionKey(sourceId)).also { jar?.let { imported -> writeCookies(sourceId, imported) } }
        }
    }

    override suspend fun renewCookieSessionIf(sourceId: Long, session: String): String? = locked {
        if (readCookieSession(cookieSessionKey(sourceId)) != session) null else startCookieSession(cookieSessionKey(sourceId))
    }

    override suspend fun setCredentialInCookieSession(sourceId: Long, session: String, credential: PluginCredential?): Boolean = locked {
        (readCookieSession(cookieSessionKey(sourceId)) == session).also { owned ->
            if (owned) writeCredentialLocked("source.$sourceId", credential.storedRecord())
        }
    }

    override suspend fun stageCredentialInCookieSession(sourceId: Long, session: String, credential: PluginCredential): Boolean {
        val staged = StoredPluginCredential.present(credential)
        return locked {
            (readCookieSession(cookieSessionKey(sourceId)) == session).also { owned ->
                if (owned) {
                    val current = readOrMigrateCredentialLocked("source.$sourceId")
                    requireReadableCredentialLocked("source.$sourceId", current)
                    writeCredentialLocked("source.$sourceId", staged.stagedOver(current, session))
                }
            }
        }
    }

    override suspend fun unstageCredentialInCookieSession(sourceId: Long, session: String): Boolean = locked {
        val owned = readCookieSession(cookieSessionKey(sourceId)) == session
        val restored = readOrMigrateCredentialLocked("source.$sourceId")?.verifiedToPutBack(session, owned)
        restored?.let { writeCredentialLocked("source.$sourceId", it) }
        restored != null
    }

    override suspend fun migrateCredential(
        targetId: Long,
        legacyId: Long,
        migrated: suspend () -> Boolean,
        markMigrated: suspend () -> Unit,
    ): Unit = locked {
        if (migrated()) return@locked
        // A target with a record of its own (a cleared one too) keeps it: the legacy credential
        // never lands over what a sign-in or sign-out (another instance's) stored meanwhile.
        // A record that is there but cannot be read (a key lost, say) is there too: kept for recovery.
        val present = (keyValueStore as? TransactionalKeyValueStore)?.contains(credentialRecordKey("source.$targetId")) == true
        if (!present && readOrMigrateCredentialLocked("source.$targetId") == null) {
            readOrMigrateCredentialLocked("source.$legacyId")?.let { writeCredentialLocked("source.$targetId", it) }
        }
        markMigrated()
    }

    override suspend fun migrateUserAgent(
        targetId: Long,
        legacyId: Long,
        migrated: suspend () -> Boolean,
        markMigrated: suspend () -> Unit,
    ): Unit = locked {
        if (migrated()) return@locked
        if (getWebChallengeUserAgent(targetId) == null) {
            getWebChallengeUserAgent(legacyId)?.let { setWebChallengeUserAgent(targetId, it) }
        }
        markMigrated()
    }

    override suspend fun clearCookiesInSession(sourceId: Long, session: String): String? = locked {
        if (readCookieSession(cookieSessionKey(sourceId)) != session) return@locked null
        startCookieSession(cookieSessionKey(sourceId)).also {
            keyValueStore.remove(cookieKey(sourceId))
            keyValueStore.remove(webChallengeUserAgentKey(sourceId))
            cookieCache.remove(cookieKey(sourceId))
        }
    }

    override suspend fun setCookieInSession(sourceId: Long, session: String, cookie: PluginCookie): Boolean {
        val normalized = requireNotNull(normalizedPluginCookieOrNull(cookie)) { "Invalid cookie" }
        return locked {
            val current = readCookieSession(cookieSessionKey(sourceId)) == session
            if (current) writeCookies(sourceId, cachedCookies(sourceId).withPluginCookie(normalized))
            current
        }
    }

    override suspend fun deleteCookieExactInSession(
        sourceId: Long,
        session: String,
        name: String,
        domain: String,
        path: String,
    ): Boolean = locked {
        val current = readCookieSession(cookieSessionKey(sourceId)) == session
        if (current) writeCookies(sourceId, cachedCookies(sourceId).withoutPluginCookie(name, domain, path))
        current
    }

    override suspend fun deleteCookie(sourceId: Long, name: String, domain: String): Unit = locked {
        writeCookies(sourceId, cachedCookies(sourceId).withoutCookieNamed(name, domain))
    }

    override suspend fun deleteCookieExact(
        sourceId: Long,
        name: String,
        domain: String,
        path: String,
    ): Unit = locked {
        writeCookies(sourceId, cachedCookies(sourceId).withoutPluginCookie(name, domain, path))
    }

    override suspend fun clearCookies(sourceId: Long): Unit = locked {
        // The new session first: should a step below fail, no earlier request's response can
        // refill what is left either.
        startCookieSession(cookieSessionKey(sourceId))
        keyValueStore.remove(cookieKey(sourceId))
        keyValueStore.remove(webChallengeUserAgentKey(sourceId))
        cookieCache.remove(cookieKey(sourceId))
    }

    override suspend fun getWebChallengeUserAgent(sourceId: Long): String? =
        keyValueStore.getString(webChallengeUserAgentKey(sourceId))
            ?.let(::normalizePluginUserAgent)

    override suspend fun setWebChallengeUserAgent(sourceId: Long, userAgent: String) {
        keyValueStore.putString(
            webChallengeUserAgentKey(sourceId),
            requireNotNull(normalizePluginUserAgent(userAgent)) { "Invalid web challenge User-Agent" },
        )
    }

    override suspend fun clearWebChallengeUserAgent(sourceId: Long) {
        keyValueStore.remove(webChallengeUserAgentKey(sourceId))
    }

    override suspend fun clearWebChallengeUserAgentInSession(sourceId: Long, session: String): Boolean = locked {
        (readCookieSession(cookieSessionKey(sourceId)) == session).also { owned ->
            if (owned) keyValueStore.remove(webChallengeUserAgentKey(sourceId))
        }
    }

    override suspend fun setPreferenceInSession(sourceId: Long, session: String, key: String, value: String): Boolean {
        requirePluginPreferenceShape(key, value)
        requireLegacyPreferenceNameNotReserved(key)
        return locked {
            (readCookieSession(cookieSessionKey(sourceId)) == session).also { owned ->
                if (owned) {
                    setPreferenceLocked(
                        namespace = legacyPreferenceNamespace(sourceId),
                        key = key,
                        value = value,
                        obsoleteKeys = listOfNotNull(legacyRawPreferenceKey(sourceId, key)),
                    )
                }
            }
        }
    }

    /** The numeric scope's jar as stored now (another instance may have changed it). */
    private suspend fun cachedCookies(sourceId: Long): List<PluginCookie> = storedCookieJar(cookieKey(sourceId))

    /**
     * The jar stored under [key]. Cookies are read for every image request and another instance
     * or process may have changed them, so the text is read every time; only decoding is skipped
     * while it is the text decoded last.
     */
    private suspend fun storedCookieJar(key: String): List<PluginCookie> {
        val encoded = keyValueStore.getString(key) ?: return emptyList()
        return cookieCache[key]?.takeIf { it.first == encoded }?.second
            ?: decodeCookieJar(encoded).also { cookieCache[key] = encoded to it }
    }

    private suspend fun writeCookies(sourceId: Long, cookies: List<PluginCookie>) {
        val (snapshot, encoded) = encodeCookieJar(cookies)
        if (encoded == null) {
            keyValueStore.remove(cookieKey(sourceId))
            cookieCache.remove(cookieKey(sourceId))
        } else {
            keyValueStore.putString(cookieKey(sourceId), encoded)
            cookieCache[cookieKey(sourceId)] = encoded to snapshot
        }
    }

    private fun cookieKey(sourceId: Long): String = "source.$sourceId.cookies"
    // Outside `source.<id>.`: an older build let a plugin keep a raw preference named like it there.
    private fun cookieSessionKey(sourceId: Long): String = "$COOKIE_SESSION_NAMESPACE.source.$sourceId"

    /**
     * The cookie session stored at [key]; none stored reads as "". One stored but unreadable (a
     * value that no longer decrypts) is no session anything holds: a fresh value each read, so
     * no check made against it passes.
     */
    private suspend fun readCookieSession(key: String): String =
        keyValueStore.getString(key) ?: if ((keyValueStore as? TransactionalKeyValueStore)?.contains(key) == true) {
            "$UNREADABLE_SESSION${newCookieSession()}"
        } else {
            ""
        }

    /** Stores a new session at [key] and returns it. */
    private suspend fun startCookieSession(key: String): String =
        newCookieSession().also { keyValueStore.putString(key, it) }

    /**
     * One step every other one waits for: this storage's [mutex] and, for a store shared by
     * processes, the store's own transaction, so a read and the write it leads to never fall
     * around another's sign-out.
     */
    private suspend fun <T> locked(block: suspend () -> T): T = mutex.withLock {
        when (val store = keyValueStore) {
            is TransactionalKeyValueStore -> store.exclusive(block)
            else -> block()
        }
    }
    private fun webChallengeUserAgentKey(sourceId: Long): String =
        "source.$sourceId.webChallenge.userAgent"

    /**
     * Exact SourceKey namespace. A persistent owner claim makes legacy read-through one-way:
     * uninstall intentionally leaves it behind, so a different package can never recycle the
     * numeric id and recover the previous extension's credentials or cookies.
     */
    private inner class ExactSourceStorage(
        private val sourceKey: SourceKey,
        private val allowLegacyMigration: Boolean,
    ) : PluginStorage {
        private val legacySourceId = requireNotNull(sourceKey.legacyLongId)
        private val namespace = "source.v2.${sourceKey.canonicalId.hexMarkerComponent()}"
        private val owner = sourceKey.canonicalId

        override suspend fun getPreference(sourceId: Long, key: String): String? {
            requireSource(sourceId)
            requirePluginPreferenceShape(key)
            return locked {
                val legacyKeys = buildList {
                    add(exactPreferenceKey(key))
                    if (claimOwnerLocked(allowLegacyMigration)) addAll(listOfNotNull(legacyRawPreferenceKey(legacySourceId, key)))
                }
                readPreferenceLocked(exactPreferenceNamespace(), key, legacyKeys)
            }
        }

        override suspend fun setPreference(sourceId: Long, key: String, value: String) {
            requireSource(sourceId)
            requirePluginPreferenceShape(key, value)
            locked {
                claimOwnerLocked(false)
                setPreferenceLocked(
                    namespace = exactPreferenceNamespace(),
                    key = key,
                    value = value,
                    obsoleteKeys = listOf(exactPreferenceKey(key)),
                )
            }
        }

        override suspend fun removePreference(sourceId: Long, key: String) {
            requireSource(sourceId)
            requirePluginPreferenceShape(key)
            locked {
                val mayReadLegacy = claimOwnerLocked(allowLegacyMigration)
                removePreferenceLocked(
                    namespace = exactPreferenceNamespace(),
                    key = key,
                    legacyKeys = buildList {
                        add(exactPreferenceKey(key))
                        if (mayReadLegacy) addAll(listOfNotNull(legacyRawPreferenceKey(legacySourceId, key)))
                    },
                )
            }
        }

        override suspend fun getCredential(sourceId: Long): PluginCredential? {
            requireSource(sourceId)
            return locked { readOrMigrateExactCredentialLocked()?.credentialOrNull() }
        }

        override suspend fun getVerifiedCredential(sourceId: Long): PluginCredential? {
            requireSource(sourceId)
            return locked { readOrMigrateExactCredentialLocked()?.lastVerified()?.credentialOrNull() }
        }

        /**
         * This source's record, or the legacy numeric one copied in. Only when there is none: a
         * record that is there but cannot be read (protected storage lost its key) is never replaced
         * by an older account's legacy credential, and reads as none.
         */
        private suspend fun readOrMigrateExactCredentialLocked(): StoredPluginCredential? =
            readOrMigrateCredentialLocked(namespace) ?: run {
                val unreadable = (keyValueStore as? TransactionalKeyValueStore)?.contains(credentialRecordKey(namespace)) == true
                val mayMigrate = !unreadable && claimOwnerLocked(allowLegacyMigration)
                if (mayMigrate) readOrMigrateCredentialLocked("source.$legacySourceId")?.also { writeCredentialLocked(namespace, it) } else null
            }

        override suspend fun setCredential(sourceId: Long, credential: PluginCredential) {
            requireSource(sourceId)
            val record = StoredPluginCredential.present(credential)
            locked {
                claimOwnerLocked(false)
                writeCredentialLocked(namespace, record)
            }
        }

        override suspend fun clearCredential(sourceId: Long) {
            requireSource(sourceId)
            locked {
                claimOwnerLocked(false)
                writeCredentialLocked(namespace, StoredPluginCredential.cleared())
            }
        }

        override suspend fun getCookies(sourceId: Long): List<PluginCookie> {
            requireSource(sourceId)
            return locked {
                readExactCookies()
            }.toList()
        }

        override suspend fun setCookie(sourceId: Long, cookie: PluginCookie) {
            requireSource(sourceId)
            val normalized = requireNotNull(normalizedPluginCookieOrNull(cookie)) { "Invalid cookie" }
            locked {
                writeExactCookies(readExactCookies().withPluginCookie(normalized))
            }
        }

        override suspend fun cookieSession(sourceId: Long): String {
            requireSource(sourceId)
            return locked { readCookieSession(exactCookieSessionKey()) }
        }

        override suspend fun renewCookieSession(sourceId: Long): String {
            requireSource(sourceId)
            return locked {
                claimOwnerLocked(false)
                startCookieSession(exactCookieSessionKey())
            }
        }

        override suspend fun renewCookieSessionDeleting(sourceId: Long, name: String, domain: String): String {
            requireSource(sourceId)
            return locked {
                claimOwnerLocked(false)
                startCookieSession(exactCookieSessionKey()).also {
                    writeExactCookies(readExactCookies().withoutCookieNamed(name, domain))
                }
            }
        }

        override suspend fun commitInCookieSession(
            sourceId: Long,
            session: String,
            preferences: Map<String, String?>,
            userAgent: String?,
            cookies: List<PluginCookie>,
        ): String? {
            requireSource(sourceId)
            preferences.forEach { (key, value) -> requirePluginPreferenceShape(key, value) }
            val normalized = userAgent?.let { requireNotNull(normalizePluginUserAgent(it)) { "Invalid web challenge User-Agent" } }
            val jarCookies = cookies.map { requireNotNull(normalizedPluginCookieOrNull(it)) { "Invalid cookie" } }
            return locked {
                if (readCookieSession(exactCookieSessionKey()) != session) return@locked null
                val mayReadLegacy = claimOwnerLocked(allowLegacyMigration)
                // As the numeric scope: built and checked first, written last.
                val jar = jarCookies.takeIf { it.isNotEmpty() }?.fold(readExactCookies()) { jar, cookie -> jar.withPluginCookie(cookie) }
                    ?.also(::encodeCookieJar)
                preferences.forEach { (key, value) ->
                    if (value == null) {
                        removePreferenceLocked(
                            namespace = exactPreferenceNamespace(),
                            key = key,
                            legacyKeys = buildList {
                                add(exactPreferenceKey(key))
                                if (mayReadLegacy) addAll(listOfNotNull(legacyRawPreferenceKey(legacySourceId, key)))
                            },
                        )
                    } else {
                        setPreferenceLocked(exactPreferenceNamespace(), key, value, listOf(exactPreferenceKey(key)))
                    }
                }
                keyValueStore.putString(exactUserAgentKey(), normalized ?: CLEARED_USER_AGENT)
                startCookieSession(exactCookieSessionKey()).also { jar?.let { imported -> writeExactCookies(imported) } }
            }
        }

        override suspend fun renewCookieSessionIf(sourceId: Long, session: String): String? {
            requireSource(sourceId)
            return locked {
                if (readCookieSession(exactCookieSessionKey()) != session) return@locked null
                claimOwnerLocked(false)
                startCookieSession(exactCookieSessionKey())
            }
        }

        override suspend fun setCredentialInCookieSession(sourceId: Long, session: String, credential: PluginCredential?): Boolean {
            requireSource(sourceId)
            return locked {
                (readCookieSession(exactCookieSessionKey()) == session).also { owned ->
                    if (owned) {
                        claimOwnerLocked(false)
                        writeCredentialLocked(namespace, credential.storedRecord())
                    }
                }
            }
        }

        override suspend fun stageCredentialInCookieSession(sourceId: Long, session: String, credential: PluginCredential): Boolean {
            requireSource(sourceId)
            val staged = StoredPluginCredential.present(credential)
            return locked {
                (readCookieSession(exactCookieSessionKey()) == session).also { owned ->
                    if (owned) {
                        // The credential a read would give now (the legacy one copied, as getCredential does) is what stays.
                        val legacyReadable = claimOwnerLocked(allowLegacyMigration)
                        val own = readOrMigrateCredentialLocked(namespace)
                        requireReadableCredentialLocked(namespace, own)
                        val current = own
                            ?: if (legacyReadable) readOrMigrateCredentialLocked("source.$legacySourceId") else null
                        writeCredentialLocked(namespace, staged.stagedOver(current, session))
                    }
                }
            }
        }

        override suspend fun unstageCredentialInCookieSession(sourceId: Long, session: String): Boolean {
            requireSource(sourceId)
            return locked {
                val owned = readCookieSession(exactCookieSessionKey()) == session
                claimOwnerLocked(false)
                val restored = readOrMigrateCredentialLocked(namespace)?.verifiedToPutBack(session, owned)
                restored?.let { writeCredentialLocked(namespace, it) }
                restored != null
            }
        }

        override suspend fun clearCookiesInSession(sourceId: Long, session: String): String? {
            requireSource(sourceId)
            return locked {
                if (readCookieSession(exactCookieSessionKey()) != session) return@locked null
                claimOwnerLocked(false)
                startCookieSession(exactCookieSessionKey()).also {
                    writeExactCookies(emptyList())
                    keyValueStore.putString(exactUserAgentKey(), CLEARED_USER_AGENT)
                }
            }
        }

        override suspend fun setCookieInSession(sourceId: Long, session: String, cookie: PluginCookie): Boolean {
            requireSource(sourceId)
            val normalized = requireNotNull(normalizedPluginCookieOrNull(cookie)) { "Invalid cookie" }
            return locked {
                val current = readCookieSession(exactCookieSessionKey()) == session
                if (current) writeExactCookies(readExactCookies().withPluginCookie(normalized))
                current
            }
        }

        override suspend fun deleteCookieExactInSession(
            sourceId: Long,
            session: String,
            name: String,
            domain: String,
            path: String,
        ): Boolean {
            requireSource(sourceId)
            return locked {
                val current = readCookieSession(exactCookieSessionKey()) == session
                if (current) writeExactCookies(readExactCookies().withoutPluginCookie(name, domain, path))
                current
            }
        }

        override suspend fun deleteCookie(sourceId: Long, name: String, domain: String) {
            requireSource(sourceId)
            locked {
                claimOwnerLocked(false)
                writeExactCookies(readExactCookies().withoutCookieNamed(name, domain))
            }
        }

        override suspend fun deleteCookieExact(sourceId: Long, name: String, domain: String, path: String) {
            requireSource(sourceId)
            locked {
                writeExactCookies(readExactCookies().withoutPluginCookie(name, domain, path))
            }
        }

        override suspend fun deleteExpiredCookies(sourceId: Long, nowEpochMillis: Long) {
            requireSource(sourceId)
            locked { dropExpiredExactCookies(nowEpochMillis) }
        }

        override suspend fun deleteExpiredCookiesInSession(sourceId: Long, session: String, nowEpochMillis: Long): Boolean {
            requireSource(sourceId)
            return locked {
                claimOwnerLocked(false)
                val current = readCookieSession(exactCookieSessionKey()) == session
                if (current) dropExpiredExactCookies(nowEpochMillis)
                current
            }
        }

        private suspend fun dropExpiredExactCookies(nowEpochMillis: Long) {
            claimOwnerLocked(false)
            val cookies = readExactCookies()
            val live = cookies.withoutExpired(nowEpochMillis)
            if (live.size != cookies.size) writeExactCookies(live)
        }

        override suspend fun clearCookies(sourceId: Long) {
            requireSource(sourceId)
            locked {
                claimOwnerLocked(false)
                startCookieSession(exactCookieSessionKey())
                writeExactCookies(emptyList())
                keyValueStore.putString(exactUserAgentKey(), CLEARED_USER_AGENT)
            }
        }

        override suspend fun getWebChallengeUserAgent(sourceId: Long): String? {
            requireSource(sourceId)
            return locked {
                // The legacy one, if any, came in with the first claim (claimOwnerLocked); a cleared
                // one is stored as cleared.
                claimOwnerLocked(false)
                keyValueStore.getString(exactUserAgentKey())?.let(::normalizePluginUserAgent)
            }
        }

        override suspend fun setWebChallengeUserAgent(sourceId: Long, userAgent: String) {
            requireSource(sourceId)
            val normalized = requireNotNull(normalizePluginUserAgent(userAgent)) { "Invalid web challenge User-Agent" }
            locked {
                claimOwnerLocked(false)
                keyValueStore.putString(exactUserAgentKey(), normalized)
            }
        }

        override suspend fun clearWebChallengeUserAgent(sourceId: Long) {
            requireSource(sourceId)
            locked {
                claimOwnerLocked(false)
                keyValueStore.putString(exactUserAgentKey(), CLEARED_USER_AGENT)
            }
        }

        override suspend fun clearWebChallengeUserAgentInSession(sourceId: Long, session: String): Boolean {
            requireSource(sourceId)
            return locked {
                (readCookieSession(exactCookieSessionKey()) == session).also { owned ->
                    if (owned) {
                        claimOwnerLocked(false)
                        keyValueStore.putString(exactUserAgentKey(), CLEARED_USER_AGENT)
                    }
                }
            }
        }

        override suspend fun setPreferenceInSession(sourceId: Long, session: String, key: String, value: String): Boolean {
            requireSource(sourceId)
            requirePluginPreferenceShape(key, value)
            return locked {
                (readCookieSession(exactCookieSessionKey()) == session).also { owned ->
                    if (owned) {
                        claimOwnerLocked(false)
                        setPreferenceLocked(
                            namespace = exactPreferenceNamespace(),
                            key = key,
                            value = value,
                            obsoleteKeys = listOf(exactPreferenceKey(key)),
                        )
                    }
                }
            }
        }

        private fun exactUserAgentKey(): String = "$namespace.webChallenge.userAgent"
        private fun exactCookieSessionKey(): String = "$namespace.$COOKIE_SESSION_NAME"

        /**
         * This scope's jar as stored now; the legacy one, if any, came in with the first claim
         * ([claimOwnerLocked]). Another process may have changed it, so it is read every time;
         * only decoding is skipped while the stored text is the one decoded last.
         */
        private suspend fun readExactCookies(): List<PluginCookie> {
            claimOwnerLocked(false)
            return storedCookieJar("$namespace.cookies")
        }

        /**
         * An empty jar is stored as an empty jar, never removed, so what a sign-out cleared is
         * stored as cleared.
         */
        private suspend fun writeExactCookies(cookies: List<PluginCookie>) {
            val (snapshot, encoded) = encodeCookieJar(cookies)
            val stored = encoded ?: EMPTY_COOKIE_JAR
            keyValueStore.putString("$namespace.cookies", stored)
            cookieCache["$namespace.cookies"] = stored to snapshot
        }

        /**
         * Claims the legacy scope for this source. The first claim of a scope that may read its
         * legacy state also takes the legacy cookies and User-Agent in, before the claim is
         * written: from then on this scope's own records are all there is, so one it cleared (or
         * a jar it emptied) is never read back from the legacy scope. A scope already claimed
         * whose records are missing therefore reads none, also for a claim made by an earlier
         * version, which removed a cleared record instead of storing it as cleared: such a
         * source signs in again rather than risk bringing back a session that was signed out.
         */
        private suspend fun claimOwnerLocked(mayReadLegacy: Boolean): Boolean {
            val key = legacyOwnerKey(legacySourceId)
            val existing = keyValueStore.getString(key)
            if (existing == null) {
                if (allowLegacyMigration) takeLegacySessionLocked()
                keyValueStore.putString(key, owner)
                check(keyValueStore.getString(key) == owner) { "Could not verify plugin storage owner" }
            }
            return mayReadLegacy && keyValueStore.getString(key) == owner
        }

        /**
         * Copies the legacy jar and User-Agent into this scope where it has none yet. A jar that
         * cannot be read as one is left behind (it would fail every later read too), so the claim,
         * and every other record of the source, still works.
         */
        private suspend fun takeLegacySessionLocked() {
            if (keyValueStore.getString("$namespace.cookies") == null) {
                keyValueStore.getString(cookieKey(legacySourceId))?.let { legacyEncoded ->
                    // Validated and normalized before the copy: an oversized legacy jar never
                    // takes another source's storage allocation.
                    val legacy = runCatching { decodeCookieJar(legacyEncoded) }.getOrNull()
                    if (legacy != null) writeExactCookies(legacy)
                }
            }
            if (keyValueStore.getString(exactUserAgentKey()) == null) {
                keyValueStore.getString(webChallengeUserAgentKey(legacySourceId))
                    ?.let(::normalizePluginUserAgent)
                    ?.let { keyValueStore.putString(exactUserAgentKey(), it) }
            }
        }

        private fun requireSource(sourceId: Long) {
            require(sourceId == legacySourceId) { "Plugin storage source does not match its runtime binding" }
        }

        private fun exactPreferenceNamespace(): String = "$namespace.preferences.v2"
        private fun exactPreferenceKey(key: String): String =
            "$namespace.preference.${key.hexMarkerComponent()}"
    }

    /**
     * Preference metadata makes the aggregate quota durable without requiring a key enumeration
     * primitive from every platform store. Values remain in per-key records so the platform KV
     * layer can route token/password/secret preferences through protected storage.
     */
    private suspend fun readPreferenceLocked(
        namespace: String,
        key: String,
        legacyKeys: List<String>,
    ): String? {
        val metadataKey = preferenceMetadataKey(namespace)
        val snapshot = readPreferenceSnapshotLocked(metadataKey)
        if (key in snapshot.legacyTombstones) return null
        val valueKey = preferenceValueKey(namespace, key)
        keyValueStore.getString(valueKey)?.let { stored ->
            val value = validateStoredPluginPreference(stored)!!
            val actualBytes = value.encodeToByteArray().size.toLong()
            val reservedBytes = snapshot.valueBytes[key]
                ?: throw IllegalArgumentException("Stored plugin preference is missing quota metadata")
            require(actualBytes <= reservedBytes) { "Stored plugin preference exceeds its quota reservation" }
            return value
        }
        val legacyValue = legacyKeys.firstNotNullOfOrNull { legacyKey ->
            validateStoredPluginPreference(keyValueStore.getString(legacyKey))
        } ?: return null
        val valueBytes = legacyValue.encodeToByteArray().size.toLong()
        writePreferenceSnapshotLocked(metadataKey, snapshot.withReservation(key, valueBytes))
        keyValueStore.putString(valueKey, legacyValue)
        legacyKeys.forEach { keyValueStore.remove(it) }
        writePreferenceSnapshotLocked(
            metadataKey,
            readPreferenceSnapshotLocked(metadataKey).withReservation(key, valueBytes),
        )
        return legacyValue
    }

    private suspend fun setPreferenceLocked(
        namespace: String,
        key: String,
        value: String,
        obsoleteKeys: List<String>,
    ) {
        val metadataKey = preferenceMetadataKey(namespace)
        val snapshot = readPreferenceSnapshotLocked(metadataKey)
        val valueBytes = value.encodeToByteArray().size.toLong()
        val reservation = maxOf(snapshot.valueBytes[key] ?: 0L, valueBytes)
        writePreferenceSnapshotLocked(metadataKey, snapshot.withReservation(key, reservation))
        keyValueStore.putString(preferenceValueKey(namespace, key), value)
        obsoleteKeys.forEach { keyValueStore.remove(it) }
        writePreferenceSnapshotLocked(
            metadataKey,
            readPreferenceSnapshotLocked(metadataKey).withReservation(key, valueBytes),
        )
    }

    private suspend fun removePreferenceLocked(
        namespace: String,
        key: String,
        legacyKeys: List<String>,
    ) {
        val metadataKey = preferenceMetadataKey(namespace)
        val snapshot = readPreferenceSnapshotLocked(metadataKey)
        val valueKey = preferenceValueKey(namespace, key)
        val hasStoredValue = keyValueStore.getString(valueKey) != null ||
            legacyKeys.any { keyValueStore.getString(it) != null }
        if (hasStoredValue) {
            // Persist the tombstone first: a crash between physical deletes cannot resurrect a
            // legacy preference through exact-source read-through.
            writePreferenceSnapshotLocked(metadataKey, snapshot.withTombstone(key))
        }
        keyValueStore.remove(valueKey)
        legacyKeys.forEach { keyValueStore.remove(it) }
        writePreferenceSnapshotLocked(
            metadataKey,
            readPreferenceSnapshotLocked(metadataKey).withoutValue(key),
        )
    }

    private suspend fun readPreferenceSnapshotLocked(key: String): PluginPreferenceSnapshot {
        val encoded = keyValueStore.getString(key) ?: return PluginPreferenceSnapshot()
        require(pluginUtf8ByteCountAtMost(encoded, MAX_PLUGIN_PREFERENCE_SNAPSHOT_ENCODED_BYTES) != null) {
            "Stored plugin preference snapshot is too large"
        }
        return runCatching { json.decodeFromString(PluginPreferenceSnapshot.serializer(), encoded) }
            .getOrElse { throw IllegalArgumentException("Stored plugin preference snapshot is invalid", it) }
            .validated()
    }

    private suspend fun writePreferenceSnapshotLocked(key: String, snapshot: PluginPreferenceSnapshot) {
        val validated = snapshot.validated()
        if (validated.valueBytes.isEmpty() && validated.legacyTombstones.isEmpty()) {
            keyValueStore.remove(key)
            return
        }
        val encoded = json.encodeToString(PluginPreferenceSnapshot.serializer(), validated)
        check(pluginUtf8ByteCountAtMost(encoded, MAX_PLUGIN_PREFERENCE_SNAPSHOT_ENCODED_BYTES) != null) {
            "Encoded plugin preference snapshot exceeded its storage bound"
        }
        keyValueStore.putString(key, encoded)
    }

    private fun preferenceMetadataKey(namespace: String): String = "$namespace.metadata"

    private fun preferenceValueKey(namespace: String, key: String): String {
        val protectedMarker = if (isSensitivePluginKey(key)) ".secret" else ""
        return "$namespace$protectedMarker.value.${key.hexMarkerComponent()}"
    }

    private fun legacyPreferenceNamespace(sourceId: Long): String = "source.$sourceId.preferences.v2"
    private fun legacyOwnerKey(sourceId: Long): String = "source.$sourceId.v2.owner"

    /**
     * One versioned sensitive record is the credential commit point. A failed individual KV write
     * can therefore expose either the complete old credential or the complete new credential,
     * never a username from one update paired with a password from another. A durable cleared
     * record also prevents legacy two-key data from being resurrected after an interrupted clear.
     */
    private suspend fun readOrMigrateCredentialLocked(namespace: String): StoredPluginCredential? {
        val recordKey = credentialRecordKey(namespace)
        keyValueStore.getString(recordKey)?.let { encoded ->
            require(pluginUtf8ByteCountAtMost(encoded, MAX_PLUGIN_CREDENTIAL_RECORD_ENCODED_BYTES) != null) {
                "Stored plugin credential record is too large"
            }
            return runCatching { json.decodeFromString(StoredPluginCredential.serializer(), encoded) }
                .getOrElse { throw IllegalArgumentException("Stored plugin credential record is invalid", it) }
                .validated()
        }

        // A record that is there but cannot be read (protected storage lost its key) is never
        // replaced by split fields an interrupted earlier write left behind: it stays for recovery.
        if ((keyValueStore as? TransactionalKeyValueStore)?.contains(recordKey) == true) return null
        val usernameKey = "$namespace.credential.username"
        val passwordKey = "$namespace.credential.password"
        val username = keyValueStore.getString(usernameKey)
        val password = keyValueStore.getString(passwordKey)
        if (username == null && password == null) return null
        require(username != null && password != null) {
            "Stored legacy plugin credential is incomplete"
        }
        val migrated = StoredPluginCredential.present(PluginCredential(username, password))
        writeCredentialLocked(namespace, migrated)
        return migrated
    }

    /**
     * A credential record that is there but cannot be read (protected storage lost its key) is
     * never staged over: the credential it holds could not be put back if the sign-in is refused.
     */
    private suspend fun requireReadableCredentialLocked(namespace: String, read: StoredPluginCredential?) {
        val present = (keyValueStore as? TransactionalKeyValueStore)?.contains(credentialRecordKey(namespace)) == true
        check(read != null || !present) { "The stored credential cannot be read" }
    }

    private suspend fun writeCredentialLocked(namespace: String, record: StoredPluginCredential) {
        val validated = record.validated()
        val encoded = json.encodeToString(StoredPluginCredential.serializer(), validated)
        check(pluginUtf8ByteCountAtMost(encoded, MAX_PLUGIN_CREDENTIAL_RECORD_ENCODED_BYTES) != null) {
            "Encoded plugin credential record exceeded its storage bound"
        }

        // This single sensitive write is authoritative. Obsolete two-key values are removed only
        // after it succeeds; interruption during cleanup cannot create a mixed credential.
        keyValueStore.putString(credentialRecordKey(namespace), encoded)
        removeObsoleteCredentialFieldsLocked(namespace)
    }

    /**
     * Cleanup after the commit, never part of it: the record already decides every read (fields
     * beside it are ignored), so a removal that fails leaves the write done, and the next write
     * removes them again. A caller is never told a credential that is stored was not.
     */
    @Suppress("TooGenericExceptionCaught", "SwallowedException")
    private suspend fun removeObsoleteCredentialFieldsLocked(namespace: String) {
        try {
            keyValueStore.remove("$namespace.credential.username")
            keyValueStore.remove("$namespace.credential.password")
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            // Retried by the next credential write.
        }
    }

    private fun credentialRecordKey(namespace: String): String = "$namespace.credential.record.v2"

    private fun decodeCookieJar(encoded: String): List<PluginCookie> {
        require(pluginUtf8ByteCountAtMost(encoded, MAX_PLUGIN_COOKIE_JAR_ENCODED_BYTES) != null) {
            "Stored plugin cookie jar is too large"
        }
        val decoded = runCatching {
            json.decodeFromString(ListSerializer(PluginCookie.serializer()), encoded)
        }.getOrElse { throw IllegalArgumentException("Stored plugin cookie jar is invalid", it) }
        require(decoded.size <= MAX_COOKIES_PER_SOURCE) { "Stored plugin cookie count quota exceeded" }
        val normalized = LinkedHashMap<Triple<String, String, String>, PluginCookie>()
        decoded.forEach { cookie ->
            val valid = requireNotNull(normalizedPluginCookieOrNull(cookie)) {
                "Stored plugin cookie jar contains an invalid cookie"
            }
            normalized[Triple(valid.name, valid.domain.lowercase(), valid.path)] = valid
        }
        return normalized.values.toList()
    }

    private fun encodeCookieJar(cookies: List<PluginCookie>): Pair<List<PluginCookie>, String?> {
        val snapshot = cookies.toList()
        return snapshot to encodedPluginCookieJar(snapshot, json)
    }
}

/** The stored form of a jar, or null for an empty one; a jar over either quota is refused. */
internal fun encodedPluginCookieJar(cookies: List<PluginCookie>, json: Json = PluginJson): String? {
    require(cookies.size <= MAX_COOKIES_PER_SOURCE) { "Plugin cookie count quota exceeded" }
    if (cookies.isEmpty()) return null
    val encoded = json.encodeToString(ListSerializer(PluginCookie.serializer()), cookies)
    requireNotNull(pluginUtf8ByteCountAtMost(encoded, MAX_PLUGIN_COOKIE_JAR_ENCODED_BYTES)) {
        "Plugin cookie jar byte quota exceeded"
    }
    return encoded
}

/** [cookies] without the cookie of [name], [domain] and [path] (as [PluginStorage.deleteCookieExact] names one). */
internal fun List<PluginCookie>.withoutPluginCookie(name: String, domain: String, path: String): List<PluginCookie> {
    val canonicalDomain = canonicalCookieDomain(domain)
    val canonicalPath = path.takeIf { it.startsWith('/') } ?: "/"
    return filterNot {
        it.name == name && it.domain.equals(canonicalDomain, ignoreCase = true) && it.path == canonicalPath
    }
}

/** A new, unguessable cookie session marker ([PluginStorage.cookieSession]). */
/** The cookies not expired at [nowEpochMillis]. */
private fun List<PluginCookie>.withoutExpired(nowEpochMillis: Long): List<PluginCookie> =
    filterNot { cookie -> cookie.expiresAtEpochMillis?.let { it <= nowEpochMillis } == true }

private fun newCookieSession(): String = Random.nextBytes(COOKIE_SESSION_BYTES).joinToString("") { byte ->
    (byte.toInt() and 0xff).toString(16).padStart(2, '0')
}

/** [cookies] with [normalized] stored: it replaces the cookie of the same name, domain and path. */
internal fun List<PluginCookie>.withPluginCookie(normalized: PluginCookie): List<PluginCookie> =
    filterNot {
        it.name == normalized.name &&
            it.domain.equals(normalized.domain, ignoreCase = true) &&
            it.path == normalized.path
    } + normalized

@Serializable
private data class StoredPluginCredential(
    val version: Int = CURRENT_VERSION,
    val username: String? = null,
    val password: String? = null,
    val isCleared: Boolean = false,
    // Set only on a staged (not yet verified) credential: the one last verified, put back if refused.
    val verified: StoredPluginCredential? = null,
    // The cookie session the staging attempt owned: only that attempt puts [verified] back.
    val stagedIn: String? = null,
) {
    /** [this] staged over [current] by the attempt owning [session]: it keeps the credential last verified (none: a cleared record). */
    fun stagedOver(current: StoredPluginCredential?, session: String): StoredPluginCredential =
        copy(verified = current?.let { it.verified ?: it } ?: cleared(), stagedIn = session)

    /** The credential to put back for the attempt that owned [session], or null when this one is not that attempt's staged one. */
    fun verifiedToPutBack(session: String, owned: Boolean): StoredPluginCredential? =
        verified?.takeIf { stagedIn == session || stagedIn == null && owned }

    /** The credential last verified: the one a staged record would be put back to, or this one. */
    fun lastVerified(): StoredPluginCredential = verified ?: this

    fun credentialOrNull(): PluginCredential? =
        if (isCleared) null else PluginCredential(requireNotNull(username), requireNotNull(password))

    fun validated(): StoredPluginCredential = also {
        require(version == CURRENT_VERSION) { "Unsupported plugin credential record version" }
        require(
            if (isCleared) username == null && password == null
            else username != null && password != null,
        ) {
            "Plugin credential record has conflicting state"
        }
        if (!isCleared) credentialOrNull()?.validated()
        require(verified == null || !isCleared && verified.verified == null) {
            "Plugin credential record has conflicting state"
        }
        require(stagedIn == null || verified != null) { "Plugin credential record has conflicting state" }
        verified?.validated()
    }

    companion object {
        const val CURRENT_VERSION: Int = 1

        fun present(credential: PluginCredential): StoredPluginCredential =
            credential.validated().let { StoredPluginCredential(username = it.username, password = it.password) }

        fun cleared(): StoredPluginCredential = StoredPluginCredential(isCleared = true)
    }
}

@Serializable
private data class PluginPreferenceSnapshot(
    val valueBytes: Map<String, Long> = emptyMap(),
    val legacyTombstones: Set<String> = emptySet(),
) {
    fun withReservation(key: String, bytes: Long): PluginPreferenceSnapshot = copy(
        valueBytes = valueBytes + (key to bytes),
        legacyTombstones = legacyTombstones - key,
    ).validated()

    fun withTombstone(key: String): PluginPreferenceSnapshot = copy(
        valueBytes = valueBytes - key,
        legacyTombstones = legacyTombstones + key,
    ).validated()

    fun withoutValue(key: String): PluginPreferenceSnapshot = copy(
        valueBytes = valueBytes - key,
        legacyTombstones = legacyTombstones - key,
    ).validated()

    fun validated(): PluginPreferenceSnapshot {
        require(valueBytes.keys.intersect(legacyTombstones).isEmpty()) {
            "Plugin preference metadata has conflicting states"
        }
        val allKeys = valueBytes.keys + legacyTombstones
        require(allKeys.size <= MAX_PLUGIN_PREFERENCES_PER_SOURCE) {
            "Plugin preference key quota exceeded"
        }
        var totalBytes = 0L
        allKeys.forEach { key ->
            requirePluginPreferenceShape(key)
            totalBytes += key.encodeToByteArray().size
        }
        valueBytes.values.forEach { bytes ->
            require(bytes in 0..MAX_PLUGIN_PREFERENCE_VALUE_BYTES.toLong()) {
                "Plugin preference byte reservation is invalid"
            }
            totalBytes += bytes
        }
        require(totalBytes <= MAX_PLUGIN_PREFERENCE_TOTAL_BYTES_PER_SOURCE) {
            "Plugin preference byte quota exceeded"
        }
        return copy(valueBytes = valueBytes.toMap(), legacyTombstones = legacyTombstones.toSet())
    }
}

/**
 * Lazily copies the former reviewed BiliManga session into its standalone numeric source scope.
 *
 * Each state kind migrates only when that kind is first requested. In particular, constructing the
 * storage graph and reading cookies never decrypts credentials, so an app launch cannot trigger a
 * keychain prompt merely because the package identity changed. Empty new state is marked after an
 * explicit clear to prevent stale legacy values from being restored on a later request.
 */
internal class MigratingPluginStorage(
    private val delegate: PluginStorage,
    private val migrationState: KeyValueStore,
    private val legacySourceId: Long = LEGACY_BILIMANGA_MANGA_STORAGE_ID,
    private val targetSourceId: Long = BILIMANGA_MANGA_SOURCE_ID,
) : PluginStorage, SourceKeyPluginStorage {
    private val mutex = Mutex()
    private val jarCopier: CookieJarCopyingPluginStorage = requireNotNull(delegate as? CookieJarCopyingPluginStorage) {
        "Migrating plugin storage needs a store that copies a whole cookie jar in one write"
    }

    override fun bindSource(sourceKey: SourceKey, allowLegacyMigration: Boolean): PluginStorage =
        (delegate as? SourceKeyPluginStorage)?.bindSource(sourceKey, allowLegacyMigration)
            ?: throw IllegalArgumentException("Plugin storage does not support SourceKey binding")

    // Each input is checked as the store below checks it before migration runs or a marker is
    // written: one the store refuses never leaves migration state behind.
    override suspend fun getPreference(sourceId: Long, key: String): String? {
        requirePluginPreferenceShape(key)
        migratePreferenceIfNeeded(sourceId, key)
        return delegate.getPreference(sourceId, key)
    }

    override suspend fun setPreference(sourceId: Long, key: String, value: String) {
        delegate.setPreference(sourceId, key, value)
        markMigrated(sourceId, preferenceKind(key))
    }

    override suspend fun removePreference(sourceId: Long, key: String) {
        requirePluginPreferenceShape(key)
        requireLegacyPreferenceNameNotReserved(key)
        // Mark first: if deletion succeeds but marker persistence does not, a later read could
        // otherwise resurrect the legacy value that this explicit removal was meant to suppress.
        markMigrated(sourceId, preferenceKind(key))
        delegate.removePreference(sourceId, key)
    }

    override suspend fun getCredential(sourceId: Long): PluginCredential? {
        migrateCredentialIfNeeded(sourceId)
        return delegate.getCredential(sourceId)
    }

    override suspend fun getVerifiedCredential(sourceId: Long): PluginCredential? {
        migrateCredentialIfNeeded(sourceId)
        return delegate.getVerifiedCredential(sourceId)
    }

    override suspend fun setCredential(sourceId: Long, credential: PluginCredential) {
        delegate.setCredential(sourceId, credential)
        markMigrated(sourceId, CREDENTIAL_KIND)
    }

    override suspend fun clearCredential(sourceId: Long) {
        markMigrated(sourceId, CREDENTIAL_KIND)
        delegate.clearCredential(sourceId)
    }

    override suspend fun getCookies(sourceId: Long): List<PluginCookie> {
        migrateCookiesIfNeeded(sourceId)
        return delegate.getCookies(sourceId)
    }

    override suspend fun setCookie(sourceId: Long, cookie: PluginCookie) {
        val normalized = requireNotNull(normalizedPluginCookieOrNull(cookie)) { "Invalid cookie" }
        // The jar the store would hold after this cookie is checked against its quotas before
        // anything is copied: a cookie it refuses never leaves the legacy jar migrated.
        migrateCookiesIfNeeded(sourceId) { copied -> encodedPluginCookieJar(copied.withPluginCookie(normalized)) }
        delegate.setCookie(sourceId, cookie)
    }

    override suspend fun deleteCookie(sourceId: Long, name: String, domain: String) {
        require(name.isWholeText() && domain.isWholeText()) { "Invalid cookie" }
        migrateCookiesIfNeeded(sourceId)
        delegate.deleteCookie(sourceId, name, domain)
    }

    override suspend fun deleteCookieExact(sourceId: Long, name: String, domain: String, path: String) {
        require(name.isWholeText() && domain.isWholeText() && path.isWholeText()) { "Invalid cookie" }
        migrateCookiesIfNeeded(sourceId)
        delegate.deleteCookieExact(sourceId, name, domain, path)
    }

    override suspend fun clearCookies(sourceId: Long) {
        markMigrated(sourceId, COOKIES_KIND)
        markMigrated(sourceId, USER_AGENT_KIND)
        delegate.clearCookies(sourceId)
    }

    override suspend fun cookieSession(sourceId: Long): String = delegate.cookieSession(sourceId)

    override suspend fun renewCookieSession(sourceId: Long): String {
        // The legacy jar first: a renewed session would read as a jar cleared on purpose, and hide it.
        migrateCookiesIfNeeded(sourceId)
        return delegate.renewCookieSession(sourceId)
    }

    override suspend fun renewCookieSessionDeleting(sourceId: Long, name: String, domain: String): String {
        require(name.isWholeText() && domain.isWholeText()) { "Invalid cookie" }
        migrateCookiesIfNeeded(sourceId)
        return delegate.renewCookieSessionDeleting(sourceId, name, domain)
    }

    override suspend fun commitInCookieSession(
        sourceId: Long,
        session: String,
        preferences: Map<String, String?>,
        userAgent: String?,
        cookies: List<PluginCookie>,
    ): String? {
        preferences.forEach { (key, value) ->
            requirePluginPreferenceShape(key, value)
            requireLegacyPreferenceNameNotReserved(key)
        }
        // A session already moved on writes nothing, migration included. Otherwise every legacy
        // value this step replaces comes over first (the copy any read would make), so a step that
        // then finds the session gone never leaves one hidden behind a marker.
        if (delegate.cookieSession(sourceId) != session) return null
        preferences.keys.forEach { migratePreferenceIfNeeded(sourceId, it) }
        migrateUserAgentIfNeeded(sourceId)
        if (cookies.isNotEmpty()) migrateCookiesIfNeeded(sourceId)
        return delegate.commitInCookieSession(sourceId, session, preferences, userAgent, cookies)
    }

    override suspend fun setCredentialInCookieSession(sourceId: Long, session: String, credential: PluginCredential?): Boolean {
        // No migration first: a copy of the legacy credential outside the guarded step could land
        // over a newer sign-in's. What this step writes (or clears) supersedes the legacy one, so it
        // is marked migrated only once written; one not written leaves the legacy credential for a read.
        return delegate.setCredentialInCookieSession(sourceId, session, credential).also { written ->
            if (written) markMigrated(sourceId, CREDENTIAL_KIND)
        }
    }

    override suspend fun stageCredentialInCookieSession(sourceId: Long, session: String, credential: PluginCredential): Boolean {
        // The legacy credential comes over first (only into a target with no record, in one step),
        // so the credential the staged one keeps to put back is the one a read would give.
        migrateCredentialIfNeeded(sourceId)
        return delegate.stageCredentialInCookieSession(sourceId, session, credential)
    }

    override suspend fun unstageCredentialInCookieSession(sourceId: Long, session: String): Boolean =
        delegate.unstageCredentialInCookieSession(sourceId, session)

    override suspend fun renewCookieSessionIf(sourceId: Long, session: String): String? {
        // As commitInCookieSession: nothing, migration included, once the session moved on; else
        // the legacy jar first, as renewCookieSession takes it.
        if (delegate.cookieSession(sourceId) != session) return null
        migrateCookiesIfNeeded(sourceId)
        return delegate.renewCookieSessionIf(sourceId, session)
    }

    override suspend fun clearCookiesInSession(sourceId: Long, session: String): String? {
        // As commitInCookieSession: nothing, migration included, once the session moved on.
        if (delegate.cookieSession(sourceId) != session) return null
        migrateCookiesIfNeeded(sourceId)
        migrateUserAgentIfNeeded(sourceId)
        return delegate.clearCookiesInSession(sourceId, session)
    }

    override suspend fun deleteExpiredCookies(sourceId: Long, nowEpochMillis: Long) {
        migrateCookiesIfNeeded(sourceId)
        delegate.deleteExpiredCookies(sourceId, nowEpochMillis)
    }

    override suspend fun deleteExpiredCookiesInSession(sourceId: Long, session: String, nowEpochMillis: Long): Boolean {
        migrateCookiesIfNeeded(sourceId)
        return delegate.deleteExpiredCookiesInSession(sourceId, session, nowEpochMillis)
    }

    override suspend fun setCookieInSession(sourceId: Long, session: String, cookie: PluginCookie): Boolean {
        val normalized = requireNotNull(normalizedPluginCookieOrNull(cookie)) { "Invalid cookie" }
        migrateCookiesIfNeeded(sourceId) { copied -> encodedPluginCookieJar(copied.withPluginCookie(normalized)) }
        return delegate.setCookieInSession(sourceId, session, cookie)
    }

    override suspend fun deleteCookieExactInSession(
        sourceId: Long,
        session: String,
        name: String,
        domain: String,
        path: String,
    ): Boolean {
        require(name.isWholeText() && domain.isWholeText() && path.isWholeText()) { "Invalid cookie" }
        migrateCookiesIfNeeded(sourceId)
        return delegate.deleteCookieExactInSession(sourceId, session, name, domain, path)
    }

    override suspend fun getWebChallengeUserAgent(sourceId: Long): String? {
        migrateUserAgentIfNeeded(sourceId)
        return delegate.getWebChallengeUserAgent(sourceId)
    }

    override suspend fun setWebChallengeUserAgent(sourceId: Long, userAgent: String) {
        delegate.setWebChallengeUserAgent(sourceId, userAgent)
        markMigrated(sourceId, USER_AGENT_KIND)
    }

    override suspend fun clearWebChallengeUserAgent(sourceId: Long) {
        markMigrated(sourceId, USER_AGENT_KIND)
        delegate.clearWebChallengeUserAgent(sourceId)
    }

    override suspend fun clearWebChallengeUserAgentInSession(sourceId: Long, session: String): Boolean {
        // The legacy value comes over first (the copy any read makes, marker included), so no read
        // can copy it back over the clear afterwards.
        migrateUserAgentIfNeeded(sourceId)
        return delegate.clearWebChallengeUserAgentInSession(sourceId, session)
    }

    override suspend fun setPreferenceInSession(sourceId: Long, session: String, key: String, value: String): Boolean =
        // As setPreference: what this step writes supersedes the legacy value, so it is marked once written.
        delegate.setPreferenceInSession(sourceId, session, key, value).also { written ->
            if (written) markMigrated(sourceId, preferenceKind(key))
        }

    private suspend fun migratePreferenceIfNeeded(sourceId: Long, key: String) {
        migrateIfNeeded(sourceId, preferenceKind(key)) {
            val current = delegate.getPreference(targetSourceId, key)
            if (current == null) {
                delegate.getPreference(legacySourceId, key)?.let { delegate.setPreference(targetSourceId, key, it) }
            }
        }
    }

    /**
     * The legacy credential into a target with no record of its own, as one transaction of the
     * store with the marker: a credential (or a clear) another instance's sign-in stored, in its own
     * guarded step, before or during the copy is never overwritten by it.
     */
    private suspend fun migrateCredentialIfNeeded(sourceId: Long) {
        if (sourceId != targetSourceId || isMigrated(CREDENTIAL_KIND)) return
        mutex.withLock {
            jarCopier.migrateCredential(
                targetId = targetSourceId,
                legacyId = legacySourceId,
                migrated = { isMigrated(CREDENTIAL_KIND) },
                markMigrated = { migrationState.putString(markerKey(CREDENTIAL_KIND), "1") },
            )
        }
    }

    /**
     * The legacy jar goes into a target with none of its own as one write, after [beforeCopy] has
     * accepted the jar that results (the target's own, if it has one). Marker, copy and marker
     * write are one transaction of the store, so a clear through another instance either comes
     * before it (and nothing is copied) or after it (and clears the copy). A copy cannot stop part
     * way, and one that fails writes no marker: the next call tries again.
     */
    private suspend fun migrateCookiesIfNeeded(sourceId: Long, beforeCopy: (List<PluginCookie>) -> Unit = {}) {
        if (sourceId != targetSourceId || isMigrated(COOKIES_KIND)) return
        mutex.withLock {
            jarCopier.migrateCookieJar(
                targetId = targetSourceId,
                legacyId = legacySourceId,
                migrated = { isMigrated(COOKIES_KIND) },
                markMigrated = { migrationState.putString(markerKey(COOKIES_KIND), "1") },
                check = beforeCopy,
            )
        }
    }

    /** As [migrateCredentialIfNeeded]: marker, copy and marker write in one transaction of the store. */
    private suspend fun migrateUserAgentIfNeeded(sourceId: Long) {
        if (sourceId != targetSourceId || isMigrated(USER_AGENT_KIND)) return
        mutex.withLock {
            jarCopier.migrateUserAgent(
                targetId = targetSourceId,
                legacyId = legacySourceId,
                migrated = { isMigrated(USER_AGENT_KIND) },
                markMigrated = { migrationState.putString(markerKey(USER_AGENT_KIND), "1") },
            )
        }
    }

    private suspend fun migrateIfNeeded(sourceId: Long, kind: String, block: suspend () -> Unit) {
        if (sourceId != targetSourceId || isMigrated(kind)) return
        mutex.withLock {
            if (isMigrated(kind)) return@withLock
            block()
            migrationState.putString(markerKey(kind), "1")
        }
    }

    private suspend fun markMigrated(sourceId: Long, kind: String) {
        if (sourceId == targetSourceId) mutex.withLock {
            migrationState.putString(markerKey(kind), "1")
        }
    }

    private suspend fun isMigrated(kind: String): Boolean = migrationState.getString(markerKey(kind)) == "1"
    private fun preferenceKind(key: String): String = "preference:$key"
    private fun markerKey(kind: String): String =
        "source.$targetSourceId.migration.bilimanga-reviewed-v1.${kind.hexMarkerComponent()}"

    private companion object {
        const val CREDENTIAL_KIND: String = "credential"
        const val COOKIES_KIND: String = "cookies"
        const val USER_AGENT_KIND: String = "webChallenge.userAgent"
    }
}

/** Keeps migration bookkeeping in ordinary storage even when the migrated state is sensitive. */
private fun String.hexMarkerComponent(): String = buildString(length * 2) {
    encodeToByteArray().forEach { byte ->
        val value = byte.toInt() and 0xff
        append(HEX_MARKER_DIGITS[value ushr 4])
        append(HEX_MARKER_DIGITS[value and 0x0f])
    }
}

private const val HEX_MARKER_DIGITS: String = "0123456789abcdef"

internal const val LEGACY_BILIMANGA_MANGA_STORAGE_ID: Long = -9_110_000_000_000_005L
internal const val BILIMANGA_MANGA_SOURCE_ID: Long = 7_289_707_411_592_168_382L

internal const val MAX_COOKIES_PER_SOURCE: Int = 500
internal const val MAX_COOKIE_BYTES: Int = 4_096
internal const val MAX_PLUGIN_COOKIE_JAR_ENCODED_BYTES: Int = 512 * 1_024
internal const val MAX_PLUGIN_SOURCE_PACKAGE_ID_BYTES: Int = 256
internal const val MAX_PLUGIN_SOURCE_ID_BYTES: Int = 512
internal const val MAX_PLUGIN_SOURCE_CANONICAL_ID_BYTES: Int = 768
internal const val MAX_PLUGIN_PREFERENCE_KEY_BYTES: Int = 256
internal const val MAX_PLUGIN_PREFERENCE_VALUE_BYTES: Int = 64 * 1_024
internal const val MAX_PLUGIN_PREFERENCES_PER_SOURCE: Int = 256
internal const val MAX_PLUGIN_PREFERENCE_TOTAL_BYTES_PER_SOURCE: Long = 64L * 1_024
internal const val MAX_PLUGIN_CREDENTIAL_USERNAME_BYTES: Int = 4 * 1_024
internal const val MAX_PLUGIN_CREDENTIAL_PASSWORD_BYTES: Int = 16 * 1_024
// Two credentials (a staged one and the one last verified), each escaped at worst six bytes a byte.
private const val MAX_PLUGIN_CREDENTIAL_RECORD_ENCODED_BYTES: Int = 256 * 1_024
private const val MAX_PLUGIN_PREFERENCE_SNAPSHOT_ENCODED_BYTES: Int = 256 * 1_024

private val LEGACY_RESERVED_PREFERENCE_NAMES: Set<String> = setOf(
    "credential.username",
    "credential.password",
    "cookies",
    "webchallenge.useragent",
    "v2.owner",
    "credential.record.v2",
)

/** Browse state under the same `source.<id>.` scope (`PluginBrowseCore`): never a legacy preference. */
private val LEGACY_HOST_SOURCE_KEYS: Set<String> = setOf("enabled", "signed-in")
/** Migration markers (`MigratingPluginStorage`) under the same scope. */
private val LEGACY_HOST_SOURCE_PREFIXES: List<String> = listOf("migration.")
private const val LEGACY_PREFERENCE_NAMESPACE: String = "preferences.v2"
/** An exact scope's stored empty jar, and its cleared User-Agent (read as none). */
private const val EMPTY_COOKIE_JAR: String = "[]"
private const val CLEARED_USER_AGENT: String = ""
/** Under an exact scope: its [PluginStorage.cookieSession] marker; none stored reads as "". */
private const val COOKIE_SESSION_NAME: String = "cookies.session"
/** The numeric scope's marker namespace, apart from every `source.<id>.` preference. */
private const val COOKIE_SESSION_NAMESPACE: String = "cookieSession"
private const val COOKIE_SESSION_BYTES: Int = 16
private const val UNREADABLE_SESSION: String = "unreadable."

/**
 * Exact storage turns identity text into durable physical keys, so validate before constructing
 * the canonical id or its hex representation. The component limits also bound that intermediate
 * allocation; the combined limit prevents individually-valid parts from creating an oversized
 * namespace.
 */
private fun requireExactStorageSourceKey(sourceKey: SourceKey) {
    require(pluginUtf8ByteCountAtMost(sourceKey.packageId, MAX_PLUGIN_SOURCE_PACKAGE_ID_BYTES) != null) {
        "Plugin source package id is too large for exact storage"
    }
    require(pluginUtf8ByteCountAtMost(sourceKey.sourceId, MAX_PLUGIN_SOURCE_ID_BYTES) != null) {
        "Plugin source id is too large for exact storage"
    }
    require(pluginUtf8ByteCountAtMost(sourceKey.canonicalId, MAX_PLUGIN_SOURCE_CANONICAL_ID_BYTES) != null) {
        "Plugin source canonical identity is too large for exact storage"
    }
}

internal fun canonicalCookieDomain(value: String): String = value.trim().trimStart('.').lowercase()

/** Shared jar boundary for imported, UI-entered and response cookies. */
internal fun normalizedPluginCookieOrNull(cookie: PluginCookie): PluginCookie? {
    // Checked as given: normalizing could otherwise turn a path holding half of a character into `/`.
    if (!cookie.domain.isWholeText() || !cookie.path.isWholeText()) return null
    val domain = canonicalCookieDomain(cookie.domain)
    val path = cookie.path.takeIf { it.startsWith('/') } ?: "/"
    if (!isValidCookieName(cookie.name) || !isValidCookieValue(cookie.value)) return null
    if ((!isValidCookieDomainSyntax(domain) && !isCookieIpAddress(domain)) || path.length > 1_024) return null
    if (cookie.name.encodeToByteArray().size + cookie.value.encodeToByteArray().size > MAX_COOKIE_BYTES) return null
    return cookie.copy(domain = domain, path = path)
}

internal fun isValidCookieName(value: String): Boolean = value.isNotEmpty() && value.all { character ->
    character.code in 0x21..0x7E && character !in COOKIE_NAME_SEPARATORS
}

internal fun isValidCookieValue(value: String): Boolean = value.all { character ->
    character.code in 0x20..0x7E && character != ';' && character != '\u007f'
}

internal fun isCookieIpAddress(host: String): Boolean =
    ':' in host && host.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' || it == ':' || it == '.' } ||
        host.split('.').let { labels ->
            labels.size == 4 && labels.all { label -> label.toIntOrNull() in 0..255 }
        }

internal fun isValidCookieDomainSyntax(value: String): Boolean {
    if (value.isEmpty() || value.length > 253 || value.endsWith('.')) return false
    return value.split('.').all { label ->
        label.isNotEmpty() && label.length <= 63 &&
            label.first().isLetterOrDigit() && label.last().isLetterOrDigit() &&
            label.all { it.isLetterOrDigit() || it == '-' } && label.all { it.code < 128 }
    }
}

private const val COOKIE_NAME_SEPARATORS = "()<>@,;:\\\"/[]?={} \t"

public interface PluginTrustStore {
    public suspend fun isTrusted(pluginId: String, versionCode: Int, sha256: String): Boolean
    public suspend fun trust(pluginId: String, versionCode: Int, sha256: String)
    public suspend fun revoke(pluginId: String, versionCode: Int, sha256: String)
    public suspend fun revokeAll(pluginId: String)
}

public class KeyValuePluginTrustStore(
    private val keyValueStore: KeyValueStore,
    private val json: Json = PluginJson,
) : PluginTrustStore {
    private val mutex = Mutex()
    private val key = "plugin.trustStore.trustedTokens"

    override suspend fun isTrusted(pluginId: String, versionCode: Int, sha256: String): Boolean =
        mutex.withLock {
            val token = token(pluginId, versionCode, sha256)
            val tokens = readTokens()
            token in tokens || legacyToken(pluginId, versionCode, sha256) in tokens
        }

    override suspend fun trust(pluginId: String, versionCode: Int, sha256: String): Unit = mutex.withLock {
        writeTokens(readTokens() + token(pluginId, versionCode, sha256))
    }

    override suspend fun revoke(pluginId: String, versionCode: Int, sha256: String): Unit = mutex.withLock {
        val exact = token(pluginId, versionCode, sha256)
        val legacy = legacyToken(pluginId, versionCode, sha256)
        val current = readTokens()
        writeTokens(current - exact - legacy)
    }

    override suspend fun revokeAll(pluginId: String): Unit = mutex.withLock {
        requireTrustIdentity(pluginId, 0, "")
        val exactPrefix = "${pluginId.encodeToByteArray().size}:$pluginId|"
        writeTokens(readTokens().filterNot {
            it.startsWith(exactPrefix) || legacyTokenBelongsToPlugin(it, pluginId)
        }.toSet())
    }

    private suspend fun readTokens(): Set<String> {
        val encoded = keyValueStore.getString(key) ?: return emptySet()
        if (pluginUtf8ByteCountAtMost(encoded, MAX_PLUGIN_TRUST_STORE_BYTES) == null) return emptySet()
        if (!pluginJsonArrayCountsAtMost(encoded, MAX_PLUGIN_TRUST_TOKENS)) return emptySet()
        return runCatchingCancellable {
            val decoded = json.decodeFromString(ListSerializer(String.serializer()), encoded)
            require(decoded.size <= MAX_PLUGIN_TRUST_TOKENS)
            require(decoded.all { pluginUtf8ByteCountAtMost(it, MAX_PLUGIN_TRUST_TOKEN_BYTES) != null })
            decoded.toSet()
        }
            .getOrDefault(emptySet())
    }

    private suspend fun writeTokens(tokens: Set<String>) {
        check(tokens.size <= MAX_PLUGIN_TRUST_TOKENS) { "Too many durable plugin trust grants" }
        val encoded = json.encodeToString(ListSerializer(String.serializer()), tokens.sorted())
        check(pluginUtf8ByteCountAtMost(encoded, MAX_PLUGIN_TRUST_STORE_BYTES) != null) {
            "Plugin trust store exceeds its durable size limit"
        }
        keyValueStore.putString(key, encoded)
        check(keyValueStore.getString(key) == encoded) { "Could not verify plugin trust-store write" }
    }

    private fun token(pluginId: String, versionCode: Int, sha256: String): String {
        requireTrustIdentity(pluginId, versionCode, sha256)
        return "${pluginId.encodeToByteArray().size}:$pluginId|$versionCode|${sha256.lowercase()}"
    }

    private fun legacyToken(pluginId: String, versionCode: Int, sha256: String): String {
        requireTrustIdentity(pluginId, versionCode, sha256)
        return "$pluginId:$versionCode:${sha256.lowercase()}"
    }

    private fun legacyTokenBelongsToPlugin(token: String, pluginId: String): Boolean {
        val digestSeparator = token.lastIndexOf(':')
        if (digestSeparator <= 0) return false
        val versionSeparator = token.lastIndexOf(':', digestSeparator - 1)
        if (versionSeparator <= 0) return false
        return token.substring(0, versionSeparator) == pluginId &&
            token.substring(versionSeparator + 1, digestSeparator).toIntOrNull() != null &&
            TRUST_SHA256.matches(token.substring(digestSeparator + 1))
    }

    private fun requireTrustIdentity(pluginId: String, versionCode: Int, sha256: String) {
        PluginVerifier.validateSafeFileComponent(pluginId)
        require(pluginUtf8ByteCountAtMost(pluginId, 256) != null) { "Plugin trust package id is too large" }
        require(versionCode >= 0) { "Plugin trust version code must be non-negative" }
        require(sha256.isEmpty() || TRUST_SHA256.matches(sha256.lowercase())) { "Invalid plugin trust digest" }
    }

    private companion object {
        const val MAX_PLUGIN_TRUST_TOKENS: Int = 1_024
        const val MAX_PLUGIN_TRUST_TOKEN_BYTES: Int = 384
        const val MAX_PLUGIN_TRUST_STORE_BYTES: Int = 512 * 1_024
        val TRUST_SHA256: Regex = Regex("^[0-9a-f]{64}$")
    }
}

public val PluginJson: Json = Json {
    ignoreUnknownKeys = true
    isLenient = false
    explicitNulls = false
}

/** This jar without the cookies named [name] on [domain] (any path), as [PluginStorage.deleteCookie] removes them. */
private fun List<PluginCookie>.withoutCookieNamed(name: String, domain: String): List<PluginCookie> {
    val canonicalDomain = canonicalCookieDomain(domain)
    return filterNot { it.name == name && it.domain.equals(canonicalDomain, ignoreCase = true) }
}

/** The stored form of [this]: present, or (null) cleared. */
private fun PluginCredential?.storedRecord(): StoredPluginCredential =
    this?.let(StoredPluginCredential::present) ?: StoredPluginCredential.cleared()

/**
 * The cookie session a host-started sign-in owns (the one its opening renewal returned), carried
 * to the source's login: every credential the login stores or clears is written only while that
 * session is still current ([PluginStorage.setCredentialInCookieSession]), so a sign-in that a newer
 * one (another instance's) superseded never overwrites the newer one's credential.
 */
public class PluginSignInSession(public val session: String) : AbstractCoroutineContextElement(PluginSignInSession) {
    public companion object Key : CoroutineContext.Key<PluginSignInSession>
}

/**
 * The cookie session of [sourceId] as the host checks it (a sign-in's ownership), whatever the
 * plugin's own cookie permission: the marker is never handed to the plugin.
 */
internal suspend fun PluginStorage.hostCookieSession(sourceId: Long): String =
    if (this is PermissionFilteredPluginStorage) unfilteredCookieSession(sourceId) else cookieSession(sourceId)
