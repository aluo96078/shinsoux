package dev.shinsou.kmp.sync.v3

import dev.shinsou.kmp.concurrent.runCatchingCancellable
import dev.shinsou.kmp.logging.Log
import dev.shinsou.kmp.sync.v3.SyncV3Service.Companion.KEY_ACCESS_TOKEN
import dev.shinsou.kmp.sync.v3.SyncV3Service.Companion.KEY_REFRESH_TOKEN
import dev.shinsou.kmp.sync.v3.SyncV3Service.Companion.META_ACCESS_EXPIRES
import dev.shinsou.kmp.sync.v3.SyncV3Service.Companion.META_LOGIN_GENERATION
import dev.shinsou.kmp.sync.v3.SyncV3Service.Companion.META_SESSION_SLOT
import kotlin.random.Random

/** What earlier builds left behind in the secure store (plain-text copies of the slots, the two old token keys) and how it moves into the slots (ADR-0015 §11.15). */
internal class LegacySessionMigration(
    private val secrets: SyncSecretStore,
    private val store: SyncV3Store,
    private val nowMillis: () -> Long,
) {
    /**
     * An earlier development build wrote the slots under keys the platform stores did not treat as secrets (plain text). A plain copy that is not the
     * pointer's slot or not this login's is dropped; the one that is gets into the secure slot first (verified by reading it back) and is removed after.
     */
    suspend fun movePlainSlots(pointer: String?): Boolean {
        var pointerBlocked = false
        for (slot in listOf(SessionSlots.SLOT_A, SessionSlots.SLOT_B)) {
            try {
                movePlainSlot(slot, pointer)
            } catch (failure: SecureStorageUnavailableException) {
                // Nothing of either copy is removed. A plain copy that is not the pointer's never blocks a healthy slot in use.
                Log.warn("Sync", failure) { "A plain copy of a session slot could not be handled now; it stays as it is" }
                if (slot == pointer) pointerBlocked = true
            }
        }
        return pointerBlocked
    }

    private suspend fun movePlainSlot(slot: String, pointer: String?) {
        val plainKey = SessionSlots.plainKey(slot)
        val plainText = when (val read = secrets.read(plainKey)) {
            is SecureRead.Present -> read.value
            SecureRead.Missing -> return
            is SecureRead.Corrupt -> return secrets.remove(plainKey)
            is SecureRead.Unavailable -> throw SecureStorageUnavailableException(read.reason, read.cause)
        }
        val plain = SessionSlots.decode(plainText)
        if (plain != null && slot == pointer && plain.sessionKey == store.meta(META_LOGIN_GENERATION)) copyToSecureSlot(slot, plainText, plain)
        secrets.remove(plainKey)
    }

    /** The plain copy of the pointer's slot, when the secure slot is not this login's: written, read back, compared (the plain copy goes after). */
    private suspend fun copyToSecureSlot(slot: String, plainText: String, plain: StoredSession) {
        // An unavailable secure slot says nothing about it: nothing is written over it, and the plain copy stays.
        val secure = when (val read = secrets.read(SessionSlots.slotKey(slot))) {
            is SecureRead.Present -> SessionSlots.decode(read.value)
            SecureRead.Missing, is SecureRead.Corrupt -> null
            is SecureRead.Unavailable -> throw SecureStorageUnavailableException(read.reason, read.cause)
        }
        if (secure?.sessionKey == plain.sessionKey) return
        secrets.write(SessionSlots.slotKey(slot), plainText)
        val back = SessionSlots.decode(secrets.readOrThrow(SessionSlots.slotKey(slot)))
        if (back?.sessionKey != plain.sessionKey || back.refreshToken != plain.refreshToken) {
            throw SecureStorageUnavailableException("The session could not be moved to secure storage")
        }
    }

    /** The slot the tokens an older build kept in the old keys move into; null when there are none. */
    suspend fun legacySlot(): String? = when (val read = secrets.read(KEY_REFRESH_TOKEN)) {
        is SecureRead.Present -> migrateLegacyTokens(read.value)
        SecureRead.Missing -> null
        is SecureRead.Corrupt -> {
            removeLegacyKeysStrict()
            null
        }
        is SecureRead.Unavailable -> throw SecureStorageUnavailableException(read.reason, read.cause)
    }

    /** Old keys to slot a, each step can be done again: (1) the slot (read back), (2) the pointer (with the login generation, if missing), (3) the old keys. */
    private suspend fun migrateLegacyTokens(refresh: String): String {
        // An unavailable access token keeps both old keys as they are (the refresh token is not moved without it being decided); corrupt or missing is empty.
        val access = when (val read = secrets.read(KEY_ACCESS_TOKEN)) {
            is SecureRead.Present -> read.value
            SecureRead.Missing, is SecureRead.Corrupt -> ""
            is SecureRead.Unavailable -> throw SecureStorageUnavailableException(read.reason, read.cause)
        }
        val expiresAt = store.meta(META_ACCESS_EXPIRES)?.toLongOrNull() ?: 0L
        val key = store.meta(META_LOGIN_GENERATION) ?: "${nowMillis()}-${Random.nextLong()}"
        val encoded = SessionSlots.encode(StoredSession(key, access, expiresAt, refresh))
        secrets.write(SessionSlots.slotKey(SessionSlots.SLOT_A), encoded)
        check(secrets.readOrThrow(SessionSlots.slotKey(SessionSlots.SLOT_A)) == encoded) { "The migrated session was not read back" }
        store.transaction {
            if (store.meta(META_LOGIN_GENERATION) == null) store.setMeta(META_LOGIN_GENERATION, key)
            store.setMeta(META_SESSION_SLOT, SessionSlots.SLOT_A)
            store.setMeta(META_ACCESS_EXPIRES, null)
        }
        runCatchingCancellable { removeLegacyKeysStrict() }
            .onFailure { Log.debug("Sync") { "Removing the old token keys failed; the next start does it" } }
        return SessionSlots.SLOT_A
    }

    suspend fun removeLegacyKeys() {
        runCatchingCancellable { removeLegacyKeysStrict() }.onFailure { Log.debug("Sync") { "Removing the old token keys failed; the next start does it" } }
    }

    suspend fun removeLegacyKeysStrict() {
        secrets.remove(KEY_ACCESS_TOKEN)
        secrets.remove(KEY_REFRESH_TOKEN)
    }
}
