package dev.shinsou.kmp.sync.v3

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import dev.shinsou.kmp.content.schema.columnExists
import dev.shinsou.kmp.content.sql.executeUncached
import dev.shinsou.kmp.content.sql.queryStatement

/**
 * Format 3 → 4 of the sync tables (ADR-0015 §11.14.9): the projection intents, the located rejections and the unlocated candidates of a
 * transition and of an ordinary push, two columns on the transition journal, and the data conversions. Every statement can be run again.
 */
internal object DurabilityJournalsMigration {
    private const val OLD_RESYNC = "resync"

    fun apply(driver: SqlDriver) {
        // The tables of SyncV3.sq are the create step (it also adds what is missing on a database that was written by an older format).
        driver.executeUncached(
            "CREATE TABLE IF NOT EXISTS sync3_apply_intent(pass_id TEXT NOT NULL, chunk INTEGER NOT NULL, outcomes_json TEXT NOT NULL, " +
                "bindings_json TEXT NOT NULL DEFAULT '{}', works_json TEXT NOT NULL DEFAULT '[]', created_at INTEGER NOT NULL, " +
                "PRIMARY KEY(pass_id, chunk)) WITHOUT ROWID",
            0,
        ).value
        driver.executeUncached(
            "CREATE TABLE IF NOT EXISTS sync3_e2ee_rejection(transition_id TEXT NOT NULL, kind TEXT NOT NULL, key TEXT NOT NULL, " +
                "source_seq INTEGER NOT NULL, scope TEXT NOT NULL, fields_json TEXT NOT NULL DEFAULT '[]', reason TEXT NOT NULL, detail TEXT, " +
                "local_key TEXT, located_at INTEGER NOT NULL, PRIMARY KEY(transition_id, kind, key)) WITHOUT ROWID",
            0,
        ).value
        driver.executeUncached(
            "CREATE TABLE IF NOT EXISTS sync3_e2ee_deferred(transition_id TEXT NOT NULL, kind TEXT NOT NULL, key TEXT NOT NULL, " +
                "source_seq INTEGER NOT NULL, attempts INTEGER NOT NULL DEFAULT 0, updated_at INTEGER NOT NULL, " +
                "PRIMARY KEY(transition_id, kind, key)) WITHOUT ROWID",
            0,
        ).value
        driver.executeUncached(
            "CREATE TABLE IF NOT EXISTS sync3_push_deferred(kind TEXT NOT NULL, key TEXT NOT NULL, seq INTEGER NOT NULL, " +
                "attempts INTEGER NOT NULL DEFAULT 0, since INTEGER NOT NULL, PRIMARY KEY(kind, key)) WITHOUT ROWID",
            0,
        ).value
        addMissingColumns(driver)
        // A journal row whose old ledger was dropped (a development device on format 3): its reconciliation must not prune what it was not sent.
        driver.executeUncached(
            "UPDATE sync3_e2ee_transition SET legacy_ledger = 'missing' " +
                "WHERE legacy_ledger IS NULL AND stage IN ('committing','committed','rebasing') AND full_pass = 1 " +
                "AND NOT EXISTS (SELECT 1 FROM sync3_e2ee_omission o WHERE o.transition_id = sync3_e2ee_transition.id)",
            0,
        ).value
        convertResync(driver)
    }

    /** `ALTER TABLE ... ADD COLUMN` only for what is not there yet (SQLite has no `IF NOT EXISTS` for columns). */
    fun addMissingColumns(driver: SqlDriver) {
        if (!columnExists(driver, "sync3_e2ee_transition", "legacy_ledger")) {
            driver.executeUncached("ALTER TABLE sync3_e2ee_transition ADD COLUMN legacy_ledger TEXT", 0).value
        }
        if (!columnExists(driver, "sync3_e2ee_transition", "rounds_spent")) {
            driver.executeUncached("ALTER TABLE sync3_e2ee_transition ADD COLUMN rounds_spent INTEGER NOT NULL DEFAULT 0", 0).value
        }
    }

    /** meta `resync = 1` (a reconciliation that was owed, without its reason) becomes the conservative obligation: nothing is pruned. */
    private fun convertResync(driver: SqlDriver) {
        val resync = meta(driver, OLD_RESYNC)
        if (resync == "1" && meta(driver, ReconcileMeta.KEY) == null) {
            val applied = meta(driver, "e2ee_applied_epoch")?.toLongOrNull() ?: 0L
            val target = meta(driver, "e2ee_enc_epoch")?.toLongOrNull() ?: applied
            val url = meta(driver, "server_url")
            val user = meta(driver, "user_id")
            if (url != null && user != null) {
                val due = ReconcileDue(
                    serverUrl = url, userId = user, appliedFrom = applied, target = maxOf(applied, target), reason = ReconcileReason.KeepAll,
                    observations = emptyList(), since = 0L,
                )
                driver.executeUncached(
                    "INSERT OR REPLACE INTO sync3_meta(k, v) VALUES ('${ReconcileMeta.KEY}', '${SyncWireJson.encodeToString(ReconcileDue.serializer(), due).replace("'", "''")}')",
                    0,
                ).value
            }
        }
        driver.executeUncached("DELETE FROM sync3_meta WHERE k = '$OLD_RESYNC'", 0).value
    }

    private fun meta(driver: SqlDriver, key: String): String? = driver.queryStatement(
        "SELECT v FROM sync3_meta WHERE k = ?",
        { cursor -> QueryResult.Value(if (cursor.next().value) cursor.getString(0) else null) },
        1,
    ) { bindString(0, key) }.value
}
