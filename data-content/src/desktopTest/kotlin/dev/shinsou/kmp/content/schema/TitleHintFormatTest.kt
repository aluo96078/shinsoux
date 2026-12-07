package dev.shinsou.kmp.content.schema

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import dev.shinsou.kmp.content.ContentFoundationRuntime
import dev.shinsou.kmp.content.acquisition.TextSplitChapter
import dev.shinsou.kmp.content.acquisition.TextSplitChapterKind
import dev.shinsou.kmp.content.acquisition.TextSplitPlan
import dev.shinsou.kmp.content.acquisition.splitPlanJsonCarriesTitleHint
import dev.shinsou.kmp.content.transaction.ContentCommitBatch
import dev.shinsou.kmp.content.transaction.ContentCommitSemantics
import dev.shinsou.kmp.content.transaction.ContentPublicationMutation
import dev.shinsou.kmp.content.transaction.ContentSyncMode
import dev.shinsou.kmp.content.transaction.LegacyOutboxDraft
import dev.shinsou.kmp.domain.model.Acquisition
import dev.shinsou.kmp.domain.model.AcquisitionOrigin
import dev.shinsou.kmp.domain.model.Publication
import dev.shinsou.kmp.domain.model.PublicationKey
import dev.shinsou.kmp.domain.model.PublicationUnit
import dev.shinsou.kmp.domain.model.UnitKey
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * docs/architecture/0011 section 8.10: a stored plan with a title hint is a field an older app cannot read, so the database that holds one is marked with
 * the format that refuses it (7); a plan without one leaves the database as it was, and the hint is no part of the plan's digest.
 */
class TitleHintFormatTest {
    private fun uuid(prefix: Int, index: Int): String = "%08x-0000-4000-8000-%012x".format(prefix, index)

    private fun plan(hint: String?) = TextSplitPlan(
        detectorVersion = 3,
        chapters = listOf(
            TextSplitChapter(0, "第1章", TextSplitChapterKind.HEADING),
            TextSplitChapter(10, "第2章 \"titleHint\":", TextSplitChapterKind.HEADING),
        ),
        titleHint = hint,
    )

    private fun text(index: Int, planJson: String): Publication {
        val key = PublicationKey(uuid(1, index))
        return Publication(
            key = key,
            title = "book $index",
            acquisitions = listOf(
                Acquisition(
                    id = uuid(2, index),
                    origin = AcquisitionOrigin.LocalText,
                    units = (0 until 2).map { unit -> PublicationUnit(UnitKey(key, uuid(3, index * 10 + unit)), title = "u$unit", ordinal = unit) },
                    splitPlanJson = planJson,
                ),
            ),
        )
    }

    private fun SqlDriver.format(): Long = executeQuery(
        null, "SELECT format_version FROM $TABLE_SCHEMA WHERE singleton_id = 1",
        { cursor -> QueryResult.Value(if (cursor.next().value) cursor.getLong(0) ?: -1L else -1L) }, 0,
    ).value

    @Test
    fun thePlanWithAHintMarksTheDatabaseAndOneWithoutLeavesItAsItWas() {
        val root = Files.createTempDirectory("shinsou-hint-format")
        val driver = JdbcSqliteDriver("jdbc:sqlite:${root.resolve("content.sqlite")}")
        try {
            val runtime = ContentFoundationRuntime(driver, syncModeProvider = { ContentSyncMode.INACTIVE })
            fun write(id: String, publication: Publication) = runtime.transactions.commit(
                ContentCommitBatch<LegacyOutboxDraft>(id, publications = listOf(ContentPublicationMutation(publication)), semantics = ContentCommitSemantics.MERGE_IMMUTABLE),
            )
            assertEquals(5, driver.format())
            write("plain", text(1, plan(null).canonicalJson()))
            assertEquals(5, driver.format(), "no hint: an app of before still opens it")
            write("hint", text(2, plan("書名").canonicalJson()))
            assertEquals(ContentTransactionSchema.SOURCE_EVIDENCE_VERSION, driver.format(), "a hint: the format an app of before refuses")
        } finally {
            driver.close()
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun theHintIsNoPartOfTheDigestAndATitleCannotFakeIt() {
        val without = plan(null)
        val with = plan("書名")
        assertEquals(without.digest(), with.digest(), "the same chapters are the same publication whatever the file was called")
        assertEquals(without.canonicalJson(), with.withoutTitleHint().canonicalJson())
        assertFalse(splitPlanJsonCarriesTitleHint(without.canonicalJson()), "a chapter title that spells the key is escaped")
        assertTrue(splitPlanJsonCarriesTitleHint(with.canonicalJson()))
        assertEquals("書名", TextSplitPlan.fromCanonicalJson(with.canonicalJson()).titleHint)
    }

    /** docs/reports/0013 section 9.O: the file a cut comes from is no part of what the cut is, and a database that holds one is marked like one that holds a hint. */
    @Test
    fun theFileOriginIsNoPartOfTheDigestAndMarksTheFormat() {
        val without = plan(null)
        val from = without.withFileOrigin("local-plain_text:sha256:abc:big5")
        assertEquals(without.digest(), from.digest())
        assertEquals(without.canonicalJson(), from.withoutNotes().canonicalJson())
        assertFalse(splitPlanJsonCarriesTitleHint(without.canonicalJson()))
        assertTrue(splitPlanJsonCarriesTitleHint(from.canonicalJson()))
        assertEquals("local-plain_text:sha256:abc:big5", TextSplitPlan.fromCanonicalJson(from.canonicalJson()).fileOrigin)
    }
}
