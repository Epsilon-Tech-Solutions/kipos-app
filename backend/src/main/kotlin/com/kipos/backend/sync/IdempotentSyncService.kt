package com.kipos.backend.sync

import com.kipos.backend.db.BackendDatabase
import com.kipos.shared.model.ReceiptType
import com.kipos.shared.protocol.SyncSaleDto
import com.kipos.shared.protocol.SyncSaleResultDto
import com.kipos.shared.protocol.SyncSalesBatchRequest
import com.kipos.shared.protocol.SyncSalesBatchResponse
import java.time.Clock
import java.time.Instant
import java.util.PriorityQueue

class IdempotentSyncService(
    private val db: BackendDatabase,
    private val chainAuditService: ChainAuditService,
    private val branchInvoiceSerializer: BranchInvoiceSerializer,
    private val clock: Clock = Clock.systemUTC(),
) {
    suspend fun syncSalesBatch(request: SyncSalesBatchRequest): SyncSalesBatchResponse {
        val serverUtc = Instant.now(clock).toString()
        val merchant = db.findMerchant(request.merchantId, request.branchId)
            ?: throw IllegalArgumentException(
                "Unknown merchant/branch: ${request.merchantId}/${request.branchId}",
            )

        val auditOutcome = chainAuditService.auditAndAdvanceChain(
            deviceId = request.deviceId,
            claimedChainHeadHash = request.chainHeadHash,
            sales = request.sales,
        )

        if (!auditOutcome.isAcceptable) {
            return SyncSalesBatchResponse(
                serverUtc = serverUtc,
                chainAuditStatus = auditOutcome.status,
                chainAuditMessage = auditOutcome.message,
                verifiedHeadSequence = auditOutcome.verifiedHeadSequence,
                verifiedHeadHash = auditOutcome.verifiedHeadHash,
                results = emptyList(),
            )
        }

        val orderedSales = topologicallyOrderSales(request.sales)
        val results = mutableListOf<SyncSaleResultDto>()
        for (sale in orderedSales) {
            results += branchInvoiceSerializer.submitSale(merchant, sale)
        }

        return SyncSalesBatchResponse(
            serverUtc = Instant.now(clock).toString(),
            chainAuditStatus = auditOutcome.status,
            chainAuditMessage = auditOutcome.message,
            verifiedHeadSequence = auditOutcome.verifiedHeadSequence,
            verifiedHeadHash = auditOutcome.verifiedHeadHash,
            results = results,
        )
    }

    /**
     * Orders sales by `receiptSequence ASC` while guaranteeing any `S` sale in the batch
     * precedes dependent `R` refunds referencing `originalSaleId`.
     */
    internal fun topologicallyOrderSales(sales: List<SyncSaleDto>): List<SyncSaleDto> {
        if (sales.size <= 1) return sales
        val byId = sales.associateBy { it.saleId }
        val inDegree = mutableMapOf<String, Int>()
        val dependents = mutableMapOf<String, MutableList<String>>()
        for (sale in sales) {
            inDegree[sale.saleId] = 0
        }
        for (sale in sales) {
            val origId = sale.originalSaleId
            if (sale.receiptTypeCode == ReceiptType.REFUND && origId != null && origId != sale.saleId && byId.containsKey(origId)) {
                inDegree[sale.saleId] = (inDegree[sale.saleId] ?: 0) + 1
                dependents.getOrPut(origId) { mutableListOf() }.add(sale.saleId)
            }
        }

        val ready = PriorityQueue<SyncSaleDto>(compareBy<SyncSaleDto> { it.receiptSequence }.thenBy { it.saleId })
        for (sale in sales) {
            if ((inDegree[sale.saleId] ?: 0) == 0) {
                ready.add(sale)
            }
        }

        val ordered = mutableListOf<SyncSaleDto>()
        val visited = mutableSetOf<String>()
        while (ready.isNotEmpty()) {
            val current = ready.poll()
            if (!visited.add(current.saleId)) continue
            ordered += current
            for (depId in dependents[current.saleId].orEmpty()) {
                val nextDeg = (inDegree[depId] ?: 0) - 1
                inDegree[depId] = nextDeg
                if (nextDeg == 0) {
                    byId[depId]?.let { ready.add(it) }
                }
            }
        }

        // Append any remaining elements (defensive cycle fallback) sorted by receiptSequence
        if (ordered.size < sales.size) {
            sales.filter { it.saleId !in visited }
                .sortedBy { it.receiptSequence }
                .forEach { ordered += it }
        }
        return ordered
    }
}
