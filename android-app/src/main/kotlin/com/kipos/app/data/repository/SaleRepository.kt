package com.kipos.app.data.repository

import androidx.room.withTransaction
import com.kipos.app.data.ClockIntegrityGuard
import com.kipos.app.data.KiposDatabase
import com.kipos.app.data.entity.EtimsSyncQueueEntity
import com.kipos.app.data.entity.PaymentEntity
import com.kipos.app.data.entity.SaleEntity
import com.kipos.app.data.entity.SaleFiscalResultEntity
import com.kipos.app.data.entity.SaleItemEntity
import com.kipos.app.data.entity.SalesWithSyncStatusView
import com.kipos.app.data.entity.StockMovementEntity
import com.kipos.shared.hash.CanonicalSaleSerializer.toCanonicalInput
import com.kipos.shared.hash.HmacChainVerifier
import com.kipos.shared.hash.HmacSigner
import com.kipos.shared.model.FiscalPattern
import com.kipos.shared.model.FiscalResultRecord
import com.kipos.shared.model.ItemType
import com.kipos.shared.model.MoneyAndQuantity
import com.kipos.shared.model.MovementType
import com.kipos.shared.model.PaymentMethod
import com.kipos.shared.model.PaymentRecord
import com.kipos.shared.model.PaymentVerificationStatus
import com.kipos.shared.model.QueueStatus
import com.kipos.shared.model.ReceiptType
import com.kipos.shared.model.SaleAggregate
import com.kipos.shared.model.SaleItemRecord
import com.kipos.shared.model.SaleRecord
import com.kipos.shared.model.SaleType
import com.kipos.shared.model.TaxRoundingMode
import com.kipos.shared.model.TaxType
import com.kipos.shared.tax.TaxCalculator
import com.kipos.shared.tax.TaxLineInput
import com.kipos.shared.time.KraDateFormatter
import kotlinx.coroutines.flow.Flow
import java.time.Instant
import java.util.UUID

data class CheckoutLineRequest(
    val itemId: String,
    val quantityMilli: Long,
    val unitPriceCentsOverride: Long? = null,
)

data class CheckoutPaymentRequest(
    val method: PaymentMethod,
    val amountCents: Long,
    val mpesaReference: String? = null,
    val mpesaPhone: String? = null,
    val verificationStatus: PaymentVerificationStatus? = null,
    val checkoutRequestId: String? = null,
)

data class CheckoutRequest(
    val deviceId: String,
    val cashierId: String,
    val saleType: SaleType = SaleType.NORMAL,
    val lines: List<CheckoutLineRequest>,
    val payments: List<CheckoutPaymentRequest>,
    val customerPin: String? = null,
    val customerName: String? = null,
    val cashTenderedCents: Long? = null,
    val enforceClockGuard: Boolean = true,
    val isOnlineConnected: Boolean = true,
)

data class RefundLineRequest(
    val itemId: String,
    val quantityMilli: Long,
)

data class RefundRequest(
    val deviceId: String,
    val cashierId: String,
    val originalSaleId: String,
    val lines: List<RefundLineRequest>,
    val payments: List<CheckoutPaymentRequest>,
    val saleType: SaleType = SaleType.NORMAL,
    val enforceClockGuard: Boolean = true,
    val isOnlineConnected: Boolean = true,
)

class ClockIntegrityBlockedException(message: String) : IllegalStateException(message)
class OfflineNotAllowedInPatternBException(message: String) : IllegalStateException(message)

/**
 * Transactional fiscal sale & refund repository:
 * - Computes HMAC-SHA256 `entry_hash` via [CanonicalSaleSerializer] + [HmacSigner] BEFORE inserting `sales`.
 * - Enforces payment sum invariants and normalizes `mpesa_reference` (blank -> NULL).
 * - Inserts `SALE` stock movements ONLY for Normal (`N`) non-service sales (never `T`/`P`/`C`).
 * - Validates refund linkage (`original_sale_id`), cumulative item quantity & gross refund bounds,
 *   and inserts `RETURN_IN` movements for Normal (`N`) refunds.
 */
class SaleRepository(
    private val db: KiposDatabase,
    private val hmacSigner: HmacSigner,
    private val clockIntegrityGuard: ClockIntegrityGuard? = null,
    private val utcClock: () -> Instant = { Instant.now() },
) {
    private val deviceDao = db.deviceDao()
    private val userDao = db.userDao()
    private val itemDao = db.itemDao()
    private val saleDao = db.saleDao()
    private val paymentDao = db.paymentDao()
    private val stockMovementDao = db.stockMovementDao()
    private val merchantConfigDao = db.merchantConfigDao()

    suspend fun createSale(request: CheckoutRequest): SaleAggregate {
        require(request.lines.isNotEmpty()) { "Checkout must include at least one line item" }
        require(request.payments.isNotEmpty()) { "Checkout must include at least one payment" }
        val normalizedCustomerPin = request.customerPin?.trim()?.uppercase()?.ifEmpty { null }
        if (normalizedCustomerPin != null) {
            require(MoneyAndQuantity.isValidKraPin(normalizedCustomerPin)) {
                "Invalid customer KRA PIN: '$normalizedCustomerPin'"
            }
        }
        val normalizedCustomerName = request.customerName?.trim()?.ifEmpty { null }
        if (request.cashTenderedCents != null) {
            require(request.cashTenderedCents >= 0L) { "cashTenderedCents must be >= 0" }
        }

        return db.withTransaction {
            val device = requireNotNull(deviceDao.getById(request.deviceId)) {
                "Device not found: ${request.deviceId}"
            }
            val cashier = requireNotNull(userDao.getById(request.cashierId)) {
                "Cashier not found: ${request.cashierId}"
            }
            require(cashier.active) { "Cashier '${cashier.userId}' is inactive" }

            val config = merchantConfigDao.getConfig()
            val fiscalPattern = config?.fiscalPattern?.let { FiscalPattern.valueOf(it) }
                ?: FiscalPattern.PATTERN_A_VSCU
            val roundingMode = config?.taxRoundingMode?.let { TaxRoundingMode.valueOf(it) }
                ?: TaxRoundingMode.PER_LINE_HALF_UP

            if (fiscalPattern == FiscalPattern.PATTERN_B_OSCU &&
                request.saleType == SaleType.NORMAL &&
                !request.isOnlineConnected
            ) {
                throw OfflineNotAllowedInPatternBException(
                    "Pattern B (OSCU) requires active internet connectivity for normal sales",
                )
            }

            if (request.enforceClockGuard && clockIntegrityGuard != null) {
                val clockEval = clockIntegrityGuard.evaluateForSale(request.deviceId)
                if (!clockEval.isSaleAllowed) {
                    throw ClockIntegrityBlockedException(
                        clockEval.salesBlockedReason ?: "Sale blocked by clock integrity guard",
                    )
                }
            }

            val resolvedItems = request.lines.mapIndexed { idx, lineReq ->
                require(lineReq.quantityMilli > 0L) { "Line ${idx + 1} quantityMilli must be > 0" }
                val item = requireNotNull(itemDao.getById(lineReq.itemId)) {
                    "Item not found: ${lineReq.itemId}"
                }
                require(item.active) { "Item '${item.name}' is inactive" }
                val effectivePrice = lineReq.unitPriceCentsOverride ?: item.unitPriceCents
                require(effectivePrice >= 0L) { "unitPriceCents must be >= 0" }
                Triple(idx + 1, item, effectivePrice)
            }

            val taxInputs = resolvedItems.mapIndexed { index, (lineNum, item, priceCents) ->
                TaxLineInput(
                    lineNumber = lineNum,
                    itemId = item.itemId,
                    unitPriceCents = priceCents,
                    quantityMilli = request.lines[index].quantityMilli,
                    taxType = TaxType.fromCode(item.taxTypeCode),
                    taxRateBps = item.taxRateBps,
                    taxInclusive = item.taxInclusive,
                )
            }

            val taxSummary = TaxCalculator.calculateInvoice(taxInputs, roundingMode)
            val nowInstant = utcClock()
            val nowIso = KraDateFormatter.formatUtcIso(nowInstant)
            val saleId = UUID.randomUUID().toString()
            val nextSeq = device.lastReceiptSequence + 1L
            val prevHash = device.lastChainHash

            val saleItems = taxSummary.lines.mapIndexed { index, calc ->
                val (_, item, effectivePrice) = resolvedItems[index]
                SaleItemRecord(
                    saleItemId = UUID.randomUUID().toString(),
                    saleId = saleId,
                    lineNumber = calc.lineNumber,
                    itemId = item.itemId,
                    itemNameSnapshot = item.name,
                    kraItemCodeSnapshot = item.kraItemCode,
                    quantityUnitCodeSnapshot = item.quantityUnitCode,
                    quantityMilli = request.lines[index].quantityMilli,
                    unitPriceCents = effectivePrice,
                    taxTypeCode = calc.taxType,
                    taxRateBps = calc.taxRateBps,
                    netAmountCents = calc.netAmountCents,
                    taxAmountCents = calc.taxAmountCents,
                    grossAmountCents = calc.grossAmountCents,
                )
            }

            val payments = buildValidatedPayments(
                saleId = saleId,
                requests = request.payments,
                expectedTotalGrossCents = taxSummary.totalGrossCents,
                createdAtIso = nowIso,
            )

            val changeCents = computeChangeCents(
                cashTenderedCents = request.cashTenderedCents,
                payments = payments,
            )

            val placeholderSale = SaleRecord(
                saleId = saleId,
                deviceId = device.deviceId,
                cashierId = cashier.userId,
                receiptSequence = nextSeq,
                saleTypeCode = request.saleType,
                receiptTypeCode = ReceiptType.SALE,
                originalSaleId = null,
                customerPin = normalizedCustomerPin,
                customerName = normalizedCustomerName,
                subtotalNetCents = taxSummary.subtotalNetCents,
                totalTaxCents = taxSummary.totalTaxCents,
                totalGrossCents = taxSummary.totalGrossCents,
                cashTenderedCents = request.cashTenderedCents,
                changeCents = changeCents,
                deviceTimestamp = nowIso,
                createdAt = nowIso,
                prevHash = prevHash,
                entryHash = HmacChainVerifier.GENESIS_HASH,
            )

            val canonicalInput = SaleAggregate(placeholderSale, saleItems, payments).toCanonicalInput()
            val computedEntryHash = HmacChainVerifier.computeEntryHash(canonicalInput, hmacSigner)
            val finalSale = placeholderSale.copy(entryHash = computedEntryHash)
            val aggregate = SaleAggregate(finalSale, saleItems, payments)

            // Insert sale header (with pre-computed entry_hash), items, and payments
            saleDao.insertSale(SaleEntity.fromDomain(finalSale))
            saleDao.insertSaleItems(saleItems.map(SaleItemEntity::fromDomain))
            paymentDao.insertPayments(payments.map(PaymentEntity::fromDomain))

            // Advance device hash-chain head and last device timestamp
            deviceDao.updateChainState(
                deviceId = device.deviceId,
                lastReceiptSequence = nextSeq,
                lastChainHash = computedEntryHash,
                lastDeviceTimestamp = nowIso,
            )

            // Enqueue for eTIMS sync
            saleDao.insertSyncQueueItem(
                EtimsSyncQueueEntity(
                    queueId = UUID.randomUUID().toString(),
                    saleId = saleId,
                    queueStatus = QueueStatus.PENDING.name,
                    attemptCount = 0,
                    nextRetryAt = null,
                    syncedAt = null,
                    lastErrorCode = null,
                    lastErrorMessage = null,
                    createdAt = nowIso,
                    updatedAt = nowIso,
                ),
            )

            // Record SALE stock movements ONLY for Normal ('N') non-service sales
            if (request.saleType == SaleType.NORMAL) {
                val stockMovements = resolvedItems.mapIndexedNotNull { index, (_, item, _) ->
                    if (item.itemTypeCode == ItemType.SERVICE.code) {
                        null
                    } else {
                        val qtyMilli = request.lines[index].quantityMilli
                        StockMovementEntity(
                            movementId = UUID.randomUUID().toString(),
                            itemId = item.itemId,
                            movementType = MovementType.SALE.name,
                            quantityMilli = -qtyMilli,
                            referenceSaleId = saleId,
                            note = "Sale seq #$nextSeq",
                            cashierId = cashier.userId,
                            createdAt = nowIso,
                            kraReportedAt = null,
                        )
                    }
                }
                if (stockMovements.isNotEmpty()) {
                    stockMovementDao.insertMovements(stockMovements)
                }
            }

            aggregate
        }
    }

    suspend fun createRefund(request: RefundRequest): SaleAggregate {
        require(request.lines.isNotEmpty()) { "Refund must include at least one line item" }
        require(request.payments.isNotEmpty()) { "Refund must include at least one payment" }
        require(request.originalSaleId.isNotBlank()) { "Refund requires originalSaleId" }

        return db.withTransaction {
            val device = requireNotNull(deviceDao.getById(request.deviceId)) {
                "Device not found: ${request.deviceId}"
            }
            val cashier = requireNotNull(userDao.getById(request.cashierId)) {
                "Cashier not found: ${request.cashierId}"
            }
            require(cashier.active) { "Cashier '${cashier.userId}' is inactive" }

            val config = merchantConfigDao.getConfig()
            val fiscalPattern = config?.fiscalPattern?.let { FiscalPattern.valueOf(it) }
                ?: FiscalPattern.PATTERN_A_VSCU
            val roundingMode = config?.taxRoundingMode?.let { TaxRoundingMode.valueOf(it) }
                ?: TaxRoundingMode.PER_LINE_HALF_UP

            if (fiscalPattern == FiscalPattern.PATTERN_B_OSCU &&
                request.saleType == SaleType.NORMAL &&
                !request.isOnlineConnected
            ) {
                throw OfflineNotAllowedInPatternBException(
                    "Pattern B (OSCU) requires active internet connectivity for refunds",
                )
            }

            if (request.enforceClockGuard && clockIntegrityGuard != null) {
                val clockEval = clockIntegrityGuard.evaluateForSale(request.deviceId)
                if (!clockEval.isSaleAllowed) {
                    throw ClockIntegrityBlockedException(
                        clockEval.salesBlockedReason ?: "Refund blocked by clock integrity guard",
                    )
                }
            }

            val originalSale = requireNotNull(saleDao.getSaleById(request.originalSaleId)) {
                "Original sale not found: ${request.originalSaleId}"
            }
            require(originalSale.receiptTypeCode == ReceiptType.SALE.code) {
                "Cannot refund a credit note/refund (${originalSale.saleId})"
            }
            require(originalSale.saleTypeCode == SaleType.NORMAL.code) {
                "Only Normal (N) sales can be refunded"
            }

            val originalItems = saleDao.getSaleItems(originalSale.saleId)
            val originalQtyByItem = originalItems.groupBy { it.itemId }
                .mapValues { (_, items) -> items.sumOf { it.quantityMilli } }
            val originalLineByItem = originalItems.associateBy { it.itemId }

            val alreadyRefundedByItem = saleDao.getRefundedQuantityByItem(originalSale.saleId)
                .associate { it.itemId to it.totalQuantityMilli }
            val alreadyRefundedGross = saleDao.getRefundedGrossTotal(originalSale.saleId)

            // Consolidate/validate requested quantities per item against cumulative bounds
            val requestedQtyByItem = mutableMapOf<String, Long>()
            for (line in request.lines) {
                require(line.quantityMilli > 0L) { "Refund quantityMilli must be > 0" }
                requestedQtyByItem[line.itemId] = (requestedQtyByItem[line.itemId] ?: 0L) + line.quantityMilli
            }
            for ((itemId, requestedQty) in requestedQtyByItem) {
                val origQty = originalQtyByItem[itemId]
                    ?: throw IllegalArgumentException("Item '$itemId' was not part of original sale '${originalSale.saleId}'")
                val prevRefunded = alreadyRefundedByItem[itemId] ?: 0L
                require(prevRefunded + requestedQty <= origQty) {
                    "Cumulative refund quantity (${prevRefunded + requestedQty}) for item '$itemId' exceeds original sold quantity ($origQty)"
                }
            }

            val resolvedItems = request.lines.mapIndexed { idx, line ->
                val origLine = requireNotNull(originalLineByItem[line.itemId]) {
                    "Original sale line missing for item '${line.itemId}'"
                }
                val catalogItem = itemDao.getById(line.itemId)
                Triple(idx + 1, origLine, catalogItem)
            }

            val taxInputs = resolvedItems.mapIndexed { idx, (lineNum, origLine, catalogItem) ->
                TaxLineInput(
                    lineNumber = lineNum,
                    itemId = origLine.itemId,
                    unitPriceCents = origLine.unitPriceCents,
                    quantityMilli = request.lines[idx].quantityMilli,
                    taxType = TaxType.fromCode(origLine.taxTypeCode),
                    taxRateBps = origLine.taxRateBps,
                    taxInclusive = catalogItem?.taxInclusive ?: true,
                )
            }

            val taxSummary = TaxCalculator.calculateInvoice(taxInputs, roundingMode)
            require(alreadyRefundedGross + taxSummary.totalGrossCents <= originalSale.totalGrossCents) {
                "Cumulative refund gross (${alreadyRefundedGross + taxSummary.totalGrossCents}) exceeds original sale total (${originalSale.totalGrossCents})"
            }

            val nowIso = KraDateFormatter.formatUtcIso(utcClock())
            val refundSaleId = UUID.randomUUID().toString()
            val nextSeq = device.lastReceiptSequence + 1L
            val prevHash = device.lastChainHash

            val refundItems = taxSummary.lines.mapIndexed { idx, calc ->
                val (_, origLine, _) = resolvedItems[idx]
                SaleItemRecord(
                    saleItemId = UUID.randomUUID().toString(),
                    saleId = refundSaleId,
                    lineNumber = calc.lineNumber,
                    itemId = origLine.itemId,
                    itemNameSnapshot = origLine.itemNameSnapshot,
                    kraItemCodeSnapshot = origLine.kraItemCodeSnapshot,
                    quantityUnitCodeSnapshot = origLine.quantityUnitCodeSnapshot,
                    quantityMilli = request.lines[idx].quantityMilli,
                    unitPriceCents = origLine.unitPriceCents,
                    taxTypeCode = calc.taxType,
                    taxRateBps = calc.taxRateBps,
                    netAmountCents = calc.netAmountCents,
                    taxAmountCents = calc.taxAmountCents,
                    grossAmountCents = calc.grossAmountCents,
                )
            }

            val payments = buildValidatedPayments(
                saleId = refundSaleId,
                requests = request.payments,
                expectedTotalGrossCents = taxSummary.totalGrossCents,
                createdAtIso = nowIso,
            )

            val placeholderRefund = SaleRecord(
                saleId = refundSaleId,
                deviceId = device.deviceId,
                cashierId = cashier.userId,
                receiptSequence = nextSeq,
                saleTypeCode = request.saleType,
                receiptTypeCode = ReceiptType.REFUND,
                originalSaleId = originalSale.saleId,
                customerPin = originalSale.customerPin,
                customerName = originalSale.customerName,
                subtotalNetCents = taxSummary.subtotalNetCents,
                totalTaxCents = taxSummary.totalTaxCents,
                totalGrossCents = taxSummary.totalGrossCents,
                cashTenderedCents = null,
                changeCents = null,
                deviceTimestamp = nowIso,
                createdAt = nowIso,
                prevHash = prevHash,
                entryHash = HmacChainVerifier.GENESIS_HASH,
            )

            val canonicalInput = SaleAggregate(placeholderRefund, refundItems, payments).toCanonicalInput()
            val computedEntryHash = HmacChainVerifier.computeEntryHash(canonicalInput, hmacSigner)
            val finalRefund = placeholderRefund.copy(entryHash = computedEntryHash)
            val aggregate = SaleAggregate(finalRefund, refundItems, payments)

            saleDao.insertSale(SaleEntity.fromDomain(finalRefund))
            saleDao.insertSaleItems(refundItems.map(SaleItemEntity::fromDomain))
            paymentDao.insertPayments(payments.map(PaymentEntity::fromDomain))

            deviceDao.updateChainState(
                deviceId = device.deviceId,
                lastReceiptSequence = nextSeq,
                lastChainHash = computedEntryHash,
                lastDeviceTimestamp = nowIso,
            )

            saleDao.insertSyncQueueItem(
                EtimsSyncQueueEntity(
                    queueId = UUID.randomUUID().toString(),
                    saleId = refundSaleId,
                    queueStatus = QueueStatus.PENDING.name,
                    attemptCount = 0,
                    nextRetryAt = null,
                    syncedAt = null,
                    lastErrorCode = null,
                    lastErrorMessage = null,
                    createdAt = nowIso,
                    updatedAt = nowIso,
                ),
            )

            if (request.saleType == SaleType.NORMAL) {
                val returnMovements = resolvedItems.mapIndexedNotNull { idx, (_, origLine, catalogItem) ->
                    if (catalogItem?.itemTypeCode == ItemType.SERVICE.code) {
                        null
                    } else {
                        StockMovementEntity(
                            movementId = UUID.randomUUID().toString(),
                            itemId = origLine.itemId,
                            movementType = MovementType.RETURN_IN.name,
                            quantityMilli = request.lines[idx].quantityMilli,
                            referenceSaleId = refundSaleId,
                            note = "Refund of seq #${originalSale.receiptSequence}",
                            cashierId = cashier.userId,
                            createdAt = nowIso,
                            kraReportedAt = null,
                        )
                    }
                }
                if (returnMovements.isNotEmpty()) {
                    stockMovementDao.insertMovements(returnMovements)
                }
            }

            aggregate
        }
    }

    suspend fun getSaleAggregate(saleId: String): SaleAggregate? {
        val sale = saleDao.getSaleById(saleId)?.toDomain() ?: return null
        val items = saleDao.getSaleItems(saleId).map { it.toDomain() }
        val payments = paymentDao.getPaymentsForSale(saleId).map { it.toDomain() }
        return SaleAggregate(sale, items, payments)
    }

    suspend fun reconcileMpesaPayment(
        paymentId: String,
        verificationStatus: PaymentVerificationStatus,
        mpesaReference: String?,
    ) {
        val normalizedRef = MoneyAndQuantity.normalizeMpesaReference(mpesaReference)
        paymentDao.updateMpesaReconciliation(
            paymentId = paymentId,
            verificationStatus = verificationStatus.name,
            mpesaReference = normalizedRef,
        )
    }

    suspend fun recordFiscalResult(result: FiscalResultRecord) {
        saleDao.insertFiscalResult(SaleFiscalResultEntity.fromDomain(result))
    }

    fun observeSalesWithSyncStatus(limit: Int = 100): Flow<List<SalesWithSyncStatusView>> =
        saleDao.observeSalesWithSyncStatus(limit)

    fun observePendingSyncCount(): Flow<Int> = saleDao.observePendingSyncCount()

    fun observeDeadLetterCount(): Flow<Int> = saleDao.observeDeadLetterCount()

    private fun buildValidatedPayments(
        saleId: String,
        requests: List<CheckoutPaymentRequest>,
        expectedTotalGrossCents: Long,
        createdAtIso: String,
    ): List<PaymentRecord> {
        val paymentRecords = requests.map { req ->
            val normalizedRef = MoneyAndQuantity.normalizeMpesaReference(req.mpesaReference)
            val status = req.verificationStatus ?: when (req.method) {
                PaymentMethod.CASH, PaymentMethod.CREDIT -> PaymentVerificationStatus.NOT_APPLICABLE
                PaymentMethod.MPESA -> when {
                    !req.checkoutRequestId.isNullOrBlank() -> PaymentVerificationStatus.PENDING_STK
                    normalizedRef != null -> PaymentVerificationStatus.UNVERIFIED_OFFLINE
                    else -> PaymentVerificationStatus.UNVERIFIED_OFFLINE
                }
            }
            PaymentRecord(
                paymentId = UUID.randomUUID().toString(),
                saleId = saleId,
                method = req.method,
                amountCents = req.amountCents,
                mpesaReference = normalizedRef,
                mpesaPhone = req.mpesaPhone?.trim()?.ifEmpty { null },
                verificationStatus = status,
                checkoutRequestId = req.checkoutRequestId?.trim()?.ifEmpty { null },
                createdAt = createdAtIso,
            )
        }

        val paymentSum = paymentRecords.sumOf { it.amountCents }
        require(paymentSum == expectedTotalGrossCents) {
            "Sum of payments ($paymentSum) must equal totalGrossCents ($expectedTotalGrossCents)"
        }
        if (expectedTotalGrossCents > 0L) {
            require(paymentRecords.all { it.amountCents > 0L }) {
                "Each payment row on a positive-total sale must have amountCents > 0"
            }
        }
        return paymentRecords
    }

    private fun computeChangeCents(
        cashTenderedCents: Long?,
        payments: List<PaymentRecord>,
    ): Long? {
        if (cashTenderedCents == null) return null
        val cashApplied = payments.filter { it.method == PaymentMethod.CASH }.sumOf { it.amountCents }
        require(cashTenderedCents >= cashApplied) {
            "cashTenderedCents ($cashTenderedCents) cannot be less than cash payment amount ($cashApplied)"
        }
        return cashTenderedCents - cashApplied
    }
}
