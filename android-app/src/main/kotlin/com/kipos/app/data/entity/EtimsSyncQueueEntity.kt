package com.kipos.app.data.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey
import com.kipos.shared.model.QueueStatus

@Entity(
    tableName = "etims_sync_queue",
    foreignKeys = [
        ForeignKey(
            entity = SaleEntity::class,
            parentColumns = ["sale_id"],
            childColumns = ["sale_id"],
            onDelete = ForeignKey.RESTRICT,
        ),
    ],
    indices = [
        Index(value = ["sale_id"], unique = true, name = "idx_sync_queue_sale_id"),
        Index(value = ["queue_status", "next_retry_at"], name = "idx_sync_queue_status_retry"),
    ],
)
data class EtimsSyncQueueEntity(
    @PrimaryKey
    @ColumnInfo(name = "queue_id")
    val queueId: String,
    @ColumnInfo(name = "sale_id")
    val saleId: String,
    @ColumnInfo(name = "queue_status")
    val queueStatus: String = QueueStatus.PENDING.name,
    @ColumnInfo(name = "attempt_count")
    val attemptCount: Int = 0,
    @ColumnInfo(name = "next_retry_at")
    val nextRetryAt: String? = null,
    @ColumnInfo(name = "synced_at")
    val syncedAt: String? = null,
    @ColumnInfo(name = "last_error_code")
    val lastErrorCode: String? = null,
    @ColumnInfo(name = "last_error_message")
    val lastErrorMessage: String? = null,
    @ColumnInfo(name = "created_at")
    val createdAt: String,
    @ColumnInfo(name = "updated_at")
    val updatedAt: String,
)
