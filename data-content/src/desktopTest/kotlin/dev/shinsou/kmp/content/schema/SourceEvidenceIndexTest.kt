package dev.shinsou.kmp.content.schema

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import dev.shinsou.kmp.content.ContentFoundationRuntime
import dev.shinsou.kmp.content.transaction.ContentCommitBatch
import dev.shinsou.kmp.content.transaction.ContentCommitSemantics
import dev.shinsou.kmp.content.transaction.ContentPublicationMutation
import dev.shinsou.kmp.content.transaction.ContentSyncMode
import dev.shinsou.kmp.content.transaction.LegacyOutboxDraft
import dev.shinsou.kmp.domain.model.Acquisition
import dev.shinsou.kmp.domain.model.AcquisitionOrigin
import dev.shinsou.kmp.domain.model.LocalPackageKind
import dev.shinsou.kmp.domain.model.Publication
import dev.shinsou.kmp.domain.model.PublicationKey
import dev.shinsou.kmp.domain.model.PublicationUnit
import dev.shinsou.kmp.domain.model.UnitKey
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.TimeSource

/**
 * docs/reports/0013 section 9.G (round 4 #4, #8): source evidence is looked up in an index, not by reading every publication; a database that holds some
 * is marked with format 7, which an app of before (it reads up to 6) refuses; one that holds none stays as it was.
 */
class SourceEvidenceIndexTest {
    private fun uuid(prefix: Int, index: Int): String = "%08x-0000-4000-8000-%012x".format(prefix, index)

    private fun publication(index: Int, evidence: String?, units: Int = 1): Publication {
        val key = PublicationKey(uuid(1, index))
        return Publication(
            key = key,
            title = "comic $index",
            acquisitions = listOf(
                Acquisition(
                    id = uuid(2, index),
                    origin = AcquisitionOrigin.LocalPackage(LocalPackageKind.CBZ),
                    units = (0 until units).map { unit -> PublicationUnit(UnitKey(key, uuid(3, index * 1000 + unit)), title = "u$unit") },
                    sourceEvidence = evidence,
                ),
            ),
        )
    }

    private fun ContentFoundationRuntime.write(commitId: String, publications: List<Publication>, replace: Boolean = false) {
        transactions.commit(
            ContentCommitBatch<LegacyOutboxDraft>(
                commitId = commitId,
                publications = publications.map(::ContentPublicationMutation),
                semantics = if (replace) ContentCommitSemantics.REPLACE_PORTABLE_GRAPH else ContentCommitSemantics.MERGE_IMMUTABLE,
            ),
        )
    }

    private fun SqlDriver.format(): Long = executeQuery(
        null, "SELECT format_version FROM $TABLE_SCHEMA WHERE singleton_id = 1",
        { cursor -> QueryResult.Value(if (cursor.next().value) cursor.getLong(0) ?: -1L else -1L) }, 0,
    ).value

    private fun SqlDriver.indexRows(): Int = executeQuery(
        null, "SELECT COUNT(*) FROM $TABLE_SOURCE_EVIDENCE",
        { cursor -> QueryResult.Value(if (cursor.next().value) (cursor.getLong(0) ?: 0L).toInt() else 0) }, 0,
    ).value

    private fun withRuntime(block: (SqlDriver, ContentFoundationRuntime) -> Unit) {
        val root = Files.createTempDirectory("shinsou-evidence-index")
        val driver = JdbcSqliteDriver("jdbc:sqlite:${root.resolve("content.sqlite")}")
        try {
            block(driver, ContentFoundationRuntime(driver, syncModeProvider = { ContentSyncMode.INACTIVE }))
        } finally {
            driver.close()
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun aDatabaseWithoutEvidenceStaysAsItWasAndOneWithEvidenceIsMarkedWhereAnOlderAppRefusesIt() = withRuntime { driver, runtime ->
        assertEquals(5, driver.format())
        runtime.write("plain", listOf(publication(1, null)))
        assertEquals(5, driver.format(), "no evidence: an app of before still opens it")
        assertEquals(0, driver.indexRows())
        val olderApp = SchemaComponent(
            name = "content",
            version = ContentTransactionSchema.VERSION,
            create = {},
            unrecordedVersion = { null },
            versionStore = SchemaVersionStore.Singleton(TABLE_SCHEMA),
            readsUpTo = ContentTransactionSchema.EXTERNAL_METADATA_VERSION,
        )
        assertNull(SchemaMigrator.tooNew(driver, listOf(olderApp)))

        runtime.write("evidence", listOf(publication(2, "local-archive-source:sha256:aa")))
        assertEquals(ContentTransactionSchema.SOURCE_EVIDENCE_VERSION, driver.format())
        assertEquals(7, driver.format())
        assertEquals(7, SchemaMigrator.tooNew(driver, listOf(olderApp))?.found)
        val refused = assertFailsWith<SchemaTooNewException> { SchemaMigrator.migrate(driver, olderApp) }
        assertTrue("format 7" in refused.message.orEmpty() && "up to 6" in refused.message.orEmpty(), refused.message)
        // This version opens it, and the mark stays.
        assertNull(SchemaMigrator.tooNew(driver, listOf(ContentTransactionSchema.component)))
        ContentTransactionSchema.create(driver)
        assertEquals(7, driver.format())
    }

    @Test
    fun theIndexFindsTheTitlesOfAnEvidenceAndOnlyThose() = withRuntime { driver, runtime ->
        runtime.write("a", listOf(publication(1, "e1"), publication(2, "e2"), publication(3, null), publication(4, "e1")))
        assertEquals(listOf(uuid(1, 1), uuid(1, 4)), runtime.publications.findBySourceEvidence("e1").map { it.key.value })
        assertEquals(listOf(uuid(1, 2)), runtime.publications.findBySourceEvidence("e2").map { it.key.value })
        assertEquals(emptyList(), runtime.publications.findBySourceEvidence("none"))
        assertEquals(3, driver.indexRows())
        // The hit is the whole title, as `find` reads it.
        assertEquals(runtime.publications.find(PublicationKey(uuid(1, 2))), runtime.publications.findBySourceEvidence("e2").single())
        // A graph replaced with a title of another evidence is found by the new one only.
        runtime.write("b", listOf(publication(1, "e1"), publication(2, "e3"), publication(3, null), publication(4, "e1")), replace = true)
        assertEquals(emptyList(), runtime.publications.findBySourceEvidence("e2"))
        assertEquals(listOf(uuid(1, 2)), runtime.publications.findBySourceEvidence("e3").map { it.key.value })
        assertEquals(3, driver.indexRows())
    }

    @Test
    fun theIndexRowsGoWithTheirPublicationWhenAGraphIsReplaced() = withRuntime { driver, runtime ->
        runtime.write("a", listOf(publication(1, "e1"), publication(2, "e2")))
        assertEquals(2, driver.indexRows())
        runtime.write("replace", listOf(publication(3, "e3")), replace = true)
        assertEquals(1, driver.indexRows())
        assertEquals(emptyList(), runtime.publications.findBySourceEvidence("e1"))
        assertEquals(listOf(uuid(1, 3)), runtime.publications.findBySourceEvidence("e3").map { it.key.value })
    }

    @Test
    fun aDatabaseWrittenBeforeTheIndexIsIndexedAndMarkedWhenItIsOpened() {
        val root = Files.createTempDirectory("shinsou-evidence-backfill")
        val driver = JdbcSqliteDriver("jdbc:sqlite:${root.resolve("content.sqlite")}")
        try {
            ContentFoundationRuntime(driver, syncModeProvider = { ContentSyncMode.INACTIVE }).write("a", listOf(publication(1, "e1"), publication(2, null)))
            // As the database was before the index: no table, the version of the tables.
            driver.execute(null, "DROP TABLE $TABLE_SOURCE_EVIDENCE", 0).value
            driver.execute(null, "UPDATE $TABLE_SCHEMA SET format_version = 5 WHERE singleton_id = 1", 0).value
            val reopened = ContentFoundationRuntime(driver, syncModeProvider = { ContentSyncMode.INACTIVE })
            assertEquals(1, driver.indexRows())
            assertEquals(7, driver.format())
            assertEquals(listOf(uuid(1, 1)), reopened.publications.findBySourceEvidence("e1").map { it.key.value })
        } finally {
            driver.close()
            root.toFile().deleteRecursively()
        }
    }

    /**
     * Round 4 #8: the import looked the titles of an archive up by reading every publication outline inside the transaction lock. With the index only the
     * hits are read. A synthetic library of [LIBRARY] titles (one unit each, a fiftieth of them split novels of [NOVEL_UNITS] chapters), a hundredth of them with evidence: both ways are timed; the numbers are printed
     * (docs/reports/0013 section 9.G) and the lookup must be a small fraction of the scan.
     */
    @Test
    fun theLookupDoesNotGrowWithTheLibrary() = withRuntime { _, runtime ->
        (0 until LIBRARY step BATCH).forEach { from ->
            runtime.write("fill-$from", (from until minOf(from + BATCH, LIBRARY)).map { index -> publication(index, if (index % 100 == 7) "e$index" else null, if (index % 50 == 0) NOVEL_UNITS else UNITS) })
        }
        fun scan(evidence: String) = runtime.publications.allOutlines().filter { title -> title.acquisitions.any { it.sourceEvidence == evidence } }.map { it.key }
        scan("e107")
        runtime.publications.findBySourceEvidence("e107")
        fun time(block: () -> Unit) = TimeSource.Monotonic.markNow().let { start -> block(); start.elapsedNow() }
        // The fastest of a few, taken in turns: a pause of the machine (a busy CI runner) is not the cost of either.
        val rounds = List(RUNS) { time { scan("e107") } to time { runtime.publications.findBySourceEvidence("e107") } }
        val scanned = rounds.minOf { it.first }
        val looked = rounds.minOf { it.second }
        println("SOURCE-EVIDENCE-LOOKUP library=$LIBRARY scan=${scanned.inWholeMilliseconds}ms lookup=${looked.inWholeMicroseconds / 1000.0}ms")
        assertEquals(scan("e107"), runtime.publications.findBySourceEvidence("e107").map { it.key })
        assertTrue(looked * 3 < scanned, "scan=$scanned lookup=$looked")
    }

    private companion object {
        const val LIBRARY = 5_000
        const val UNITS = 1
        const val NOVEL_UNITS = 200
        const val BATCH = 500
        const val RUNS = 7
    }
}
