package com.aether.core.database.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import com.aether.core.common.id.Ulid
import java.time.Instant

/**
 * An envelope this device has dealt with, recorded in the same transaction as its effects. The relay delivers again
 * whatever it has no acknowledgement for, and a ratchet message decrypts only once: without this record a repeated
 * envelope could not be told from one that is unreadable. Kept for a while, then pruned.
 */
@Entity(tableName = "handled_envelopes", indices = [Index(value = ["handled_at"])])
data class HandledEnvelopeEntity(
    @PrimaryKey @ColumnInfo(name = "id") val id: Ulid,
    @ColumnInfo(name = "handled_at") val handledAt: Instant,
)
