package com.krossreg.frostbooksplayer.core.objects

import com.krossreg.frostbooksplayer.core.CoverRef

/**
 * Pure, Android-free gathering of book covers per collection, for rendering a
 * collection tile as a cover grid (mirrors what [AuthorGrouping] enables for authors).
 *
 * A collection's covers are drawn from the books it holds directly plus everything in
 * its descendant sub-collections, so a top-level "Author → Series → Book" collection
 * still gets covers even when it has no direct books. Up to [DEFAULT_LIMIT] distinct
 * covers are returned per collection.
 */
object CollectionCovers {

    const val DEFAULT_LIMIT = 4

    /**
     * @param bookCovers  one (collectionId, cover) pair per book. Null entries are ignored.
     * @param collections one (id, parentId) pair per collection, describing the tree.
     * @return collectionId -> up to [limit] distinct covers (in book order, parents before children).
     */
    fun gather(
        bookCovers: List<Pair<Long?, CoverRef?>>,
        collections: List<Pair<Long, Long?>>,
        limit: Int = DEFAULT_LIMIT
    ): Map<Long, List<CoverRef>> {
        if (limit <= 0) return emptyMap()

        val directCovers = HashMap<Long, MutableList<CoverRef>>()
        for ((collectionId, cover) in bookCovers) {
            if (collectionId == null || cover == null) continue
            directCovers.getOrPut(collectionId) { mutableListOf() }.add(cover)
        }

        val childrenOf = HashMap<Long, MutableList<Long>>()
        val ids = ArrayList<Long>(collections.size)
        for ((id, parent) in collections) {
            ids.add(id)
            if (parent != null) childrenOf.getOrPut(parent) { mutableListOf() }.add(id)
        }

        val memo = HashMap<Long, List<CoverRef>>()
        val visiting = HashSet<Long>()

        fun gatherFor(id: Long): List<CoverRef> {
            memo[id]?.let { return it }
            if (!visiting.add(id)) return emptyList() // guard against malformed cycles
            val seen = HashSet<String>()
            val result = ArrayList<CoverRef>(limit)
            fun tryAdd(cover: CoverRef) {
                if (result.size < limit && seen.add(cover.key)) result.add(cover)
            }
            directCovers[id]?.forEach { tryAdd(it) }
            if (result.size < limit) {
                childrenOf[id]?.forEach { child ->
                    if (result.size < limit) gatherFor(child).forEach { tryAdd(it) }
                }
            }
            visiting.remove(id)
            return result.also { memo[id] = it }
        }

        val out = HashMap<Long, List<CoverRef>>(ids.size)
        for (id in ids) out[id] = gatherFor(id)
        return out
    }
}
