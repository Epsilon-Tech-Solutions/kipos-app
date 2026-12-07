package com.kipos.app.data.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.kipos.app.data.entity.StockMovementEntity
import kotlinx.coroutines.flow.Flow

data class ItemStockBalance(
    val itemId: String,
    val balanceMilli: Long,
)

@Dao
interface StockMovementDao {
    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertMovement(movement: StockMovementEntity)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertMovements(movements: List<StockMovementEntity>)

    @Query("SELECT * FROM stock_movements WHERE movement_id = :movementId LIMIT 1")
    suspend fun getById(movementId: String): StockMovementEntity?

    @Query("SELECT * FROM stock_movements WHERE item_id = :itemId ORDER BY created_at DESC")
    suspend fun getMovementsForItem(itemId: String): List<StockMovementEntity>

    @Query("SELECT * FROM stock_movements WHERE item_id = :itemId ORDER BY created_at DESC")
    fun observeMovementsForItem(itemId: String): Flow<List<StockMovementEntity>>

    @Query("SELECT COALESCE(SUM(quantity_milli), 0) FROM stock_movements WHERE item_id = :itemId")
    suspend fun getStockBalanceMilli(itemId: String): Long

    @Query("SELECT COALESCE(SUM(quantity_milli), 0) FROM stock_movements WHERE item_id = :itemId")
    fun observeStockBalanceMilli(itemId: String): Flow<Long>

    @Query("SELECT item_id AS itemId, COALESCE(SUM(quantity_milli), 0) AS balanceMilli FROM stock_movements GROUP BY item_id")
    suspend fun getAllStockBalances(): List<ItemStockBalance>

    @Query("SELECT item_id AS itemId, COALESCE(SUM(quantity_milli), 0) AS balanceMilli FROM stock_movements GROUP BY item_id")
    fun observeAllStockBalances(): Flow<List<ItemStockBalance>>

    @Query("SELECT * FROM stock_movements WHERE kra_reported_at IS NULL ORDER BY created_at ASC LIMIT :limit")
    suspend fun getUnreportedMovements(limit: Int = 50): List<StockMovementEntity>

    @Query(
        """
        UPDATE stock_movements
        SET kra_reported_at = :kraReportedAt
        WHERE movement_id = :movementId AND kra_reported_at IS NULL
        """,
    )
    suspend fun markKraReported(movementId: String, kraReportedAt: String)
}
