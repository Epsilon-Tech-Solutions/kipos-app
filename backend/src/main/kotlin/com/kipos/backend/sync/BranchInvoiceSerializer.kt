package com.kipos.backend.sync

import com.kipos.backend.db.BackendDatabase
import com.kipos.backend.db.BackendFiscalInvoiceRow
import com.kipos.backend.db.BackendInvoiceStatus
import com.kipos.backend.db.BackendMerchantRow
import com.kipos.backend.fiscal.KraFiscalGateway
import com.kipos.backend.fiscal.KraGatewaySaleOutcome
import com.kipos.shared.kra.KraPayloadConversions
import com.kipos.shared.kra.KraTrnsSalesItem
import com.kipos.shared.kra.KraTrnsSalesSaveReq
import com.kipos.shared.model.PaymentMethod
import com.kipos.shared.model.ReceiptType
import com.kipos.shared.model.SaleType
import com.kipos.shared.model.TaxType
import com.kipos.shared.protocol.SaleSyncDisposition
import com.kipos.shared.protocol.SyncSaleDto
import com.kipos.shared.protocol.SyncSaleResultDto
import com.kipos.shared.time.KraDateFormatter
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.SendChannel
import kotlinx.coroutines.launch
import java.io.Closeable
import java.util.concurrent.ConcurrentHashMap

/**
 * Single-writer coroutine actor per `(merchantId, branchId)`.
 *
 * Guarantees:
 * 1. Strictly sequential, gap-free `kra_invc_no` allocation across concurrent POS devices
 *    sharing the same merchant branch.
 * 2. Durable `PENDING_KRA` binding of `kra_invc_no` to `sale_id` before any external KRA call.
 * 3. Exact reuse of bound `kra_invc_no` on transient timeouts/retries and zero KRA calls on
 *    already `SYNCED` or `REJECTED_DEAD_LETTER` sales.
 */
class BranchInvoiceSerializer(
    private val db: BackendDatabase,
    private val kraGateway: KraFiscalGateway,
) : Closeable {

    private data class SubmitCommand(
        val merchant: BackendMerchantRow,
        val sale: SyncSaleDto,
        val reply: CompletableDeferred<SyncSaleResultDto>,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val branchActors = ConcurrentHashMap<String, SendChannel<SubmitCommand>>()

    suspend fun submitSale(
        merchant: BackendMerchantRow,
        sale: SyncSaleDto,
    ): SyncSaleResultDto {
        val branchKey = "${merchant.merchantId}|${merchant.branchId}"
        val channel = branchActors.computeIfAbsent(branchKey) { startBranchActor() }
        val reply = CompletableDeferred<SyncSaleResultDto>()
        channel.send(SubmitCommand(merchant, sale, reply))
        return reply.await()
    }

    private fun startBranchActor(): SendChannel<SubmitCommand> {
        val channel = Channel<SubmitCommand>(capacity = Channel.UNLIMITED)
        scope.launch {
            for (cmd in channel) {
                val result = try {
                    processSingleSale(cmd.merchant, cmd.sale)
                } catch (t: Throwable) {
                    SyncSaleResultDto(
                        saleId = cmd.sale.saleId,
                        receiptSequence = cmd.sale.receiptSequence,
                        disposition = SaleSyncDisposition.FAILED_RETRYABLE,
                        errorCode = "INTERNAL_SYNC_ERROR",
                        errorMessage = t.message ?: "Unexpected error processing sale",
                    )
                }
                cmd.reply.complete(result)
            }
        }
        return channel
    }

    private suspend fun processSingleSale(
        merchant: BackendMerchantRow,
        sale: SyncSaleDto,
    ): SyncSaleResultDto {
        val existing = db.findFiscalInvoice(sale.saleId)
        if (existing != null) {
            if (existing.merchantId != merchant.merchantId || existing.branchId != merchant.branchId) {
                return SyncSaleResultDto(
                    saleId = sale.saleId,
                    receiptSequence = sale.receiptSequence,
                    disposition = SaleSyncDisposition.REJECTED_DEAD_LETTER,
                    errorCode = "ERR_TENANT_MISMATCH",
                    errorMessage = "Sale ${sale.saleId} belongs to a different merchant/branch",
                )
            }
            when (existing.status) {
                BackendInvoiceStatus.SYNCED -> return SyncSaleResultDto(
                    saleId = existing.saleId,
                    receiptSequence = existing.receiptSequence,
                    disposition = SaleSyncDisposition.SYNCED,
                    fiscalResult = existing.toFiscalResultDto(),
                    idempotentReplay = true,
                )

                BackendInvoiceStatus.REJECTED_DEAD_LETTER -> return SyncSaleResultDto(
                    saleId = existing.saleId,
                    receiptSequence = existing.receiptSequence,
                    disposition = SaleSyncDisposition.REJECTED_DEAD_LETTER,
                    errorCode = existing.errorCode,
                    errorMessage = existing.errorMessage,
                    idempotentReplay = true,
                )

                BackendInvoiceStatus.PENDING_KRA -> {
                    // Continue below and reuse existing.kraInvcNo
                }
            }
        }

        // Resolve original sale & refund bounds if this is a credit note (R)
        var resolvedOrgInvcNo = 0L
        if (sale.receiptTypeCode == ReceiptType.REFUND) {
            val origSaleId = sale.originalSaleId
            if (origSaleId.isNullOrBlank()) {
                val rejected = db.recordPreKraRejectedInvoice(
                    merchantId = merchant.merchantId,
                    branchId = merchant.branchId,
                    sale = sale,
                    errorCode = "ERR_MISSING_ORG_SALE_ID",
                    errorMessage = "Credit note requires originalSaleId",
                )
                return rejected.toSyncResult(idempotentReplay = false)
            }

            val refundState = db.loadOriginalSaleRefundState(
                merchantId = merchant.merchantId,
                branchId = merchant.branchId,
                originalSaleId = origSaleId,
                excludeRefundSaleId = sale.saleId,
            )

            if (refundState == null || refundState.originalInvoice.status == BackendInvoiceStatus.PENDING_KRA) {
                return SyncSaleResultDto(
                    saleId = sale.saleId,
                    receiptSequence = sale.receiptSequence,
                    disposition = SaleSyncDisposition.FAILED_RETRYABLE,
                    errorCode = "ERR_ORIGINAL_SALE_NOT_SYNCED",
                    errorMessage = "Original sale $origSaleId is not yet synced to KRA",
                )
            }

            if (refundState.originalInvoice.merchantId != merchant.merchantId ||
                refundState.originalInvoice.branchId != merchant.branchId
            ) {
                val rejected = db.recordPreKraRejectedInvoice(
                    merchantId = merchant.merchantId,
                    branchId = merchant.branchId,
                    sale = sale,
                    errorCode = "ERR_ORIGINAL_SALE_TENANT_MISMATCH",
                    errorMessage = "Original sale $origSaleId belongs to a different merchant/branch",
                )
                return rejected.toSyncResult(idempotentReplay = false)
            }

            if (refundState.originalInvoice.receiptTypeCode != ReceiptType.SALE.code ||
                refundState.originalInvoice.saleTypeCode != SaleType.NORMAL.code
            ) {
                val rejected = db.recordPreKraRejectedInvoice(
                    merchantId = merchant.merchantId,
                    branchId = merchant.branchId,
                    sale = sale,
                    errorCode = "ERR_INVALID_ORIGINAL_SALE_TYPE",
                    errorMessage = "Credit note originalSaleId $origSaleId must reference a Normal Sale (N/S), got ${refundState.originalInvoice.saleTypeCode}/${refundState.originalInvoice.receiptTypeCode}",
                )
                return rejected.toSyncResult(idempotentReplay = false)
            }

            if (refundState.originalInvoice.status == BackendInvoiceStatus.REJECTED_DEAD_LETTER) {
                val rejected = db.recordPreKraRejectedInvoice(
                    merchantId = merchant.merchantId,
                    branchId = merchant.branchId,
                    sale = sale,
                    errorCode = "ERR_ORIGINAL_SALE_DEAD_LETTER",
                    errorMessage = "Original sale $origSaleId was permanently rejected by KRA",
                )
                return rejected.toSyncResult(idempotentReplay = false)
            }

            val origInvcNo = refundState.originalInvoice.etimsInvcNo ?: refundState.originalInvoice.kraInvcNo
            if (origInvcNo == null || origInvcNo <= 0L) {
                return SyncSaleResultDto(
                    saleId = sale.saleId,
                    receiptSequence = sale.receiptSequence,
                    disposition = SaleSyncDisposition.FAILED_RETRYABLE,
                    errorCode = "ERR_ORIGINAL_INVC_UNAVAILABLE",
                    errorMessage = "Original sale $origSaleId has no KRA invoice number",
                )
            }
            resolvedOrgInvcNo = origInvcNo

            // Enforce cumulative refund bounds (gross amount + per-item quantities)
            if (refundState.alreadyRefundedGrossCents + sale.totalGrossCents > refundState.originalInvoice.totalGrossCents) {
                val rejected = db.recordPreKraRejectedInvoice(
                    merchantId = merchant.merchantId,
                    branchId = merchant.branchId,
                    sale = sale,
                    errorCode = "ERR_REFUND_EXCEEDS_ORIGINAL",
                    errorMessage = "Cumulative refund gross (${refundState.alreadyRefundedGrossCents + sale.totalGrossCents}) exceeds original (${refundState.originalInvoice.totalGrossCents})",
                )
                return rejected.toSyncResult(idempotentReplay = false)
            }

            val requestedQtyByItem = sale.items.groupBy { it.itemId }
                .mapValues { (_, lines) -> lines.sumOf { it.quantityMilli } }

            for ((itemId, requestedQty) in requestedQtyByItem) {
                val originalQty = refundState.originalItemQtyByItemId[itemId] ?: 0L
                val alreadyRefundedQty = refundState.alreadyRefundedQtyByItemId[itemId] ?: 0L
                if (alreadyRefundedQty + requestedQty > originalQty) {
                    val rejected = db.recordPreKraRejectedInvoice(
                        merchantId = merchant.merchantId,
                        branchId = merchant.branchId,
                        sale = sale,
                        errorCode = "ERR_REFUND_EXCEEDS_ORIGINAL",
                        errorMessage = "Cumulative refund quantity for item $itemId (${alreadyRefundedQty + requestedQty}) exceeds original ($originalQty)",
                    )
                    return rejected.toSyncResult(idempotentReplay = false)
                }
            }
        }

        // Atomically bind durable PENDING_KRA kra_invc_no (or reuse existing PENDING_KRA binding)
        val boundRow = db.getOrBindPendingKraInvoice(
            merchantId = merchant.merchantId,
            branchId = merchant.branchId,
            sale = sale,
        )
        val boundInvcNo = requireNotNull(boundRow.kraInvcNo) {
            "Expected non-null kraInvcNo for PENDING_KRA sale ${sale.saleId}"
        }

        val kraReq = toKraTrnsSalesSaveReq(
            merchant = merchant,
            sale = sale,
            invcNo = boundInvcNo,
            orgInvcNo = resolvedOrgInvcNo,
        )

        return when (val outcome = kraGateway.submitSale(merchant.kraPin, merchant.branchId, merchant.vscuBaseUrl, kraReq)) {
            is KraGatewaySaleOutcome.Success -> {
                val synced = db.markInvoiceSynced(
                    saleId = sale.saleId,
                    etimsRcptNo = outcome.data.curRcptNo,
                    etimsInvcNo = boundInvcNo,
                    etimsCuSerial = outcome.data.mrcNo,
                    etimsIntrlData = outcome.data.intrlData,
                    etimsReceiptSign = outcome.data.rcptSign,
                    etimsQrCodeUrl = outcome.data.qrCodeUrl,
                    fiscalMode = outcome.fiscalMode,
                )
                synced.toSyncResult(idempotentReplay = false)
            }

            is KraGatewaySaleOutcome.RetryableFailure -> {
                val pending = db.updateInvoicePendingError(
                    saleId = sale.saleId,
                    errorCode = outcome.errorCode,
                    errorMessage = outcome.errorMessage,
                )
                pending.toSyncResult(idempotentReplay = false)
            }

            is KraGatewaySaleOutcome.PermanentRejection -> {
                val deadLetter = db.markInvoiceDeadLetter(
                    saleId = sale.saleId,
                    errorCode = outcome.errorCode,
                    errorMessage = outcome.errorMessage,
                )
                deadLetter.toSyncResult(idempotentReplay = false)
            }
        }
    }

    private fun BackendFiscalInvoiceRow.toSyncResult(idempotentReplay: Boolean): SyncSaleResultDto =
        SyncSaleResultDto(
            saleId = saleId,
            receiptSequence = receiptSequence,
            disposition = toDisposition(),
            fiscalResult = toFiscalResultDto(),
            errorCode = errorCode,
            errorMessage = errorMessage,
            idempotentReplay = idempotentReplay,
        )

    private fun toKraTrnsSalesSaveReq(
        merchant: BackendMerchantRow,
        sale: SyncSaleDto,
        invcNo: Long,
        orgInvcNo: Long,
    ): KraTrnsSalesSaveReq {
        val cfmDt = KraDateFormatter.formatKraTimestamp(sale.deviceTimestamp)
        val salesDt = KraDateFormatter.formatKraDate(sale.deviceTimestamp)

        val distinctMethods = sale.payments.map { it.method }.distinct()
        val pmtTyCd = when {
            distinctMethods.size > 1 -> "07"
            distinctMethods.singleOrNull() == PaymentMethod.CASH -> "01"
            distinctMethods.singleOrNull() == PaymentMethod.CREDIT -> "02"
            distinctMethods.singleOrNull() == PaymentMethod.MPESA -> "06"
            else -> "01"
        }

        val netByTax = mutableMapOf<TaxType, Long>()
        val taxByTax = mutableMapOf<TaxType, Long>()
        for (item in sale.items) {
            netByTax[item.taxTypeCode] = (netByTax[item.taxTypeCode] ?: 0L) + item.netAmountCents
            taxByTax[item.taxTypeCode] = (taxByTax[item.taxTypeCode] ?: 0L) + item.taxAmountCents
        }

        val kraItems = sale.items.sortedBy { it.lineNumber }.map { item ->
            KraTrnsSalesItem(
                itemSeq = item.lineNumber,
                itemCd = item.kraItemCodeSnapshot ?: item.itemId,
                itemClsCd = item.itemClassCodeSnapshot,
                itemNm = item.itemNameSnapshot,
                pkgUnitCd = item.packagingUnitCodeSnapshot,
                pkg = 1.0,
                qtyUnitCd = item.quantityUnitCodeSnapshot,
                qty = KraPayloadConversions.milliToQtyDouble(item.quantityMilli),
                prc = KraPayloadConversions.centsToKesDouble(item.unitPriceCents),
                splyAmt = KraPayloadConversions.centsToKesDouble(item.grossAmountCents),
                dcRt = 0.0,
                dcAmt = 0.0,
                taxTyCd = item.taxTypeCode.code,
                taxblAmt = KraPayloadConversions.centsToKesDouble(item.netAmountCents),
                taxAmt = KraPayloadConversions.centsToKesDouble(item.taxAmountCents),
                totAmt = KraPayloadConversions.centsToKesDouble(item.grossAmountCents),
            )
        }

        return KraTrnsSalesSaveReq(
            tin = merchant.kraPin,
            bhfId = merchant.branchId,
            invcNo = invcNo,
            orgInvcNo = orgInvcNo,
            custTin = sale.customerPin,
            custNm = sale.customerName,
            salesTyCd = sale.saleTypeCode.code,
            rcptTyCd = sale.receiptTypeCode.code,
            pmtTyCd = pmtTyCd,
            salesSttsCd = "02",
            cfmDt = cfmDt,
            salesDt = salesDt,
            stockRlsDt = if (sale.saleTypeCode == SaleType.NORMAL) cfmDt else null,
            totItemCnt = kraItems.size,
            taxblAmtA = KraPayloadConversions.centsToKesDouble(netByTax[TaxType.A_EXEMPT] ?: 0L),
            taxblAmtB = KraPayloadConversions.centsToKesDouble(netByTax[TaxType.B_VAT_16] ?: 0L),
            taxblAmtC = KraPayloadConversions.centsToKesDouble(netByTax[TaxType.C_ZERO_RATED] ?: 0L),
            taxblAmtD = KraPayloadConversions.centsToKesDouble(netByTax[TaxType.D_NON_VAT] ?: 0L),
            taxblAmtE = KraPayloadConversions.centsToKesDouble(netByTax[TaxType.E_VAT_8] ?: 0L),
            taxAmtA = KraPayloadConversions.centsToKesDouble(taxByTax[TaxType.A_EXEMPT] ?: 0L),
            taxAmtB = KraPayloadConversions.centsToKesDouble(taxByTax[TaxType.B_VAT_16] ?: 0L),
            taxAmtC = KraPayloadConversions.centsToKesDouble(taxByTax[TaxType.C_ZERO_RATED] ?: 0L),
            taxAmtD = KraPayloadConversions.centsToKesDouble(taxByTax[TaxType.D_NON_VAT] ?: 0L),
            taxAmtE = KraPayloadConversions.centsToKesDouble(taxByTax[TaxType.E_VAT_8] ?: 0L),
            totTaxblAmt = KraPayloadConversions.centsToKesDouble(sale.subtotalNetCents),
            totTaxAmt = KraPayloadConversions.centsToKesDouble(sale.totalTaxCents),
            totAmt = KraPayloadConversions.centsToKesDouble(sale.totalGrossCents),
            prchrAcptcYn = "Y",
            regrId = sale.cashierId,
            regrNm = sale.cashierName,
            modrId = sale.cashierId,
            modrNm = sale.cashierName,
            itemList = kraItems,
        )
    }

    override fun close() {
        branchActors.values.forEach { it.close() }
        branchActors.clear()
        scope.cancel()
    }
}
