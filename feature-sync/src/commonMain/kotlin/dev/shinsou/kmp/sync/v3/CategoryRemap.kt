package dev.shinsou.kmp.sync.v3

import dev.shinsou.kmp.domain.model.Category

/**
 * What a whole replacement of the library (a restored backup, an import, a reset) did to the custom categories, worked out
 * from the categories before and after it and from which uuids the sync holds for the ids before (docs/architecture/0017
 * section 9.18). Pure: the same inputs, the same plan, so it can be run again over any two snapshots.
 *
 * A category is the same entity only when its id and its name (trimmed, any case) both are: an id alone says nothing after a
 * replacement, and calling two different entities one would push the rename of one under the uuid of the other, while
 * calling one entity two only costs the account a remove and an add that settles to the same thing.
 */
internal class CategoryRemap(
    /** Same id, same name: edited field by field as an ordinary edit is. */
    val same: List<Pair<Category, Category>>,
    /** Another id, the only category of that name before and the only one after: the uuid goes with the name. */
    val moves: List<Pair<Category, Category>>,
    /** Before and not after: removed from the account, when it was bound and the account still holds it. */
    val removed: List<Category>,
    /** After and not before: new on the account, under a uuid made when it is promoted. */
    val added: List<Category>,
) {
    /** Every id whose meaning changed: a title linked to one of them has a different set of categories now. */
    val affectedIds: Set<Long>
        get() = buildSet {
            moves.forEach { (before, after) -> add(before.id); add(after.id) }
            removed.forEach { add(it.id) }
            added.forEach { add(it.id) }
        }

    companion object {
        fun norm(name: String): String = name.trim().lowercase()

        /** [dropped] are the uuids the account is known not to hold any more (the prune journal): they are neither moved nor removed. */
        fun plan(before: List<Category>, after: List<Category>, uuidOf: (Long) -> String?, dropped: Set<String>): CategoryRemap {
            val custom = { c: Category -> c.id != Category.Default.id }
            val prev = before.filter(custom)
            val next = after.filter(custom)
            val same = prev.mapNotNull { p -> next.firstOrNull { it.id == p.id && norm(it.name) == norm(p.name) }?.let { p to it } }
            val sameIds = same.map { it.first.id }.toSet()
            val restPrev = prev.filter { it.id !in sameIds }
            val restNext = next.filter { it.id !in sameIds }
            val moves = restPrev.mapNotNull { p ->
                val named = norm(p.name)
                val target = restNext.singleOrNull { norm(it.name) == named }
                val unique = restPrev.count { norm(it.name) == named } == 1
                val held = uuidOf(p.id)?.let { it !in dropped } ?: true
                if (target != null && unique && held) p to target else null
            }
            val movedFrom = moves.map { it.first.id }.toSet()
            val movedTo = moves.map { it.second.id }.toSet()
            return CategoryRemap(
                same = same,
                moves = moves,
                removed = restPrev.filter { it.id !in movedFrom },
                added = restNext.filter { it.id !in movedTo },
            )
        }
    }
}
