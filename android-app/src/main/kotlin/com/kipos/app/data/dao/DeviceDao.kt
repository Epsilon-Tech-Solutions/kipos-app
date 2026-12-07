package com.kipos.app.data.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import com.kipos.app.data.entity.DeviceEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface DeviceDao {
    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(device: DeviceEntity)

    @Update
    suspend fun update(device: DeviceEntity)

    @Query("SELECT * FROM devices WHERE device_id = :deviceId LIMIT 1")
    suspend fun getById(deviceId: String): DeviceEntity?

    @Query("SELECT * FROM devices ORDER BY created_at ASC LIMIT 1")
    suspend fun getPrimaryDevice(): DeviceEntity?

    @Query("SELECT * FROM devices ORDER BY created_at ASC LIMIT 1")
    fun observePrimaryDevice(): Flow<DeviceEntity?>

    @Query(
        """
        UPDATE devices
        SET last_receipt_sequence = :lastReceiptSequence,
            last_chain_hash = :lastChainHash,
            last_device_timestamp = :lastDeviceTimestamp
        WHERE device_id = :deviceId
        """,
    )
    suspend fun updateChainState(
        deviceId: String,
        lastReceiptSequence: Long,
        lastChainHash: String,
        lastDeviceTimestamp: String,
    )

    @Query(
        """
        UPDATE devices
        SET last_server_synced_at = :lastServerSyncedAt,
            last_server_monotonic_ms = :lastServerMonotonicMs,
            clock_tamper_flagged = :clockTamperFlagged
        WHERE device_id = :deviceId
        """,
    )
    suspend fun updateServerSyncAnchor(
        deviceId: String,
        lastServerSyncedAt: String,
        lastServerMonotonicMs: Long,
        clockTamperFlagged: Boolean,
    )

    @Query(
        """
        UPDATE devices
        SET last_device_timestamp = :lastDeviceTimestamp,
            clock_tamper_flagged = :clockTamperFlagged
        WHERE device_id = :deviceId
        """,
    )
    suspend fun updateClockTamperState(
        deviceId: String,
        lastDeviceTimestamp: String,
        clockTamperFlagged: Boolean,
    )

    @Query("UPDATE devices SET play_integrity_status = :status WHERE device_id = :deviceId")
    suspend fun updatePlayIntegrityStatus(deviceId: String, status: String)
}
