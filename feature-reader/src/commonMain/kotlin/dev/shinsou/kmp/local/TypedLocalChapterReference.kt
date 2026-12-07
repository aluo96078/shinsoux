package dev.shinsou.kmp.local

import dev.shinsou.kmp.domain.model.PublicationKey
import dev.shinsou.kmp.domain.model.TYPED_LOCAL_URL_PREFIX
import dev.shinsou.kmp.domain.model.UnitKey
import dev.shinsou.kmp.domain.model.encodeTypedLocalChapterUrl

/** The chapter URL of one unit of a local publication, parsed: which publication, acquisition and unit it names. */
internal data class TypedLocalChapterReference(
    val publicationKey: PublicationKey,
    val acquisitionId: String,
    val unitKey: UnitKey,
) {
    fun encode(): String = encodeTypedLocalChapterUrl(publicationKey, acquisitionId, unitKey)

    companion object {
        fun parse(value: String): TypedLocalChapterReference? {
            val parts = value.takeIf { it.startsWith(TYPED_LOCAL_URL_PREFIX) }
                ?.removePrefix(TYPED_LOCAL_URL_PREFIX)?.split('/')
            // A parse probe: a reference that does not validate answers null.
            return parts?.takeIf { it.size == 3 }?.let {
                runCatching {
                    val publication = PublicationKey(it[0])
                    TypedLocalChapterReference(
                        publicationKey = publication,
                        acquisitionId = it[1].also { id -> require(PublicationKey.isPortableUuid(id)) },
                        unitKey = UnitKey(publication, it[2]),
                    )
                }.getOrNull()
            }
        }
    }
}
