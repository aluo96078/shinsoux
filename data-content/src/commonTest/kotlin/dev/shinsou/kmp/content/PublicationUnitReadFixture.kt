package dev.shinsou.kmp.content

import dev.shinsou.kmp.content.acquisition.ContentAcquisitionResult
import dev.shinsou.kmp.content.acquisition.LocalAcquisitionTarget
import dev.shinsou.kmp.content.acquisition.TextAcquisitionMetadata
import dev.shinsou.kmp.content.acquisition.TextAcquisitionRequest
import dev.shinsou.kmp.content.acquisition.TextAcquisitionService
import dev.shinsou.kmp.content.acquisition.TextSplitChapter
import dev.shinsou.kmp.content.acquisition.TextSplitChapterKind
import dev.shinsou.kmp.content.acquisition.TextSplitPlan
import dev.shinsou.kmp.content.blob.ContentBlobStore
import dev.shinsou.kmp.content.blob.ContentManifestOwner
import dev.shinsou.kmp.content.blob.ManifestAttachment
import dev.shinsou.kmp.content.transaction.ContentCommitBatch
import dev.shinsou.kmp.content.transaction.ContentPublicationMutation
import dev.shinsou.kmp.content.transaction.LegacyOutboxDraft
import dev.shinsou.kmp.domain.model.PublicationKey

/** A three-chapter split text, as an importer commits it: one attachment per unit and the publication. */
internal object PublicationUnitReadFixture {
    const val TEXT: String = "Intro\n\nChapter 1\nalpha\n\nChapter 2\nbeta\n"

    val plan: TextSplitPlan = TextSplitPlan(
        detectorVersion = 1,
        chapters = listOf(
            TextSplitChapter(0, "", TextSplitChapterKind.LEADING),
            TextSplitChapter(TEXT.indexOf("Chapter 1"), "Chapter 1", TextSplitChapterKind.HEADING),
            TextSplitChapter(TEXT.indexOf("Chapter 2"), "Chapter 2", TextSplitChapterKind.HEADING),
        ),
    )

    fun acquire(blobStore: ContentBlobStore): ContentAcquisitionResult<TextAcquisitionMetadata> {
        val target = LocalAcquisitionTarget(
            publicationKey = PublicationKey("33333333-3333-4333-8333-333333333333"),
            publicationTitle = "Split fixture",
            stableImportId = plan.splitImportId("fixture-file"),
            acquiredAtEpochMillis = 1,
        )
        return TextAcquisitionService(blobStore).acquireSplit(TextAcquisitionRequest(target, TEXT.encodeToByteArray()), plan)
    }

    fun batch(result: ContentAcquisitionResult<*>): ContentCommitBatch<LegacyOutboxDraft> = ContentCommitBatch(
        commitId = "split-fixture",
        receipts = result.publishedBlobs,
        attachments = result.units.zip(result.manifests).map { (unit, manifest) ->
            ManifestAttachment(
                ContentManifestOwner(result.publicationDraft.key, result.acquisition.id, unit.key),
                manifest,
            )
        },
        publications = listOf(ContentPublicationMutation(result.publicationDraft)),
    )
}
