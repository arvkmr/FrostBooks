package com.krossreg.frostbooksplayer.ui.adapters

import androidx.recyclerview.widget.RecyclerView
import com.krossreg.frostbooksplayer.core.CoverRef
import com.krossreg.frostbooksplayer.core.db.CollectionEntity
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class AudioRecyclerAdapterTest {

    @Test
    fun `derived covers rebind already visible collection-only rows`() {
        val adapter = AudioRecyclerAdapter().apply {
            setViewType(AudioRecyclerAdapter.ViewType.COLLECTIONS_ONLY)
            setCollections(
                listOf(
                    CollectionEntity(
                        id = 7L,
                        name = "Shelf",
                        path = "collection://shelf",
                    ),
                ),
                sync = true,
            )
        }
        var update: Triple<Int, Int, Any?>? = null
        adapter.registerAdapterDataObserver(object : RecyclerView.AdapterDataObserver() {
            override fun onItemRangeChanged(positionStart: Int, itemCount: Int, payload: Any?) {
                update = Triple(positionStart, itemCount, payload)
            }
        })

        adapter.setCollectionGridCovers(
            mapOf(7L to listOf(CoverRef.Path("/covers/book.jpg"))),
        )

        assertEquals(
            Triple(0, 1, AudioRecyclerAdapter.PAYLOAD_COLLECTION_COVERS),
            update,
        )
    }
}
