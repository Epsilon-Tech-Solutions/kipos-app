package com.kipos.app.ui.pos

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.kipos.app.data.ClockIntegrityGuard
import com.kipos.app.data.entity.ItemEntity
import com.kipos.app.data.entity.MerchantConfigEntity
import com.kipos.app.data.entity.UserEntity
import com.kipos.app.data.repository.BootstrapRepository
import com.kipos.app.data.repository.CatalogRepository
import com.kipos.app.data.repository.CheckoutLineRequest
import com.kipos.app.data.repository.CheckoutPaymentRequest
import com.kipos.app.data.repository.CheckoutRequest
import com.kipos.app.data.repository.InventoryRepository
import com.kipos.app.data.repository.SaleRepository
import com.kipos.app.network.BackendApiClient
import com.kipos.app.printing.ReceiptPrintInput
import com.kipos.shared.model.FiscalPattern
import com.kipos.shared.model.MoneyAndQuantity
import com.kipos.shared.model.PaymentMethod
import com.kipos.shared.model.PaymentVerificationStatus
import com.kipos.shared.model.SaleType
import com.kipos.shared.model.TaxRoundingMode
import com.kipos.shared.model.TaxType
import com.kipos.shared.protocol.MpesaStkPushRequest
import com.kipos.shared.tax.InvoiceTaxSummary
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
import java.util.UUID

data class CartLine(
    val item: ItemEntity,
    val quantityMilli: Long,
)

data class PaymentDraftRow(
    val id: String = UUID.randomUUID().toString(),
    val method: PaymentMethod = PaymentMethod.CASH,
    val amountInput: String = "",
    val mpesaReference: String = "",
    val mpesaPhone: String = "",
    val isOnlineStk: Boolean = false,
    val checkoutRequestId: String? = null,
    val verificationStatus: PaymentVerificationStatus? = null,
    val stkMessage: String? = null,
)

data class PosUiState(
    val activeItems: List<ItemEntity> = emptyList(),
    val quickAddItems: List<ItemEntity> = emptyList(),
    val stockBalancesMilli: Map<String, Long> = emptyMap(),
    val searchQuery: String = "",
    val cartLines: List<CartLine> = emptyList(),
    val taxSummary: InvoiceTaxSummary? = null,
    val taxBreakdownByType: Map<TaxType, Pair<Long, Long>> = emptyMap(),
    val saleType: SaleType = SaleType.NORMAL,
    val customerName: String = "",
    val customerPin: String = "",
    val isCameraScannerOpen: Boolean = false,
    val isCheckoutSheetOpen: Boolean = false,
    val paymentRows: List<PaymentDraftRow> = emptyList(),
    val cashTenderedInput: String = "",
    val checkoutBlockedReason: String? = null,
    val isSubmittingSale: Boolean = false,
    val isSendingStk: Boolean = false,
    val lastFeedbackMessage: String? = null,
    val errorMessage: String? = null,
    val completedReceipt: ReceiptPrintInput? = null,
) {
    val filteredItems: List<ItemEntity>
        get() {
            val q = searchQuery.trim().lowercase()
            if (q.isEmpty()) return activeItems
            return activeItems.filter {
                it.name.lowercase().contains(q) || it.sku.lowercase().contains(q)
            }
        }

    val totalGrossCents: Long
        get() = taxSummary?.totalGrossCents ?: 0L

    val allocatedPaymentCents: Long
        get() = paymentRows.sumOf { row ->
            runCatching { MoneyAndQuantity.parseKesToCents(row.amountInput) }.getOrDefault(0L)
        }

    val remainingPaymentCents: Long
        get() = totalGrossCents - allocatedPaymentCents

    val cashPaymentTotalCents: Long
        get() = paymentRows
            .filter { it.method == PaymentMethod.CASH }
            .sumOf { runCatching { MoneyAndQuantity.parseKesToCents(it.amountInput) }.getOrDefault(0L) }

    val computedChangeCents: Long?
        get() {
            if (cashTenderedInput.isBlank()) return null
            val tendered = runCatching { MoneyAndQuantity.parseKesToCents(cashTenderedInput) }.getOrNull()
                ?: return null
            return if (tendered >= cashPaymentTotalCents) tendered - cashPaymentTotalCents else null
        }
}

class PosViewModel(
    private val bootstrapRepository: BootstrapRepository,
    private val catalogRepository: CatalogRepository,
    private val inventoryRepository: InventoryRepository,
    private val saleRepository: SaleRepository,
    private val clockIntegrityGuard: ClockIntegrityGuard,
    private val apiClient: BackendApiClient,
    private val isOnlineConnected: () -> Boolean = { true },
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : ViewModel() {

    private val _uiState = MutableStateFlow(PosUiState())
    val uiState: StateFlow<PosUiState> = _uiState.asStateFlow()

    private var cachedConfig: MerchantConfigEntity? = null
    private var cachedDeviceId: String? = null
    private var cachedDeviceSerial: String = "POS-001"

    init {
        viewModelScope.launch {
            catalogRepository.observeActiveItems().collect { items ->
                _uiState.update { it.copy(activeItems = items) }
            }
        }
        viewModelScope.launch {
            catalogRepository.observeQuickAddItems().collect { quickItems ->
                _uiState.update { it.copy(quickAddItems = quickItems) }
            }
        }
        viewModelScope.launch {
            inventoryRepository.observeAllStockBalancesMap().collect { balances ->
                _uiState.update { it.copy(stockBalancesMilli = balances) }
            }
        }
        viewModelScope.launch {
            bootstrapRepository.observeMerchantConfig().collect { config ->
                cachedConfig = config
                recalculateCartTax()
                refreshCheckoutGuard()
            }
        }
        viewModelScope.launch {
            bootstrapRepository.observePrimaryDevice().collect { device ->
                cachedDeviceId = device?.deviceId
                cachedDeviceSerial = device?.deviceSerial ?: "POS-001"
                refreshCheckoutGuard()
            }
        }
    }

    fun refreshCheckoutGuard() {
        val deviceId = cachedDeviceId ?: return
        val config = cachedConfig
        viewModelScope.launch {
            val blockReason = withContext(ioDispatcher) {
                val pattern = config?.fiscalPattern?.let {
                    runCatching { FiscalPattern.valueOf(it) }.getOrNull()
                } ?: FiscalPattern.PATTERN_A_VSCU

                if (pattern == FiscalPattern.PATTERN_B_OSCU &&
                    _uiState.value.saleType == SaleType.NORMAL &&
                    !isOnlineConnected()
                ) {
                    return@withContext "Pattern B (OSCU) requires active internet connectivity for normal sales"
                }

                val eval = runCatching { clockIntegrityGuard.evaluateForSale(deviceId) }.getOrNull()
                if (eval != null && !eval.isSaleAllowed) {
                    eval.salesBlockedReason ?: "Sales blocked by clock integrity / offline window guard"
                } else {
                    null
                }
            }
            _uiState.update { it.copy(checkoutBlockedReason = blockReason) }
        }
    }

    fun updateSearchQuery(query: String) {
        _uiState.update { it.copy(searchQuery = query, errorMessage = null) }
    }

    fun setCameraScannerOpen(open: Boolean) {
        _uiState.update { it.copy(isCameraScannerOpen = open) }
    }

    fun setSaleType(saleType: SaleType) {
        _uiState.update { it.copy(saleType = saleType, errorMessage = null) }
        refreshCheckoutGuard()
    }

    fun updateCustomerName(name: String) {
        _uiState.update { it.copy(customerName = name, errorMessage = null) }
    }

    fun updateCustomerPin(pin: String) {
        _uiState.update { it.copy(customerPin = pin.uppercase(), errorMessage = null) }
    }

    fun addItemToCart(item: ItemEntity, deltaMilli: Long = MoneyAndQuantity.MILLI_PER_UNIT) {
        require(deltaMilli > 0L) { "deltaMilli must be > 0" }
        _uiState.update { state ->
            val existingIdx = state.cartLines.indexOfFirst { it.item.itemId == item.itemId }
            val updatedLines = if (existingIdx >= 0) {
                state.cartLines.mapIndexed { idx, line ->
                    if (idx == existingIdx) line.copy(quantityMilli = line.quantityMilli + deltaMilli) else line
                }
            } else {
                state.cartLines + CartLine(item = item, quantityMilli = deltaMilli)
            }
            state.copy(
                cartLines = updatedLines,
                errorMessage = null,
                lastFeedbackMessage = "Added ${item.name}",
            )
        }
        recalculateCartTax()
    }

    fun adjustLineQuantity(itemId: String, deltaMilli: Long) {
        _uiState.update { state ->
            val updated = state.cartLines.mapNotNull { line ->
                if (line.item.itemId != itemId) {
                    line
                } else {
                    val nextQty = line.quantityMilli + deltaMilli
                    if (nextQty <= 0L) null else line.copy(quantityMilli = nextQty)
                }
            }
            state.copy(cartLines = updated, errorMessage = null)
        }
        recalculateCartTax()
    }

    fun setLineQuantityFromDecimal(itemId: String, quantityInput: String): Boolean {
        val parsed = runCatching { MoneyAndQuantity.parseQuantityToMilli(quantityInput) }.getOrNull()
        if (parsed == null || parsed <= 0L) {
            _uiState.update { it.copy(errorMessage = "Invalid quantity '$quantityInput' (use up to 3 decimals, > 0)") }
            return false
        }
        _uiState.update { state ->
            val updated = state.cartLines.map { line ->
                if (line.item.itemId == itemId) line.copy(quantityMilli = parsed) else line
            }
            state.copy(cartLines = updated, errorMessage = null)
        }
        recalculateCartTax()
        return true
    }

    fun removeCartLine(itemId: String) {
        _uiState.update { state ->
            state.copy(
                cartLines = state.cartLines.filterNot { it.item.itemId == itemId },
                errorMessage = null,
            )
        }
        recalculateCartTax()
    }

    fun clearCart() {
        _uiState.update {
            it.copy(
                cartLines = emptyList(),
                taxSummary = null,
                taxBreakdownByType = emptyMap(),
                customerName = "",
                customerPin = "",
                isCheckoutSheetOpen = false,
                paymentRows = emptyList(),
                cashTenderedInput = "",
                errorMessage = null,
            )
        }
    }

    fun onBarcodeScanned(rawBarcode: String) {
        val trimmed = rawBarcode.trim()
        if (trimmed.isEmpty()) return
        viewModelScope.launch {
            val found = withContext(ioDispatcher) {
                catalogRepository.findItemByBarcode(trimmed)
                    ?: catalogRepository.searchActiveItems(trimmed)
                        .firstOrNull { it.sku.equals(trimmed, ignoreCase = true) }
            }
            if (found != null) {
                addItemToCart(found, MoneyAndQuantity.MILLI_PER_UNIT)
            } else {
                _uiState.update {
                    it.copy(
                        lastFeedbackMessage = null,
                        errorMessage = "No active item matched barcode '$trimmed'",
                    )
                }
            }
        }
    }

    fun openCheckoutSheet() {
        val state = _uiState.value
        if (state.cartLines.isEmpty()) {
            _uiState.update { it.copy(errorMessage = "Add at least one item to the cart") }
            return
        }
        refreshCheckoutGuard()
        val totalStr = MoneyAndQuantity.formatKes(state.totalGrossCents)
        _uiState.update {
            it.copy(
                isCheckoutSheetOpen = true,
                paymentRows = listOf(
                    PaymentDraftRow(
                        method = PaymentMethod.CASH,
                        amountInput = totalStr,
                    ),
                ),
                cashTenderedInput = totalStr,
                errorMessage = null,
            )
        }
    }

    fun closeCheckoutSheet() {
        _uiState.update { it.copy(isCheckoutSheetOpen = false, errorMessage = null) }
    }

    fun selectSinglePaymentMethod(method: PaymentMethod) {
        val totalStr = MoneyAndQuantity.formatKes(_uiState.value.totalGrossCents)
        _uiState.update {
            it.copy(
                paymentRows = listOf(
                    PaymentDraftRow(
                        method = method,
                        amountInput = totalStr,
                        isOnlineStk = method == PaymentMethod.MPESA && isOnlineConnected(),
                    ),
                ),
                cashTenderedInput = if (method == PaymentMethod.CASH) totalStr else "",
                errorMessage = null,
            )
        }
    }

    fun addSplitPaymentRow(method: PaymentMethod = PaymentMethod.MPESA) {
        val remaining = _uiState.value.remainingPaymentCents.coerceAtLeast(0L)
        _uiState.update { state ->
            state.copy(
                paymentRows = state.paymentRows + PaymentDraftRow(
                    method = method,
                    amountInput = if (remaining > 0L) MoneyAndQuantity.formatKes(remaining) else "",
                ),
                errorMessage = null,
            )
        }
    }

    fun removeSplitPaymentRow(rowId: String) {
        _uiState.update { state ->
            if (state.paymentRows.size <= 1) state
            else state.copy(paymentRows = state.paymentRows.filterNot { it.id == rowId }, errorMessage = null)
        }
    }

    fun updatePaymentRow(rowId: String, transform: (PaymentDraftRow) -> PaymentDraftRow) {
        _uiState.update { state ->
            state.copy(
                paymentRows = state.paymentRows.map { if (it.id == rowId) transform(it) else it },
                errorMessage = null,
            )
        }
    }

    fun updateCashTenderedInput(value: String) {
        _uiState.update { it.copy(cashTenderedInput = value, errorMessage = null) }
    }

    fun initiateStkPushForRow(rowId: String) {
        val state = _uiState.value
        val row = state.paymentRows.firstOrNull { it.id == rowId } ?: return
        val config = cachedConfig
        val deviceId = cachedDeviceId
        if (config == null || deviceId == null) {
            _uiState.update { it.copy(errorMessage = "Device is not bootstrapped") }
            return
        }
        val phone = row.mpesaPhone.trim()
        if (phone.length < 9) {
            _uiState.update { it.copy(errorMessage = "Enter a valid M-Pesa phone number (e.g. 2547XXXXXXXX)") }
            return
        }
        val amountCents = runCatching { MoneyAndQuantity.parseKesToCents(row.amountInput) }.getOrNull()
        if (amountCents == null || amountCents <= 0L) {
            _uiState.update { it.copy(errorMessage = "Enter a valid positive M-Pesa amount") }
            return
        }

        _uiState.update { it.copy(isSendingStk = true, errorMessage = null) }

        viewModelScope.launch {
            try {
                val resp = withContext(ioDispatcher) {
                    apiClient.initiateMpesaStkPush(
                        MpesaStkPushRequest(
                            merchantId = config.merchantId,
                            branchId = config.branchId,
                            deviceId = deviceId,
                            saleId = "pending-${row.id}",
                            paymentId = row.id,
                            phoneNumber = phone,
                            amountCents = amountCents,
                            accountReference = config.branchId,
                        ),
                    )
                }
                _uiState.update { current ->
                    current.copy(
                        isSendingStk = false,
                        paymentRows = current.paymentRows.map {
                            if (it.id == rowId) {
                                it.copy(
                                    checkoutRequestId = resp.checkoutRequestId,
                                    verificationStatus = resp.verificationStatus,
                                    stkMessage = resp.customerMessage,
                                )
                            } else {
                                it
                            }
                        },
                    )
                }
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(
                        isSendingStk = false,
                        errorMessage = "STK Push failed (you may record offline M-Pesa code): ${e.message}",
                    )
                }
            }
        }
    }

    fun completeSale(
        currentUser: UserEntity,
        onSaleCreated: () -> Unit = {},
    ) {
        val state = _uiState.value
        val config = cachedConfig
        val deviceId = cachedDeviceId
        if (config == null || deviceId == null) {
            _uiState.update { it.copy(errorMessage = "Device not initialized") }
            return
        }
        if (state.cartLines.isEmpty()) {
            _uiState.update { it.copy(errorMessage = "Cart is empty") }
            return
        }
        if (state.saleType == SaleType.NORMAL && state.checkoutBlockedReason != null) {
            _uiState.update { it.copy(errorMessage = state.checkoutBlockedReason) }
            return
        }

        val normalizedPin = state.customerPin.trim().uppercase().ifEmpty { null }
        if (normalizedPin != null && !MoneyAndQuantity.isValidKraPin(normalizedPin)) {
            _uiState.update { it.copy(errorMessage = "Invalid customer KRA PIN '$normalizedPin'") }
            return
        }

        val paymentRequests = mutableListOf<CheckoutPaymentRequest>()
        for (row in state.paymentRows) {
            val amountCents = runCatching { MoneyAndQuantity.parseKesToCents(row.amountInput) }.getOrNull()
            if (amountCents == null || (state.totalGrossCents > 0L && amountCents <= 0L)) {
                _uiState.update { it.copy(errorMessage = "All payment rows must have valid positive amounts") }
                return
            }
            val normalizedMpesaRef = MoneyAndQuantity.normalizeMpesaReference(row.mpesaReference)
            if (row.method == PaymentMethod.MPESA &&
                row.checkoutRequestId.isNullOrBlank() &&
                normalizedMpesaRef == null
            ) {
                _uiState.update {
                    it.copy(errorMessage = "M-Pesa payment requires either STK Push or manual M-Pesa receipt code")
                }
                return
            }
            paymentRequests += CheckoutPaymentRequest(
                method = row.method,
                amountCents = amountCents,
                mpesaReference = normalizedMpesaRef,
                mpesaPhone = row.mpesaPhone.trim().ifEmpty { null },
                verificationStatus = row.verificationStatus,
                checkoutRequestId = row.checkoutRequestId,
            )
        }

        val paymentSum = paymentRequests.sumOf { it.amountCents }
        if (paymentSum != state.totalGrossCents) {
            _uiState.update {
                it.copy(
                    errorMessage = "Payment sum KES ${MoneyAndQuantity.formatKes(paymentSum)} must equal total KES ${MoneyAndQuantity.formatKes(state.totalGrossCents)}",
                )
            }
            return
        }

        val hasCash = paymentRequests.any { it.method == PaymentMethod.CASH }
        val cashTenderedCents = if (hasCash && state.cashTenderedInput.isNotBlank()) {
            val parsed = runCatching { MoneyAndQuantity.parseKesToCents(state.cashTenderedInput) }.getOrNull()
            val cashTotal = paymentRequests.filter { it.method == PaymentMethod.CASH }.sumOf { it.amountCents }
            if (parsed == null || parsed < cashTotal) {
                _uiState.update { it.copy(errorMessage = "Cash tendered cannot be less than cash payment amount") }
                return
            }
            parsed
        } else {
            null
        }

        _uiState.update { it.copy(isSubmittingSale = true, errorMessage = null) }

        viewModelScope.launch {
            try {
                val aggregate = withContext(ioDispatcher) {
                    saleRepository.createSale(
                        CheckoutRequest(
                            deviceId = deviceId,
                            cashierId = currentUser.userId,
                            saleType = state.saleType,
                            lines = state.cartLines.map { line ->
                                CheckoutLineRequest(
                                    itemId = line.item.itemId,
                                    quantityMilli = line.quantityMilli,
                                )
                            },
                            payments = paymentRequests,
                            customerPin = normalizedPin,
                            customerName = state.customerName.trim().ifEmpty { null },
                            cashTenderedCents = cashTenderedCents,
                            enforceClockGuard = state.saleType == SaleType.NORMAL,
                            isOnlineConnected = isOnlineConnected(),
                        ),
                    )
                }

                val receiptInput = ReceiptPrintInput(
                    businessName = config.businessName,
                    branchName = config.branchName,
                    kraPin = config.kraPin,
                    cashierName = currentUser.fullName,
                    deviceSerial = cachedDeviceSerial,
                    saleAggregate = aggregate,
                    fiscalResult = null,
                    isReprint = false,
                )

                _uiState.update {
                    it.copy(
                        cartLines = emptyList(),
                        taxSummary = null,
                        taxBreakdownByType = emptyMap(),
                        customerName = "",
                        customerPin = "",
                        isCheckoutSheetOpen = false,
                        paymentRows = emptyList(),
                        cashTenderedInput = "",
                        isSubmittingSale = false,
                        completedReceipt = receiptInput,
                        lastFeedbackMessage = "Sale #${aggregate.sale.receiptSequence} saved",
                    )
                }
                refreshCheckoutGuard()
                onSaleCreated()
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(
                        isSubmittingSale = false,
                        errorMessage = e.message ?: "Checkout failed",
                    )
                }
                refreshCheckoutGuard()
            }
        }
    }

    fun dismissReceiptDialog() {
        _uiState.update { it.copy(completedReceipt = null) }
    }

    fun clearFeedback() {
        _uiState.update { it.copy(lastFeedbackMessage = null, errorMessage = null) }
    }

    private fun recalculateCartTax() {
        val lines = _uiState.value.cartLines
        if (lines.isEmpty()) {
            _uiState.update { it.copy(taxSummary = null, taxBreakdownByType = emptyMap()) }
            return
        }
        val roundingMode = cachedConfig?.taxRoundingMode?.let {
            runCatching { TaxRoundingMode.valueOf(it) }.getOrNull()
        } ?: TaxRoundingMode.PER_LINE_HALF_UP

        val inputs = lines.mapIndexed { idx, cartLine ->
            TaxLineInput(
                lineNumber = idx + 1,
                itemId = cartLine.item.itemId,
                unitPriceCents = cartLine.item.unitPriceCents,
                quantityMilli = cartLine.quantityMilli,
                taxType = TaxType.fromCode(cartLine.item.taxTypeCode),
                taxRateBps = cartLine.item.taxRateBps,
                taxInclusive = cartLine.item.taxInclusive,
            )
        }
        val summary = TaxCalculator.calculateInvoice(inputs, roundingMode)
        val breakdown = summary.lines.groupBy { it.taxType }.mapValues { (_, group) ->
            group.sumOf { it.netAmountCents } to group.sumOf { it.taxAmountCents }
        }
        _uiState.update { it.copy(taxSummary = summary, taxBreakdownByType = breakdown) }
    }
}
