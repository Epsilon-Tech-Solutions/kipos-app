package com.kipos.app.data.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.kipos.app.data.entity.MerchantConfigEntity
import com.kipos.app.data.entity.SyncTelemetryEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface TelemetryDao {
    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(event: SyncTelemetryEntity)

    @Query("SELECT * FROM sync_telemetry WHERE uploaded_at IS NULL ORDER BY created_at ASC LIMIT :limit")
    suspend fun getPendingUpload(limit: Int = 50): List<SyncTelemetryEntity>

    @Query("UPDATE sync_telemetry SET uploaded_at = :uploadedAt WHERE event_id IN (:eventIds)")
    suspend fun markUploaded(eventIds: List<String>, uploadedAt: String)

    @Query("SELECT COUNT(*) FROM sync_telemetry WHERE uploaded_at IS NULL")
    suspend fun countPendingUpload(): Int
}

@Dao
interface MerchantConfigDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(config: MerchantConfigEntity)

    @Query("SELECT * FROM merchant_config WHERE config_id = 1 LIMIT 1")
    suspend fun getConfig(): MerchantConfigEntity?

    @Query("SELECT * FROM merchant_config WHERE config_id = 1 LIMIT 1")
    fun observeConfig(): Flow<MerchantConfigEntity?>

    @Query(
        """
        UPDATE merchant_config
        SET onboarding_status = :status,
            updated_at = :updatedAt
        WHERE config_id = 1
        """,
    )
    suspend fun updateOnboardingStatus(status: String, updatedAt: String)
}
