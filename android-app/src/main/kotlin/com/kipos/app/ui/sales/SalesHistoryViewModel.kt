package com.kipos.app.ui.sales

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.kipos.app.data.dao.SaleDao
import com.kipos.app.data.dao.UserDao
import com.kipos.app.data.entity.MerchantConfigEntity
import com.kipos.app.data.entity.SaleItemEntity
import com.kipos.app.data.entity.SalesWithSyncStatusView
import com.kipos.app.data.entity.UserEntity
import com.kipos.app.data.repository.BootstrapRepository
import com.kipos.app.data.repository.CheckoutPaymentRequest
import com.kipos.app.data.repository.RefundLineRequest
import com.kipos.app.data.repository.RefundRequest
import com.kipos.app.data.repository.SaleRepository
import com.kipos.app.printing.ReceiptPrintInput
import com.kipos.shared.model.FiscalResultRecord
import com.kipos.shared.model.MoneyAndQuantity
import com.kipos.shared.model.PaymentMethod
import com.kipos.shared.model.QueueStatus
import com.kipos.shared.model.ReceiptType
import com.kipos.shared.model.SaleType
import com.kipos.shared.model.TaxRoundingMode
import com.kipos.shared.model.TaxType
import com.kipos.shared.tax.TaxCalculator
import com.kipos.shared.tax.TaxLineInput
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class SalesFilter {
    ALL,
    PENDING,
    SYNCED,
    DEAD_LETTER,
    REFUNDS,
}

data class RefundLineDraft(
    val itemId: String,
    val itemName: String,
    val quantityUnitCode: String,
    val unitPriceCents: Long,
    val taxType: TaxType,
    val taxRateBps: Int,
    val taxInclusive: Boolean = true,
    val originalQtyMilli: Long,
    val alreadyRefundedQtyMilli: Long,
    val refundQtyInput: String,
) {
    val maxRefundableQtyMilli: Long
        get() = (originalQtyMilli - alreadyRefundedQtyMilli).coerceAtLeast(0L)
}

data class RefundDraftState(
    val originalSale: SalesWithSyncStatusView,
    val lines: List<RefundLineDraft>,
    val remainingRefundableGrossCents: Long,
    val computedRefundGrossCents: Long = 0L,
    val refundPaymentMethod: PaymentMethod = PaymentMethod.CASH,
    val mpesaReference: String = "",
    val isSubmitting: Boolean = false,
    val errorMessage: String? = null,
)

data class SalesHistoryUiState(
    val allSales: List<SalesWithSyncStatusView> = emptyList(),
    val filter: SalesFilter = SalesFilter.ALL,
    val selectedReceipt: ReceiptPrintInput? = null,
    val refundDraft: RefundDraftState? = null,
    val errorMessage: String? = null,
) {
    val filteredSales: List<SalesWithSyncStatusView>
        get() = when (filter) {
            SalesFilter.ALL -> allSales
            SalesFilter.PENDING -> allSales.filter {
                it.queueStatus == QueueStatus.PENDING.name ||
                    it.queueStatus == QueueStatus.IN_FLIGHT.name ||
                    it.queueStatus == QueueStatus.FAILED_RETRYABLE.name
            }
            SalesFilter.SYNCED -> allSales.filter { it.queueStatus == QueueStatus.SYNCED.name }
            SalesFilter.DEAD_LETTER -> allSales.filter { it.queueStatus == QueueStatus.DEAD_LETTER.name }
            SalesFilter.REFUNDS -> allSales.filter { it.receiptTypeCode == ReceiptType.REFUND.code }
        }
}

class SalesHistoryViewModel(
    private val saleRepository: SaleRepository,
    private val saleDao: SaleDao,
    private val userDao: UserDao,
    private val bootstrapRepository: BootstrapRepository,
    private val catalogRepository: com.kipos.app.data.repository.CatalogRepository? = null,
    private val isOnlineConnected: () -> Boolean = { true },
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : ViewModel() {

    private val _uiState = MutableStateFlow(SalesHistoryUiState())
    val uiState: StateFlow<SalesHistoryUiState> = _uiState.asStateFlow()

    private var cachedConfig: MerchantConfigEntity? = null
    private var cachedDeviceId: String? = null
    private var cachedDeviceSerial: String = "POS-001"

    init {
        viewModelScope.launch {
            saleRepository.observeSalesWithSyncStatus(limit = 200).collect { sales ->
                _uiState.update { it.copy(allSales = sales) }
            }
        }
        viewModelScope.launch {
            bootstrapRepository.observeMerchantConfig().collect { cfg ->
                cachedConfig = cfg
            }
        }
        viewModelScope.launch {
            bootstrapRepository.observePrimaryDevice().collect { dev ->
                cachedDeviceId = dev?.deviceId
                cachedDeviceSerial = dev?.deviceSerial ?: "POS-001"
            }
        }
    }

    fun setFilter(filter: SalesFilter) {
        _uiState.update { it.copy(filter = filter) }
    }

    fun openReceiptPreview(saleId: String, isReprint: Boolean = true) {
        viewModelScope.launch {
            try {
                val receipt = withContext(ioDispatcher) {
                    val agg = saleRepository.getSaleAggregate(saleId)
                        ?: throw IllegalStateException("Sale not found: $saleId")
                    val fiscal: FiscalResultRecord? = saleDao.getFiscalResult(saleId)?.toDomain()
                    val cashierName = userDao.getById(agg.sale.cashierId)?.fullName ?: "Cashier"
                    val cfg = cachedConfig ?: bootstrapRepository.getMerchantConfig()
                    ReceiptPrintInput(
                        businessName = cfg?.businessName ?: "Kipos POS",
                        branchName = cfg?.branchName ?: "Main",
                        kraPin = cfg?.kraPin ?: "",
                        cashierName = cashierName,
                        deviceSerial = cachedDeviceSerial,
                        saleAggregate = agg,
                        fiscalResult = fiscal,
                        isReprint = isReprint,
                    )
                }
                _uiState.update { it.copy(selectedReceipt = receipt, errorMessage = null) }
            } catch (e: Exception) {
                _uiState.update { it.copy(errorMessage = e.message ?: "Failed to load receipt") }
            }
        }
    }

    fun dismissReceiptPreview() {
        _uiState.update { it.copy(selectedReceipt = null) }
    }

    fun startRefundFlow(saleView: SalesWithSyncStatusView) {
        if (saleView.receiptTypeCode != ReceiptType.SALE.code ||
            saleView.saleTypeCode != SaleType.NORMAL.code
        ) {
            _uiState.update { it.copy(errorMessage = "Only Normal (N) Sale (S) receipts can be refunded") }
            return
        }

        viewModelScope.launch {
            try {
                val draft = withContext(ioDispatcher) {
                    val items: List<SaleItemEntity> = saleDao.getSaleItems(saleView.saleId)
                    val refundedByItem = saleDao.getRefundedQuantityByItem(saleView.saleId)
                        .associate { it.itemId to it.totalQuantityMilli }
                    val refundedGross = saleDao.getRefundedGrossTotal(saleView.saleId)
                    val remainingGross = (saleView.totalGrossCents - refundedGross).coerceAtLeast(0L)

                    val drafts = items.groupBy { it.itemId }.map { (itemId, itemLines) ->
                        val first = itemLines.first()
                        val origQty = itemLines.sumOf { it.quantityMilli }
                        val alreadyRefunded = refundedByItem[itemId] ?: 0L
                        val maxRemaining = (origQty - alreadyRefunded).coerceAtLeast(0L)
                        val taxInclusive = catalogRepository?.getItemById(itemId)?.taxInclusive ?: true
                        RefundLineDraft(
                            itemId = itemId,
                            itemName = first.itemNameSnapshot,
                            quantityUnitCode = first.quantityUnitCodeSnapshot,
                            unitPriceCents = first.unitPriceCents,
                            taxType = TaxType.fromCode(first.taxTypeCode),
                            taxRateBps = first.taxRateBps,
                            taxInclusive = taxInclusive,
                            originalQtyMilli = origQty,
                            alreadyRefundedQtyMilli = alreadyRefunded,
                            refundQtyInput = if (maxRemaining > 0L) {
                                MoneyAndQuantity.formatMilliUnits(maxRemaining)
                            } else {
                                "0"
                            },
                        )
                    }
                    val initialTotal = computeDraftRefundGross(drafts)
                    RefundDraftState(
                        originalSale = saleView,
                        lines = drafts,
                        remainingRefundableGrossCents = remainingGross,
                        computedRefundGrossCents = initialTotal,
                    )
                }

                if (draft.remainingRefundableGrossCents <= 0L ||
                    draft.lines.all { it.maxRefundableQtyMilli <= 0L }
                ) {
                    _uiState.update { it.copy(errorMessage = "Sale #${saleView.receiptSequence} has already been fully refunded") }
                    return@launch
                }

                _uiState.update { it.copy(refundDraft = draft, errorMessage = null) }
            } catch (e: Exception) {
                _uiState.update { it.copy(errorMessage = e.message ?: "Unable to prepare refund") }
            }
        }
    }

    fun updateRefundLineQty(itemId: String, qtyInput: String) {
        _uiState.update { state ->
            val draft = state.refundDraft ?: return@update state
            val updatedLines = draft.lines.map { line ->
                if (line.itemId == itemId) line.copy(refundQtyInput = qtyInput) else line
            }
            val gross = computeDraftRefundGross(updatedLines)
            state.copy(
                refundDraft = draft.copy(
                    lines = updatedLines,
                    computedRefundGrossCents = gross,
                    errorMessage = null,
                ),
            )
        }
    }

    fun updateRefundPaymentMethod(method: PaymentMethod) {
        _uiState.update { state ->
            val draft = state.refundDraft ?: return@update state
            state.copy(
                refundDraft = draft.copy(
                    refundPaymentMethod = method,
                    errorMessage = null,
                ),
            )
        }
    }

    fun updateRefundMpesaReference(ref: String) {
        _uiState.update { state ->
            val draft = state.refundDraft ?: return@update state
            state.copy(
                refundDraft = draft.copy(
                    mpesaReference = ref.uppercase(),
                    errorMessage = null,
                ),
            )
        }
    }

    fun dismissRefundFlow() {
        _uiState.update { it.copy(refundDraft = null) }
    }

    fun submitRefund(
        currentUser: UserEntity,
        onRefundCreated: () -> Unit = {},
    ) {
        val draft = _uiState.value.refundDraft ?: return
        val deviceId = cachedDeviceId
        val cfg = cachedConfig
        if (deviceId == null || cfg == null) {
            _uiState.update {
                it.copy(refundDraft = draft.copy(errorMessage = "Device not initialized"))
            }
            return
        }

        val requestedLines = mutableListOf<RefundLineRequest>()
        for (line in draft.lines) {
            if (line.refundQtyInput.isBlank() || line.refundQtyInput.trim() == "0") continue
            val qtyMilli = runCatching { MoneyAndQuantity.parseQuantityToMilli(line.refundQtyInput) }.getOrNull()
            if (qtyMilli == null || qtyMilli < 0L) {
                _uiState.update {
                    it.copy(refundDraft = draft.copy(errorMessage = "Invalid refund quantity for ${line.itemName}"))
                }
                return
            }
            if (qtyMilli == 0L) continue
            if (qtyMilli > line.maxRefundableQtyMilli) {
                _uiState.update {
                    it.copy(
                        refundDraft = draft.copy(
                            errorMessage = "Refund qty for ${line.itemName} exceeds remaining refundable ${MoneyAndQuantity.formatMilliUnits(line.maxRefundableQtyMilli)}",
                        ),
                    )
                }
                return
            }
            requestedLines += RefundLineRequest(itemId = line.itemId, quantityMilli = qtyMilli)
        }

        if (requestedLines.isEmpty()) {
            _uiState.update {
                it.copy(refundDraft = draft.copy(errorMessage = "Specify at least one item quantity > 0 to refund"))
            }
            return
        }

        val refundGross = draft.computedRefundGrossCents
        if (refundGross <= 0L || refundGross > draft.remainingRefundableGrossCents) {
            _uiState.update {
                it.copy(
                    refundDraft = draft.copy(
                        errorMessage = "Refund total KES ${MoneyAndQuantity.formatKes(refundGross)} exceeds remaining KES ${MoneyAndQuantity.formatKes(draft.remainingRefundableGrossCents)}",
                    ),
                )
            }
            return
        }

        val normalizedRef = MoneyAndQuantity.normalizeMpesaReference(draft.mpesaReference)
        if (draft.refundPaymentMethod == PaymentMethod.MPESA && normalizedRef == null) {
            _uiState.update {
                it.copy(refundDraft = draft.copy(errorMessage = "Enter an M-Pesa reference for M-Pesa refund"))
            }
            return
        }

        _uiState.update { it.copy(refundDraft = draft.copy(isSubmitting = true, errorMessage = null)) }

        viewModelScope.launch {
            try {
                val refundAggregate = withContext(ioDispatcher) {
                    saleRepository.createRefund(
                        RefundRequest(
                            deviceId = deviceId,
                            cashierId = currentUser.userId,
                            originalSaleId = draft.originalSale.saleId,
                            lines = requestedLines,
                            payments = listOf(
                                CheckoutPaymentRequest(
                                    method = draft.refundPaymentMethod,
                                    amountCents = refundGross,
                                    mpesaReference = normalizedRef,
                                ),
                            ),
                            isOnlineConnected = isOnlineConnected(),
                        ),
                    )
                }
                val receipt = ReceiptPrintInput(
                    businessName = cfg.businessName,
                    branchName = cfg.branchName,
                    kraPin = cfg.kraPin,
                    cashierName = currentUser.fullName,
                    deviceSerial = cachedDeviceSerial,
                    saleAggregate = refundAggregate,
                    fiscalResult = null,
                    isReprint = false,
                )
                _uiState.update {
                    it.copy(
                        refundDraft = null,
                        selectedReceipt = receipt,
                        errorMessage = null,
                    )
                }
                onRefundCreated()
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(
                        refundDraft = draft.copy(
                            isSubmitting = false,
                            errorMessage = e.message ?: "Refund failed",
                        ),
                    )
                }
            }
        }
    }

    private fun computeDraftRefundGross(lines: List<RefundLineDraft>): Long {
        val roundingMode = cachedConfig?.taxRoundingMode?.let {
            runCatching { TaxRoundingMode.valueOf(it) }.getOrNull()
        } ?: TaxRoundingMode.PER_LINE_HALF_UP

        val taxInputs = lines.mapNotNull { line ->
            val qty = runCatching { MoneyAndQuantity.parseQuantityToMilli(line.refundQtyInput) }.getOrNull()
                ?.takeIf { it > 0L } ?: return@mapNotNull null
            TaxLineInput(
                lineNumber = requestedLineNumCounter(lines, line.itemId),
                itemId = line.itemId,
                unitPriceCents = line.unitPriceCents,
                quantityMilli = qty,
                taxType = line.taxType,
                taxRateBps = line.taxRateBps,
                taxInclusive = line.taxInclusive,
            )
        }
        if (taxInputs.isEmpty()) return 0L
        return TaxCalculator.calculateInvoice(taxInputs, roundingMode).totalGrossCents
    }

    private fun requestedLineNumCounter(lines: List<RefundLineDraft>, itemId: String): Int =
        lines.indexOfFirst { it.itemId == itemId }.coerceAtLeast(0) + 1
}
