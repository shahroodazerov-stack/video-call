package com.aether.core.database.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.aether.core.common.id.Ulid
import com.aether.core.database.entity.HandledEnvelopeEntity
import java.time.Instant

@Dao
interface HandledEnvelopeDao {
    @Query("SELECT id FROM handled_envelopes WHERE id IN (:ids)")
    suspend fun handledAmong(ids: List<Ulid>): List<Ulid>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun record(envelopes: List<HandledEnvelopeEntity>)

    @Query("DELETE FROM handled_envelopes WHERE handled_at < :before")
    suspend fun prune(before: Instant): Int
}
