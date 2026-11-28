package dev.shinsou.kmp.content.table

import dev.shinsou.kmp.content.blob.BlobPublishReceipt
import dev.shinsou.kmp.content.schema.TABLE_COMMITS
import dev.shinsou.kmp.content.schema.TABLE_COMMIT_RECEIPT_PARTS
import dev.shinsou.kmp.content.transaction.ContentCommitResult
import dev.shinsou.kmp.domain.content.BlobRef
import kotlinx.serialization.Serializable

/** The commit journal: one row per committed batch with its fingerprint and receipt descriptors. */
internal class ContentCommitJournal(sql: ContentSqlOps) : ContentSqlOps by sql {
    fun findCommit(commitId: String): PersistedCommit? {
        val row = queryRows(
            TABLE_COMMITS,
            "fingerprint, result_json, receipt_descriptors_json WHERE commit_id = ?",
            commitId,
        ).singleOrNull() ?: return null
        val result = PersistedCommitResult.toRuntime(
            decodeJournal(PersistedCommitResult.serializer(), row.string("result_json")),
        )
        check(result.commitId == commitId) { "Commit journal result/id mismatch" }
        val list = decodeJournal(PersistedReceiptDescriptorList.serializer(), row.string("receipt_descriptors_json"))
        val descriptors = if (list.parts == 0) {
            list.receipts
        } else {
            // The receipts of a commit of external metadata are in parts (docs/architecture/0011 section 6.2), each a list of its own.
            check(list.receipts.isEmpty()) { "Commit journal row has receipts and parts" }
            val parts = queryRows(TABLE_COMMIT_RECEIPT_PARTS, "part, receipts_json WHERE commit_id = ? ORDER BY part", commitId)
            check(parts.size == list.parts && parts.withIndex().all { (index, part) -> part.long("part") == index.toLong() }) {
                "Commit journal receipt parts are missing"
            }
            parts.flatMap { part -> decodeJournal(PersistedReceiptDescriptorList.serializer(), part.string("receipts_json")).receipts }
        }.onEach(::validateReceiptDescriptor)
        check(descriptors.map(PersistedReceiptDescriptor::commitToken).distinct().size == descriptors.size) {
            "Duplicate receipt descriptor token in commit journal"
        }
        check(descriptors.map { it.reference.blobId }.distinct().size == descriptors.size) {
            "Duplicate receipt descriptor blob id in commit journal"
        }
        val journalFingerprint = row.string("fingerprint")
        check(SHA256_HEX.matches(journalFingerprint)) { "Commit journal fingerprint is invalid" }
        return PersistedCommit(journalFingerprint, result, descriptors)
    }

    fun insertCommit(
        commitId: String,
        fingerprint: String,
        result: ContentCommitResult,
        receipts: List<BlobPublishReceipt>,
        inParts: Boolean = false,
    ) {
        val encodedResult = encodeJournal(PersistedCommitResult.serializer(), PersistedCommitResult.from(result))
        // A commit of a book of 50,000 bodies has more receipts than one row holds, and more than its text may be held at once: its row
        // names how many parts there are, and each part of RECEIPTS_PER_PART receipts is a row of its own. Every other commit is as it was.
        // A commit whose receipts are more than one row may hold (a rich book of 50,000 pictures) is written in parts too: it was refused
        // before, so no commit that fitted changes.
        val partitioned = inParts || receiptListChars(receipts) > MAX_JOURNAL_JSON_CHARS
        val parts = if (partitioned) receipts.chunked(RECEIPTS_PER_PART) else emptyList()
        val encodedReceipts = if (partitioned) "$RECEIPT_LIST_PREFIX$RECEIPT_LIST_SUFFIX_PARTS${parts.size}}" else encodeReceiptList(receipts)
        parts.forEachIndexed { index, part ->
            execute("INSERT INTO $TABLE_COMMIT_RECEIPT_PARTS(commit_id, part, receipts_json) VALUES (?, ?, ?)", 3) {
                bindString(0, commitId)
                bindLong(1, index.toLong())
                bindString(2, encodeReceiptList(part))
            }
        }
        execute(
            "INSERT INTO $TABLE_COMMITS(commit_id, fingerprint, result_json, receipt_descriptors_json) VALUES (?, ?, ?, ?)",
            4,
        ) {
            bindString(0, commitId)
            bindString(1, fingerprint)
            bindString(2, encodedResult)
            bindString(3, encodedReceipts)
        }
    }

    /**
     * The receipts as the JSON [PersistedReceiptDescriptorList] has, written one descriptor at a time: the list of a book of
     * thousands of chapters (a receipt for each body, 16,000 of them) is not first made a list of descriptor objects and then handed to the encoder
     * whole, which holds the descriptors, the encoder's growing buffer and the string at once (a commit of such a book ran out of memory there).
     * The text is the same as the list's, so [findCommit] reads it as it always did.
     */
    /** The characters [encodeReceiptList] would make of [receipts], counted one descriptor at a time (nothing of it is held). */
    private fun receiptListChars(receipts: List<BlobPublishReceipt>): Long {
        var total = (RECEIPT_LIST_PREFIX.length + RECEIPT_LIST_SUFFIX.length).toLong() + maxOf(0, receipts.size - 1)
        for (receipt in receipts) {
            total += codec.encodeToString(PersistedReceiptDescriptor.serializer(), PersistedReceiptDescriptor.from(receipt)).length
            if (total > MAX_JOURNAL_JSON_CHARS) return total
        }
        return total
    }

    private fun encodeReceiptList(receipts: List<BlobPublishReceipt>): String {
        val text = StringBuilder(RECEIPT_LIST_PREFIX.length + receipts.size * ESTIMATED_RECEIPT_JSON_CHARS + RECEIPT_LIST_SUFFIX.length)
        text.append(RECEIPT_LIST_PREFIX)
        receipts.forEachIndexed { index, receipt ->
            if (index > 0) text.append(',')
            text.append(codec.encodeToString(PersistedReceiptDescriptor.serializer(), PersistedReceiptDescriptor.from(receipt)))
            require(text.length <= MAX_JOURNAL_JSON_CHARS) { "Content transaction payload is too large" }
        }
        text.append(RECEIPT_LIST_SUFFIX)
        return text.toString()
    }

    /**
     * The journal lists one receipt and one owner id per body of the commit, so a book of 10,000
     * chapters (one body each) needs more than the 4,000,000 characters a row of the publication
     * graph may have; the journal rows have a bound of their own ([MAX_JOURNAL_JSON_CHARS]).
     */
    private fun <T> encodeJournal(serializer: kotlinx.serialization.KSerializer<T>, value: T): String =
        codec.encodeToString(serializer, value).also {
            require(it.length <= MAX_JOURNAL_JSON_CHARS) { "Content transaction payload is too large" }
        }

    private fun <T> decodeJournal(serializer: kotlinx.serialization.KSerializer<T>, value: String): T {
        require(value.length <= MAX_JOURNAL_JSON_CHARS) { "Content transaction payload is too large" }
        return codec.decodeFromString(serializer, value)
    }

    fun validateReceiptDescriptor(descriptor: PersistedReceiptDescriptor) {
        requireSafeSqlKey(descriptor.storeInstanceId, "Receipt store instance id")
        requireSafeSqlKey(descriptor.commitToken, "Receipt commit token")
        descriptor.reference.validate()
        require(descriptor.incarnation > 0) { "Receipt incarnation must be positive" }
        require(descriptor.generation >= 0) { "Receipt generation must be non-negative" }
        require(descriptor.publishedAtEpochMillis >= 0) {
            "Receipt publication timestamp must be non-negative"
        }
    }
}

internal data class PersistedCommit(
    val fingerprint: String,
    val result: ContentCommitResult,
    val receiptDescriptors: List<PersistedReceiptDescriptor>,
)

@Serializable
private data class PersistedCommitResult(
    val commitId: String,
    val replayed: Boolean,
    val deferred: Boolean,
    val committedGeneration: Long?,
    val attachedOwnerIds: List<String>,
    val outboxDraftIds: List<String>,
    val migrationKeys: List<String>,
    val publicationIds: List<String> = emptyList(),
    val auxiliaryAttachmentIds: List<String> = emptyList(),
    val quarantineIds: List<String> = emptyList(),
    val rightsGrantIds: List<String> = emptyList(),
    val blobSyncJobIds: List<String> = emptyList(),
    val blobRemovalIntentIds: List<String> = emptyList(),
) {
    companion object {
        fun from(result: ContentCommitResult): PersistedCommitResult = PersistedCommitResult(
            commitId = result.commitId,
            replayed = false,
            deferred = result.deferred,
            committedGeneration = result.committedGeneration,
            attachedOwnerIds = result.attachedOwnerIds,
            outboxDraftIds = result.outboxDraftIds,
            migrationKeys = result.migrationKeys,
            publicationIds = result.publicationIds,
            auxiliaryAttachmentIds = result.auxiliaryAttachmentIds,
            quarantineIds = result.quarantineIds,
            rightsGrantIds = result.rightsGrantIds,
            blobSyncJobIds = result.blobSyncJobIds,
            blobRemovalIntentIds = result.blobRemovalIntentIds,
        )

        fun toRuntime(result: PersistedCommitResult): ContentCommitResult = ContentCommitResult(
            commitId = result.commitId,
            replayed = result.replayed,
            deferred = result.deferred,
            committedGeneration = result.committedGeneration,
            attachedOwnerIds = result.attachedOwnerIds,
            outboxDraftIds = result.outboxDraftIds,
            migrationKeys = result.migrationKeys,
            publicationIds = result.publicationIds,
            auxiliaryAttachmentIds = result.auxiliaryAttachmentIds,
            quarantineIds = result.quarantineIds,
            rightsGrantIds = result.rightsGrantIds,
            blobSyncJobIds = result.blobSyncJobIds,
            blobRemovalIntentIds = result.blobRemovalIntentIds,
        )
    }
}

@Serializable
internal data class PersistedReceiptDescriptor(
    val storeInstanceId: String,
    val commitToken: String,
    val reference: BlobRef,
    val incarnation: Long,
    val generation: Long,
    val publishedAtEpochMillis: Long,
) {
    companion object {
        fun from(receipt: BlobPublishReceipt): PersistedReceiptDescriptor = PersistedReceiptDescriptor(
            storeInstanceId = receipt.storeInstanceId,
            commitToken = receipt.commitToken,
            reference = receipt.reference,
            incarnation = receipt.incarnation,
            generation = receipt.generation,
            publishedAtEpochMillis = receipt.publishedAtEpochMillis,
        )
    }
}

@OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
@Serializable
private data class PersistedReceiptDescriptorList(
    val receipts: List<PersistedReceiptDescriptor>,
    /** How many rows of [TABLE_COMMIT_RECEIPT_PARTS] hold the receipts instead; never written when there are none. */
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val parts: Int = 0,
)

private val SHA256_HEX = Regex("[0-9a-f]{64}")

private const val RECEIPT_LIST_PREFIX: String = "{\"receipts\":["
private const val RECEIPT_LIST_SUFFIX: String = "]}"
private const val RECEIPT_LIST_SUFFIX_PARTS: String = "],\"parts\":"

/** The receipts of one part of the journal of a commit of external metadata (about 840,000 characters). */
private const val RECEIPTS_PER_PART: Int = 2_000
private const val ESTIMATED_RECEIPT_JSON_CHARS: Int = 420

/** The most characters one commit-journal row holds: 10,000 chapters, each with a receipt and an owner id. */
private const val MAX_JOURNAL_JSON_CHARS: Int = 16_000_000
