package com.krossreg.frostbooksplayer.core

import com.krossreg.frostbooksplayer.core.objects.CollectionCovers
import org.junit.Assert.*
import org.junit.Test

class CollectionCoversTest {

    private fun cover(tag: Int): CoverRef = CoverRef.Bytes(byteArrayOf(tag.toByte(), tag.toByte(), tag.toByte()))

    @Test
    fun `gathers direct book covers`() {
        val result = CollectionCovers.gather(
            bookCovers = listOf(1L to cover(1), 1L to cover(2)),
            collections = listOf(1L to null)
        )
        assertEquals(2, result[1L]!!.size)
    }

    @Test
    fun `caps at the limit`() {
        val result = CollectionCovers.gather(
            bookCovers = (1..10).map { 1L to cover(it) },
            collections = listOf(1L to null),
            limit = 4
        )
        assertEquals(4, result[1L]!!.size)
    }

    @Test
    fun `dedupes identical covers`() {
        val result = CollectionCovers.gather(
            bookCovers = listOf(1L to cover(7), 1L to cover(7), 1L to cover(8)),
            collections = listOf(1L to null)
        )
        assertEquals(2, result[1L]!!.size)
    }

    @Test
    fun `parent pulls covers from descendant sub-collections`() {
        // parent(1) has no direct books; child(2) and grandchild(3) do.
        val result = CollectionCovers.gather(
            bookCovers = listOf(2L to cover(1), 3L to cover(2)),
            collections = listOf(1L to null, 2L to 1L, 3L to 2L)
        )
        assertEquals(2, result[1L]!!.size) // own (none) + child + grandchild
        assertEquals(2, result[2L]!!.size) // own + grandchild
        assertEquals(1, result[3L]!!.size) // own only
    }

    @Test
    fun `ignores blank and null covers`() {
        val result = CollectionCovers.gather(
            // CoverRef.of(emptyBytes, null) == null, so only cover(5) survives.
            bookCovers = listOf(1L to null, 1L to CoverRef.of(ByteArray(0), null), 1L to cover(5)),
            collections = listOf(1L to null)
        )
        assertEquals(1, result[1L]!!.size)
    }

    @Test
    fun `collection with no books yields empty list`() {
        val result = CollectionCovers.gather(
            bookCovers = emptyList(),
            collections = listOf(1L to null)
        )
        assertEquals(emptyList<ByteArray>(), result[1L])
    }

    @Test
    fun `tolerates cyclic parent references`() {
        // 1 -> 2 -> 1 (malformed). Should not stack-overflow.
        val result = CollectionCovers.gather(
            bookCovers = listOf(2L to cover(1)),
            collections = listOf(1L to 2L, 2L to 1L)
        )
        assertNotNull(result[1L])
        assertNotNull(result[2L])
    }
}
