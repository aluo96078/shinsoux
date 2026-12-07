package dev.shinsou.kmp.content.transaction

import dev.shinsou.kmp.content.acquisition.LocalAcquisitionTarget
import dev.shinsou.kmp.content.acquisition.TextAcquisitionRequest
import dev.shinsou.kmp.content.acquisition.TextAcquisitionService
import dev.shinsou.kmp.content.acquisition.TextSplitChapter
import dev.shinsou.kmp.content.acquisition.TextSplitChapterKind
import dev.shinsou.kmp.content.acquisition.TextSplitPlan
import dev.shinsou.kmp.content.blob.InMemoryContentBlobStore
import dev.shinsou.kmp.domain.model.Publication
import dev.shinsou.kmp.domain.model.PublicationKey
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertTrue

/**
 * The fingerprint of a commit that carries a publication is written without holding the element of the whole publication
 * (docs/architecture/0011 stage S4: that element, for a book of thousands of chapters, was what the commit ran out of memory
 * on). Its bytes must stay what they were, or a commit that is replayed would be refused as another one.
 */
class ContentCommitFingerprintTest {
    private val codec = Json {
        encodeDefaults = true
        explicitNulls = true
        ignoreUnknownKeys = false
        allowStructuredMapKeys = true
    }

    private val text = "Intro\n\nChapter 1\nalpha\n\nChapter 2\nbeta\n\nChapter 3\ngamma\n"

    private fun target(plan: TextSplitPlan?) = LocalAcquisitionTarget(
        publicationKey = PublicationKey("11111111-1111-4111-8111-111111111111"),
        publicationTitle = "Book",
        stableImportId = plan?.splitImportId("local-plain_text:sha256:fixture") ?: "local-plain_text:sha256:fixture",
        unitTitle = "Book",
        contentRevision = 0,
        acquiredAtEpochMillis = 100,
    )

    private fun whatTheElementGives(publication: Publication): ByteArray {
        val element = canonicalElementBytes(codec.encodeToJsonElement(Publication.serializer(), publication))
        // The length prefix of SqlCanonicalWriter.bytes: eight bytes, big endian.
        return ByteArray(Long.SIZE_BYTES) { index -> (element.size.toLong() ushr (56 - 8 * index)).toByte() } + element
    }

    private fun splitPublication(): Publication {
        val plan = TextSplitPlan(
            1,
            listOf(
                TextSplitChapter(0, "Intro", TextSplitChapterKind.LEADING),
                TextSplitChapter(text.indexOf("Chapter 1"), "Chapter 1", TextSplitChapterKind.HEADING),
                TextSplitChapter(text.indexOf("Chapter 2"), "Chapter 2", TextSplitChapterKind.HEADING),
                TextSplitChapter(text.indexOf("Chapter 3"), "Chapter 3", TextSplitChapterKind.HEADING),
            ),
        )
        return TextAcquisitionService(InMemoryContentBlobStore())
            .acquireSplit(TextAcquisitionRequest(target(plan), text.encodeToByteArray()), plan).publicationDraft
    }

    @Test
    fun aPublicationWithManifestsHasTheBytesOfItsElement() {
        val publication = splitPublication()
        assertTrue(publication.acquisitions.single().units.all { it.manifestRevisions.isNotEmpty() })
        assertContentEquals(whatTheElementGives(publication), publicationCanonicalBytes(publication, codec))
    }

    @Test
    fun aSingleUnitPublicationHasTheBytesOfItsElement() {
        val publication = TextAcquisitionService(InMemoryContentBlobStore())
            .acquire(TextAcquisitionRequest(target(null), text.encodeToByteArray())).publicationDraft
        assertContentEquals(whatTheElementGives(publication), publicationCanonicalBytes(publication, codec))
    }

    @Test
    fun aPublicationWithoutManifestsHasTheBytesOfItsElement() {
        val outline = splitPublication().withoutManifestRevisions()
        assertContentEquals(whatTheElementGives(outline), publicationCanonicalBytes(outline, codec))
    }

    @Test
    fun aPublicationWithSomeUnitsWithoutManifestsHasTheBytesOfItsElement() {
        val publication = splitPublication()
        val acquisition = publication.acquisitions.single()
        val mixed = publication.copy(
            acquisitions = listOf(
                acquisition.copy(units = acquisition.units.mapIndexed { index, unit -> if (index % 2 == 0) unit.copy(manifestRevisions = emptyList()) else unit }),
            ),
        )
        assertContentEquals(whatTheElementGives(mixed), publicationCanonicalBytes(mixed, codec))
    }
}
