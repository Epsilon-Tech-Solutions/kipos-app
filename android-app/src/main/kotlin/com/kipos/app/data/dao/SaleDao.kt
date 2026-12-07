package com.kipos.app.data.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.kipos.app.data.entity.EtimsSyncQueueEntity
import com.kipos.app.data.entity.SaleEntity
import com.kipos.app.data.entity.SaleFiscalResultEntity
import com.kipos.app.data.entity.SaleItemEntity
import com.kipos.app.data.entity.SalesWithSyncStatusView
import kotlinx.coroutines.flow.Flow

data class ItemQuantitySum(
    val itemId: String,
    val totalQuantityMilli: Long,
)

@Dao
interface SaleDao {
    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertSale(sale: SaleEntity)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertSaleItems(items: List<SaleItemEntity>)

    @Query("SELECT * FROM sales WHERE sale_id = :saleId LIMIT 1")
    suspend fun getSaleById(saleId: String): SaleEntity?

    @Query("SELECT * FROM sale_items WHERE sale_id = :saleId ORDER BY line_number ASC")
    suspend fun getSaleItems(saleId: String): List<SaleItemEntity>

    @Query("SELECT * FROM sales WHERE device_id = :deviceId ORDER BY receipt_sequence ASC")
    suspend fun getSalesOrderedBySequence(deviceId: String): List<SaleEntity>

    @Query(
        """
        SELECT * FROM sales
        WHERE device_id = :deviceId
          AND receipt_sequence >= :fromSequenceInclusive
        ORDER BY receipt_sequence ASC
        LIMIT :limit
        """,
    )
    suspend fun getSalesPage(
        deviceId: String,
        fromSequenceInclusive: Long,
        limit: Int,
    ): List<SaleEntity>

    @Query("SELECT * FROM sale_items WHERE sale_id IN (:saleIds) ORDER BY sale_id ASC, line_number ASC")
    suspend fun getSaleItemsForSales(saleIds: List<String>): List<SaleItemEntity>

    @Query(
        """
        SELECT * FROM sales
        WHERE original_sale_id = :originalSaleId AND receipt_type_code = 'R'
        ORDER BY receipt_sequence ASC
        """,
    )
    suspend fun getRefundsForOriginalSale(originalSaleId: String): List<SaleEntity>

    @Query(
        """
        SELECT COALESCE(SUM(total_gross_cents), 0)
        FROM sales
        WHERE original_sale_id = :originalSaleId
          AND receipt_type_code = 'R'
          AND sale_type_code = 'N'
        """,
    )
    suspend fun getRefundedGrossTotal(originalSaleId: String): Long

    @Query(
        """
        SELECT si.item_id AS itemId, COALESCE(SUM(si.quantity_milli), 0) AS totalQuantityMilli
        FROM sale_items si
        INNER JOIN sales s ON s.sale_id = si.sale_id
        WHERE s.original_sale_id = :originalSaleId
          AND s.receipt_type_code = 'R'
          AND s.sale_type_code = 'N'
        GROUP BY si.item_id
        """,
    )
    suspend fun getRefundedQuantityByItem(originalSaleId: String): List<ItemQuantitySum>

    @Query("SELECT * FROM sales_with_sync_status ORDER BY receipt_sequence DESC LIMIT :limit")
    suspend fun getSalesWithSyncStatus(limit: Int = 100): List<SalesWithSyncStatusView>

    @Query("SELECT * FROM sales_with_sync_status ORDER BY receipt_sequence DESC LIMIT :limit")
    fun observeSalesWithSyncStatus(limit: Int = 100): Flow<List<SalesWithSyncStatusView>>

    @Query("SELECT * FROM sales_with_sync_status WHERE sale_id = :saleId LIMIT 1")
    suspend fun getSaleWithSyncStatus(saleId: String): SalesWithSyncStatusView?

    @Query(
        """
        SELECT COALESCE(SUM(
            CASE WHEN receipt_type_code = 'S' THEN total_gross_cents ELSE -total_gross_cents END
        ), 0)
        FROM sales
        WHERE sale_type_code = 'N'
          AND device_timestamp >= :fromIso
          AND device_timestamp <= :toIso
        """,
    )
    suspend fun getNetNormalRevenueCents(fromIso: String, toIso: String): Long

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertFiscalResult(result: SaleFiscalResultEntity)

    @Query("SELECT * FROM sale_fiscal_results WHERE sale_id = :saleId LIMIT 1")
    suspend fun getFiscalResult(saleId: String): SaleFiscalResultEntity?

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertSyncQueueItem(item: EtimsSyncQueueEntity)

    @Query("SELECT * FROM etims_sync_queue WHERE sale_id = :saleId LIMIT 1")
    suspend fun getSyncQueueBySaleId(saleId: String): EtimsSyncQueueEntity?

    @Query(
        """
        SELECT q.* FROM etims_sync_queue q
        INNER JOIN sales s ON s.sale_id = q.sale_id
        WHERE s.device_id = :deviceId
          AND q.queue_status IN ('PENDING', 'FAILED_RETRYABLE')
        ORDER BY s.receipt_sequence ASC
        """,
    )
    suspend fun getPendingAndRetryableQueueItemsOrdered(deviceId: String): List<EtimsSyncQueueEntity>

    @Query(
        """
        SELECT MAX(s.receipt_sequence)
        FROM sales s
        INNER JOIN etims_sync_queue q ON q.sale_id = s.sale_id
        WHERE s.device_id = :deviceId AND q.queue_status = 'SYNCED'
        """,
    )
    suspend fun getMaxSyncedReceiptSequence(deviceId: String): Long?

    @Query(
        """
        SELECT q.* FROM etims_sync_queue q
        INNER JOIN sales s ON s.sale_id = q.sale_id
        WHERE q.queue_status IN ('PENDING', 'FAILED_RETRYABLE')
          AND (q.next_retry_at IS NULL OR q.next_retry_at <= :nowIso)
        ORDER BY s.receipt_sequence ASC
        LIMIT :limit
        """,
    )
    suspend fun getSyncableQueueItems(nowIso: String, limit: Int = 50): List<EtimsSyncQueueEntity>

    @Query("SELECT * FROM etims_sync_queue ORDER BY created_at ASC")
    suspend fun getAllQueueItems(): List<EtimsSyncQueueEntity>

    @Query("SELECT COUNT(*) FROM etims_sync_queue WHERE queue_status IN ('PENDING', 'IN_FLIGHT', 'FAILED_RETRYABLE')")
    fun observePendingSyncCount(): Flow<Int>

    @Query("SELECT COUNT(*) FROM etims_sync_queue WHERE queue_status = 'DEAD_LETTER'")
    fun observeDeadLetterCount(): Flow<Int>

    @Query("SELECT * FROM sales_with_sync_status WHERE queue_status = 'DEAD_LETTER' ORDER BY receipt_sequence DESC")
    fun observeDeadLetterSales(): Flow<List<SalesWithSyncStatusView>>

    @Query(
        """
        UPDATE etims_sync_queue
        SET queue_status = CASE WHEN attempt_count = 0 THEN 'PENDING' ELSE 'FAILED_RETRYABLE' END,
            updated_at = :nowIso
        WHERE queue_status = 'IN_FLIGHT'
        """,
    )
    suspend fun resetStaleInFlight(nowIso: String)

    @Query(
        """
        UPDATE etims_sync_queue
        SET queue_status = :status,
            attempt_count = :attemptCount,
            next_retry_at = :nextRetryAt,
            synced_at = :syncedAt,
            last_error_code = :errorCode,
            last_error_message = :errorMessage,
            updated_at = :updatedAt
        WHERE sale_id = :saleId
        """,
    )
    suspend fun updateSyncQueueStatus(
        saleId: String,
        status: String,
        attemptCount: Int,
        nextRetryAt: String?,
        syncedAt: String?,
        errorCode: String?,
        errorMessage: String?,
        updatedAt: String,
    )

    @Query(
        """
        UPDATE etims_sync_queue
        SET queue_status = 'PENDING',
            next_retry_at = NULL,
            updated_at = :updatedAt
        WHERE sale_id = :saleId AND queue_status = 'DEAD_LETTER'
        """,
    )
    suspend fun retryDeadLetter(saleId: String, updatedAt: String)
}
