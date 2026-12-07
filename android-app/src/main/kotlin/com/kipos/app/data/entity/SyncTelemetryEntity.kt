package com.kipos.app.data.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "sync_telemetry",
    indices = [
        Index(value = ["uploaded_at", "created_at"], name = "idx_sync_telemetry_uploaded"),
    ],
)
data class SyncTelemetryEntity(
    @PrimaryKey
    @ColumnInfo(name = "event_id")
    val eventId: String,
    @ColumnInfo(name = "event_type")
    val eventType: String,
    @ColumnInfo(name = "severity")
    val severity: String,
    @ColumnInfo(name = "payload_json")
    val payloadJson: String,
    @ColumnInfo(name = "created_at")
    val createdAt: String,
    @ColumnInfo(name = "uploaded_at")
    val uploadedAt: String? = null,
)
