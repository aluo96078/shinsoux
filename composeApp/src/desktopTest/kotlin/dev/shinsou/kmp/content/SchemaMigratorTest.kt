package dev.shinsou.kmp.content

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import dev.shinsou.kmp.annotation.ContentAnnotationSchema
import dev.shinsou.kmp.app.contentSchemaComponents
import dev.shinsou.kmp.content.hotstate.LegacyHotStateSchema
import dev.shinsou.kmp.content.schema.ContentTransactionSchema
import dev.shinsou.kmp.content.schema.SchemaComponent
import dev.shinsou.kmp.content.schema.SchemaMigrator
import dev.shinsou.kmp.content.schema.SchemaTooNewException
import dev.shinsou.kmp.content.schema.columnExists
import dev.shinsou.kmp.content.schema.tableExists
import dev.shinsou.kmp.search.LocalFullTextIndexSchema
import dev.shinsou.kmp.sync.v3.SyncV3Schema
import dev.shinsou.kmp.translation.TranslationMemorySchema
import dev.shinsou.kmp.translation.TranslationMemoryStore
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** R3-1 (docs/architecture/0006): every format the app shipped opens with its data intact. */
class SchemaMigratorTest {
    private val driver: SqlDriver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)

    @AfterTest
    fun close() = driver.close()

    @Test
    fun aFreshDatabaseRecordsEveryVersion() {
        createAll()
        assertEquals(5, singleton("content_transaction_schema"))
        assertEquals(2, shared("content_blobs"))
        assertEquals(1, shared("content_annotations"))
        assertEquals(6, shared("sync_v3"))
        assertEquals(1, shared("legacy_hot_state"))
        assertEquals(TranslationMemorySchema.VERSION, shared("translation_memory"))
        assertEquals(2, singleton("content_search_v2_schema"))
        assertTrue(columnExists(driver, "tm_work", "from_picked"))
        assertNull(SchemaMigrator.tooNew(driver, contentSchemaComponents()))
    }

    @Test
    fun openingTwiceChangesNothing() {
        createAll()
        exec("INSERT INTO sync3_meta(k, v) VALUES ('cursor', '42')")
        createAll()
        assertEquals("42", text("SELECT v FROM sync3_meta WHERE k = 'cursor'"))
    }

    /**
     * The sync tables as an ADR-0015 development build recorded its format 2 (before the merge with docs/architecture/0017, where that number
     * meant sync3_remote_key): no transition journal, the unfinished transition kept in meta `e2ee.transition`. After the merge 2 is 0017's
     * format, so such a database runs the steps from 3 on; every one is safe on what is there, and it still ends with every table.
     */
    private fun writeSyncFormat2(old: SqlDriver, transition: String?) {
        SyncV3Schema.create(old)
        listOf(
            "sync3_e2ee_transition", "sync3_e2ee_consent", "sync3_e2ee_omission", "sync3_local_only", "sync3_prune",
            "sync3_apply_intent", "sync3_e2ee_rejection", "sync3_e2ee_deferred", "sync3_push_deferred",
        ).forEach { exec("DROP TABLE $it", old) }
        exec("INSERT OR REPLACE INTO shinsou_schema_versions(component, version) VALUES ('sync_v3', 2)", old)
        exec("INSERT INTO sync3_meta(k, v) VALUES ('device_id', 'device-1')", old)
        exec("INSERT INTO sync3_meta(k, v) VALUES ('cursor', '42')", old)
        transition?.let { exec("INSERT INTO sync3_meta(k, v) VALUES ('e2ee.transition', '${it.replace("'", "''")}')", old) }
    }

    @Test
    fun syncFormatTwoUpgradesToThreeAndMovesTheUnfinishedTransitionIntoTheJournal() {
        val legacy = """{"id":"t-1","serverUrl":"https://sync.example","userId":"u-1","from":"none","to":"e2ee","fromEpoch":0,"toEpoch":1,""" +
            """"phase":"committing","createdAtMillis":1700000000000,"ledger":[{"kind":"library","key":"k","seq":1,"whole":true}]}"""
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { old ->
            writeSyncFormat2(old, legacy)

            SyncV3Schema.create(old)

            assertEquals(6, shared("sync_v3", old))
            listOf("sync3_e2ee_transition", "sync3_e2ee_consent", "sync3_e2ee_omission", "sync3_local_only", "sync3_prune")
                .forEach { assertTrue(tableExists(old, it), "$it exists") }
            assertEquals("t-1|https://sync.example|u-1|device-1|none|e2ee|0|1|committing|1|1|1", text(
                "SELECT id || '|' || server_url || '|' || user_id || '|' || device_id || '|' || from_mode || '|' || to_mode || '|' || from_epoch || '|' || " +
                    "to_epoch || '|' || stage || '|' || pending_key || '|' || full_pass || '|' || (SELECT COUNT(*) FROM sync3_e2ee_transition) " +
                    "FROM sync3_e2ee_transition",
                old,
            ), "the legacy ledger counted fields without naming them: not carried over, the next round stages everything again")
            assertNull(text("SELECT v FROM sync3_meta WHERE k = 'e2ee.transition'", old), "the old meta is gone")
            assertEquals("42", text("SELECT v FROM sync3_meta WHERE k = 'cursor'", old), "nothing else was touched")
        }
    }

    @Test
    fun syncFormatTwoWithNoTransitionOrAnUnreadableOneUpgradesAndJustDropsTheMeta() {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { old ->
            writeSyncFormat2(old, null)
            SyncV3Schema.create(old)
            assertEquals(6, shared("sync_v3", old))
            assertEquals("0", text("SELECT COUNT(*) FROM sync3_e2ee_transition", old))
        }
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { old ->
            writeSyncFormat2(old, "not json")
            SyncV3Schema.create(old)
            assertEquals(6, shared("sync_v3", old))
            assertEquals("0", text("SELECT COUNT(*) FROM sync3_e2ee_transition", old))
            assertNull(text("SELECT v FROM sync3_meta WHERE k = 'e2ee.transition'", old))
        }
    }

    @Test
    fun syncFormatTwoWithoutARecordedVersionIsRecognisedByItsTablesAndUpgraded() {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { old ->
            writeSyncFormat2(old, null)
            exec("DELETE FROM shinsou_schema_versions WHERE component = 'sync_v3'", old)
            // Format 2 had sync3_remote_key and no journal: it is read as format 2, then upgraded (the create step is safe on what is there).
            SyncV3Schema.create(old)
            assertEquals(6, shared("sync_v3", old))
            assertTrue(tableExists(old, "sync3_e2ee_transition"))
        }
    }

    /** The sync tables as an ADR-0015 development build recorded its format 3 (the development devices): the journal without `legacy_ledger` and `rounds_spent`, none of the format 4 tables. */
    private fun writeSyncFormat3(old: SqlDriver) {
        SyncV3Schema.create(old)
        listOf("sync3_apply_intent", "sync3_e2ee_rejection", "sync3_e2ee_deferred", "sync3_push_deferred", "sync3_e2ee_transition").forEach { exec("DROP TABLE $it", old) }
        exec(
            "CREATE TABLE sync3_e2ee_transition(id TEXT NOT NULL PRIMARY KEY, server_url TEXT NOT NULL, user_id TEXT NOT NULL, device_id TEXT NOT NULL, " +
                "from_mode TEXT NOT NULL, to_mode TEXT NOT NULL, from_epoch INTEGER NOT NULL, to_epoch INTEGER NOT NULL, keyring_json TEXT, " +
                "pending_key INTEGER NOT NULL, stage TEXT NOT NULL, abort_requested INTEGER NOT NULL DEFAULT 0, full_pass INTEGER NOT NULL DEFAULT 0, " +
                "result_json TEXT, outcome TEXT, summary_json TEXT, created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL) WITHOUT ROWID",
            old,
        )
        exec("CREATE UNIQUE INDEX IF NOT EXISTS sync3_e2ee_transition_open ON sync3_e2ee_transition(server_url, user_id) WHERE stage <> 'done'", old)
        exec("INSERT OR REPLACE INTO shinsou_schema_versions(component, version) VALUES ('sync_v3', 3)", old)
    }

    @Test
    fun syncFormatTwoLedgersBecomeOmissionRowsAndWhatCouldNotBeCarriedIsMarked() {
        data class Case(val name: String, val from: String, val ledger: String?, val remoteKey: Boolean, val rows: Int, val legacy: String?)
        val cases = listOf(
            Case("complete", "e2ee", """[{"kind":"library","key":"k","seq":1,"whole":true,"localKey":"k"}]""", false, 1, null),
            Case("whole entries of a standard account carry their own key", "e2ee", """[{"kind":"library","key":"k","seq":1,"whole":true}]""", false, 1, null),
            Case("blinded without a remote key", "e2ee_blinded", """[{"kind":"library","key":"h1","seq":1,"whole":true}]""", false, 0, "partial"),
            Case("blinded with a remote key", "e2ee_blinded", """[{"kind":"library","key":"h1","seq":1,"whole":true}]""", true, 1, null),
            Case("fields only", "e2ee", """[{"kind":"library","key":"k","seq":1,"whole":false}]""", false, 0, "partial"),
            Case("no ledger", "e2ee", null, false, 0, "missing"),
            Case("a ledger that is not a list", "e2ee", "\"nonsense\"", false, 0, "missing"),
        )
        for (phase in listOf("starting", "staging", "committing")) {
            for (case in cases) {
                JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { old ->
                    val ledger = case.ledger?.let { ",\"ledger\":$it" }.orEmpty()
                    val legacy = """{"id":"t-1","serverUrl":"https://sync.example","userId":"u-1","from":"${case.from}","to":"none","fromEpoch":1,"toEpoch":2,""" +
                        """"phase":"$phase","createdAtMillis":1700000000000$ledger}"""
                    writeSyncFormat2(old, legacy)
                    if (case.remoteKey) exec("INSERT INTO sync3_remote_key(kind, key, remote_key, ident_work) VALUES ('library', 'local-key', 'h1', NULL)", old)

                    SyncV3Schema.create(old)

                    val label = "${case.name} / $phase"
                    assertEquals(case.rows.toString(), text("SELECT COUNT(*) FROM sync3_e2ee_omission", old), label)
                    assertEquals(case.legacy, text("SELECT legacy_ledger FROM sync3_e2ee_transition", old), label)
                    if (case.rows == 1) {
                        assertEquals("whole|confirmed|0", text("SELECT scope || '|' || status || '|' || auto FROM sync3_e2ee_omission", old), label)
                        val expectedKey = if (case.remoteKey) "local-key" else "k"
                        assertEquals(expectedKey, text("SELECT local_key FROM sync3_e2ee_omission", old), label)
                    }
                    assertEquals("0", text("SELECT rounds_spent FROM sync3_e2ee_transition", old), label)
                }
            }
        }
    }

    @Test
    fun syncFormatThreeIsUpgradedToFourMarksLostLedgersTurnsResyncIntoAnObligationAndTheStepCanRunAgain() {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { old ->
            writeSyncFormat3(old)
            exec("INSERT INTO sync3_meta(k, v) VALUES ('server_url', 'https://sync.example')", old)
            exec("INSERT INTO sync3_meta(k, v) VALUES ('user_id', 'u-1')", old)
            exec("INSERT INTO sync3_meta(k, v) VALUES ('device_id', 'device-1')", old)
            exec("INSERT INTO sync3_meta(k, v) VALUES ('resync', '1')", old)
            exec("INSERT INTO sync3_meta(k, v) VALUES ('e2ee_applied_epoch', '2')", old)
            exec("INSERT INTO sync3_meta(k, v) VALUES ('e2ee_enc_epoch', '3')", old)
            exec(
                "INSERT INTO sync3_e2ee_transition(id, server_url, user_id, device_id, from_mode, to_mode, from_epoch, to_epoch, pending_key, stage, " +
                    "abort_requested, full_pass, created_at, updated_at) VALUES ('t-1', 'https://sync.example', 'u-1', 'device-1', 'e2ee', 'none', 2, 3, 0, " +
                    "'committing', 0, 1, 1, 1)",
                old,
            )

            SyncV3Schema.create(old)

            assertEquals(6, shared("sync_v3", old))
            listOf("sync3_apply_intent", "sync3_e2ee_rejection", "sync3_e2ee_deferred", "sync3_push_deferred").forEach { assertTrue(tableExists(old, it), "$it exists") }
            assertEquals("missing", text("SELECT legacy_ledger FROM sync3_e2ee_transition", old), "the ledger was dropped by the development format")
            assertNull(text("SELECT v FROM sync3_meta WHERE k = 'resync'", old), "the general flag is gone")
            val due = checkNotNull(text("SELECT v FROM sync3_meta WHERE k = 'sync.reconcile'", old))
            assertTrue(""""reason":"keep_all"""" in due && """"appliedFrom":2""" in due && """"target":3""" in due, due)

            // The step is safe to repeat (an upgrade that was cut short): the same result.
            val query = "SELECT legacy_ledger || '|' || (SELECT v FROM sync3_meta WHERE k = 'sync.reconcile') FROM sync3_e2ee_transition"
            val before = text(query, old)
            SyncV3Schema.component.steps.getValue(5L)(old)
            assertEquals(before, text(query, old))
            assertEquals("1", text("SELECT COUNT(*) FROM sync3_e2ee_transition", old))
        }
    }

    /** Every table of the sync group: the ones of docs/architecture/0017 (format 2) and of ADR-0015 (formats 3 to 6). */
    private val syncTables = listOf(
        "sync3_repo_intent", "sync3_repo_forget_scope", "sync3_prune_pending", "sync3_remote_key", "sync3_e2ee_transition", "sync3_e2ee_consent",
        "sync3_e2ee_omission", "sync3_local_only", "sync3_prune", "sync3_apply_intent", "sync3_e2ee_rejection", "sync3_e2ee_deferred",
        "sync3_push_deferred", "sync3_unconfirmed",
    )

    @Test
    fun syncFormatOneOfMasterUpgradesThroughBothSetsOfSteps() {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { old ->
            SyncV3Schema.create(old)
            syncTables.forEach { exec("DROP TABLE $it", old) }
            exec("INSERT OR REPLACE INTO shinsou_schema_versions(component, version) VALUES ('sync_v3', 1)", old)
            exec("INSERT INTO sync3_meta(k, v) VALUES ('cursor', '42')", old)

            SyncV3Schema.create(old)

            assertEquals(6, shared("sync_v3", old))
            syncTables.forEach { assertTrue(tableExists(old, it), "$it exists") }
            assertEquals("42", text("SELECT v FROM sync3_meta WHERE k = 'cursor'", old))
        }
    }

    @Test
    fun syncFormatTwoOfTheRepositoryIntentsKeepsItsRowsAndGainsTheE2eeTables() {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { old ->
            SyncV3Schema.create(old)
            syncTables.drop(3).forEach { exec("DROP TABLE $it", old) }
            exec("INSERT OR REPLACE INTO shinsou_schema_versions(component, version) VALUES ('sync_v3', 2)", old)
            exec("INSERT INTO sync3_repo_intent(url, want, want_clock) VALUES ('https://repo.example/index.json', 'Live', 'c')", old)

            SyncV3Schema.create(old)

            assertEquals(6, shared("sync_v3", old))
            syncTables.forEach { assertTrue(tableExists(old, it), "$it exists") }
            assertEquals("Live", text("SELECT want FROM sync3_repo_intent", old))
        }
    }

    @Test
    fun aDatabaseAnE2eeDevelopmentBuildRecordedAsFiveGainsTheRepositoryTables() {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { old ->
            SyncV3Schema.create(old)
            syncTables.take(3).forEach { exec("DROP TABLE $it", old) }
            exec("INSERT OR REPLACE INTO shinsou_schema_versions(component, version) VALUES ('sync_v3', 5)", old)

            SyncV3Schema.create(old)

            assertEquals(6, shared("sync_v3", old))
            syncTables.forEach { assertTrue(tableExists(old, it), "$it exists") }
        }
    }

    @Test
    fun translationMemoryOfEveryUnrecordedFormatUpgradesWithItsRows() {
        for (format in 1..4) {
            JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { old ->
                writeTranslationMemoryFormat(old, format)
                TranslationMemoryStore(old)
                assertEquals(TranslationMemorySchema.VERSION, shared("translation_memory", old), "format $format")
                assertEquals("譯文", text("SELECT text FROM tm_segment WHERE source_hash = 'h'", old), "format $format")
                listOf("exportable" to "tm_segment", "turned_off" to "tm_work", "from_picked" to "tm_work").forEach {
                    assertTrue(columnExists(old, it.second, it.first), "format $format lacks ${it.first}")
                }
                // Format 4 knew which source languages were picked; older ones are inferred.
                val picked = text("SELECT from_picked FROM tm_work WHERE work_key = 'w'", old)
                assertEquals(if (format < 4) "1" else "0", picked, "format $format")
            }
        }
    }

    @Test
    fun aNewerFormatIsRefusedBeforeAnythingChanges() {
        createAll()
        exec("UPDATE content_transaction_schema SET format_version = 9 WHERE singleton_id = 1")
        val found = SchemaMigrator.tooNew(driver, contentSchemaComponents())
        assertEquals("content", found?.component)
        assertEquals(9, found?.found)
        val thrown = assertFailsWith<SchemaTooNewException> { ContentTransactionSchema.create(driver) }
        // Format 6 is the one a database is marked with when it holds a manifest kept in a metadata blob (docs/architecture/0011 section 6.2), format 7
        // when it holds an acquisition with source evidence (docs/reports/0013 section 9.G): this version reads up to the newer.
        assertEquals(ContentTransactionSchema.SOURCE_EVIDENCE_VERSION, thrown.supported)
        assertEquals(9, singleton("content_transaction_schema"))
    }

    @Test
    fun theFormatOfMetadataBlobsOpensAsItIsAndStaysMarked() {
        createAll()
        exec("UPDATE content_transaction_schema SET format_version = 6 WHERE singleton_id = 1")
        assertNull(SchemaMigrator.tooNew(driver, contentSchemaComponents()))
        ContentTransactionSchema.create(driver)
        assertEquals(6, singleton("content_transaction_schema"))
    }

    @Test
    fun theFormatOfSourceEvidenceOpensAsItIsAndStaysMarked() {
        createAll()
        exec("UPDATE content_transaction_schema SET format_version = 7 WHERE singleton_id = 1")
        assertNull(SchemaMigrator.tooNew(driver, contentSchemaComponents()))
        ContentTransactionSchema.create(driver)
        assertEquals(7, singleton("content_transaction_schema"))
    }

    @Test
    fun aNewerSharedVersionIsRefusedToo() {
        createAll()
        exec("UPDATE shinsou_schema_versions SET version = 7 WHERE component = 'translation_memory'")
        assertEquals("translation_memory", SchemaMigrator.tooNew(driver, contentSchemaComponents())?.component)
        assertFailsWith<SchemaTooNewException> { TranslationMemoryStore(driver) }
    }

    @Test
    fun theSearchIndexOfAnotherFormatIsRebuilt() {
        createAll()
        exec(
            "INSERT INTO content_search_v2_contexts(context_key, publication_id, acquisition_id, unit_id, " +
                "content_revision, resource_id, canonical_length_utf16, context_json) VALUES (1, 'p', 'a', 'u', 1, 'r', 0, '{}')",
        )
        exec("UPDATE content_search_v2_schema SET format_version = 3 WHERE singleton_id = 1")
        assertNull(SchemaMigrator.tooNew(driver, contentSchemaComponents()))
        LocalFullTextIndexSchema.create(driver)
        assertEquals(2, singleton("content_search_v2_schema"))
        assertEquals("0", text("SELECT COUNT(*) FROM content_search_v2_contexts"))
    }

    @Test
    fun theSearchIndexOfAnOlderFormatIsRebuiltToo() {
        createAll()
        exec(
            "INSERT INTO content_search_v2_contexts(context_key, publication_id, acquisition_id, unit_id, " +
                "content_revision, resource_id, canonical_length_utf16, context_json) VALUES (1, 'p', 'a', 'u', 1, 'r', 0, '{}')",
        )
        exec("UPDATE content_search_v2_schema SET format_version = 1 WHERE singleton_id = 1")
        LocalFullTextIndexSchema.create(driver)
        assertEquals(2, singleton("content_search_v2_schema"))
        // not the old tables under the new version: what was indexed in the old format is gone
        assertEquals("0", text("SELECT COUNT(*) FROM content_search_v2_contexts"))
    }

    @Test
    fun aFailedStepLeavesTheOldFormat() {
        val component = SchemaComponent(
            name = "broken",
            version = 2,
            create = { it.execute(null, "CREATE TABLE broken(a INTEGER)", 0).value },
            steps = mapOf(2L to { d ->
                d.execute(null, "ALTER TABLE broken ADD COLUMN b INTEGER", 0).value
                error("step failed")
            }),
            unrecordedVersion = { null },
        )
        SchemaMigrator.migrate(driver, SchemaComponent("broken", 1, component.create, unrecordedVersion = { null }))
        assertFailsWith<IllegalStateException> { SchemaMigrator.migrate(driver, component) }
        assertEquals(1, shared("broken"))
        assertFalse(columnExists(driver, "broken", "b"))
    }

    private fun createAll() {
        ContentTransactionSchema.create(driver)
        ContentAnnotationSchema.create(driver)
        SyncV3Schema.create(driver)
        LegacyHotStateSchema.create(driver)
        LocalFullTextIndexSchema.create(driver)
        TranslationMemoryStore(driver)
    }

    /** The translation memory tables as each format left them, before versions were recorded. */
    private fun writeTranslationMemoryFormat(old: SqlDriver, format: Int) {
        val exportable = if (format >= 2) ", exportable INTEGER NOT NULL DEFAULT 0" else ""
        val turnedOff = if (format >= 3) ", turned_off INTEGER NOT NULL DEFAULT 0" else ""
        val fromPicked = if (format >= 4) ", from_picked INTEGER NOT NULL DEFAULT 0" else ""
        exec(
            "CREATE TABLE tm_segment(source_hash TEXT NOT NULL, from_lang TEXT NOT NULL, to_lang TEXT NOT NULL, " +
                "engine TEXT NOT NULL, text TEXT NOT NULL, paid INTEGER NOT NULL DEFAULT 0, bytes INTEGER NOT NULL, " +
                "used_at INTEGER NOT NULL$exportable, PRIMARY KEY(source_hash, from_lang, to_lang, engine)) WITHOUT ROWID",
            old,
        )
        exec(
            "CREATE TABLE tm_work(work_key TEXT NOT NULL PRIMARY KEY, enabled INTEGER NOT NULL, from_lang TEXT NOT NULL, " +
                "to_lang TEXT NOT NULL, mode TEXT NOT NULL$turnedOff$fromPicked) WITHOUT ROWID",
            old,
        )
        exec("INSERT INTO tm_segment(source_hash, from_lang, to_lang, engine, text, bytes, used_at) VALUES ('h', 'ja', 'zh-TW', 'e', '譯文', 6, 1)", old)
        exec("INSERT INTO tm_work(work_key, enabled, from_lang, to_lang, mode) VALUES ('w', 1, 'ko', 'zh-TW', 'auto')", old)
    }

    private fun exec(sql: String, on: SqlDriver = driver) {
        on.execute(null, sql, 0).value
    }

    private fun text(sql: String, on: SqlDriver = driver): String? =
        on.executeQuery(null, sql, { QueryResult.Value(if (it.next().value) it.getString(0) else null) }, 0).value

    private fun singleton(table: String): Long? =
        text("SELECT format_version FROM $table WHERE singleton_id = 1")?.toLong()

    private fun shared(component: String, on: SqlDriver = driver): Long? =
        text("SELECT version FROM shinsou_schema_versions WHERE component = '$component'", on)?.toLong()
}
