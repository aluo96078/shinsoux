package dev.shinsou.kmp.sync.v3

/** Name, platform and version this device reports to the server. */
public data class SyncDeviceInfo(val defaultName: String, val platform: String, val appVersion: String)

/** What a background sync run tells the platform scheduler. */
public enum class SyncBackgroundResult {
    /** Synced, or nothing to do (signed out). */
    Completed,

    /** Network trouble, rate limit, server error or out of time: an early retry can succeed. */
    RetryLater,

    /** Needs the user or a fix (expired session, rejected request): wait for the next period. */
    Failed,
}

/** What a "Sync now" press did (R4-7, docs/architecture/0006). */
public enum class ManualSyncResult { Synced, Failed, InProgress }

/** Everything the Settings page shows about sync. */
public data class SyncUiState(
    val signedIn: Boolean = false,
    /** True after the server rejected our refresh token; the user has to sign in again. */
    val sessionExpired: Boolean = false,
    /** With [sessionExpired]: the outcome of the last refresh could not be confirmed (the device was not revoked, and signing in again is the same device). */
    val sessionExpiredUnconfirmed: Boolean = false,
    /** The credentials are kept in a plain file (0600), not in a system secure store: the screen says so, and encryption cannot be enabled (ADR-0015 §11.15.6). */
    val credentialsUnprotected: Boolean = false,
    /** The newest tokens could not be written to the secure store yet (they are kept in memory and written again): a sync that succeeds does not clear this, only a write does. */
    val credentialsUnsaved: Boolean = false,
    /** Why a reconciliation of the account is put off (the server holds live records this device cannot identify), or null: nothing is put off. */
    val reconcileDeferred: String? = null,
    /** How many local records the deferred reconciliation could not confirm (held back from the library and from the upload). */
    val unconfirmedCount: Int = 0,
    /** How many keys have a server version that cannot be verified (a clock that does not read): not applied, not pushed over, until a readable version comes (§11.20). */
    val unverifiedCount: Int = 0,
    val serverUrl: String? = null,
    val insecureLan: Boolean = false,
    val username: String? = null,
    val deviceName: String? = null,
    val syncing: Boolean = false,
    val lastSyncAt: Long? = null,
    /** Local edits not pushed yet. */
    val pendingCount: Int = 0,
    /** Server records that cannot be applied here yet (unknown title, chapter or source). */
    val pendingRemoteCount: Int = 0,
    /** Library titles without a portable identity (for example a legacy source that is not installed). */
    val unsyncableCount: Int = 0,
    val rejectedCount: Int = 0,
    /** Encrypted fields that could not be opened and were dropped (E2EE only). */
    val undecryptableFieldCount: Int = 0,
    /** Encrypted records this device could not identify and skipped (E2EE, blinded keys only). */
    val undecryptableRecordCount: Int = 0,
    val streamConnected: Boolean = false,
    val lastError: String? = null,
    /** The server lets accounts share works with each other (last known answer). */
    val sharingEnabled: Boolean = false,
    /** The server offers work reviews (last known answer). */
    val reviewsEnabled: Boolean = false,
    /**
     * Sources the account's titles come from that are not installed here, by package. Those titles
     * join the library on their own once the package is installed.
     */
    val missingSources: List<SyncMissingSource> = emptyList(),
)

/** A package this device needs for some of the account's titles. */
public data class SyncMissingSource(
    val packageId: String,
    /** The source's name as the device that added the titles knew it; the package id otherwise. */
    val name: String,
    val language: String?,
    /** The repository that published the package, when the adding device knew it. */
    val repositoryUrl: String?,
    val titleCount: Int,
    /** The waiting titles' names, sorted, so the library can say which titles will appear. */
    val titles: List<String> = emptyList(),
)

/** The three lists of people an account keeps. */
public enum class SyncRelation(internal val path: String) {
    Following("following"),
    Followers("followers"),
    Blocks("blocks"),
}

internal fun SyncApiException.userMessage(): String = when {
    isVersionIncompatible -> "The sync server needs a different app version; update Shinsou X or the server"
    code == "network" -> "Network error: $message"
    code == "rate_limited" -> "Rate limited, retrying later"
    else -> "$code: $message"
}

/**
 * The sign-in did not finish: the tokens or the identity could not be written (nothing of it is in effect, the previous sign-in is as it was;
 * when it was the same installation, the server has already ended the old session, so the next request asks to sign in again; ADR-0015 §11.14.1).
 */
public class SyncSignInIncompleteException(cause: Throwable) : Exception("Signing in did not finish", cause)
