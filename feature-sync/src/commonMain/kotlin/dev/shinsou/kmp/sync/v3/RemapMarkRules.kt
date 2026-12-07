package dev.shinsou.kmp.sync.v3

/**
 * What a mark that was written to the journal of a replacement has to look like (docs/architecture/0017 section 9.26): the same shapes the
 * diff writes and [SyncPromoter] reads, so that nothing the promoter would have to guess at is ever stored. Anything else is damage.
 */
internal object RemapMarkRules {
    private val deleted = DirtyEntry.DELETED_FIELD

    fun valid(mark: DirtyEntry): Boolean {
        val fields = fieldsOf(mark.kind) ?: return false
        return mark.field in fields && validRef(mark) && validDeleted(mark) &&
            (mark.clock.isEmpty() || runCatching { SyncClock.parse(mark.clock) }.isSuccess)
    }

    /** The fields a kind has marks for. */
    private fun fieldsOf(kind: String): Set<String>? = when (kind) {
        SyncKinds.LIBRARY -> setOf(deleted, "addedAt", "categoryIds")
        SyncKinds.UNIT -> setOf("read", "bookmarked", "lastPageIndex")
        SyncKinds.HISTORY -> setOf(deleted, "lastReadAt", "unitRemoteId")
        SyncKinds.PROGRESS -> setOf(deleted, "unitRemoteId", "locator", "progression")
        SyncKinds.CATEGORY -> setOf(deleted, "name", "order", "flags")
        SyncKinds.REPOSITORY -> SyncDiff.REPOSITORY_FIELDS.toSet() + deleted
        SyncKinds.SETTING -> setOf(SyncDiff.SETTING_FIELD)
        SyncKinds.PACKAGE -> SyncV3Service.PACKAGE_FIELDS.toSet()
        else -> null
    }

    /** `k:` + a local id (a category), `m:` (a title, its history, its progress), `c:` (a chapter); a removal adds `#` and the record key. */
    private fun validRef(mark: DirtyEntry): Boolean {
        val ref = mark.ref
        val body = ref.drop(2)
        return when (mark.kind) {
            SyncKinds.SETTING -> ref.startsWith("s:") && body.isNotBlank()
            SyncKinds.PACKAGE -> ref.startsWith("p:") && SyncV3Service.PACKAGE_KEY.matches(body)
            SyncKinds.REPOSITORY -> ref.startsWith("r:") && body.isNotBlank()
            else -> ref.startsWith(prefixOf(mark.kind)) && validLocalId(body)
        }
    }

    private fun prefixOf(kind: String): String = when (kind) {
        SyncKinds.CATEGORY -> "k:"
        SyncKinds.UNIT -> "c:"
        else -> "m:"
    }

    /**
     * Only a ref made of a local number takes a `#`: `k:3#uuid` (a category removal) or `m:7#key` (a title removal), as [removedRef] writes
     * them. In the ref of a repository (`r:` + a URL, which may have a fragment) and of a setting or a package it is part of the text.
     */
    private fun carriesRemoval(kind: String): Boolean = kind != SyncKinds.REPOSITORY && kind != SyncKinds.SETTING && kind != SyncKinds.PACKAGE

    private fun validLocalId(body: String): Boolean {
        val id = body.substringBefore(REMOVED_REF_SEPARATOR).toLongOrNull()
        val key = if (REMOVED_REF_SEPARATOR in body) body.substringAfter(REMOVED_REF_SEPARATOR) else "x"
        return id != null && key.isNotBlank()
    }

    /** The register of a removal says `true` or `false`; one that names the record it removes (`#`) must be a `true` that carries that key. */
    private fun validDeleted(mark: DirtyEntry): Boolean {
        val removal = carriesRemoval(mark.kind) && REMOVED_REF_SEPARATOR in mark.ref
        return when {
            mark.field == deleted -> mark.aux in setOf("true", "false") && (!removal || (mark.aux == "true" && mark.tombKey == mark.ref.substringAfter(REMOVED_REF_SEPARATOR)))
            else -> !removal
        }
    }

    /** The local category id a mark of the `category` kind is about, if it is one. */
    fun categoryId(mark: DirtyEntry): Long? =
        mark.ref.takeIf { mark.kind == SyncKinds.CATEGORY && it.startsWith("k:") }?.drop(2)?.substringBefore(REMOVED_REF_SEPARATOR)?.toLongOrNull()
}
