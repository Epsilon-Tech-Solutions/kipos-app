package com.kipos.app.data.repository

import com.kipos.app.data.dao.ItemDao
import com.kipos.app.data.dao.StockMovementDao
import com.kipos.app.data.entity.StockMovementEntity
import com.kipos.shared.kra.StockMovementMapper
import com.kipos.shared.model.MovementType
import com.kipos.shared.time.KraDateFormatter
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import java.time.Instant
import java.util.UUID

/**
 * Append-only milli-unit inventory ledger repository.
 * Stock movements are immutable once inserted (only `kra_reported_at` may be set once).
 */
class InventoryRepository(
    private val stockMovementDao: StockMovementDao,
    private val itemDao: ItemDao,
    private val utcClock: () -> Instant = { Instant.now() },
) {
    suspend fun recordMovement(
        itemId: String,
        movementType: MovementType,
        quantityMilli: Long,
        cashierId: String,
        note: String? = null,
        referenceSaleId: String? = null,
        movementId: String = UUID.randomUUID().toString(),
    ): StockMovementEntity {
        StockMovementMapper.validateSign(movementType, quantityMilli)
        requireNotNull(itemDao.getById(itemId)) { "Item not found: $itemId" }

        val entity = StockMovementEntity(
            movementId = movementId,
            itemId = itemId,
            movementType = movementType.name,
            quantityMilli = quantityMilli,
            referenceSaleId = referenceSaleId,
            note = note?.trim()?.ifEmpty { null },
            cashierId = cashierId,
            createdAt = KraDateFormatter.formatUtcIso(utcClock()),
            kraReportedAt = null,
        )
        stockMovementDao.insertMovement(entity)
        return entity
    }

    suspend fun getStockBalanceMilli(itemId: String): Long =
        stockMovementDao.getStockBalanceMilli(itemId)

    fun observeStockBalanceMilli(itemId: String): Flow<Long> =
        stockMovementDao.observeStockBalanceMilli(itemId)

    suspend fun getAllStockBalancesMap(): Map<String, Long> =
        stockMovementDao.getAllStockBalances().associate { it.itemId to it.balanceMilli }

    fun observeAllStockBalancesMap(): Flow<Map<String, Long>> =
        stockMovementDao.observeAllStockBalances().map { list ->
            list.associate { it.itemId to it.balanceMilli }
        }

    suspend fun getMovementsForItem(itemId: String): List<StockMovementEntity> =
        stockMovementDao.getMovementsForItem(itemId)

    fun observeMovementsForItem(itemId: String): Flow<List<StockMovementEntity>> =
        stockMovementDao.observeMovementsForItem(itemId)

    suspend fun getUnreportedMovements(limit: Int = 50): List<StockMovementEntity> =
        stockMovementDao.getUnreportedMovements(limit)

    suspend fun markKraReported(movementId: String, kraReportedAt: String) {
        stockMovementDao.markKraReported(movementId, kraReportedAt)
    }
}
