package dev.shinsou.kmp.backup

import dev.shinsou.kmp.content.access.ContentOperationGate
import dev.shinsou.kmp.content.blob.ContentBlobStore
import dev.shinsou.kmp.content.blob.ContentManifestOwner
import dev.shinsou.kmp.content.blob.ManifestAttachment
import dev.shinsou.kmp.crypto.Sha256
import dev.shinsou.kmp.domain.model.Publication
import dev.shinsou.kmp.domain.model.PublicationKey
import dev.shinsou.kmp.domain.model.PublicationUnit
import dev.shinsou.kmp.domain.model.UnitKey
import kotlinx.serialization.Serializable

/*
 * docs/architecture/0011 section 6.2: a content backup in parts (format 3). Format 2 keeps the manifests of every unit of the library
 * twice in two JSON files of at most 64 MiB each (the portable state and the archive manifest) and at most 100,000 entries; a library
 * with a book of 50,000 documents is more than that. Format 3 keeps:
 *
 * - `manifest-v3.json`: the format, the time, and the list of the parts below, each with its size and SHA-256 (and a digest of itself);
 * - `metadata/portable-state-v3.json`: the portable state with its publications as outlines (their units without manifests);
 * - `metadata/units/NNNNN.json`: the units with their manifests, a part of at most [PART_BYTES] each (a unit is in one part);
 * - `index/entries-NNNNN.json`: the descriptors of the body entries, [ENTRIES_PER_PART] a part;
 * - `index/attachments-NNNNN.json`: the keys of the attachments whose bodies are in the backup and those left out, with why;
 * - `blobs/<id>.bin`: the bodies, as format 2 has them.
 *
 * Reading one puts the same structures together that a backup of format 2 gives ([BackupV2Inspection]: the whole state and an archive
 * manifest of format 3), so a restore goes the way it always did. The binary container of a backup of format 3 is version 2, which an
 * app of before refuses ("container version is unsupported") before it reads anything of it.
 */

@Serializable
public enum class BackupV3PartKind { PORTABLE_STATE, UNITS, ENTRIES, ATTACHMENTS }

@Serializable
public data class BackupV3PartDescriptor(
    val path: String,
    val kind: BackupV3PartKind,
    val byteSize: Long,
    val sha256: String,
    /** How many units, entries or attachments the part holds. */
    val count: Int,
)

@Serializable
public data class BackupV3ArchiveManifest(
    val format: String = SHINSOU_CONTENT_BACKUP_FORMAT,
    val formatVersion: Int = SHINSOU_CONTENT_BACKUP_SEGMENTED_FORMAT_VERSION,
    val createdAtEpochMillis: Long,
    val appVersion: String = "",
    val parts: List<BackupV3PartDescriptor>,
) {
    public fun validate(): BackupV3ArchiveManifest {
        require(format == SHINSOU_CONTENT_BACKUP_FORMAT) { "Not a Shinsou X content backup" }
        require(formatVersion == SHINSOU_CONTENT_BACKUP_SEGMENTED_FORMAT_VERSION) { "Unsupported content backup version $formatVersion" }
        require(createdAtEpochMillis >= 0) { "Backup creation time must be non-negative" }
        require(appVersion.length <= 1_024 && appVersion.none(Char::isISOControl)) { "Backup app version is invalid" }
        require(parts.count { it.kind == BackupV3PartKind.PORTABLE_STATE } == 1 && parts.first().kind == BackupV3PartKind.PORTABLE_STATE) {
            "Backup needs exactly one portable-state part, first"
        }
        require(parts.size <= MAX_PARTS && parts.map { it.path }.distinct().size == parts.size) { "Backup parts are invalid" }
        parts.forEach { part ->
            require(part.path.startsWith(prefixOf(part.kind)) && part.byteSize in 0..MAX_PART_BYTES && part.count >= 0) {
                "Backup part ${part.path} is invalid"
            }
            require(SHA256_HEX.matches(part.sha256)) { "Backup part checksum must be lowercase SHA-256" }
        }
        return this
    }
}

@Serializable
public data class BackupV3ManifestEnvelope(val manifest: BackupV3ArchiveManifest, val manifestSha256: String)

/** A unit of the library with its manifests, and where it is. */
@Serializable
internal data class BackupV3Unit(val publicationKey: PublicationKey, val acquisitionId: String, val unit: PublicationUnit)

@Serializable
internal data class BackupV3UnitPart(val units: List<BackupV3Unit>)

@Serializable
internal data class BackupV3EntryPart(val entries: List<BackupV2EntryDescriptor>)

@Serializable
internal data class BackupV3AttachmentPart(
    val included: List<String> = emptyList(),
    val omitted: List<BackupV2OmittedAttachment> = emptyList(),
)

internal object PortableContentBackupV3 {
    const val MANIFEST_PATH: String = "manifest-v3.json"

    fun isSegmented(archive: BackupV2Archive): Boolean = archive.entry(MANIFEST_PATH) != null

    @Suppress("LongParameterList") // [PortableContentBackupV2Service.create]'s.
    fun create(
        sanitizedState: BackupV2PortableState,
        candidates: List<BackupV2AttachmentCandidate>,
        blobStore: ContentBlobStore,
        operationGate: ContentOperationGate,
        createdAtEpochMillis: Long,
        appVersion: String,
        policy: BackupV2CreatePolicy,
    ): BackupV2CreateResult {
        PortableContentBackupV2Service.requireCandidatesMatchState(sanitizedState, candidates)
        val outline = sanitizedState.copy(
            schemaVersion = SHINSOU_CONTENT_BACKUP_SEGMENTED_FORMAT_VERSION,
            publications = sanitizedState.publications.map(Publication::withoutManifests),
        )
        val stateBytes = BackupV2Json.encodeToUtf8(BackupV2PortableState.serializer(), outline, maximumBytes = MAX_PORTABLE_STATE_BYTES.toLong()) {
            "Portable backup metadata exceeds the archive limit"
        }
        val assembly = PortableContentBackupV2Service.ArchiveAssembly(blobStore, operationGate, policy, stateBytes, PORTABLE_STATE_V3_PATH)
        candidates.sortedBy { it.attachment.attachmentKey }.forEach(assembly::addCandidate)

        val parts = ArrayList<BackupV3PartDescriptor>()
        val archiveEntries = LinkedHashMap<String, BackupV2ArchiveEntry>()
        fun addPart(path: String, kind: BackupV3PartKind, bytes: ByteArray, count: Int) {
            parts += BackupV3PartDescriptor(path, kind, bytes.size.toLong(), Sha256.hex(bytes), count)
            archiveEntries[path] = MemoryBackupV2ArchiveEntry(bytes)
        }
        addPart(PORTABLE_STATE_V3_PATH, BackupV3PartKind.PORTABLE_STATE, stateBytes, outline.publications.size)
        unitParts(sanitizedState).forEachIndexed { index, (bytes, count) -> addPart(partPath(BackupV3PartKind.UNITS, index), BackupV3PartKind.UNITS, bytes, count) }
        val blobDescriptors = assembly.descriptors.values.filter { it.kind == BackupV2EntryKind.CONTENT_BLOB }.sortedBy { it.path }
        blobDescriptors.chunked(ENTRIES_PER_PART).forEachIndexed { index, chunk ->
            addPart(partPath(BackupV3PartKind.ENTRIES, index), BackupV3PartKind.ENTRIES, encode(BackupV3EntryPart.serializer(), BackupV3EntryPart(chunk)), chunk.size)
        }
        val included = assembly.included.map { it.attachment.attachmentKey }
        val attachmentParts = maxOf(1, (maxOf(included.size, assembly.omitted.size) + ENTRIES_PER_PART - 1) / ENTRIES_PER_PART)
        for (index in 0 until attachmentParts) {
            val part = BackupV3AttachmentPart(included.chunkAt(index), assembly.omitted.chunkAt(index))
            addPart(partPath(BackupV3PartKind.ATTACHMENTS, index), BackupV3PartKind.ATTACHMENTS, encode(BackupV3AttachmentPart.serializer(), part), part.included.size + part.omitted.size)
        }
        val manifest = BackupV3ArchiveManifest(createdAtEpochMillis = createdAtEpochMillis, appVersion = appVersion, parts = parts).validate()
        val manifestBytes = encode(BackupV3ManifestEnvelope.serializer(), BackupV3ManifestEnvelope(manifest, digest(manifest)))
        val total = parts.drop(1).fold(assembly.archiveBytes + manifestBytes.size) { sum, part -> checkedAdd(sum, part.byteSize) }
        require(total <= policy.maximumArchiveBytes) { "Backup manifest exceeds the archive limit" }
        archiveEntries[MANIFEST_PATH] = MemoryBackupV2ArchiveEntry(manifestBytes)
        assembly.archiveEntries.forEach { (path, entry) -> if (path !in archiveEntries) archiveEntries[path] = entry }
        val inMemory = BackupV2ArchiveManifest(
            formatVersion = SHINSOU_CONTENT_BACKUP_SEGMENTED_FORMAT_VERSION,
            createdAtEpochMillis = createdAtEpochMillis,
            appVersion = appVersion,
            entries = listOf(stateDescriptor(parts.first())) + blobDescriptors,
            attachments = assembly.included,
            omittedAttachments = assembly.omitted,
        )
        return BackupV2CreateResult(
            BackupV2Archive.fromOwnedEntries(archiveEntries),
            BackupV2ManifestEnvelope(inMemory, BackupV2ManifestCodec.digest(inMemory)),
        )
    }

    /** The units of [state] with manifests, encoded one at a time into parts of at most [PART_BYTES] (a larger unit is a part of its own). */
    private fun unitParts(state: BackupV2PortableState): List<Pair<ByteArray, Int>> {
        val parts = ArrayList<Pair<ByteArray, Int>>()
        val current = okio.Buffer()
        var count = 0
        fun flush() {
            if (count == 0) return
            current.writeUtf8("]}")
            parts += current.readByteArray() to count
            count = 0
        }
        state.publications.forEach { publication ->
            publication.acquisitions.forEach { acquisition ->
                acquisition.units.filter { it.manifestRevisions.isNotEmpty() }.forEach { unit ->
                    val bytes = encode(BackupV3Unit.serializer(), BackupV3Unit(publication.key, acquisition.id, unit))
                    if (count > 0 && current.size + bytes.size > PART_BYTES) flush()
                    current.writeUtf8(if (count == 0) "{\"units\":[" else ",")
                    current.write(bytes)
                    count++
                }
            }
        }
        flush()
        return parts
    }

    fun inspect(archive: BackupV2Archive, maximumArchiveBytes: Long): BackupV2Inspection {
        val reader = PartReader(archive, maximumArchiveBytes)
        val manifest = reader.manifest()
        val byKind = manifest.parts.groupBy { it.kind }
        val entries = byKind[BackupV3PartKind.ENTRIES].orEmpty().flatMap { part ->
            reader.decode(part, BackupV3EntryPart.serializer()).entries.also { formatRequire(it.size == part.count) { "Content backup entry index is invalid" } }
        }
        formatRequire(entries.all { it.kind == BackupV2EntryKind.CONTENT_BLOB } && entries.map { it.path }.distinct().size == entries.size) {
            "Content backup entry index is invalid"
        }
        val expectedPaths = LinkedHashSet<String>(entries.size + manifest.parts.size + 1)
        expectedPaths += MANIFEST_PATH
        manifest.parts.mapTo(expectedPaths) { it.path }
        entries.mapTo(expectedPaths) { it.path }
        formatRequire(archive.paths == expectedPaths) { "Content backup contains missing or undeclared entries" }
        entries.forEach { descriptor -> reader.verify(descriptor.path, descriptor.byteSize, descriptor.sha256) }
        val statePart = manifest.parts.first()
        val outline = reader.decode(statePart, BackupV2PortableState.serializer())
        formatRequire(outline.schemaVersion == SHINSOU_CONTENT_BACKUP_SEGMENTED_FORMAT_VERSION) { "Portable backup state is not of format 3" }
        val units = unitsOf(reader, byKind[BackupV3PartKind.UNITS].orEmpty())
        val state = format { outline.copy(publications = outline.publications.map { it.withManifestsFrom(units) }).validate() }
        formatRequire(units.isEmpty()) { "Content backup holds a unit of no publication" }
        val attachments = byKind[BackupV3PartKind.ATTACHMENTS].orEmpty().map { reader.decode(it, BackupV3AttachmentPart.serializer()) }
        val inMemory = format {
            BackupV2ArchiveManifest(
                formatVersion = SHINSOU_CONTENT_BACKUP_SEGMENTED_FORMAT_VERSION,
                createdAtEpochMillis = manifest.createdAtEpochMillis,
                appVersion = manifest.appVersion,
                entries = listOf(stateDescriptor(statePart)) + entries,
                attachments = includedRecords(state, attachments.flatMap { it.included }),
                omittedAttachments = attachments.flatMap { it.omitted },
            )
        }
        return BackupV2Inspection(BackupV2ManifestEnvelope(inMemory, BackupV2ManifestCodec.digest(inMemory)), state)
    }

    /** Reads the parts of a backup of format 3, checking each against its size and checksum and the whole against its limit. */
    private class PartReader(private val archive: BackupV2Archive, private val maximumArchiveBytes: Long) {
        private var total = 0L

        fun manifest(): BackupV3ArchiveManifest {
            val entry = requireNotNull(archive.entry(MANIFEST_PATH))
            formatRequire(entry.byteSize <= MAX_MANIFEST_BYTES) { "Backup manifest is too large" }
            val bytes = entry.readFully()
            add(bytes.size.toLong())
            val envelope = format { BackupV2Json.decodeFromUtf8(BackupV3ManifestEnvelope.serializer(), bytes) }
            val manifest = format { envelope.manifest.validate() }
            formatRequire(envelope.manifestSha256 == digest(manifest)) { "Backup manifest checksum mismatch" }
            return manifest
        }

        fun verify(path: String, byteSize: Long, sha256: String): BackupV2ArchiveEntry {
            val entry = archive.entry(path) ?: throw BackupFormatException("Content backup entry is missing: $path")
            add(entry.byteSize)
            PortableContentBackupV2Service.verifyArchiveEntry(entry, byteSize, sha256)
            return entry
        }

        fun <T> decode(part: BackupV3PartDescriptor, serializer: kotlinx.serialization.KSerializer<T>): T {
            val bytes = verify(part.path, part.byteSize, part.sha256).readFully()
            return format { BackupV2Json.decodeFromUtf8(serializer, bytes) }
        }

        private fun add(bytes: Long) {
            total = checkedAdd(total, bytes)
            formatRequire(total <= maximumArchiveBytes) { "Content backup is too large" }
        }
    }

    /** Every unit of the unit parts, by where it is; a unit twice, or a part of another count than it says, is refused. */
    private fun unitsOf(reader: PartReader, parts: List<BackupV3PartDescriptor>): MutableMap<Triple<PublicationKey, String, UnitKey>, PublicationUnit> {
        val units = HashMap<Triple<PublicationKey, String, UnitKey>, PublicationUnit>()
        parts.forEach { part ->
            val decoded = reader.decode(part, BackupV3UnitPart.serializer()).units
            formatRequire(decoded.size == part.count) { "Content backup unit part is invalid" }
            decoded.forEach { stored ->
                formatRequire(units.put(Triple(stored.publicationKey, stored.acquisitionId, stored.unit.key), stored.unit) == null) {
                    "Content backup holds a unit twice"
                }
            }
        }
        return units
    }

    /** The attachment records of the [keys] the backup says it holds the bodies of, each with the entries of its blob graph. */
    private fun includedRecords(state: BackupV2PortableState, keys: List<String>): List<BackupV2AttachmentRecord> {
        val attachmentsByKey = state.publications.flatMap { publication ->
            publication.acquisitions.flatMap { acquisition ->
                acquisition.units.flatMap { unit ->
                    unit.manifestRevisions.map { ManifestAttachment(ContentManifestOwner(publication.key, acquisition.id, unit.key), it) }
                }
            }
        }.associateBy { it.attachmentKey }
        return keys.map { key ->
            val attachment = attachmentsByKey[key] ?: throw BackupFormatException("Content backup includes an absent attachment")
            BackupV2AttachmentRecord(attachment, attachment.blobs.map(::blobPath))
        }
    }

    private fun stateDescriptor(part: BackupV3PartDescriptor) = BackupV2EntryDescriptor(
        path = PORTABLE_STATE_V3_PATH,
        kind = BackupV2EntryKind.PORTABLE_STATE,
        byteSize = part.byteSize,
        sha256 = part.sha256,
        mediaType = "application/json",
    )

    private fun digest(manifest: BackupV3ArchiveManifest): String = Sha256.hex(encode(BackupV3ArchiveManifest.serializer(), manifest))

    private fun <T> encode(serializer: kotlinx.serialization.KSerializer<T>, value: T): ByteArray =
        BackupV2Json.encodeToUtf8(serializer, value, maximumBytes = MAX_PART_BYTES) { "Backup part is too large" }

    /** A part of a backup that is not what it says (a decoding or a validation failure) is a [BackupFormatException], with what was wrong. */
    private inline fun <T> format(block: () -> T): T = try {
        block()
    } catch (error: IllegalArgumentException) {
        throw error as? BackupFormatException ?: BackupFormatException(error.message ?: "Invalid content backup part", error)
    }

    private inline fun formatRequire(condition: Boolean, message: () -> String) {
        if (!condition) throw BackupFormatException(message())
    }

    private fun <T> List<T>.chunkAt(index: Int): List<T> =
        subList(minOf(size, index * ENTRIES_PER_PART), minOf(size, (index + 1) * ENTRIES_PER_PART))

    private fun partPath(kind: BackupV3PartKind, index: Int): String = prefixOf(kind) + index.toString().padStart(5, '0') + ".json"
}

/** [this] with the manifests of its units taken out of [units] (each unit's outline must be the outline's). */
private fun Publication.withManifestsFrom(units: MutableMap<Triple<PublicationKey, String, UnitKey>, PublicationUnit>): Publication =
    copy(
        acquisitions = acquisitions.map { acquisition ->
            acquisition.copy(
                units = acquisition.units.map { unit ->
                    require(unit.manifestRevisions.isEmpty()) { "A backup outline holds a manifest" }
                    units.remove(Triple(key, acquisition.id, unit.key))?.also { stored ->
                        require(stored.copy(manifestRevisions = emptyList()) == unit) { "A backup unit is not the one of its outline" }
                    } ?: unit
                },
            )
        },
    )

private fun Publication.withoutManifests(): Publication = copy(
    acquisitions = acquisitions.map { acquisition -> acquisition.copy(units = acquisition.units.map { it.copy(manifestRevisions = emptyList()) }) },
)

/** Whether a unit of the state holds a manifest kept in a metadata blob (docs/architecture/0011 section 6.2). */
internal fun BackupV2PortableState.hasExternalMetadata(): Boolean =
    publications.any { publication -> publication.units.any { unit -> unit.manifestRevisions.any { it.hasExternalMetadata } } }

/**
 * Whether a publication of the state has an acquisition with source evidence ([dev.shinsou.kmp.domain.model.Acquisition.sourceEvidence],
 * docs/reports/0013 section 9.G): a field a backup of format 2 of before cannot read (its JSON refuses keys it does not know). Such a state is
 * written as format 3, which an app that reads only format 2 refuses by its container instead of failing on the field.
 */
internal fun BackupV2PortableState.hasSourceEvidence(): Boolean =
    publications.any { publication ->
        publication.acquisitions.any { it.sourceEvidence != null || dev.shinsou.kmp.content.acquisition.splitPlanJsonCarriesTitleHint(it.splitPlanJson) }
    }

private fun prefixOf(kind: BackupV3PartKind): String = when (kind) {
    BackupV3PartKind.PORTABLE_STATE -> PORTABLE_STATE_V3_PATH
    BackupV3PartKind.UNITS -> "metadata/units/"
    BackupV3PartKind.ENTRIES -> "index/entries-"
    BackupV3PartKind.ATTACHMENTS -> "index/attachments-"
}

internal const val PORTABLE_STATE_V3_PATH = "metadata/portable-state-v3.json"

/** The most entries a backup of format 3 may have (each body is one): ten books of 100,000. */
internal const val MAX_SEGMENTED_ARCHIVE_ENTRIES = 1_000_000

/** What one part of units is written up to (one unit larger than this is a part of its own); every part is at most [MAX_PART_BYTES]. */
private const val PART_BYTES = 8L * 1024 * 1024
private const val MAX_PART_BYTES = 64L * 1024 * 1024
private const val ENTRIES_PER_PART = 20_000
private const val MAX_PARTS = 10_000
private val SHA256_HEX = Regex("[0-9a-f]{64}")
