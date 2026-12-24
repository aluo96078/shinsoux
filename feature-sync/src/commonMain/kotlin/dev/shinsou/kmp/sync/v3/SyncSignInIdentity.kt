package dev.shinsou.kmp.sync.v3

import dev.shinsou.kmp.sync.v3.SyncV3Service.Companion.META_DEVICE_ID
import dev.shinsou.kmp.sync.v3.SyncV3Service.Companion.META_DEVICE_NAME
import dev.shinsou.kmp.sync.v3.SyncV3Service.Companion.META_ERROR
import dev.shinsou.kmp.sync.v3.SyncV3Service.Companion.META_INSECURE_LAN
import dev.shinsou.kmp.sync.v3.SyncV3Service.Companion.META_LOGIN_GENERATION
import dev.shinsou.kmp.sync.v3.SyncV3Service.Companion.META_LOGIN_NAME
import dev.shinsou.kmp.sync.v3.SyncV3Service.Companion.META_SERVER_URL
import dev.shinsou.kmp.sync.v3.SyncV3Service.Companion.META_SIGNED_IN
import dev.shinsou.kmp.sync.v3.SyncV3Service.Companion.META_SYNC_DEVICE_ID
import dev.shinsou.kmp.sync.v3.SyncV3Service.Companion.META_USERNAME
import dev.shinsou.kmp.sync.v3.SyncV3Service.Companion.META_USER_ID

/** Whether [session] is the account this store already holds (same user on the same server): then its data is kept. */
internal fun SyncV3Store.isSameAccount(address: SyncServerAddress, session: WireSession): Boolean =
    meta(META_USER_ID) == session.user.id && meta(META_SERVER_URL) == address.baseUrl

/**
 * Writes the identity of a sign-in: server, user, device, name and the login generation (the session key of the token slot). Called inside
 * the one transaction a sign-in is committed in ([SyncSessionTokens.replaceSession]), after the previous account's data was cleared when it
 * is another account.
 */
internal fun SyncV3Store.writeSignInIdentity(address: SyncServerAddress, session: WireSession, loginGeneration: String, typedName: String? = null) {
    // Always written, so a sign-in without a typed name never keeps the previous one's.
    setMeta(META_LOGIN_NAME, typedName?.trim()?.lowercase())
    setMeta(META_SERVER_URL, address.baseUrl)
    setMeta(META_INSECURE_LAN, if (address.insecureLan) "1" else "0")
    setMeta(META_USER_ID, session.user.id)
    setMeta(META_USERNAME, session.user.username)
    setMeta(META_DEVICE_ID, session.device.id)
    setMeta(META_SYNC_DEVICE_ID, session.device.syncDeviceId)
    setMeta(META_DEVICE_NAME, session.device.name)
    setMeta(META_SIGNED_IN, "1")
    setMeta(META_ERROR, null)
    setMeta(META_LOGIN_GENERATION, loginGeneration)
}
