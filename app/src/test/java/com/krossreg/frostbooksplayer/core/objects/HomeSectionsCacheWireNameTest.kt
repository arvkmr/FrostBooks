package com.krossreg.frostbooksplayer.core.objects

import com.google.gson.Gson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The home-screen cache is written by one build of the app and read by the next, so its
 * JSON keys are a compatibility surface even though nothing external consumes them.
 *
 * Left unannotated, R8 renames the properties, each release writes the cache under a
 * different set of obfuscated keys, and the home screen loses its instant cold-start
 * display on every update -- or, when a rename collides with another field of the same
 * type, restores the wrong section into it. These assertions pin the names.
 */
class HomeSectionsCacheWireNameTest {
    private val gson = Gson()

    private fun sectionItem(name: String) = SectionItemCache(
        displayId = "book:7",
        name = name,
        author = "Ursula K. Le Guin",
        narrator = "Harlan Ellison",
        addedOn = 1_700_000_000_000L,
        lastActivity = 1_700_000_900_000L,
        isFinished = false,
        audioBookId = 7L,
        coverPath = "/data/user/0/app/files/square_covers/audiobook_7_3.jpg",
        progressPercent = 42,
    )

    @Test
    fun serializedCacheUsesStablePropertyNames() {
        val json = gson.toJson(
            HomeSectionsCache(
                recentlyAdded = listOf(sectionItem("A Wizard of Earthsea")),
                started = emptyList(),
                collections = listOf(
                    CollectionCache(
                        id = 3L,
                        name = "Earthsea",
                        bookCount = 6,
                        path = "primary:Books/Earthsea",
                        parentCollectionId = null,
                        gridCoverPaths = listOf("/covers/a.jpg"),
                    ),
                ),
                authors = listOf(
                    AuthorCache(
                        name = "Ursula K. Le Guin",
                        bookCount = 6,
                        path = "author:Ursula K. Le Guin",
                        gridCoverPaths = listOf("/covers/a.jpg"),
                    ),
                ),
                finished = emptyList(),
                mostRecent = sectionItem("The Left Hand of Darkness"),
                collectionCovers = mapOf(3L to listOf("/covers/a.jpg")),
            ),
        )

        listOf(
            "recentlyAdded", "started", "collections", "authors", "finished",
            "mostRecent", "collectionCovers", "schemaVersion",
            "displayId", "name", "author", "narrator", "addedOn", "lastActivity",
            "isFinished", "audioBookId", "coverPath", "progressPercent",
            "id", "bookCount", "path", "gridCoverPaths",
        ).forEach { key ->
            assertTrue("Cache JSON lost the \"$key\" key", json.contains("\"$key\":"))
        }
    }

    @Test
    fun cacheWrittenByAnEarlierBuildStillRestores() {
        val onDisk = """
            {"recentlyAdded":[{"displayId":"book:7","name":"A Wizard of Earthsea",
              "author":"Ursula K. Le Guin","narrator":"","addedOn":1700000000000,
              "lastActivity":1700000900000,"isFinished":false,"audioBookId":7,
              "ebookId":-1,"coverPath":"/covers/a.jpg","progressPercent":42}],
             "started":[],"collections":[{"id":3,"name":"Earthsea","bookCount":6,
              "path":"primary:Books/Earthsea","gridCoverPaths":["/covers/a.jpg"]}],
             "authors":[{"name":"Ursula K. Le Guin","bookCount":6,
              "path":"author:Ursula K. Le Guin","gridCoverPaths":[]}],
             "finished":[],"mostRecent":null,
             "collectionCovers":{"3":["/covers/a.jpg"]},"schemaVersion":1}
        """.trimIndent()

        val cache = gson.fromJson(onDisk, HomeSectionsCache::class.java)

        assertEquals(1, cache.recentlyAdded.size)
        assertEquals("A Wizard of Earthsea", cache.recentlyAdded.single().name)
        assertEquals(7L, cache.recentlyAdded.single().audioBookId)
        assertEquals(42, cache.recentlyAdded.single().progressPercent)
        assertEquals("Earthsea", cache.collections.single().name)
        assertEquals(6, cache.authors.single().bookCount)
        assertEquals(listOf("/covers/a.jpg"), cache.collectionCovers[3L])
        assertEquals(1, cache.schemaVersion)

        // And it survives the conversion the home screen actually performs on it.
        val restored = cache.toHomeState()
        assertEquals(1, restored.sections.recentlyAdded.size)
        assertEquals(1, restored.collectionCovers[3L]?.size)
    }
}
