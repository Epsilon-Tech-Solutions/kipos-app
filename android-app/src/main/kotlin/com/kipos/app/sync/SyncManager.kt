package com.kipos.app.sync

import com.kipos.app.data.ClockIntegrityGuard
import com.kipos.app.data.KiposDatabase
import com.kipos.app.data.entity.EtimsSyncQueueEntity
import com.kipos.app.data.entity.KraCodeListEntity
import com.kipos.app.data.entity.SaleFiscalResultEntity
import com.kipos.app.network.BackendApiClient
import com.kipos.app.network.BackendApiException
import com.kipos.app.telemetry.TelemetryReporter
import com.kipos.shared.hash.ChainVerificationResult
import com.kipos.shared.hash.HmacChainVerifier
import com.kipos.shared.hash.HmacSigner
import com.kipos.shared.model.ChainAuditStatus
import com.kipos.shared.model.FiscalPattern
import com.kipos.shared.model.MoneyAndQuantity
import com.kipos.shared.model.MovementType
import com.kipos.shared.model.PaymentVerificationStatus
import com.kipos.shared.model.QueueStatus
import com.kipos.shared.model.ReceiptType
import com.kipos.shared.model.SaleAggregate
import com.kipos.shared.model.TaxRoundingMode
import com.kipos.shared.model.TaxType
import com.kipos.shared.protocol.MpesaReconcileItemDto
import com.kipos.shared.protocol.MpesaReconcileRequest
import com.kipos.shared.protocol.SaleSyncDisposition
import com.kipos.shared.protocol.StockMovementSyncDto
import com.kipos.shared.protocol.SyncPaymentDto
import com.kipos.shared.protocol.SyncSaleDto
import com.kipos.shared.protocol.SyncSaleItemDto
import com.kipos.shared.protocol.SyncSalesBatchRequest
import com.kipos.shared.protocol.SyncStockMovementsRequest
import com.kipos.shared.time.ClockPolicy
import com.kipos.shared.time.KraDateFormatter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.Instant
import java.util.PriorityQueue
import kotlin.math.min

data class SyncStatusSummary(
    val pendingCount: Int = 0,
    val deadLetterCount: Int = 0,
    val unverifiedMpesaCount: Int = 0,
    val lastSyncedAt: String? = null,
    val offlineWindowExpired: Boolean = false,
    val isSyncing: Boolean = false,
    val lastErrorMessage: String? = null,
)

data class SalesSyncOutcome(
    val syncedCount: Int = 0,
    val retryableCount: Int = 0,
    val deadLetterCount: Int = 0,
    val deferredCount: Int = 0,
    val chainAuditFailed: Boolean = false,
    val errorMessage: String? = null,
)

data class SyncAllOutcome(
    val timeAnchored: Boolean = false,
    val salesOutcome: SalesSyncOutcome = SalesSyncOutcome(),
    val stockMovementsReported: Int = 0,
    val mpesaReconciledCount: Int = 0,
    val kraCodesRefreshed: Int = 0,
    val telemetryUploadedCount: Int = 0,
) {
    val hasTransientFailures: Boolean
        get() = salesOutcome.retryableCount > 0 || salesOutcome.errorMessage != null
}

/**
 * Orchestrates offline-first eTIMS sync, H2 crash recovery, local hash-chain verification,
 * topological S -> R ordering, exponential backoff, stock movement reporting, M-Pesa
 * reconciliation, KRA code-list refresh, clock anchoring, and telemetry upload.
 */
class SyncManager(
    private val db: KiposDatabase,
    private val apiClient: BackendApiClient,
    private val hmacSigner: HmacSigner,
    private val clockIntegrityGuard: ClockIntegrityGuard,
    private val telemetryReporter: TelemetryReporter? = null,
    private val utcClock: () -> Instant = { Instant.now() },
    observeScope: CoroutineScope? = null,
) {
    private val deviceDao = db.deviceDao()
    private val userDao = db.userDao()
    private val itemDao = db.itemDao()
    private val saleDao = db.saleDao()
    private val paymentDao = db.paymentDao()
    private val stockMovementDao = db.stockMovementDao()
    private val kraCodeListDao = db.kraCodeListDao()
    private val merchantConfigDao = db.merchantConfigDao()

    private val syncMutex = Mutex()
    private val _statusSummary = MutableStateFlow(SyncStatusSummary())
    val statusSummary: StateFlow<SyncStatusSummary> = _statusSummary.asStateFlow()

    init {
        observeScope?.launch {
            combine(
                saleDao.observePendingSyncCount(),
                saleDao.observeDeadLetterCount(),
                paymentDao.observePaymentsPendingReconciliation(),
                deviceDao.observePrimaryDevice(),
                merchantConfigDao.observeConfig(),
            ) { pending, deadLetter, pendingMpesa, device, config ->
                val now = utcClock()
                val expired = isOfflineWindowExpired(
                    lastSyncedAtIso = device?.lastServerSyncedAt,
                    fiscalPatternRaw = config?.fiscalPattern,
                    maxOfflineHours = config?.maxOfflineWindowHours ?: ClockPolicy.DEFAULT_MAX_OFFLINE_WINDOW_HOURS,
                    now = now,
                )
                Triple(
                    Triple(pending, deadLetter, pendingMpesa.size),
                    device?.lastServerSyncedAt,
                    expired,
                )
            }.collect { (counts, lastSyncedAt, expired) ->
                _statusSummary.update { current ->
                    current.copy(
                        pendingCount = counts.first,
                        deadLetterCount = counts.second,
                        unverifiedMpesaCount = counts.third,
                        lastSyncedAt = lastSyncedAt,
                        offlineWindowExpired = expired,
                    )
                }
            }
        }
    }

    /**
     * H2 Crash recovery: resets any stale `IN_FLIGHT` queue items left by process death
     * back to `PENDING` (`attempt_count == 0`) or `FAILED_RETRYABLE` (`attempt_count > 0`).
     */
    suspend fun recoverCrashInFlightState() {
        val nowIso = KraDateFormatter.formatUtcIso(utcClock())
        saleDao.resetStaleInFlight(nowIso)
        refreshStatus()
    }

    suspend fun refreshStatus() {
        val device = deviceDao.getPrimaryDevice()
        val config = merchantConfigDao.getConfig()
        val allQueue = saleDao.getAllQueueItems()
        val pendingCount = allQueue.count {
            it.queueStatus == QueueStatus.PENDING.name ||
                it.queueStatus == QueueStatus.IN_FLIGHT.name ||
                it.queueStatus == QueueStatus.FAILED_RETRYABLE.name
        }
        val deadLetterCount = allQueue.count { it.queueStatus == QueueStatus.DEAD_LETTER.name }
        val unverifiedMpesaCount = paymentDao.getPaymentsPendingReconciliation().size
        val expired = isOfflineWindowExpired(
            lastSyncedAtIso = device?.lastServerSyncedAt,
            fiscalPatternRaw = config?.fiscalPattern,
            maxOfflineHours = config?.maxOfflineWindowHours ?: ClockPolicy.DEFAULT_MAX_OFFLINE_WINDOW_HOURS,
            now = utcClock(),
        )
        _statusSummary.update { current ->
            current.copy(
                pendingCount = pendingCount,
                deadLetterCount = deadLetterCount,
                unverifiedMpesaCount = unverifiedMpesaCount,
                lastSyncedAt = device?.lastServerSyncedAt,
                offlineWindowExpired = expired,
            )
        }
    }

    suspend fun syncAll(refreshKraCodes: Boolean = false): SyncAllOutcome = syncMutex.withLock {
        _statusSummary.update { it.copy(isSyncing = true, lastErrorMessage = null) }
        try {
            val nowIso = KraDateFormatter.formatUtcIso(utcClock())
            saleDao.resetStaleInFlight(nowIso)

            val timeAnchored = runCatching { anchorTimeInternal() }.getOrDefault(false)
            val salesOutcome = syncPendingSalesInternal()
            val stockReported = runCatching { syncStockMovementsInternal() }.getOrDefault(0)
            val mpesaReconciled = runCatching { reconcilePendingMpesaInternal() }.getOrDefault(0)
            val codesRefreshed = runCatching { refreshKraCodeListsInternal(refreshKraCodes) }.getOrDefault(0)
            val telemetryUploaded = runCatching { uploadTelemetryInternal() }.getOrDefault(0)

            return SyncAllOutcome(
                timeAnchored = timeAnchored,
                salesOutcome = salesOutcome,
                stockMovementsReported = stockReported,
                mpesaReconciledCount = mpesaReconciled,
                kraCodesRefreshed = codesRefreshed,
                telemetryUploadedCount = telemetryUploaded,
            )
        } finally {
            _statusSummary.update { it.copy(isSyncing = false) }
            refreshStatus()
        }
    }

    suspend fun anchorTime(): Boolean = syncMutex.withLock {
        val ok = anchorTimeInternal()
        refreshStatus()
        ok
    }

    suspend fun syncPendingSales(batchSize: Int = DEFAULT_BATCH_SIZE): SalesSyncOutcome = syncMutex.withLock {
        _statusSummary.update { it.copy(isSyncing = true, lastErrorMessage = null) }
        try {
            saleDao.resetStaleInFlight(KraDateFormatter.formatUtcIso(utcClock()))
            return syncPendingSalesInternal(batchSize)
        } finally {
            _statusSummary.update { it.copy(isSyncing = false) }
            refreshStatus()
        }
    }

    suspend fun syncStockMovements(batchSize: Int = DEFAULT_BATCH_SIZE): Int = syncMutex.withLock {
        val count = syncStockMovementsInternal(batchSize)
        refreshStatus()
        count
    }

    suspend fun reconcilePendingMpesa(): Int = syncMutex.withLock {
        val count = reconcilePendingMpesaInternal()
        refreshStatus()
        count
    }

    suspend fun refreshKraCodeLists(forceRefreshFromKra: Boolean = false): Int = syncMutex.withLock {
        val count = refreshKraCodeListsInternal(forceRefreshFromKra)
        refreshStatus()
        count
    }

    suspend fun uploadTelemetry(): Int = syncMutex.withLock {
        uploadTelemetryInternal()
    }

    private suspend fun anchorTimeInternal(): Boolean {
        val device = deviceDao.getPrimaryDevice() ?: return false
        val serverTime = apiClient.serverTime()
        clockIntegrityGuard.recordServerTimeAnchor(
            deviceId = device.deviceId,
            serverUtc = KraDateFormatter.parseUtcIso(serverTime.serverUtc),
        )
        return true
    }

    private suspend fun syncPendingSalesInternal(batchSize: Int = MAX_SYNC_BATCH_SIZE): SalesSyncOutcome {
        val config = merchantConfigDao.getConfig() ?: return SalesSyncOutcome()
        val device = deviceDao.getPrimaryDevice() ?: return SalesSyncOutcome()

        // 1. Verify full local hash-chain integrity in bounded O(PAGE_SIZE) pages before upload
        val chainResult = verifyLocalChainPaged(device.deviceId)
        if (!chainResult.valid) {
            val msg = chainResult.failureReason ?: "Local HMAC hash chain verification failed"
            telemetryReporter?.recordChainIntegrityFailure(msg, chainResult.failedSaleId)
            _statusSummary.update { it.copy(lastErrorMessage = msg) }
            return SalesSyncOutcome(chainAuditFailed = true, errorMessage = msg)
        }

        // 2. Load pending/retryable queue items in strict receipt_sequence ASC order
        //    and enforce head-of-line blocking: stop as soon as a head item is still in backoff.
        val now = utcClock()
        val nowIso = KraDateFormatter.formatUtcIso(now)
        val orderedQueue = saleDao.getPendingAndRetryableQueueItemsOrdered(device.deviceId)
        if (orderedQueue.isEmpty()) return SalesSyncOutcome()

        val selectedQueue = mutableListOf<EtimsSyncQueueEntity>()
        val selectedSaleEntities = mutableMapOf<String, com.kipos.app.data.entity.SaleEntity>()
        var deadLetteredLocally = 0

        for (queueItem in orderedQueue) {
            if (selectedQueue.size >= batchSize) break

            // Head-of-line sequence guard: do NOT skip over a FAILED_RETRYABLE item still in backoff
            if (queueItem.nextRetryAt != null && queueItem.nextRetryAt > nowIso) {
                break
            }

            val saleEntity = saleDao.getSaleById(queueItem.saleId) ?: continue

            // If this is a refund ('R') whose original sale is already DEAD_LETTER,
            // transition the refund to DEAD_LETTER cleanly without blocking sales behind it.
            val origId = saleEntity.originalSaleId
            if (saleEntity.receiptTypeCode == ReceiptType.REFUND.code && origId != null) {
                val origQueue = saleDao.getSyncQueueBySaleId(origId)
                if (origQueue?.queueStatus == QueueStatus.DEAD_LETTER.name) {
                    val dlqMessage = "Original sale $origId is DEAD_LETTER"
                    saleDao.updateSyncQueueStatus(
                        saleId = queueItem.saleId,
                        status = QueueStatus.DEAD_LETTER.name,
                        attemptCount = queueItem.attemptCount + 1,
                        nextRetryAt = null,
                        syncedAt = null,
                        errorCode = "ERR_ORIGINAL_SALE_DEAD_LETTER",
                        errorMessage = dlqMessage,
                        updatedAt = nowIso,
                    )
                    telemetryReporter?.recordDeadLetter(
                        saleId = queueItem.saleId,
                        receiptSequence = saleEntity.receiptSequence,
                        errorCode = "ERR_ORIGINAL_SALE_DEAD_LETTER",
                        errorMessage = dlqMessage,
                    )
                    deadLetteredLocally += 1
                    continue
                }
            }

            selectedQueue += queueItem
            selectedSaleEntities[saleEntity.saleId] = saleEntity
        }

        if (selectedQueue.isEmpty()) {
            return SalesSyncOutcome(deadLetterCount = deadLetteredLocally)
        }

        // Batch-load items & payments only for the bounded upload batch (<= MAX_SYNC_BATCH_SIZE)
        val batchSaleIds = selectedQueue.map { it.saleId }
        val itemsBySaleId = saleDao.getSaleItemsForSales(batchSaleIds).groupBy { it.saleId }
        val paymentsBySaleId = paymentDao.getPaymentsForSales(batchSaleIds).groupBy { it.saleId }
        val candidateSaleIds = batchSaleIds.toSet()

        val readyItems = mutableListOf<Pair<EtimsSyncQueueEntity, SaleAggregate>>()
        var deferredCount = 0

        for (queueItem in selectedQueue) {
            val saleEntity = selectedSaleEntities[queueItem.saleId] ?: continue
            val items = itemsBySaleId[saleEntity.saleId].orEmpty().map { it.toDomain() }
            val payments = paymentsBySaleId[saleEntity.saleId].orEmpty().map { it.toDomain() }
            val aggregate = SaleAggregate(saleEntity.toDomain(), items, payments)

            val origId = aggregate.sale.originalSaleId
            if (aggregate.sale.receiptTypeCode == ReceiptType.REFUND && origId != null) {
                val origQueue = saleDao.getSyncQueueBySaleId(origId)
                val origStatus = origQueue?.queueStatus
                val origReadyInSameBatch = origId in candidateSaleIds
                val origSynced = origStatus == QueueStatus.SYNCED.name
                if (!origSynced && !origReadyInSameBatch) {
                    deferredCount += 1
                    continue
                }
            }
            readyItems += queueItem to aggregate
        }

        if (readyItems.isEmpty()) {
            return SalesSyncOutcome(
                deadLetterCount = deadLetteredLocally,
                deferredCount = deferredCount,
            )
        }

        // 3. Order topologically (S before dependent R, tie-broken by receiptSequence ASC)
        val orderedPairs = topologicallyOrderQueuePairs(readyItems)
        val queueBySaleId = orderedPairs.associate { it.first.saleId to it.first }

        // 4. Mark IN_FLIGHT before network request
        for ((queueItem, _) in orderedPairs) {
            saleDao.updateSyncQueueStatus(
                saleId = queueItem.saleId,
                status = QueueStatus.IN_FLIGHT.name,
                attemptCount = queueItem.attemptCount,
                nextRetryAt = queueItem.nextRetryAt,
                syncedAt = queueItem.syncedAt,
                errorCode = queueItem.lastErrorCode,
                errorMessage = queueItem.lastErrorMessage,
                updatedAt = nowIso,
            )
        }

        // 5. Build DTO payload
        val userNameCache = mutableMapOf<String, String>()
        val itemCache = mutableMapOf<String, Pair<String, String>>()
        val saleDtos = orderedPairs.map { (_, agg) ->
            val cashierName = userNameCache.getOrPut(agg.sale.cashierId) {
                userDao.getById(agg.sale.cashierId)?.fullName ?: "Cashier"
            }
            val itemDtos = agg.items.map { line ->
                val (itemClassCode, pkgCode) = itemCache.getOrPut(line.itemId) {
                    val catalogItem = itemDao.getById(line.itemId)
                    (catalogItem?.itemClassCode ?: DEFAULT_FALLBACK_ITEM_CLASS) to
                        (catalogItem?.packagingUnitCode ?: DEFAULT_PACKAGING_UNIT)
                }
                SyncSaleItemDto(
                    saleItemId = line.saleItemId,
                    lineNumber = line.lineNumber,
                    itemId = line.itemId,
                    itemNameSnapshot = line.itemNameSnapshot,
                    kraItemCodeSnapshot = line.kraItemCodeSnapshot,
                    itemClassCodeSnapshot = itemClassCode,
                    packagingUnitCodeSnapshot = pkgCode,
                    quantityUnitCodeSnapshot = line.quantityUnitCodeSnapshot,
                    quantityMilli = line.quantityMilli,
                    unitPriceCents = line.unitPriceCents,
                    taxTypeCode = line.taxTypeCode,
                    taxRateBps = line.taxRateBps,
                    netAmountCents = line.netAmountCents,
                    taxAmountCents = line.taxAmountCents,
                    grossAmountCents = line.grossAmountCents,
                )
            }
            val paymentDtos = agg.payments.map { p ->
                SyncPaymentDto(
                    paymentId = p.paymentId,
                    method = p.method,
                    amountCents = p.amountCents,
                    mpesaReference = p.mpesaReference,
                    mpesaPhone = p.mpesaPhone,
                    verificationStatus = p.verificationStatus,
                    checkoutRequestId = p.checkoutRequestId,
                )
            }
            SyncSaleDto(
                saleId = agg.sale.saleId,
                deviceId = agg.sale.deviceId,
                cashierId = agg.sale.cashierId,
                cashierName = cashierName,
                receiptSequence = agg.sale.receiptSequence,
                saleTypeCode = agg.sale.saleTypeCode,
                receiptTypeCode = agg.sale.receiptTypeCode,
                originalSaleId = agg.sale.originalSaleId,
                customerPin = agg.sale.customerPin,
                customerName = agg.sale.customerName,
                subtotalNetCents = agg.sale.subtotalNetCents,
                totalTaxCents = agg.sale.totalTaxCents,
                totalGrossCents = agg.sale.totalGrossCents,
                cashTenderedCents = agg.sale.cashTenderedCents,
                changeCents = agg.sale.changeCents,
                deviceTimestamp = agg.sale.deviceTimestamp,
                prevHash = agg.sale.prevHash,
                entryHash = agg.sale.entryHash,
                items = itemDtos,
                payments = paymentDtos,
            )
        }

        val request = SyncSalesBatchRequest(
            merchantId = config.merchantId,
            branchId = config.branchId,
            deviceId = device.deviceId,
            chainHeadHash = device.lastChainHash,
            fiscalPattern = FiscalPattern.valueOf(config.fiscalPattern),
            taxRoundingMode = TaxRoundingMode.valueOf(config.taxRoundingMode),
            sales = saleDtos,
        )

        val response = try {
            apiClient.syncSales(request)
        } catch (e: Exception) {
            val errorCode = (e as? BackendApiException)?.errorCode ?: e::class.java.simpleName
            val errorMessage = e.message ?: "Sync failed"
            markBatchRetryable(orderedPairs.map { it.first }, now, errorCode, errorMessage)
            telemetryReporter?.recordSyncFailure(
                stage = "sync_sales",
                errorCode = errorCode,
                errorMessage = errorMessage,
                retryable = true,
                saleCount = orderedPairs.size,
            )
            _statusSummary.update { it.copy(lastErrorMessage = errorMessage) }
            return SalesSyncOutcome(
                retryableCount = orderedPairs.size,
                deferredCount = deferredCount,
                errorMessage = errorMessage,
            )
        }

        // 6. Update clock anchor from serverUtc on every sync response
        val serverUtcInstant = runCatching { KraDateFormatter.parseUtcIso(response.serverUtc) }
            .getOrElse { utcClock() }
        clockIntegrityGuard.recordServerTimeAnchor(device.deviceId, serverUtcInstant)

        // 7. Check server-side chain audit outcome
        if (response.chainAuditStatus == ChainAuditStatus.CHAIN_TAMPER_DETECTED ||
            response.chainAuditStatus == ChainAuditStatus.SEQUENCE_GAP_DETECTED
        ) {
            val msg = response.chainAuditMessage
                ?: "Server chain audit rejected batch: ${response.chainAuditStatus}"
            telemetryReporter?.recordChainIntegrityFailure(msg, orderedPairs.firstOrNull()?.first?.saleId)
            markBatchRetryable(
                orderedPairs.map { it.first },
                now,
                response.chainAuditStatus.name,
                msg,
            )
            _statusSummary.update { it.copy(lastErrorMessage = msg) }
            return SalesSyncOutcome(
                retryableCount = orderedPairs.size,
                deferredCount = deferredCount,
                chainAuditFailed = true,
                errorMessage = msg,
            )
        }

        // 8. Reconcile per-sale dispositions
        var syncedCount = 0
        var retryableCount = 0
        var deadLetterCount = deadLetteredLocally
        val processedSaleIds = mutableSetOf<String>()

        for (result in response.results) {
            val queueItem = queueBySaleId[result.saleId] ?: continue
            processedSaleIds += result.saleId

            when (result.disposition) {
                SaleSyncDisposition.SYNCED -> {
                    val fiscalDto = result.fiscalResult
                    if (fiscalDto != null && saleDao.getFiscalResult(result.saleId) == null) {
                        saleDao.insertFiscalResult(
                            SaleFiscalResultEntity(
                                saleId = result.saleId,
                                etimsRcptNo = fiscalDto.etimsRcptNo,
                                etimsInvcNo = fiscalDto.etimsInvcNo,
                                etimsCuSerial = fiscalDto.etimsCuSerial,
                                etimsIntrlData = fiscalDto.etimsIntrlData,
                                etimsReceiptSign = fiscalDto.etimsReceiptSign,
                                etimsQrCodeUrl = fiscalDto.etimsQrCodeUrl,
                                fiscalMode = fiscalDto.fiscalMode.name,
                                receivedAt = fiscalDto.receivedAt,
                            ),
                        )
                    }
                    saleDao.updateSyncQueueStatus(
                        saleId = result.saleId,
                        status = QueueStatus.SYNCED.name,
                        attemptCount = queueItem.attemptCount + 1,
                        nextRetryAt = null,
                        syncedAt = response.serverUtc,
                        errorCode = null,
                        errorMessage = null,
                        updatedAt = response.serverUtc,
                    )
                    syncedCount += 1
                }

                SaleSyncDisposition.FAILED_RETRYABLE -> {
                    val nextAttempt = queueItem.attemptCount + 1
                    val backoffSeconds = calculateBackoffSeconds(queueItem.attemptCount)
                    val nextRetryIso = KraDateFormatter.formatUtcIso(now.plusSeconds(backoffSeconds))
                    saleDao.updateSyncQueueStatus(
                        saleId = result.saleId,
                        status = QueueStatus.FAILED_RETRYABLE.name,
                        attemptCount = nextAttempt,
                        nextRetryAt = nextRetryIso,
                        syncedAt = null,
                        errorCode = result.errorCode,
                        errorMessage = result.errorMessage,
                        updatedAt = response.serverUtc,
                    )
                    telemetryReporter?.recordSyncFailure(
                        stage = "sync_sales_item",
                        errorCode = result.errorCode,
                        errorMessage = result.errorMessage,
                        retryable = true,
                        saleCount = 1,
                    )
                    retryableCount += 1
                }

                SaleSyncDisposition.REJECTED_DEAD_LETTER -> {
                    saleDao.updateSyncQueueStatus(
                        saleId = result.saleId,
                        status = QueueStatus.DEAD_LETTER.name,
                        attemptCount = queueItem.attemptCount + 1,
                        nextRetryAt = null,
                        syncedAt = null,
                        errorCode = result.errorCode,
                        errorMessage = result.errorMessage,
                        updatedAt = response.serverUtc,
                    )
                    telemetryReporter?.recordDeadLetter(
                        saleId = result.saleId,
                        receiptSequence = result.receiptSequence,
                        errorCode = result.errorCode,
                        errorMessage = result.errorMessage,
                    )
                    deadLetterCount += 1
                }
            }
        }

        // Defensively revert any IN_FLIGHT item missing from server results
        val missing = orderedPairs.map { it.first }.filter { it.saleId !in processedSaleIds }
        if (missing.isNotEmpty()) {
            markBatchRetryable(missing, now, "MISSING_RESULT", "Server omitted sale result")
            retryableCount += missing.size
        }

        return SalesSyncOutcome(
            syncedCount = syncedCount,
            retryableCount = retryableCount,
            deadLetterCount = deadLetterCount,
            deferredCount = deferredCount,
        )
    }

    private suspend fun markBatchRetryable(
        queueItems: List<EtimsSyncQueueEntity>,
        now: Instant,
        errorCode: String?,
        errorMessage: String?,
    ) {
        val nowIso = KraDateFormatter.formatUtcIso(now)
        for (item in queueItems) {
            val nextAttempt = item.attemptCount + 1
            val backoffSeconds = calculateBackoffSeconds(item.attemptCount)
            val nextRetryIso = KraDateFormatter.formatUtcIso(now.plusSeconds(backoffSeconds))
            saleDao.updateSyncQueueStatus(
                saleId = item.saleId,
                status = QueueStatus.FAILED_RETRYABLE.name,
                attemptCount = nextAttempt,
                nextRetryAt = nextRetryIso,
                syncedAt = null,
                errorCode = errorCode,
                errorMessage = errorMessage,
                updatedAt = nowIso,
            )
        }
    }

    private suspend fun syncStockMovementsInternal(batchSize: Int = DEFAULT_BATCH_SIZE): Int {
        val config = merchantConfigDao.getConfig() ?: return 0
        val device = deviceDao.getPrimaryDevice() ?: return 0
        val unreported = stockMovementDao.getUnreportedMovements(limit = batchSize)
        if (unreported.isEmpty()) return 0

        val dtos = unreported.mapNotNull { mv ->
            val item = itemDao.getById(mv.itemId) ?: return@mapNotNull null
            val cashierName = userDao.getById(mv.cashierId)?.fullName ?: "Cashier"
            StockMovementSyncDto(
                movementId = mv.movementId,
                itemId = mv.itemId,
                kraItemCode = item.kraItemCode,
                itemClassCode = item.itemClassCode,
                itemName = item.name,
                packagingUnitCode = item.packagingUnitCode,
                quantityUnitCode = item.quantityUnitCode,
                taxTypeCode = TaxType.fromCode(item.taxTypeCode),
                unitPriceCents = item.unitPriceCents,
                movementType = MovementType.valueOf(mv.movementType),
                quantityMilli = mv.quantityMilli,
                referenceSaleId = mv.referenceSaleId,
                note = mv.note,
                cashierId = mv.cashierId,
                cashierName = cashierName,
                createdAt = mv.createdAt,
            )
        }
        if (dtos.isEmpty()) return 0

        val response = apiClient.syncStockMovements(
            SyncStockMovementsRequest(
                merchantId = config.merchantId,
                branchId = config.branchId,
                deviceId = device.deviceId,
                movements = dtos,
            ),
        )
        clockIntegrityGuard.recordServerTimeAnchor(
            deviceId = device.deviceId,
            serverUtc = KraDateFormatter.parseUtcIso(response.serverUtc),
        )

        var reportedCount = 0
        for (res in response.results) {
            if (res.accepted) {
                stockMovementDao.markKraReported(
                    movementId = res.movementId,
                    kraReportedAt = res.kraReportedAt ?: response.serverUtc,
                )
                reportedCount += 1
            }
        }
        return reportedCount
    }

    private suspend fun reconcilePendingMpesaInternal(): Int {
        val config = merchantConfigDao.getConfig() ?: return 0
        val device = deviceDao.getPrimaryDevice() ?: return 0
        val pendingPayments = paymentDao.getPaymentsPendingReconciliation()
        if (pendingPayments.isEmpty()) return 0

        val response = apiClient.reconcileMpesa(
            MpesaReconcileRequest(
                merchantId = config.merchantId,
                branchId = config.branchId,
                deviceId = device.deviceId,
                items = pendingPayments.map { p ->
                    MpesaReconcileItemDto(
                        paymentId = p.paymentId,
                        saleId = p.saleId,
                        mpesaReference = p.mpesaReference,
                        checkoutRequestId = p.checkoutRequestId,
                        amountCents = p.amountCents,
                    )
                },
            ),
        )
        clockIntegrityGuard.recordServerTimeAnchor(
            deviceId = device.deviceId,
            serverUtc = KraDateFormatter.parseUtcIso(response.serverUtc),
        )

        val paymentById = pendingPayments.associateBy { it.paymentId }
        var reconciledCount = 0
        for (res in response.results) {
            val existing = paymentById[res.paymentId] ?: continue
            val normalizedRef = MoneyAndQuantity.normalizeMpesaReference(
                res.mpesaReference ?: existing.mpesaReference,
            )
            if (res.verificationStatus == PaymentVerificationStatus.VERIFIED ||
                res.verificationStatus == PaymentVerificationStatus.FAILED ||
                normalizedRef != existing.mpesaReference
            ) {
                paymentDao.updateMpesaReconciliation(
                    paymentId = res.paymentId,
                    verificationStatus = res.verificationStatus.name,
                    mpesaReference = normalizedRef,
                )
                if (res.verificationStatus == PaymentVerificationStatus.VERIFIED ||
                    res.verificationStatus == PaymentVerificationStatus.FAILED
                ) {
                    reconciledCount += 1
                }
            }
        }
        return reconciledCount
    }

    private suspend fun refreshKraCodeListsInternal(forceRefreshFromKra: Boolean): Int {
        val device = deviceDao.getPrimaryDevice() ?: return 0
        val response = apiClient.fetchCodeLists(group = null, refresh = forceRefreshFromKra)
        clockIntegrityGuard.recordServerTimeAnchor(
            deviceId = device.deviceId,
            serverUtc = KraDateFormatter.parseUtcIso(response.serverUtc),
        )
        if (response.items.isNotEmpty()) {
            kraCodeListDao.upsertAll(
                response.items.map { KraCodeListEntity.fromDomain(it, response.serverUtc) },
            )
        }
        return response.items.size
    }

    private suspend fun uploadTelemetryInternal(): Int {
        val config = merchantConfigDao.getConfig() ?: return 0
        val device = deviceDao.getPrimaryDevice() ?: return 0
        val reporter = telemetryReporter ?: return 0
        return reporter.uploadPending(
            merchantId = config.merchantId,
            branchId = config.branchId,
            deviceId = device.deviceId,
        )
    }

    /**
     * Verifies the full local HMAC-SHA256 hash chain in bounded [CHAIN_VERIFY_PAGE_SIZE] pages,
     * retaining only O(page) records in memory at any time.
     */
    internal suspend fun verifyLocalChainPaged(deviceId: String): ChainVerificationResult {
        var fromSeq = 1L
        var expectedPrevHash = HmacChainVerifier.GENESIS_HASH
        var totalVerified = 0
        var finalSeq = 0L

        while (true) {
            val page = saleDao.getSalesPage(
                deviceId = deviceId,
                fromSequenceInclusive = fromSeq,
                limit = CHAIN_VERIFY_PAGE_SIZE,
            )
            if (page.isEmpty()) break

            val saleIds = page.map { it.saleId }
            val itemsBySaleId = if (saleIds.isNotEmpty()) {
                saleDao.getSaleItemsForSales(saleIds).groupBy { it.saleId }
            } else {
                emptyMap()
            }
            val paymentsBySaleId = if (saleIds.isNotEmpty()) {
                paymentDao.getPaymentsForSales(saleIds).groupBy { it.saleId }
            } else {
                emptyMap()
            }

            val pageAggregates = page.map { saleEntity ->
                SaleAggregate(
                    sale = saleEntity.toDomain(),
                    items = itemsBySaleId[saleEntity.saleId].orEmpty().map { it.toDomain() },
                    payments = paymentsBySaleId[saleEntity.saleId].orEmpty().map { it.toDomain() },
                )
            }

            val pageResult = HmacChainVerifier.verifyChain(
                salesInOrder = pageAggregates,
                expectedPrevHash = expectedPrevHash,
                expectedStartingSequence = fromSeq,
                signer = hmacSigner,
            )
            if (!pageResult.valid) {
                return ChainVerificationResult(
                    valid = false,
                    verifiedCount = totalVerified + pageResult.verifiedCount,
                    finalHeadHash = pageResult.finalHeadHash,
                    finalSequence = pageResult.finalSequence,
                    failureReason = pageResult.failureReason,
                    failedSaleId = pageResult.failedSaleId,
                )
            }

            totalVerified += pageResult.verifiedCount
            expectedPrevHash = pageResult.finalHeadHash
            finalSeq = pageResult.finalSequence
            fromSeq = finalSeq + 1L

            if (page.size < CHAIN_VERIFY_PAGE_SIZE) break
        }

        return ChainVerificationResult(
            valid = true,
            verifiedCount = totalVerified,
            finalHeadHash = expectedPrevHash,
            finalSequence = finalSeq,
        )
    }

    internal fun topologicallyOrderQueuePairs(
        pairs: List<Pair<EtimsSyncQueueEntity, SaleAggregate>>,
    ): List<Pair<EtimsSyncQueueEntity, SaleAggregate>> {
        if (pairs.size <= 1) return pairs
        val bySaleId = pairs.associateBy { it.first.saleId }
        val inDegree = mutableMapOf<String, Int>()
        val dependents = mutableMapOf<String, MutableList<String>>()
        for ((queue, _) in pairs) {
            inDegree[queue.saleId] = 0
        }
        for ((queue, agg) in pairs) {
            val origId = agg.sale.originalSaleId
            if (agg.sale.receiptTypeCode == ReceiptType.REFUND &&
                origId != null &&
                origId != queue.saleId &&
                bySaleId.containsKey(origId)
            ) {
                inDegree[queue.saleId] = (inDegree[queue.saleId] ?: 0) + 1
                dependents.getOrPut(origId) { mutableListOf() }.add(queue.saleId)
            }
        }

        val ready = PriorityQueue<Pair<EtimsSyncQueueEntity, SaleAggregate>>(
            compareBy<Pair<EtimsSyncQueueEntity, SaleAggregate>> { it.second.sale.receiptSequence }
                .thenBy { it.first.saleId },
        )
        for (pair in pairs) {
            if ((inDegree[pair.first.saleId] ?: 0) == 0) {
                ready.add(pair)
            }
        }

        val ordered = mutableListOf<Pair<EtimsSyncQueueEntity, SaleAggregate>>()
        val visited = mutableSetOf<String>()
        while (ready.isNotEmpty()) {
            val current = ready.poll()
            if (!visited.add(current.first.saleId)) continue
            ordered += current
            for (depId in dependents[current.first.saleId].orEmpty()) {
                val nextDeg = (inDegree[depId] ?: 0) - 1
                inDegree[depId] = nextDeg
                if (nextDeg == 0) {
                    bySaleId[depId]?.let { ready.add(it) }
                }
            }
        }

        if (ordered.size < pairs.size) {
            pairs.filter { it.first.saleId !in visited }
                .sortedBy { it.second.sale.receiptSequence }
                .forEach { ordered += it }
        }
        return ordered
    }

    private fun isOfflineWindowExpired(
        lastSyncedAtIso: String?,
        fiscalPatternRaw: String?,
        maxOfflineHours: Int,
        now: Instant,
    ): Boolean {
        val pattern = fiscalPatternRaw?.let { runCatching { FiscalPattern.valueOf(it) }.getOrNull() }
            ?: FiscalPattern.PATTERN_A_VSCU
        if (pattern != FiscalPattern.PATTERN_A_VSCU) return false
        val lastSync = lastSyncedAtIso?.let { runCatching { KraDateFormatter.parseUtcIso(it) }.getOrNull() }
            ?: return false
        val elapsedMs = (now.toEpochMilli() - lastSync.toEpochMilli()).coerceAtLeast(0L)
        return elapsedMs > maxOfflineHours.toLong() * 3_600_000L
    }

    companion object {
        const val DEFAULT_BATCH_SIZE: Int = 50
        const val MAX_SYNC_BATCH_SIZE: Int = DEFAULT_BATCH_SIZE
        const val CHAIN_VERIFY_PAGE_SIZE: Int = 100
        const val INITIAL_BACKOFF_SECONDS: Long = 30L
        const val MAX_BACKOFF_SECONDS: Long = 3_600L // 60 minutes
        private const val DEFAULT_FALLBACK_ITEM_CLASS = "99999999"
        private const val DEFAULT_PACKAGING_UNIT = "NT"

        /**
         * Computes exponential backoff: `min(60m, 30s * 2^attempt)`.
         * Clamps exponent to avoid Long overflow on large attempt counts.
         */
        fun calculateBackoffSeconds(attempt: Int): Long {
            val safeAttempt = attempt.coerceIn(0, 10)
            val multiplier = 1L shl safeAttempt
            return min(MAX_BACKOFF_SECONDS, INITIAL_BACKOFF_SECONDS * multiplier)
        }
    }
}
