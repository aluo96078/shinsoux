package dev.shinsou.kmp.sync.v3

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import dev.shinsou.kmp.content.schema.tableExists
import dev.shinsou.kmp.content.sql.executeStatement
import dev.shinsou.kmp.content.sql.queryStatement
import dev.shinsou.kmp.crypto.e2ee.Keyring
import dev.shinsou.kmp.sync.v3.sql.SyncV3Database
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

/**
 * Format 2 → 3 of the sync tables (ADR-0015 §11.13.11): the transition journal and its companions are created (the DDL of
 * SyncV3.sq, which is safe to run on tables that are already there), and the transition an older build kept in meta
 * `e2ee.transition` moves into the journal.
 */
internal object TransitionJournalMigration {
    private const val OLD_META = "e2ee.transition"
    private const val DEVICE_META = "device_id"

    /** The meta an older build wrote; the ledger it also held counted fields without naming them, so it is not carried over. */
    @Suppress("LongParameterList") // The shape of what an older build wrote, field for field.
    @Serializable
    private class LegacyTransition(
        val id: String,
        val serverUrl: String,
        val userId: String,
        val from: String,
        val to: String,
        val fromEpoch: Long,
        val toEpoch: Long,
        val phase: String,
        val createdAtMillis: Long,
        val keyring: Keyring? = null,
        /** `[{kind, key, seq, whole, auto?, localKey?}]` (what the old build counted); read leniently, see [convertLedger]. */
        val ledger: JsonElement? = null,
    )

    fun apply(driver: SqlDriver) {
        SyncV3Database.Schema.create(driver).value
        // A table that exists without the format 4 columns (an interrupted earlier run) gets them before the row is written.
        DurabilityJournalsMigration.addMissingColumns(driver)
        val legacy = meta(driver, OLD_META)?.let { runCatching { SyncWireJson.decodeFromString(LegacyTransition.serializer(), it) }.getOrNull() }
        val deviceId = meta(driver, DEVICE_META)
        if (legacy != null && deviceId != null && legacy.phase in STAGES) insert(driver, legacy, deviceId)
        driver.executeStatement("DELETE FROM sync3_meta WHERE k = ?", 1) { bindString(0, OLD_META) }.value
    }

    private fun meta(driver: SqlDriver, key: String): String? = driver.queryStatement(
        "SELECT v FROM sync3_meta WHERE k = ?",
        { cursor -> QueryResult.Value(if (cursor.next().value) cursor.getString(0) else null) },
        1,
    ) { bindString(0, key) }.value

    /**
     * `full_pass = 1`: the next round stages everything again, and the ledger is rebuilt from the results. The whole-record entries of the
     * old ledger become omission rows (ADR-0015 §11.14.5(a)); what cannot be carried over leaves `legacy_ledger` set, so the reconciliation
     * after the commit keeps what it was not sent (`commit_keep_unseen`) instead of pruning it.
     */
    private fun insert(driver: SqlDriver, legacy: LegacyTransition, deviceId: String) {
        val keyring = legacy.keyring?.let { SyncWireJson.encodeToString(Keyring.serializer(), it) }
        val converted = convertLedger(driver, legacy)
        driver.executeStatement(
            "INSERT OR REPLACE INTO sync3_e2ee_transition(id, server_url, user_id, device_id, from_mode, to_mode, from_epoch, to_epoch, " +
                "keyring_json, pending_key, stage, abort_requested, full_pass, result_json, outcome, summary_json, created_at, updated_at, " +
                "legacy_ledger, rounds_spent) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0, 1, NULL, NULL, NULL, ?, ?, ?, 0)",
            14,
        ) {
            bindString(0, legacy.id)
            bindString(1, legacy.serverUrl)
            bindString(2, legacy.userId)
            bindString(3, deviceId)
            bindString(4, legacy.from)
            bindString(5, legacy.to)
            bindLong(6, legacy.fromEpoch)
            bindLong(7, legacy.toEpoch)
            bindString(8, keyring)
            bindLong(9, if (legacy.to != "none") 1L else 0L)
            bindString(10, legacy.phase)
            bindLong(11, legacy.createdAtMillis)
            bindLong(12, legacy.createdAtMillis)
            bindString(13, converted.legacyLedger)
        }.value
        converted.omissions.forEach { item ->
            driver.executeStatement(
                "INSERT OR REPLACE INTO sync3_e2ee_omission(transition_id, kind, key, source_seq, scope, fields_json, auto, local_key, status, updated_at) " +
                    "VALUES (?, ?, ?, ?, 'whole', '[]', ?, ?, 'confirmed', ?)",
                7,
            ) {
                bindString(0, legacy.id)
                bindString(1, item.kind)
                bindString(2, item.key)
                bindLong(3, item.seq)
                bindLong(4, if (item.auto) 1L else 0L)
                bindString(5, item.localKey)
                bindLong(6, legacy.createdAtMillis)
            }.value
        }
    }

    private class LedgerItem(val kind: String, val key: String, val seq: Long, val auto: Boolean, val localKey: String?)

    private class Converted(val omissions: List<LedgerItem>, val legacyLedger: String?)

    /** Whole-record entries with a findable local key become rows; anything else (field-only entries, unknown keys, no ledger) is `partial`/`missing`. */
    private fun convertLedger(driver: SqlDriver, legacy: LegacyTransition): Converted {
        val array = legacy.ledger as? JsonArray ?: return Converted(emptyList(), LEGACY_MISSING)
        val items = array.map { element -> ledgerItem(driver, legacy, element as? JsonObject) }
        return Converted(items.filterNotNull(), if (items.any { it == null }) LEGACY_PARTIAL else null)
    }

    /** The omission a ledger entry stands for; null when it is not a whole-record entry or its local key cannot be found. */
    private fun ledgerItem(driver: SqlDriver, legacy: LegacyTransition, item: JsonObject?): LedgerItem? {
        val whole = wholeEntry(item)
        return if (item == null || whole == null) {
            null
        } else {
            val (kind, key) = whole
            val local = item["localKey"]?.jsonPrimitive?.contentOrNull ?: localKeyOf(driver, legacy, kind, key)
            local?.let { LedgerItem(kind, key, item["seq"]?.jsonPrimitive?.longOrNull ?: 0L, item["auto"]?.jsonPrimitive?.booleanOrNull == true, it) }
        }
    }

    /** `(kind, key)` of an entry that stands for a whole record; null for a field-only (or unreadable) entry. */
    private fun wholeEntry(item: JsonObject?): Pair<String, String>? {
        val kind = item?.get("kind")?.jsonPrimitive?.contentOrNull
        val key = item?.get("key")?.jsonPrimitive?.contentOrNull
        return if (kind != null && key != null && item["whole"]?.jsonPrimitive?.booleanOrNull == true) kind to key else null
    }

    private fun localKeyOf(driver: SqlDriver, legacy: LegacyTransition, kind: String, key: String): String? =
        if (legacy.from != BLINDED) key else standardKeyOf(driver, kind, key)

    private fun standardKeyOf(driver: SqlDriver, kind: String, remoteKey: String): String? {
        if (!tableExists(driver, "sync3_remote_key")) return null
        return driver.queryStatement(
            "SELECT key FROM sync3_remote_key WHERE kind = ? AND remote_key = ?",
            { cursor -> QueryResult.Value(if (cursor.next().value) cursor.getString(0) else null) },
            2,
        ) {
            bindString(0, kind)
            bindString(1, remoteKey)
        }.value
    }

    internal const val LEGACY_PARTIAL = "partial"
    internal const val LEGACY_MISSING = "missing"
    private const val BLINDED = "e2ee_blinded"

    private val STAGES = setOf("starting", "staging", "committing")
}
