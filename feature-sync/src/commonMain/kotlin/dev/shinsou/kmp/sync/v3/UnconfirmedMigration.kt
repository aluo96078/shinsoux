package dev.shinsou.kmp.sync.v3

import dev.shinsou.kmp.content.sql.executeUncached

/**
 * Format 4 → 5 of the sync tables (ADR-0015 §11.16.4): the table of records a deferred reconciliation could not confirm. What the previous round wrote as
 * records kept only on this device with the reason `deferred` (a permanent keep that nobody could end) moves into it, and is removed from the kept ones.
 * The old `pull.full` formats are not converted: they are dropped when read. Every statement can be run again.
 */
internal object UnconfirmedMigration {
    fun apply(driver: app.cash.sqldelight.db.SqlDriver) {
        driver.executeUncached(
            "CREATE TABLE IF NOT EXISTS sync3_unconfirmed(kind TEXT NOT NULL, key TEXT NOT NULL, target INTEGER NOT NULL, marked_at INTEGER NOT NULL, " +
                "PRIMARY KEY(kind, key)) WITHOUT ROWID",
            0,
        ).value
        driver.executeUncached(
            "INSERT OR REPLACE INTO sync3_unconfirmed(kind, key, target, marked_at) " +
                "SELECT kind, key, epoch, since FROM sync3_local_only WHERE reason = 'deferred'",
            0,
        ).value
        driver.executeUncached("DELETE FROM sync3_local_only WHERE reason = 'deferred'", 0).value
    }
}
