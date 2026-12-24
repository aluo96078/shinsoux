package dev.shinsou.kmp.backup

import dev.shinsou.kmp.data.AppSnapshot
import dev.shinsou.kmp.data.AppSnapshotJson
import dev.shinsou.kmp.data.ShinsouRepository
import dev.shinsou.kmp.data.keepingDeviceState
import dev.shinsou.kmp.data.withoutPortableSecrets
import dev.shinsou.kmp.domain.model.BackupStatus
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.okio.encodeToBufferedSink
import okio.BufferedSink

public object SnapshotBackupService {
    public fun create(
        snapshot: AppSnapshot,
        createdAt: Long,
        appVersion: String = "",
        deviceId: String? = null,
    ): BackupEnvelope = BackupEnvelope(
        createdAt = createdAt,
        appVersion = appVersion,
        deviceId = deviceId,
        snapshot = snapshot.validate().withoutPortableSecrets(),
    )

    public fun encode(envelope: BackupEnvelope): String {
        val validated = envelope.validate()
        return AppSnapshotJson.format.encodeToString(
            validated.copy(snapshot = validated.snapshot.withoutPortableSecrets()),
        )
    }

    /** [encode] as UTF-8 bytes, without the whole library as a `String` in between (R3-5). */
    internal fun encodeToBytes(envelope: BackupEnvelope): ByteArray =
        AppSnapshotJson.format.encodeToUtf8(BackupEnvelope.serializer(), exported(envelope))

    /** [encodeToBytes] written straight into [sink], byte for byte the same (R3-5). */
    @OptIn(ExperimentalSerializationApi::class)
    public fun encodeTo(envelope: BackupEnvelope, sink: BufferedSink) {
        AppSnapshotJson.format.encodeToBufferedSink(BackupEnvelope.serializer(), exported(envelope), sink)
    }

    private fun exported(envelope: BackupEnvelope): BackupEnvelope {
        val validated = envelope.validate()
        return validated.copy(snapshot = validated.snapshot.withoutPortableSecrets())
    }

    public fun decode(encoded: String): BackupEnvelope = AppSnapshotJson.format.decodeFromString<BackupEnvelope>(encoded).validate()

    public fun decode(encoded: ByteArray): BackupEnvelope =
        AppSnapshotJson.format.decodeFromUtf8(BackupEnvelope.serializer(), encoded).validate()

    /**
     * Applies selected backup domains with replace semantics while preserving unselected domains.
     * Dependent records that cannot refer to an existing selected parent are skipped and reported.
     */
    public fun restore(
        current: AppSnapshot,
        envelope: BackupEnvelope,
        selection: RestoreSelection = RestoreSelection.All,
        restoredAt: Long = envelope.createdAt,
    ): RestoreResult {
        current.validate()
        val backup = envelope.validate().snapshot

        val mangas = if (selection.library) backup.mangas else current.mangas
        val mangaIds = mangas.mapTo(mutableSetOf()) { it.id }

        val rawCategories = if (selection.categories) backup.categories else current.categories
        val categories = if (rawCategories.any { it.id == 0L }) rawCategories else listOf(dev.shinsou.kmp.domain.model.Category.Default) + rawCategories
        val categoryIds = categories.mapTo(mutableSetOf()) { it.id }

        val sourceLinks = if (selection.categories) backup.mangaCategories else current.mangaCategories
        val mangaCategories = sourceLinks.filter { it.mangaId in mangaIds && it.categoryId in categoryIds }

        val sourceChapters = if (selection.chapters) backup.chapters else current.chapters
        val chapters = sourceChapters.filter { it.mangaId in mangaIds }
        val chapterIds = chapters.mapTo(mutableSetOf()) { it.id }

        val sourceHistories = if (selection.history) backup.histories else current.histories
        val histories = sourceHistories.filter { it.chapterId in chapterIds }

        val sourceTracks = if (selection.tracks) backup.tracks else current.tracks
        val tracks = sourceTracks.filter { it.mangaId in mangaIds }

        val settings = if (selection.settings) backup.settings else current.settings
        val repositories = if (selection.repositories) backup.extensionRepositories else current.extensionRepositories

        val restored = current.copy(
            revision = current.revision + 1,
            settings = settings,
            backupState = current.backupState.copy(
                status = BackupStatus.COMPLETED,
                lastRestoreAt = restoredAt,
                errorMessage = null,
            ),
            mangas = mangas,
            chapters = chapters,
            categories = categories,
            mangaCategories = mangaCategories,
            histories = histories,
            tracks = tracks,
            extensionRepositories = repositories,
        )
            // Secure settings and runtime queues stay local, and must still mean the same things.
            .keepingDeviceState(current)
            .validate()

        val counts = RestoreCounts(
            mangas = if (selection.library) mangas.size else 0,
            categories = if (selection.categories) categories.size else 0,
            categoryLinks = if (selection.categories) mangaCategories.size else 0,
            chapters = if (selection.chapters) chapters.size else 0,
            histories = if (selection.history) histories.size else 0,
            tracks = if (selection.tracks) tracks.size else 0,
            repositories = if (selection.repositories) repositories.size else 0,
            skippedChapters = if (selection.chapters) sourceChapters.size - chapters.size else 0,
            skippedHistories = if (selection.history) sourceHistories.size - histories.size else 0,
            skippedTracks = if (selection.tracks) sourceTracks.size - tracks.size else 0,
            skippedCategoryLinks = if (selection.categories) sourceLinks.size - mangaCategories.size else 0,
        )
        return RestoreResult(restored, selection, counts)
    }
}

public fun ShinsouRepository.createBackupEnvelope(
    createdAt: Long,
    appVersion: String = "",
    deviceId: String? = null,
): BackupEnvelope = SnapshotBackupService.create(currentSnapshot, createdAt, appVersion, deviceId)

public suspend fun ShinsouRepository.restoreBackup(
    envelope: BackupEnvelope,
    selection: RestoreSelection = RestoreSelection.All,
    restoredAt: Long = envelope.createdAt,
): RestoreResult {
    val result = SnapshotBackupService.restore(currentSnapshot, envelope, selection, restoredAt)
    val persisted = replaceSnapshot(result.snapshot)
    return result.copy(snapshot = persisted)
}
