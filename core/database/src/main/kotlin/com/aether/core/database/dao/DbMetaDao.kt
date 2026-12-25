package com.aether.core.database.dao

import androidx.room.Dao
import androidx.room.Query
import androidx.room.Upsert
import com.aether.core.database.entity.DbMetaEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface DbMetaDao {
    @Upsert
    suspend fun put(entry: DbMetaEntity)

    @Query("SELECT * FROM db_meta WHERE `key` = :key")
    suspend fun get(key: String): DbMetaEntity?

    @Query("DELETE FROM db_meta WHERE `key` = :key")
    suspend fun delete(key: String)

    @Query("SELECT value FROM db_meta WHERE `key` = :key")
    fun observeValue(key: String): Flow<String?>
}
