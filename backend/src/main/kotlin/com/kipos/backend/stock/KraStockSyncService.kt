package com.kipos.backend.stock

import com.kipos.backend.db.BackendDatabase
import com.kipos.backend.db.BackendStockReportStatus
import com.kipos.backend.fiscal.KraFiscalGateway
import com.kipos.shared.kra.StockMovementMapper
import com.kipos.shared.model.ItemRecord
import com.kipos.shared.model.ItemType
import com.kipos.shared.model.StockMovementRecord
import com.kipos.shared.protocol.StockMovementSyncDto
import com.kipos.shared.protocol.StockMovementSyncResultDto
import com.kipos.shared.protocol.SyncStockMovementsRequest
import com.kipos.shared.protocol.SyncStockMovementsResponse
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.Clock
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

class KraStockSyncService(
    private val db: BackendDatabase,
    private val kraGateway: KraFiscalGateway,
    private val clock: Clock = Clock.systemUTC(),
) {
    private val branchMutexes = ConcurrentHashMap<String, Mutex>()

    suspend fun syncStockMovements(request: SyncStockMovementsRequest): SyncStockMovementsResponse {
        val merchant = db.findMerchant(request.merchantId, request.branchId)
            ?: throw IllegalArgumentException("Unknown merchant/branch: ${request.merchantId}/${request.branchId}")

        val branchMutex = branchMutexes.computeIfAbsent("${request.merchantId}|${request.branchId}") { Mutex() }
        val results = branchMutex.withLock {
            request.movements.map { dto ->
                syncSingleMovement(
                    merchantTin = merchant.kraPin,
                    vscuBaseUrlOverride = merchant.vscuBaseUrl,
                    request = request,
                    dto = dto,
                )
            }
        }

        return SyncStockMovementsResponse(
            serverUtc = Instant.now(clock).toString(),
            results = results,
        )
    }

    private suspend fun syncSingleMovement(
        merchantTin: String,
        vscuBaseUrlOverride: String?,
        request: SyncStockMovementsRequest,
        dto: StockMovementSyncDto,
    ): StockMovementSyncResultDto {
        db.findStockReport(dto.movementId)?.let { existing ->
            if (existing.merchantId != request.merchantId || existing.branchId != request.branchId) {
                return StockMovementSyncResultDto(
                    movementId = dto.movementId,
                    accepted = false,
                    errorCode = "ERR_TENANT_MISMATCH",
                    errorMessage = "Movement ${dto.movementId} belongs to a different merchant/branch",
                )
            }
            if (existing.status == BackendStockReportStatus.SYNCED) {
                return StockMovementSyncResultDto(
                    movementId = dto.movementId,
                    accepted = true,
                    kraReportedAt = existing.kraReportedAt,
                )
            }
        }

        val (movement, item) = try {
            val mov = StockMovementRecord(
                movementId = dto.movementId,
                itemId = dto.itemId,
                movementType = dto.movementType,
                quantityMilli = dto.quantityMilli,
                referenceSaleId = dto.referenceSaleId,
                note = dto.note,
                cashierId = dto.cashierId,
                createdAt = dto.createdAt,
            )
            val itm = ItemRecord(
                itemId = dto.itemId,
                sku = dto.kraItemCode ?: dto.itemId,
                name = dto.itemName,
                kraItemCode = dto.kraItemCode,
                itemTypeCode = ItemType.FINISHED_PRODUCT,
                itemClassCode = dto.itemClassCode,
                packagingUnitCode = dto.packagingUnitCode,
                quantityUnitCode = dto.quantityUnitCode,
                taxTypeCode = dto.taxTypeCode,
                taxRateBps = dto.taxTypeCode.defaultRateBps,
                unitPriceCents = dto.unitPriceCents,
                createdAt = dto.createdAt,
                updatedAt = dto.createdAt,
            )
            mov to itm
        } catch (e: IllegalArgumentException) {
            return StockMovementSyncResultDto(
                movementId = dto.movementId,
                accepted = false,
                errorCode = "ERR_INVALID_STOCK_MOVEMENT",
                errorMessage = e.message,
            )
        }

        // Durably bind sar_no to movement_id (PENDING_KRA) before calling KRA so retries reuse sar_no
        val boundReport = db.getOrBindPendingStockReport(
            merchantId = request.merchantId,
            branchId = request.branchId,
            deviceId = request.deviceId,
            dto = dto,
        )
        if (boundReport.merchantId != request.merchantId || boundReport.branchId != request.branchId) {
            return StockMovementSyncResultDto(
                movementId = dto.movementId,
                accepted = false,
                errorCode = "ERR_TENANT_MISMATCH",
                errorMessage = "Movement ${dto.movementId} belongs to a different merchant/branch",
            )
        }
        if (boundReport.status == BackendStockReportStatus.SYNCED) {
            return StockMovementSyncResultDto(
                movementId = dto.movementId,
                accepted = true,
                kraReportedAt = boundReport.kraReportedAt,
            )
        }

        val kraReq = StockMovementMapper.toKraStockIoRequest(
            tin = merchantTin,
            bhfId = request.branchId,
            sarNo = boundReport.sarNo,
            movement = movement,
            item = item,
            operatorName = dto.cashierName,
        )

        val resp = kraGateway.insertStockIo(
            merchantTin = merchantTin,
            branchId = request.branchId,
            vscuBaseUrlOverride = vscuBaseUrlOverride,
            req = kraReq,
        )

        return if (resp.resultCd == "000") {
            val reportedAt = Instant.now(clock).toString()
            db.markStockReportSynced(dto.movementId, reportedAt)
            StockMovementSyncResultDto(
                movementId = dto.movementId,
                accepted = true,
                kraReportedAt = reportedAt,
            )
        } else {
            StockMovementSyncResultDto(
                movementId = dto.movementId,
                accepted = false,
                errorCode = "KRA_${resp.resultCd}",
                errorMessage = resp.resultMsg,
            )
        }
    }
}
