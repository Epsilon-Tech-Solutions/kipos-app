package com.kipos.app.ui.inventory

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.kipos.app.data.entity.ItemBarcodeEntity
import com.kipos.app.data.entity.ItemEntity
import com.kipos.app.data.entity.KraCodeListEntity
import com.kipos.app.data.entity.MerchantConfigEntity
import com.kipos.app.data.entity.StockMovementEntity
import com.kipos.app.data.entity.UserEntity
import com.kipos.app.data.repository.BootstrapRepository
import com.kipos.app.data.repository.CatalogRepository
import com.kipos.app.data.repository.CreateItemParams
import com.kipos.app.data.repository.InventoryRepository
import com.kipos.app.network.BackendApiClient
import com.kipos.shared.kra.KraDefaultCodeLists
import com.kipos.shared.model.ItemType
import com.kipos.shared.model.MoneyAndQuantity
import com.kipos.shared.model.MovementType
import com.kipos.shared.model.TaxType
import com.kipos.shared.protocol.RegisterItemRequest
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs

data class ItemEditorDraft(
    val existingItem: ItemEntity? = null,
    val sku: String = "",
    val name: String = "",
    val kraItemCode: String = "",
    val itemTypeCode: String = ItemType.FINISHED_PRODUCT.code,
    val itemClassCode: String = "50161509",
    val originCountryCode: String = "KE",
    val packagingUnitCode: String = "NT",
    val quantityUnitCode: String = "U",
    val taxTypeCode: String = TaxType.B_VAT_16.code,
    val unitPriceInput: String = "",
    val taxInclusive: Boolean = true,
    val isQuickAdd: Boolean = false,
    val quickAddOrderInput: String = "0",
    val primaryBarcodeInput: String = "",
    val isSaving: Boolean = false,
    val errorMessage: String? = null,
)

data class StockAdjustmentDraft(
    val item: ItemEntity,
    val movementType: MovementType = MovementType.PURCHASE,
    val quantityInput: String = "",
    val note: String = "",
    val movements: List<StockMovementEntity> = emptyList(),
    val isSaving: Boolean = false,
    val errorMessage: String? = null,
)

data class BarcodeManagerDraft(
    val item: ItemEntity,
    val barcodes: List<ItemBarcodeEntity> = emptyList(),
    val newBarcodeInput: String = "",
    val isPrimary: Boolean = false,
    val errorMessage: String? = null,
)

data class InventoryUiState(
    val items: List<ItemEntity> = emptyList(),
    val stockBalancesMilli: Map<String, Long> = emptyMap(),
    val searchQuery: String = "",
    val unitCodes: List<KraCodeListEntity> = emptyList(),
    val packagingCodes: List<KraCodeListEntity> = emptyList(),
    val taxTypeCodes: List<KraCodeListEntity> = emptyList(),
    val itemTypeCodes: List<KraCodeListEntity> = emptyList(),
    val originCountryCodes: List<KraCodeListEntity> = emptyList(),
    val itemClassCodes: List<KraCodeListEntity> = emptyList(),
    val itemEditor: ItemEditorDraft? = null,
    val stockAdjustment: StockAdjustmentDraft? = null,
    val barcodeManager: BarcodeManagerDraft? = null,
    val statusMessage: String? = null,
    val errorMessage: String? = null,
) {
    val filteredItems: List<ItemEntity>
        get() {
            val q = searchQuery.trim().lowercase()
            if (q.isEmpty()) return items
            return items.filter { it.name.lowercase().contains(q) || it.sku.lowercase().contains(q) }
        }
}

class InventoryViewModel(
    private val catalogRepository: CatalogRepository,
    private val inventoryRepository: InventoryRepository,
    private val bootstrapRepository: BootstrapRepository,
    private val apiClient: BackendApiClient,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : ViewModel() {

    private val _uiState = MutableStateFlow(InventoryUiState())
    val uiState: StateFlow<InventoryUiState> = _uiState.asStateFlow()

    private var cachedConfig: MerchantConfigEntity? = null
    private var cachedDeviceId: String? = null
    private var barcodeObserveJob: Job? = null
    private var movementObserveJob: Job? = null

    init {
        viewModelScope.launch {
            catalogRepository.observeActiveItems().collect { items ->
                _uiState.update { it.copy(items = items) }
            }
        }
        viewModelScope.launch {
            inventoryRepository.observeAllStockBalancesMap().collect { balances ->
                _uiState.update { it.copy(stockBalancesMilli = balances) }
            }
        }
        viewModelScope.launch {
            catalogRepository.observeKraCodeList(KraDefaultCodeLists.GROUP_UNIT).collect { list ->
                _uiState.update { it.copy(unitCodes = list) }
            }
        }
        viewModelScope.launch {
            catalogRepository.observeKraCodeList(KraDefaultCodeLists.GROUP_PACKAGING).collect { list ->
                _uiState.update { it.copy(packagingCodes = list) }
            }
        }
        viewModelScope.launch {
            catalogRepository.observeKraCodeList(KraDefaultCodeLists.GROUP_TAX_TYPE).collect { list ->
                _uiState.update { it.copy(taxTypeCodes = list) }
            }
        }
        viewModelScope.launch {
            catalogRepository.observeKraCodeList(KraDefaultCodeLists.GROUP_ITEM_TYPE).collect { list ->
                _uiState.update { it.copy(itemTypeCodes = list) }
            }
        }
        viewModelScope.launch {
            catalogRepository.observeKraCodeList(KraDefaultCodeLists.GROUP_ORIGIN_COUNTRY).collect { list ->
                _uiState.update { it.copy(originCountryCodes = list) }
            }
        }
        viewModelScope.launch {
            catalogRepository.observeKraCodeList(KraDefaultCodeLists.GROUP_ITEM_CLASS).collect { list ->
                _uiState.update { it.copy(itemClassCodes = list) }
            }
        }
        viewModelScope.launch {
            bootstrapRepository.observeMerchantConfig().collect { cfg -> cachedConfig = cfg }
        }
        viewModelScope.launch {
            bootstrapRepository.observePrimaryDevice().collect { dev -> cachedDeviceId = dev?.deviceId }
        }
    }

    fun updateSearchQuery(query: String) {
        _uiState.update { it.copy(searchQuery = query) }
    }

    fun openCreateItemEditor() {
        _uiState.update {
            it.copy(
                itemEditor = ItemEditorDraft(),
                errorMessage = null,
                statusMessage = null,
            )
        }
    }

    fun openEditItemEditor(item: ItemEntity) {
        _uiState.update {
            it.copy(
                itemEditor = ItemEditorDraft(
                    existingItem = item,
                    sku = item.sku,
                    name = item.name,
                    kraItemCode = item.kraItemCode.orEmpty(),
                    itemTypeCode = item.itemTypeCode,
                    itemClassCode = item.itemClassCode,
                    originCountryCode = item.originCountryCode,
                    packagingUnitCode = item.packagingUnitCode,
                    quantityUnitCode = item.quantityUnitCode,
                    taxTypeCode = item.taxTypeCode,
                    unitPriceInput = MoneyAndQuantity.formatKes(item.unitPriceCents),
                    taxInclusive = item.taxInclusive,
                    isQuickAdd = item.isQuickAdd,
                    quickAddOrderInput = item.quickAddOrder.toString(),
                ),
                errorMessage = null,
                statusMessage = null,
            )
        }
    }

    fun updateItemEditor(transform: (ItemEditorDraft) -> ItemEditorDraft) {
        _uiState.update { state ->
            val editor = state.itemEditor ?: return@update state
            state.copy(itemEditor = transform(editor).copy(errorMessage = null))
        }
    }

    fun dismissItemEditor() {
        _uiState.update { it.copy(itemEditor = null) }
    }

    fun saveItemEditor() {
        val draft = _uiState.value.itemEditor ?: return
        if (draft.sku.isBlank()) {
            _uiState.update { it.copy(itemEditor = draft.copy(errorMessage = "SKU is required")) }
            return
        }
        if (draft.name.isBlank()) {
            _uiState.update { it.copy(itemEditor = draft.copy(errorMessage = "Item name is required")) }
            return
        }
        if (!MoneyAndQuantity.isValidItemClassCode(draft.itemClassCode.trim())) {
            _uiState.update {
                it.copy(itemEditor = draft.copy(errorMessage = "KRA Item Class Code must be 8–10 numeric digits"))
            }
            return
        }
        val priceCents = runCatching { MoneyAndQuantity.parseKesToCents(draft.unitPriceInput) }.getOrNull()
        if (priceCents == null || priceCents < 0L) {
            _uiState.update {
                it.copy(itemEditor = draft.copy(errorMessage = "Enter a valid non-negative price in KES"))
            }
            return
        }

        val taxType = TaxType.fromCode(draft.taxTypeCode)
        val itemType = ItemType.fromCode(draft.itemTypeCode)
        val quickOrder = draft.quickAddOrderInput.toIntOrNull() ?: 0

        _uiState.update { it.copy(itemEditor = draft.copy(isSaving = true, errorMessage = null)) }

        viewModelScope.launch {
            try {
                withContext(ioDispatcher) {
                    val existing = draft.existingItem
                    if (existing == null) {
                        catalogRepository.createItem(
                            CreateItemParams(
                                sku = draft.sku.trim(),
                                name = draft.name.trim(),
                                kraItemCode = draft.kraItemCode.trim().ifEmpty { null },
                                itemType = itemType,
                                itemClassCode = draft.itemClassCode.trim(),
                                originCountryCode = draft.originCountryCode.trim().uppercase(),
                                packagingUnitCode = draft.packagingUnitCode.trim().uppercase(),
                                quantityUnitCode = draft.quantityUnitCode.trim().uppercase(),
                                taxType = taxType,
                                taxRateBps = taxType.defaultRateBps,
                                unitPriceCents = priceCents,
                                taxInclusive = draft.taxInclusive,
                                isQuickAdd = draft.isQuickAdd,
                                quickAddOrder = quickOrder,
                                primaryBarcode = draft.primaryBarcodeInput.trim().ifEmpty { null },
                            ),
                        )
                    } else {
                        val cleanKraCode = draft.kraItemCode.trim().ifEmpty { null }
                        catalogRepository.updateItem(
                            existing.copy(
                                sku = draft.sku.trim(),
                                name = draft.name.trim(),
                                kraItemCode = cleanKraCode,
                                itemTypeCode = itemType.code,
                                itemClassCode = draft.itemClassCode.trim(),
                                originCountryCode = draft.originCountryCode.trim().uppercase(),
                                packagingUnitCode = draft.packagingUnitCode.trim().uppercase(),
                                quantityUnitCode = draft.quantityUnitCode.trim().uppercase(),
                                taxTypeCode = taxType.code,
                                taxRateBps = taxType.defaultRateBps,
                                unitPriceCents = priceCents,
                                taxInclusive = draft.taxInclusive,
                                isQuickAdd = draft.isQuickAdd,
                                quickAddOrder = quickOrder,
                                kraRegistered = existing.kraRegistered || cleanKraCode != null,
                            ),
                        )
                    }
                }
                _uiState.update {
                    it.copy(
                        itemEditor = null,
                        statusMessage = "Saved item '${draft.name.trim()}'",
                    )
                }
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(
                        itemEditor = draft.copy(
                            isSaving = false,
                            errorMessage = e.message ?: "Failed to save item",
                        ),
                    )
                }
            }
        }
    }

    fun registerItemWithKra(item: ItemEntity, currentUser: UserEntity) {
        val cfg = cachedConfig
        val deviceId = cachedDeviceId
        if (cfg == null || deviceId == null) {
            _uiState.update { it.copy(errorMessage = "Device is not bootstrapped") }
            return
        }
        val kraCode = item.kraItemCode?.takeIf { it.isNotBlank() }
            ?: "KE${item.itemTypeCode}${item.packagingUnitCode}${item.quantityUnitCode}${item.sku.take(10).uppercase()}"

        viewModelScope.launch {
            try {
                val resp = withContext(ioDispatcher) {
                    val barcodes = catalogRepository.getBarcodesForItem(item.itemId)
                    val res = apiClient.registerItem(
                        RegisterItemRequest(
                            merchantId = cfg.merchantId,
                            branchId = cfg.branchId,
                            deviceId = deviceId,
                            itemId = item.itemId,
                            sku = item.sku,
                            name = item.name,
                            kraItemCode = kraCode,
                            itemTypeCode = item.itemTypeCode,
                            itemClassCode = item.itemClassCode,
                            originCountryCode = item.originCountryCode,
                            packagingUnitCode = item.packagingUnitCode,
                            quantityUnitCode = item.quantityUnitCode,
                            taxTypeCode = TaxType.fromCode(item.taxTypeCode),
                            unitPriceCents = item.unitPriceCents,
                            barcode = barcodes.firstOrNull()?.barcode,
                            operatorId = currentUser.userId,
                            operatorName = currentUser.fullName,
                        ),
                    )
                    if (res.registered) {
                        catalogRepository.markKraRegistered(item.itemId, res.kraItemCode)
                    }
                    res
                }
                _uiState.update {
                    it.copy(
                        statusMessage = if (resp.registered) {
                            "Registered '${item.name}' with KRA (${resp.kraItemCode})"
                        } else {
                            "KRA item registration rejected: ${resp.resultMessage}"
                        },
                        errorMessage = null,
                    )
                }
            } catch (e: Exception) {
                _uiState.update { it.copy(errorMessage = "KRA item registration failed: ${e.message}") }
            }
        }
    }

    fun openBarcodeManager(item: ItemEntity) {
        barcodeObserveJob?.cancel()
        _uiState.update {
            it.copy(barcodeManager = BarcodeManagerDraft(item = item))
        }
        barcodeObserveJob = viewModelScope.launch {
            catalogRepository.observeBarcodesForItem(item.itemId).collect { list ->
                _uiState.update { state ->
                    val current = state.barcodeManager ?: return@update state
                    if (current.item.itemId != item.itemId) return@update state
                    state.copy(barcodeManager = current.copy(barcodes = list))
                }
            }
        }
    }

    fun updateBarcodeInput(value: String) {
        _uiState.update { state ->
            val current = state.barcodeManager ?: return@update state
            state.copy(barcodeManager = current.copy(newBarcodeInput = value, errorMessage = null))
        }
    }

    fun updateBarcodeIsPrimary(primary: Boolean) {
        _uiState.update { state ->
            val current = state.barcodeManager ?: return@update state
            state.copy(barcodeManager = current.copy(isPrimary = primary))
        }
    }

    fun addBarcode() {
        val draft = _uiState.value.barcodeManager ?: return
        val raw = draft.newBarcodeInput.trim()
        if (raw.isEmpty()) {
            _uiState.update { it.copy(barcodeManager = draft.copy(errorMessage = "Enter or scan a barcode")) }
            return
        }
        viewModelScope.launch {
            try {
                withContext(ioDispatcher) {
                    catalogRepository.addBarcodeToItem(
                        itemId = draft.item.itemId,
                        rawBarcode = raw,
                        isPrimary = draft.isPrimary,
                    )
                }
                _uiState.update { state ->
                    state.barcodeManager?.let {
                        state.copy(barcodeManager = it.copy(newBarcodeInput = "", errorMessage = null))
                    } ?: state
                }
            } catch (e: Exception) {
                _uiState.update { state ->
                    state.barcodeManager?.let {
                        state.copy(barcodeManager = it.copy(errorMessage = e.message ?: "Failed to add barcode"))
                    } ?: state
                }
            }
        }
    }

    fun removeBarcode(barcodeId: String) {
        viewModelScope.launch {
            runCatching {
                withContext(ioDispatcher) {
                    catalogRepository.removeBarcode(barcodeId)
                }
            }
        }
    }

    fun dismissBarcodeManager() {
        barcodeObserveJob?.cancel()
        _uiState.update { it.copy(barcodeManager = null) }
    }

    fun openStockAdjustment(item: ItemEntity) {
        movementObserveJob?.cancel()
        _uiState.update {
            it.copy(stockAdjustment = StockAdjustmentDraft(item = item))
        }
        movementObserveJob = viewModelScope.launch {
            inventoryRepository.observeMovementsForItem(item.itemId).collect { list ->
                _uiState.update { state ->
                    val current = state.stockAdjustment ?: return@update state
                    if (current.item.itemId != item.itemId) return@update state
                    state.copy(stockAdjustment = current.copy(movements = list))
                }
            }
        }
    }

    fun updateStockAdjustment(transform: (StockAdjustmentDraft) -> StockAdjustmentDraft) {
        _uiState.update { state ->
            val current = state.stockAdjustment ?: return@update state
            state.copy(stockAdjustment = transform(current).copy(errorMessage = null))
        }
    }

    fun submitStockAdjustment(currentUser: UserEntity) {
        val draft = _uiState.value.stockAdjustment ?: return
        val qtyAbsMilli = runCatching { MoneyAndQuantity.parseQuantityToMilli(draft.quantityInput) }.getOrNull()
        if (qtyAbsMilli == null || qtyAbsMilli <= 0L) {
            _uiState.update {
                it.copy(stockAdjustment = draft.copy(errorMessage = "Enter a positive quantity (up to 3 decimals)"))
            }
            return
        }

        val signedQtyMilli = if (draft.movementType.isInbound) abs(qtyAbsMilli) else -abs(qtyAbsMilli)
        _uiState.update { it.copy(stockAdjustment = draft.copy(isSaving = true, errorMessage = null)) }

        viewModelScope.launch {
            try {
                withContext(ioDispatcher) {
                    inventoryRepository.recordMovement(
                        itemId = draft.item.itemId,
                        movementType = draft.movementType,
                        quantityMilli = signedQtyMilli,
                        cashierId = currentUser.userId,
                        note = draft.note.trim().ifEmpty { null },
                    )
                }
                _uiState.update { state ->
                    state.stockAdjustment?.let {
                        state.copy(
                            stockAdjustment = it.copy(
                                quantityInput = "",
                                note = "",
                                isSaving = false,
                                errorMessage = null,
                            ),
                            statusMessage = "Recorded ${draft.movementType.name} for '${draft.item.name}'",
                        )
                    } ?: state
                }
            } catch (e: Exception) {
                _uiState.update { state ->
                    state.stockAdjustment?.let {
                        state.copy(
                            stockAdjustment = it.copy(
                                isSaving = false,
                                errorMessage = e.message ?: "Stock adjustment failed",
                            ),
                        )
                    } ?: state
                }
            }
        }
    }

    fun dismissStockAdjustment() {
        movementObserveJob?.cancel()
        _uiState.update { it.copy(stockAdjustment = null) }
    }

    companion object {
        val MANUAL_MOVEMENT_TYPES: List<MovementType> = listOf(
            MovementType.OPENING,
            MovementType.PURCHASE,
            MovementType.ADJUSTMENT_IN,
            MovementType.ADJUSTMENT_OUT,
            MovementType.DAMAGE_LOSS,
        )
    }
}
