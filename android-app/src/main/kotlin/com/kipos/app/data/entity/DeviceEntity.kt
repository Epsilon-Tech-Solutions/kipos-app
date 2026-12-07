package com.kipos.app.data.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "devices",
    indices = [
        Index(value = ["merchant_id", "branch_id"], name = "idx_devices_merchant_branch"),
    ],
)
data class DeviceEntity(
    @PrimaryKey
    @ColumnInfo(name = "device_id")
    val deviceId: String,
    @ColumnInfo(name = "merchant_id")
    val merchantId: String,
    @ColumnInfo(name = "branch_id")
    val branchId: String,
    @ColumnInfo(name = "device_serial")
    val deviceSerial: String,
    @ColumnInfo(name = "cmc_registered")
    val cmcRegistered: Boolean = false,
    @ColumnInfo(name = "last_receipt_sequence")
    val lastReceiptSequence: Long = 0L,
    @ColumnInfo(name = "last_chain_hash")
    val lastChainHash: String,
    @ColumnInfo(name = "last_server_synced_at")
    val lastServerSyncedAt: String? = null,
    @ColumnInfo(name = "last_server_monotonic_ms")
    val lastServerMonotonicMs: Long? = null,
    @ColumnInfo(name = "last_device_timestamp")
    val lastDeviceTimestamp: String? = null,
    @ColumnInfo(name = "clock_tamper_flagged")
    val clockTamperFlagged: Boolean = false,
    @ColumnInfo(name = "play_integrity_status")
    val playIntegrityStatus: String = "UNKNOWN",
    @ColumnInfo(name = "created_at")
    val createdAt: String,
)
