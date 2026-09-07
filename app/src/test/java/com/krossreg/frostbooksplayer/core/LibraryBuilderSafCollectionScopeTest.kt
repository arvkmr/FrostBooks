package com.krossreg.frostbooksplayer.core

import com.krossreg.frostbooksplayer.core.db.CollectionEntity
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LibraryBuilderSafCollectionScopeTest {

    @Test
    fun `SAF reconciliation only owns collections inside the scanned tree`() {
        val root = "content://provider/tree/Audiobooks"

        assertTrue(collection("$root/children/fantasy").belongsToScannedTree(root))
        assertFalse(collection("user_collection://42").belongsToScannedTree(root))
        assertFalse(
            collection("audiobookshelf-group://profile/library/collection/favorites")
                .belongsToScannedTree(root),
        )
    }

    private fun collection(path: String) = CollectionEntity(
        name = "Collection",
        path = path,
    )
}
