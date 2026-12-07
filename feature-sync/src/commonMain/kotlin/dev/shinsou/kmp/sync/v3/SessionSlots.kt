package dev.shinsou.kmp.sync.v3

import kotlinx.serialization.Serializable

/**
 * 一個登入的權杖（ADR-0015 §11.14.1）：存在安全儲存的兩個固定槽之一（[SessionSlots]），一個槽只用一次 `putString` 寫入。
 * [sessionKey] 必須等於 SQLite 的 `login_generation`，槽才會被採用。
 */
@Serializable
internal data class StoredSession(
    val sessionKey: String,
    val accessToken: String,
    val accessExpiresAt: Long,
    val refreshToken: String,
    /** The last `refreshGraceSeconds` the server said (login or refresh), stored with the tokens; 0 when it never said (and after an upgrade): no retry. */
    val refreshGraceSeconds: Int = 0,
    /** The server said it supports refresh attempt identifiers (ADR-0015 §11.15.10); false when it never said (and after an upgrade). */
    val refreshAttemptIds: Boolean = false,
)

/** 權杖槽：`KeyValueStore` 不能列舉鍵，所以固定兩個。「目前用哪一個」是 SQLite meta `session.slot`（登入的提交點）。 */
public object SessionSlots {
    internal const val SLOT_A = "a"
    internal const val SLOT_B = "b"

    /**
     * The key of a slot. It carries the word `token`, which is what the platform key-value stores treat as a secret (`isSensitivePluginKey`):
     * Android encrypts it, iOS puts it in the Keychain, the desktop in its protected store (ADR-0015 §11.14.1).
     */
    public fun slotKey(slot: String): String = "sync.v3.session.token.$slot"

    /** The key an earlier development build used (plain text); only read, to be moved ([SyncSessionTokens]). */
    internal fun plainKey(slot: String): String = "sync.v3.session.$slot"

    /** 登入要寫進的槽：不是目前在用的那一個。沒有登入（或還沒轉換的舊權杖）視為 a 在用。 */
    internal fun targetFor(active: String?): String = if (active == SLOT_B) SLOT_A else SLOT_B

    internal fun encode(session: StoredSession): String = SyncWireJson.encodeToString(StoredSession.serializer(), session)

    internal fun decode(text: String?): StoredSession? =
        text?.let { runCatching { SyncWireJson.decodeFromString(StoredSession.serializer(), it) }.getOrNull() }
}

/** 一次取出的、屬於同一個已提交登入的 URL 與權杖（[SyncSessionTokens.withSession]）。 */
internal class SessionView(
    val serverUrl: String,
    val sessionKey: String,
    val generation: Long,
    val accessToken: String,
)
