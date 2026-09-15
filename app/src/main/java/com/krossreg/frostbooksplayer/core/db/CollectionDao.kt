package com.krossreg.frostbooksplayer.core.db

import androidx.lifecycle.LiveData
import androidx.room.*
import kotlinx.coroutines.flow.Flow

@Entity(tableName = "collections", indices = [Index("parentCollectionId")])
data class CollectionEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String,
    val path: String,
    val bookCount: Int = 0,
    val parentCollectionId: Long? = null,
    val coverArt: ByteArray? = null,
    val isUserCreated: Boolean = false
) {
    /**
     * Transient (not persisted) cover references used by home-section cache models.
     * Kept as an @Ignore body property so Room uses the primary constructor unchanged.
     */
    @Ignore
    var gridCovers: List<com.krossreg.frostbooksplayer.core.CoverRef> = emptyList()
}

@Entity(tableName = "auto_collection_suppressions")
data class AutoCollectionSuppressionEntity(
    @PrimaryKey val path: String,
    val suppressedAt: Long = System.currentTimeMillis()
)

@Dao
interface CollectionDao {
    suspend fun insert(collection: CollectionEntity): Long =
        insertUnchecked(collection.copy(coverArt = null))

    /** Room binding; regular production writes must use [insert]. */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertUnchecked(collection: CollectionEntity): Long

    @Transaction
    suspend fun moveCollectionContents(fromId: Long, toId: Long) {
        moveAudiobooks(fromId, toId)
        moveEbooks(fromId, toId)
        moveChildCollections(fromId, toId)
    }

    @Query("UPDATE audiobooks SET collectionId = :toId WHERE collectionId = :fromId")
    suspend fun moveAudiobooks(fromId: Long, toId: Long)

    @Query("UPDATE ebooks SET collectionId = :toId WHERE collectionId = :fromId")
    suspend fun moveEbooks(fromId: Long, toId: Long)

    @Query("UPDATE collections SET parentCollectionId = :toId WHERE parentCollectionId = :fromId")
    suspend fun moveChildCollections(fromId: Long, toId: Long)

    @Delete
    suspend fun delete(collection: CollectionEntity)

    @Query("SELECT $COLLECTION_LIBRARY_COLUMNS FROM collections WHERE parentCollectionId IS NULL ORDER BY name ASC")
    fun getRootCollections(): LiveData<List<CollectionEntity>>

    @Query("SELECT $COLLECTION_LIBRARY_COLUMNS FROM collections WHERE parentCollectionId IS NULL ORDER BY name ASC")
    fun getRootCollectionsFlow(): Flow<List<CollectionEntity>>

    @Query("SELECT $COLLECTION_LIBRARY_COLUMNS FROM collections WHERE parentCollectionId IS NULL ORDER BY name ASC")
    suspend fun getRootCollectionsSync(): List<CollectionEntity>

    @Query("SELECT $COLLECTION_LIBRARY_COLUMNS FROM collections WHERE parentCollectionId = :parentCollectionId ORDER BY name ASC")
    fun getCollectionsInCollection(parentCollectionId: Long): LiveData<List<CollectionEntity>>

    @Query("SELECT * FROM collections WHERE id = :collectionId")
    suspend fun getCollectionById(collectionId: Long): CollectionEntity?

    @Query("SELECT $COLLECTION_LIBRARY_COLUMNS FROM collections ORDER BY name ASC")
    fun getAllCollections(): LiveData<List<CollectionEntity>>

    @Query("SELECT $COLLECTION_LIBRARY_COLUMNS FROM collections ORDER BY name ASC")
    suspend fun getAllCollectionsSync(): List<CollectionEntity>

    @Query("SELECT * FROM collections WHERE path = :path")
    suspend fun getCollectionByPath(path: String): CollectionEntity?

    suspend fun update(collection: CollectionEntity) {
        updateUnchecked(collection.copy(coverArt = null))
    }

    /** Room binding; regular production writes must use [update]. */
    @Update
    suspend fun updateUnchecked(collection: CollectionEntity)

    /**
     * Adjust a collection total without first reading the row. The scanner uses this
     * as each book is imported so visible totals do not wait for final reconciliation.
     */
    @Query("UPDATE collections SET bookCount = MAX(0, bookCount + :delta) WHERE id = :collectionId")
    suspend fun adjustBookCount(collectionId: Long, delta: Int)

    /** Legacy collection covers duplicate book cover files and are derived at render time. */
    @Query("UPDATE collections SET coverArt = NULL WHERE coverArt IS NOT NULL")
    suspend fun clearDerivedCoverArt(): Int

    @Query("DELETE FROM collections WHERE path = :path")
    suspend fun deleteCollectionByPath(path: String)

    @Query("DELETE FROM collections")
    suspend fun deleteAllCollections()

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertSuppression(suppression: AutoCollectionSuppressionEntity)

    @Query("SELECT EXISTS(SELECT 1 FROM auto_collection_suppressions WHERE path = :path)")
    suspend fun isAutoCollectionSuppressed(path: String): Boolean

    @Query("DELETE FROM auto_collection_suppressions WHERE path = :path")
    suspend fun deleteSuppression(path: String)

    @Query("DELETE FROM auto_collection_suppressions")
    suspend fun deleteAllSuppressions()

    // Get all sub-collection IDs for a given collection (recursive)
    @Query("""
        WITH RECURSIVE sub_collections AS (
            SELECT id FROM collections WHERE id = :collectionId
            UNION
            SELECT c.id FROM collections c
            INNER JOIN sub_collections sc ON c.parentCollectionId = sc.id
        )
        SELECT id FROM sub_collections
    """)
    suspend fun getAllSubCollectionIds(collectionId: Long): List<Long>
}

/** Never materialize legacy cover BLOBs in collection-sized queries. */
private const val COLLECTION_LIBRARY_COLUMNS =
    "id, name, path, bookCount, parentCollectionId, NULL AS coverArt, isUserCreated"
