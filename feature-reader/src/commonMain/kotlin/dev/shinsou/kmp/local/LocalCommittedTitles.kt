package dev.shinsou.kmp.local

import dev.shinsou.kmp.content.ContentFoundationRuntime
import dev.shinsou.kmp.domain.model.Publication
import dev.shinsou.kmp.domain.model.PublicationKey
import dev.shinsou.kmp.domain.model.UnitKey

/**
 * A committed title as an import reuses it: what its library rows describe, and the id of the manifest of each unit
 * whose body was found readable.
 */
internal class CommittedTitle(val content: LocalTypedImport, val verified: Map<UnitKey, String>)

/**
 * Finds the committed titles an import can reuse and checks them again at commit, a unit at a time
 * (docs/architecture/0011 stage S4): a book of thousands of chapters is never decoded whole, as [ContentFoundationRuntime.publications]
 * `find` does, only its outline and one unit's row at once.
 */
internal class LocalCommittedTitles(
    private val foundation: ContentFoundationRuntime,
    private val bodies: LocalPublicationBodies,
) {
    /**
     * The committed title of [key] an import can reuse instead of staging its file again; null when there is none, and
     * when it is a local title left without the body of any of its units, which the import then gives back.
     */
    fun find(key: PublicationKey): CommittedTitle? {
        val outline = foundation.publications.findOutline(key)
        val verified = outline?.let(::readableManifests)
        return if (outline == null || verified == null) {
            null
        } else {
            CommittedTitle(
                outline.toLocalTypedImport { unit -> foundation.publications.readUnit(outline, unit.key)?.latestManifest },
                verified,
            )
        }
    }

    /** The manifest id of each unit of [outline] whose body is readable; null when a unit's is not. */
    private fun readableManifests(outline: Publication): Map<UnitKey, String>? {
        val acquisition = outline.acquisitions.singleOrNull() ?: return emptyMap()
        val verified = HashMap<UnitKey, String>()
        val allReadable = acquisition.units.all { unit ->
            val read = foundation.publications.readUnit(outline, unit.key)
            val readable = read != null && bodies.isReadable(acquisition, read)
            if (readable) read.latestManifest?.let { verified[unit.key] = it.manifestId }
            readable
        }
        return verified.takeIf { allReadable }
    }

    /**
     * Whether every unit [content] names still has its body attached, as the store records it, and is the manifest whose
     * bodies were found readable ([verified]) when there was one. Runs under the repository lock.
     */
    fun isAttached(content: LocalTypedImport, verified: Map<UnitKey, String>): Boolean {
        val references = content.references()
        val outline = references?.let { foundation.publications.findOutline(it.first().publicationKey) }
        return references != null && outline != null && references.all { reference ->
            outline.unitOf(reference)?.let { (acquisition, outlined) ->
                foundation.publications.readUnit(outline, outlined.key)?.let { unit ->
                    val expected = verified[reference.unitKey]
                    (expected == null || unit.latestManifest?.manifestId == expected) && bodies.isAttached(outline, acquisition, unit)
                }
            } == true
        }
    }
}
