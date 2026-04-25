package com.krossreg.frostbooksplayer.core.db

import androidx.room.*
import kotlinx.coroutines.flow.Flow

@Dao
interface EbookDao {
    @Query("SELECT * FROM ebooks ORDER BY addedOn DESC")
    fun getAllEbooks(): Flow<List<EbookEntity>>

    @Query("SELECT * FROM ebooks WHERE collectionId = :collectionId")
    fun getEbooksByCollection(collectionId: Long): Flow<List<EbookEntity>>

    @Query("SELECT * FROM ebooks WHERE collectionId IS NULL")
    fun getRootEbooks(): Flow<List<EbookEntity>>

    @Query("SELECT * FROM ebooks WHERE path = :path LIMIT 1")
    suspend fun getEbookByPath(path: String): EbookEntity?

    @Query("SELECT * FROM ebooks WHERE id = :id LIMIT 1")
    suspend fun getEbookById(id: Int): EbookEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertEbook(ebook: EbookEntity): Long

    @Update
    suspend fun updateEbook(ebook: EbookEntity)

    @Delete
    suspend fun deleteEbook(ebook: EbookEntity)
    
    @Query("DELETE FROM ebooks")
    suspend fun deleteAllEbooks()
}
