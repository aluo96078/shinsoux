package dev.shinsou.kmp.sync.v3

import dev.shinsou.kmp.data.AppSnapshot
import dev.shinsou.kmp.domain.model.Category
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

/**
 * The record keys of the local categories, for one promotion of [snapshot]. A category that has none yet takes the account's category of
 * the same name, as the projection does ([SyncApplier]): names are unique on a device, so the two are one category. Only when the account
 * has none is a new key made, and only when the account was read to its end ([accountListed]): what was not read may hold it, and a key
 * made too early is a second category of that name on every device.
 */
@OptIn(ExperimentalUuidApi::class)
internal class CategoryKeys(
    private val store: SyncV3Store,
    private val snapshot: AppSnapshot,
    private val accountListed: Boolean,
) {
    /** The account's live categories by name; read once, whether one is still free is asked when it is about to be taken. */
    private val accountByName: Map<String, List<String>> by lazy {
        store.liveRecords(SyncKinds.CATEGORY).filter { it.key != DEFAULT_KEY }
            .mapNotNull { record -> (record.state.fields["name"]?.value as? JsonPrimitive)?.contentOrNull?.let { CategoryRemap.norm(it) to record.key } }
            .groupBy({ it.first }, { it.second })
    }

    /** The key of the category [localId] (bound to it from now on), or null when it has to wait for the rest of the account. */
    fun keyOf(localId: Long): String? = when {
        localId == Category.Default.id -> DEFAULT_KEY
        else -> store.categoryUuid(localId) ?: (accountKeyFor(localId) ?: newKey())?.also { store.bindCategory(localId, it) }
    }

    private fun newKey(): String? = if (accountListed) Uuid.random().toString() else null

    private fun accountKeyFor(localId: Long): String? {
        val name = snapshot.categories.firstOrNull { it.id == localId }?.name?.takeIf { localId !in store.noAdoptCategories() }
        return accountByName[name?.let(CategoryRemap::norm)]?.firstOrNull { key ->
            store.categoryLocalId(key) == null && store.loadRecord(SyncKinds.CATEGORY, key)?.state?.isLive == true
        }
    }

    private companion object {
        const val DEFAULT_KEY = "default"
    }
}
