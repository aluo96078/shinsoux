package dev.shinsou.kmp.sync.v3

import dev.shinsou.kmp.content.acquisition.TextSplitChapter
import dev.shinsou.kmp.content.acquisition.TextSplitChapterKind
import dev.shinsou.kmp.content.acquisition.TextSplitPlan
import dev.shinsou.kmp.domain.model.Acquisition
import dev.shinsou.kmp.domain.model.AcquisitionOrigin
import dev.shinsou.kmp.domain.model.Chapter
import dev.shinsou.kmp.domain.model.HlcTimestamp
import dev.shinsou.kmp.domain.model.Manga
import dev.shinsou.kmp.domain.model.Publication
import dev.shinsou.kmp.domain.model.PublicationKey
import dev.shinsou.kmp.domain.model.PublicationUnit
import dev.shinsou.kmp.domain.model.ReadingLocator
import dev.shinsou.kmp.domain.model.UnitKey
import dev.shinsou.kmp.domain.model.encodeTypedLocalChapterUrl
import dev.shinsou.kmp.domain.model.encodeTypedLocalPublicationUrl
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * docs/architecture/0011 section 8.7: a local text's `local:` library record carries how the book was made (the title its chapters were found
 * under, the digest of its plan, the plan when it is small), so another device that imports the file, under any name, makes the same publication
 * and what sync parked as `local_content_missing` is applied.
 */
class SyncV3LocalSourceTest {
    private val book = PublicationKey("11111111-1111-4111-8111-111111111111")
    private val acquisitionId = "22222222-2222-4222-8222-222222222222"
    private fun unitKey(index: Int) = UnitKey(book, "33333333-3333-4333-8333-33333333333$index")

    private val plan = TextSplitPlan(
        detectorVersion = 3,
        chapters = listOf(
            TextSplitChapter(0, "書名第1章", TextSplitChapterKind.HEADING),
            TextSplitChapter(100, "書名第2章", TextSplitChapterKind.HEADING),
            TextSplitChapter(200, "書名第3章", TextSplitChapterKind.HEADING),
        ),
        titleHint = "書名",
    )

    private fun TestDevice.addSplitText(planJson: String?, count: Int = 3, favorite: Boolean = true): Pair<Manga, List<Chapter>> {
        fixtures.publications[book] = Publication(
            key = book,
            title = "renamed",
            acquisitions = listOf(
                Acquisition(
                    id = acquisitionId,
                    origin = AcquisitionOrigin.LocalText,
                    units = (0 until count).map { PublicationUnit(unitKey(it), "Chapter ${it + 1}", ordinal = it) },
                    splitPlanJson = planJson,
                ),
            ),
        )
        return runBlocking {
            val manga = repository.upsertManga(
                Manga(source = 0, favorite = favorite, url = encodeTypedLocalPublicationUrl(book), title = "renamed", initialized = true),
            )
            val chapters = repository.upsertChapters(
                (0 until count).map { index ->
                    Chapter(
                        mangaId = manga.id,
                        url = encodeTypedLocalChapterUrl(book, acquisitionId, unitKey(index)),
                        name = "Chapter ${index + 1}",
                        chapterNumber = index + 1.0,
                        sourceOrder = count - 1 - index,
                    )
                },
            )
            manga to chapters.sortedBy { it.chapterNumber }
        }
    }

    @Test
    fun theLibraryRecordOfASplitTextCarriesHowItWasMadeAndAnotherDeviceReadsItWhileTheBookIsMissing() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = TestDevice(server, "A")
        val b = TestDevice(server, "B")
        try {
            val (_, chapters) = a.addSplitTextWith(plan.canonicalJson())
            a.signIn(register = true)
            assertTrue(a.sync())
            val record = assertNotNull(server.accountRecords("alice")[SyncKinds.LIBRARY to "local:${book.value}"])
            val source = assertNotNull(record.fields[SyncLocalSource.FIELD]?.value as? JsonObject)
            assertEquals(JsonPrimitive(SyncLocalSource.VERSION), source["v"])
            assertEquals(JsonPrimitive(plan.digest()), source["digest"], "the digest of the chapters")
            assertEquals(JsonPrimitive("書名"), source["hint"])
            assertEquals(JsonPrimitive(plan.canonicalJson()), source["plan"], "a small plan travels whole")
            assertEquals(3, chapters.size)

            b.signIn()
            assertTrue(b.sync())
            val waiting = b.service.waitingLocalSources().single()
            assertEquals(book, waiting.publicationKey)
            assertEquals("書名", waiting.titleHint)
            assertEquals(plan.digest(), waiting.planDigest)
            assertEquals(plan.canonicalJson(), assertNotNull(waiting.sentPlan).canonicalJson())
            assertTrue(!waiting.unsplit)
        } finally {
            a.close()
            b.close()
        }
    }

    @Test
    fun anUnsplitTextSaysSoAndAPlanTooLargeToTravelIsLeftOutKeepingItsDigest() = runBlocking<Unit> {
        val unsplit = SyncLocalSource.of(publicationOf(null))
        assertEquals(JsonObject(mapOf("v" to JsonPrimitive(1), "unsplit" to JsonPrimitive(true))), unsplit)
        val parsed = assertNotNull(SyncLocalSource.parse("local:${book.value}", unsplit))
        assertTrue(parsed.unsplit)

        val big = TextSplitPlan(3, (0 until 600).map { TextSplitChapter(it * 100, "第${it + 1}章 一個很長的章節標題", TextSplitChapterKind.HEADING) }, titleHint = "書名")
        val large = assertNotNull(SyncLocalSource.of(publicationOf(big.canonicalJson())))
        assertNull(large["plan"], "over the size a record's fields have room for")
        assertEquals(JsonPrimitive(big.digest()), large["digest"])
        assertEquals(JsonPrimitive("書名"), large["hint"])
        assertEquals(big.digest(), SyncLocalSource.parse("local:${book.value}", large)?.planDigest)
    }

    @Test
    fun aValueOfAnotherVersionOrOneThatDoesNotReadIsIgnoredAndNotATextIsNoSource() {
        val key = "local:${book.value}"
        assertNull(SyncLocalSource.parse(key, buildJsonObject { put("v", 2); put("digest", "x") }))
        assertNull(SyncLocalSource.parse(key, buildJsonObject { put("v", 1) }))
        assertNull(SyncLocalSource.parse(key, JsonPrimitive("not an object")))
        assertNull(SyncLocalSource.parse("local:not-a-uuid", buildJsonObject { put("v", 1); put("unsplit", true) }))
        // An EPUB or a comic has no such source.
        val epub = publicationOf(null).let { it.copy(acquisitions = it.acquisitions.map { a -> a.copy(origin = AcquisitionOrigin.LocalEpub) }) }
        assertNull(SyncLocalSource.of(epub))
    }

    @Test
    fun theBookAnotherDeviceHoldsIsAppliedOnceItIsImportedHere() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = TestDevice(server, "A")
        val b = TestDevice(server, "B")
        try {
            val (_, chapters) = a.addSplitTextWith(plan.canonicalJson())
            val scope = assertNotNull(a.identity.scopeFor(chapters[1]))
            a.repository.markChapterProgress(
                chapters[1].id, 1, false, readAt = 1_700_000_100_000, timeRead = 10,
                lastLocator = ReadingLocator.Text(scope.schemaVersion, scope, "body", "b0", 5), lastPageCount = 4,
            )
            a.repository.recordHistory(chapters[1].id, lastRead = 1_700_000_100_000)
            a.signIn(register = true)
            assertTrue(a.sync())
            b.signIn()
            assertTrue(b.sync())
            assertEquals(0, b.repository.currentSnapshot.mangas.count { it.favorite }, "nothing to show: the book is not here")
            assertEquals(1, b.service.waitingLocalSources().size)

            // The file is imported here: the very publication and chapter urls of the other device (what the importer makes of the source).
            b.addSplitTextWith(plan.canonicalJson(), favorite = false)
            b.service.retryPendingRemote()

            assertEquals(0, b.service.waitingLocalSources().size, "no longer waiting")
            val imported = b.repository.currentSnapshot.mangas.single()
            assertTrue(imported.favorite, "the library entry of the other device is applied")
            val history = b.repository.currentSnapshot.histories.single()
            val chapterRead = b.repository.chapter(history.chapterId)!!
            assertEquals(chapters[1].url, chapterRead.url, "the reading position follows the same chapter")
        } finally {
            a.close()
            b.close()
        }
    }

    /** A plan of [count] chapters whose titles are [titleChars] Chinese characters each: well under 6,000 UTF-16 units in all, and about three bytes a character on the wire. */
    private fun chinesePlan(count: Int, titleChars: Int) = TextSplitPlan(
        detectorVersion = 3,
        chapters = (0 until count).map { index ->
            TextSplitChapter(index * 1_000, "第${index + 1}章" + "章".repeat(titleChars), TextSplitChapterKind.HEADING)
        },
        titleHint = "書名",
    )

    private val bookTitleText = "長".repeat(200)
    private val bookAuthorText = "作".repeat(100)

    /** The fields of the library record of the text made by [plan], with its whole plan in the source. */
    private fun recordFieldsWith(plan: TextSplitPlan): Map<String, kotlinx.serialization.json.JsonElement> = mapOf(
        "addedAt" to JsonPrimitive(1_700_000_000_000L),
        "title" to JsonPrimitive(bookTitleText),
        "author" to JsonPrimitive(bookAuthorText),
        "contentKind" to JsonPrimitive("novel"),
        SyncLocalSource.FIELD to JsonObject(
            mapOf("v" to JsonPrimitive(1), "digest" to JsonPrimitive(plan.digest()), "hint" to JsonPrimitive("書名"), "plan" to JsonPrimitive(plan.canonicalJson())),
        ),
    )

    @Test
    fun aPlanOfLegalChineseTitlesThatIsOverTheServersByteLimitTravelsAsItsDigestAndTheRecordIsAccepted() = runBlocking<Unit> {
        // Round 5 #2: 24 chapters of about 195-character titles are about 5,900 UTF-16 units (under the 6,000 the plan was once held to) and with the title and the author
        // of the book about 16.5 KB as the server counts them (over its 16 KiB): the whole record was refused as invalid_record and the other device never got the library entry.
        val big = chinesePlan(24, 190)
        assertTrue(big.canonicalJson().length < 6_000, "under the old limit in characters: ${big.canonicalJson().length}")
        val record0 = recordFieldsWith(big)
        assertTrue(SyncFieldsBudget.encodedSize(record0) > SyncFieldsBudget.SERVER_MAX_BYTES, "over the server's in bytes: ${SyncFieldsBudget.encodedSize(record0)}")
        val server = FakeSyncServer()
        val a = TestDevice(server, "A")
        val b = TestDevice(server, "B")
        try {
            val (manga, _) = a.addSplitTextWith(big.canonicalJson())
            a.repository.upsertManga(manga.copy(title = bookTitleText, author = bookAuthorText))
            a.signIn(register = true)
            assertTrue(a.sync())
            val record = assertNotNull(server.accountRecords("alice")[SyncKinds.LIBRARY to "local:${book.value}"], "the library record was accepted")
            val source = assertNotNull(record.fields[SyncLocalSource.FIELD]?.value as? JsonObject)
            assertNull(source["plan"], "the full plan is left out")
            assertEquals(JsonPrimitive(big.digest()), source["digest"])
            assertEquals(JsonPrimitive("書名"), source["hint"])
            assertTrue(SyncFieldsBudget.encodedSize(record.fields.mapValues { it.value.value }) <= SyncFieldsBudget.SERVER_MAX_BYTES)
            b.signIn()
            assertTrue(b.sync())
            val waiting = b.service.waitingLocalSources().single()
            assertEquals(big.digest(), waiting.planDigest)
            assertNull(waiting.sentPlan)
        } finally {
            a.close()
            b.close()
        }
    }

    @Test
    fun aRecordWithManyCategoriesIsSentWithoutItsPlanWhenTheFieldsWouldBeOverTheServersLimit() = runBlocking<Unit> {
        // The plan (small enough by itself) plus a few hundred categories are over 16 KiB together: the plan, which another device can find again from the
        // digest, is the part that is left out, and the categories are what the server keeps.
        val small = chinesePlan(5, 190)
        assertTrue(SyncFieldsBudget.encodedSize(JsonPrimitive(small.canonicalJson())) <= 6_000)
        val server = FakeSyncServer()
        val a = TestDevice(server, "A")
        try {
            val (manga, _) = a.addSplitTextWith(small.canonicalJson())
            val categories = (1..380).map { a.repository.createCategory("Shelf $it") }
            a.repository.setMangaCategories(manga.id, categories.map { it.id })
            a.signIn(register = true)
            assertTrue(a.sync())
            val record = assertNotNull(server.accountRecords("alice")[SyncKinds.LIBRARY to "local:${book.value}"], "accepted, not refused as invalid_record")
            val source = assertNotNull(record.fields[SyncLocalSource.FIELD]?.value as? JsonObject)
            check(source["plan"] == null) { "fields ${record.fields.mapValues { SyncFieldsBudget.encodedSize(it.value.value) }}" }
            assertEquals(JsonPrimitive(small.digest()), source["digest"])
            assertEquals(380, (record.fields["categoryIds"]?.value as kotlinx.serialization.json.JsonArray).size)
        } finally {
            a.close()
        }
    }

    @Test
    fun aRecordAnEarlierVersionHadRefusedForItsSizeIsSentAgainWithoutThePlan() = runBlocking<Unit> {
        val big = chinesePlan(24, 190)
        val server = FakeSyncServer()
        val a = TestDevice(server, "A")
        try {
            a.addSplitTextWith(big.canonicalJson())
            a.signIn(register = true)
            // What the earlier version stored: the whole plan in the unpushed field, the record parked as invalid_record.
            val clock = SyncClock.format(HlcTimestamp(System.currentTimeMillis() - 1_000, 0, "A"))
            fun field(value: kotlinx.serialization.json.JsonElement) = LwwMerge.LocalField(value, clock, dirty = true)
            val whole = JsonObject(mapOf("v" to JsonPrimitive(1), "digest" to JsonPrimitive(big.digest()), "hint" to JsonPrimitive("書名"), "plan" to JsonPrimitive(big.canonicalJson())))
            a.store.saveRecord(
                StoredRecord(SyncKinds.LIBRARY, "local:${book.value}").copy(
                    state = LwwMerge.LocalState(
                        mapOf(
                            "addedAt" to field(JsonPrimitive(1L)),
                            "title" to field(JsonPrimitive(bookTitleText)),
                            "author" to field(JsonPrimitive(bookAuthorText)),
                            "contentKind" to field(JsonPrimitive("novel")),
                            SyncLocalSource.FIELD to field(whole),
                        ),
                    ),
                    rejectReason = "invalid_record",
                    rejectedAt = System.currentTimeMillis(),
                ),
            )
            assertTrue(a.sync())
            val record = assertNotNull(server.accountRecords("alice")[SyncKinds.LIBRARY to "local:${book.value}"], "sent again and accepted")
            val source = assertNotNull(record.fields[SyncLocalSource.FIELD]?.value as? JsonObject)
            assertNull(source["plan"])
            assertEquals(JsonPrimitive(big.digest()), source["digest"])
            assertNull(a.store.loadRecord(SyncKinds.LIBRARY, "local:${book.value}")?.rejectReason)
        } finally {
            a.close()
        }
    }

    private fun publicationOf(planJson: String?) = Publication(
        key = book,
        title = "renamed",
        acquisitions = listOf(
            Acquisition(
                id = acquisitionId,
                origin = AcquisitionOrigin.LocalText,
                units = listOf(PublicationUnit(unitKey(0), "Chapter 1", ordinal = 0)),
                splitPlanJson = planJson,
            ),
        ),
    )

    private fun TestDevice.addSplitTextWith(planJson: String?, favorite: Boolean = true): Pair<Manga, List<Chapter>> {
        return addSplitText(planJson, favorite = favorite)
    }
}
