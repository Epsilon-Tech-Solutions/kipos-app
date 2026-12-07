package com.kipos.app.ui.inventory

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Inventory
import androidx.compose.material.icons.filled.QrCode2
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuAnchorType
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.kipos.app.data.entity.ItemEntity
import com.kipos.app.data.entity.KraCodeListEntity
import com.kipos.app.data.entity.UserEntity
import com.kipos.app.ui.components.trackManualInputFocus
import com.kipos.app.ui.theme.LocalKiposStatusColors
import com.kipos.app.ui.theme.StatusBadge
import com.kipos.shared.model.MoneyAndQuantity

@Composable
fun InventoryScreen(
    viewModel: InventoryViewModel,
    currentUser: UserEntity,
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val statusColors = LocalKiposStatusColors.current

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "Inventory & KRA Catalog",
                style = MaterialTheme.typography.titleMedium,
            )
            Button(onClick = viewModel::openCreateItemEditor) {
                Icon(Icons.Default.Add, contentDescription = null)
                Spacer(modifier = Modifier.width(4.dp))
                Text("New Item")
            }
        }

        OutlinedTextField(
            value = state.searchQuery,
            onValueChange = viewModel::updateSearchQuery,
            label = { Text("Filter items by name or SKU") },
            leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth().trackManualInputFocus(),
        )

        state.statusMessage?.let { msg ->
            Text(
                text = msg,
                color = statusColors.syncedFg,
                fontWeight = FontWeight.SemiBold,
            )
        }
        state.errorMessage?.let { err ->
            Text(
                text = err,
                color = MaterialTheme.colorScheme.error,
                fontWeight = FontWeight.SemiBold,
            )
        }

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            items(state.filteredItems, key = { it.itemId }) { item ->
                val balance = state.stockBalancesMilli[item.itemId] ?: 0L
                InventoryItemCard(
                    item = item,
                    stockBalanceMilli = balance,
                    onEdit = { viewModel.openEditItemEditor(item) },
                    onBarcodes = { viewModel.openBarcodeManager(item) },
                    onStockAdjust = { viewModel.openStockAdjustment(item) },
                    onRegisterKra = { viewModel.registerItemWithKra(item, currentUser) },
                )
            }
        }
    }

    state.itemEditor?.let { draft ->
        ItemEditorDialog(
            draft = draft,
            state = state,
            viewModel = viewModel,
        )
    }

    state.barcodeManager?.let { draft ->
        BarcodeManagerDialog(
            draft = draft,
            viewModel = viewModel,
        )
    }

    state.stockAdjustment?.let { draft ->
        StockAdjustmentDialog(
            draft = draft,
            currentStockMilli = state.stockBalancesMilli[draft.item.itemId] ?: 0L,
            viewModel = viewModel,
            currentUser = currentUser,
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun InventoryItemCard(
    item: ItemEntity,
    stockBalanceMilli: Long,
    onEdit: () -> Unit,
    onBarcodes: () -> Unit,
    onStockAdjust: () -> Unit,
    onRegisterKra: () -> Unit,
) {
    val statusColors = LocalKiposStatusColors.current
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(item.name, fontWeight = FontWeight.Bold)
                    Text(
                        text = "SKU: ${item.sku} • Class: ${item.itemClassCode} • Tax: ${item.taxTypeCode}",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Text(
                    text = "KES ${MoneyAndQuantity.formatKes(item.unitPriceCents)}",
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.primary,
                )
            }

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                StatusBadge(
                    label = "On Hand: ${MoneyAndQuantity.formatMilliUnits(stockBalanceMilli)} ${item.quantityUnitCode}",
                    backgroundColor = if (stockBalanceMilli > 0L) statusColors.syncedBg else statusColors.pendingBg,
                    contentColor = if (stockBalanceMilli > 0L) statusColors.syncedFg else statusColors.pendingFg,
                )
                StatusBadge(
                    label = if (item.kraRegistered) "KRA Registered (${item.kraItemCode.orEmpty()})" else "Not KRA Registered",
                    backgroundColor = if (item.kraRegistered) statusColors.infoBg else statusColors.pendingBg,
                    contentColor = if (item.kraRegistered) statusColors.infoFg else statusColors.pendingFg,
                )
                if (item.isQuickAdd) {
                    StatusBadge(
                        label = "Quick-Add",
                        backgroundColor = MaterialTheme.colorScheme.primaryContainer,
                        contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                    )
                }
            }

            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                OutlinedButton(onClick = onStockAdjust) {
                    Icon(Icons.Default.Inventory, contentDescription = null)
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("Stock")
                }
                OutlinedButton(onClick = onBarcodes) {
                    Icon(Icons.Default.QrCode2, contentDescription = null)
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("Barcodes")
                }
                OutlinedButton(onClick = onEdit) {
                    Icon(Icons.Default.Edit, contentDescription = null)
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("Edit")
                }
                if (!item.kraRegistered) {
                    TextButton(onClick = onRegisterKra) {
                        Text("Register KRA")
                    }
                }
            }
        }
    }
}

@Composable
private fun ItemEditorDialog(
    draft: ItemEditorDraft,
    state: InventoryUiState,
    viewModel: InventoryViewModel,
) {
    AlertDialog(
        onDismissRequest = viewModel::dismissItemEditor,
        title = { Text(if (draft.existingItem == null) "Create Item" else "Edit Item") },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 460.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(
                    value = draft.sku,
                    onValueChange = { v -> viewModel.updateItemEditor { it.copy(sku = v) } },
                    label = { Text("SKU") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().trackManualInputFocus(),
                )
                OutlinedTextField(
                    value = draft.name,
                    onValueChange = { v -> viewModel.updateItemEditor { it.copy(name = v) } },
                    label = { Text("Item Name") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().trackManualInputFocus(),
                )
                OutlinedTextField(
                    value = draft.unitPriceInput,
                    onValueChange = { v -> viewModel.updateItemEditor { it.copy(unitPriceInput = v) } },
                    label = { Text("Unit Price (KES)") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().trackManualInputFocus(),
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("Tax-Inclusive Price")
                    Switch(
                        checked = draft.taxInclusive,
                        onCheckedChange = { v -> viewModel.updateItemEditor { it.copy(taxInclusive = v) } },
                    )
                }

                KraCodeDropdown(
                    label = "Tax Type",
                    selectedCode = draft.taxTypeCode,
                    options = state.taxTypeCodes,
                    onSelected = { code -> viewModel.updateItemEditor { it.copy(taxTypeCode = code) } },
                )
                KraCodeDropdown(
                    label = "Item Type",
                    selectedCode = draft.itemTypeCode,
                    options = state.itemTypeCodes,
                    onSelected = { code -> viewModel.updateItemEditor { it.copy(itemTypeCode = code) } },
                )
                KraCodeDropdown(
                    label = "Suggested Item Class (UNSPSC)",
                    selectedCode = draft.itemClassCode,
                    options = state.itemClassCodes,
                    onSelected = { code -> viewModel.updateItemEditor { it.copy(itemClassCode = code) } },
                )
                OutlinedTextField(
                    value = draft.itemClassCode,
                    onValueChange = { v ->
                        viewModel.updateItemEditor { it.copy(itemClassCode = v.filter { c -> c.isDigit() }) }
                    },
                    label = { Text("KRA Item Class Code (8–10 digits)") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().trackManualInputFocus(),
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    KraCodeDropdown(
                        label = "Qty Unit",
                        selectedCode = draft.quantityUnitCode,
                        options = state.unitCodes,
                        onSelected = { code -> viewModel.updateItemEditor { it.copy(quantityUnitCode = code) } },
                        modifier = Modifier.weight(1f),
                    )
                    KraCodeDropdown(
                        label = "Packaging",
                        selectedCode = draft.packagingUnitCode,
                        options = state.packagingCodes,
                        onSelected = { code -> viewModel.updateItemEditor { it.copy(packagingUnitCode = code) } },
                        modifier = Modifier.weight(1f),
                    )
                }
                KraCodeDropdown(
                    label = "Origin Country",
                    selectedCode = draft.originCountryCode,
                    options = state.originCountryCodes,
                    onSelected = { code -> viewModel.updateItemEditor { it.copy(originCountryCode = code) } },
                )
                OutlinedTextField(
                    value = draft.kraItemCode,
                    onValueChange = { v -> viewModel.updateItemEditor { it.copy(kraItemCode = v) } },
                    label = { Text("KRA Item Code (Optional)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().trackManualInputFocus(),
                )
                if (draft.existingItem == null) {
                    OutlinedTextField(
                        value = draft.primaryBarcodeInput,
                        onValueChange = { v -> viewModel.updateItemEditor { it.copy(primaryBarcodeInput = v) } },
                        label = { Text("Primary Barcode (Optional)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth().trackManualInputFocus(),
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("Quick-Add Grid (Loose/Frequent)")
                    Switch(
                        checked = draft.isQuickAdd,
                        onCheckedChange = { v -> viewModel.updateItemEditor { it.copy(isQuickAdd = v) } },
                    )
                }

                draft.errorMessage?.let { err ->
                    Text(
                        text = err,
                        color = MaterialTheme.colorScheme.error,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = viewModel::saveItemEditor,
                enabled = !draft.isSaving,
            ) {
                Text(if (draft.isSaving) "Saving..." else "Save Item")
            }
        },
        dismissButton = {
            TextButton(onClick = viewModel::dismissItemEditor) {
                Text("Cancel")
            }
        },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun KraCodeDropdown(
    label: String,
    selectedCode: String,
    options: List<KraCodeListEntity>,
    onSelected: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    var expanded by remember { mutableStateOf(false) }
    val selectedDisplay = options.firstOrNull { it.code == selectedCode }?.let { "${it.code} - ${it.name}" }
        ?: selectedCode

    ExposedDropdownMenuBox(
        expanded = expanded,
        onExpandedChange = { expanded = !expanded },
        modifier = modifier.fillMaxWidth(),
    ) {
        OutlinedTextField(
            value = selectedDisplay,
            onValueChange = {},
            readOnly = true,
            label = { Text(label) },
            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = expanded) },
            modifier = Modifier
                .menuAnchor(MenuAnchorType.PrimaryNotEditable)
                .fillMaxWidth(),
        )
        ExposedDropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
        ) {
            options.forEach { option ->
                DropdownMenuItem(
                    text = { Text("${option.code} — ${option.name}") },
                    onClick = {
                        onSelected(option.code)
                        expanded = false
                    },
                )
            }
        }
    }
}

@Composable
private fun BarcodeManagerDialog(
    draft: BarcodeManagerDraft,
    viewModel: InventoryViewModel,
) {
    AlertDialog(
        onDismissRequest = viewModel::dismissBarcodeManager,
        title = { Text("Barcodes: ${draft.item.name}") },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 420.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(
                    value = draft.newBarcodeInput,
                    onValueChange = viewModel::updateBarcodeInput,
                    label = { Text("Add Barcode (UPC-A / EAN-13 / Code128)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().trackManualInputFocus(),
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(
                        checked = draft.isPrimary,
                        onCheckedChange = viewModel::updateBarcodeIsPrimary,
                    )
                    Text("Primary barcode")
                    Spacer(modifier = Modifier.weight(1f))
                    Button(onClick = viewModel::addBarcode) {
                        Text("Add")
                    }
                }

                draft.errorMessage?.let { err ->
                    Text(err, color = MaterialTheme.colorScheme.error, fontWeight = FontWeight.SemiBold)
                }

                if (draft.barcodes.isEmpty()) {
                    Text("No barcodes linked yet.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                } else {
                    draft.barcodes.forEach { bc ->
                        Card(modifier = Modifier.fillMaxWidth()) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 10.dp, vertical = 6.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(bc.barcode, fontWeight = FontWeight.SemiBold)
                                    Text(
                                        text = "${bc.barcodeFormat}${if (bc.isPrimary) " • PRIMARY" else ""}",
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                IconButton(onClick = { viewModel.removeBarcode(bc.barcodeId) }) {
                                    Icon(Icons.Default.Delete, contentDescription = "Remove barcode")
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = viewModel::dismissBarcodeManager) {
                Text("Done")
            }
        },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun StockAdjustmentDialog(
    draft: StockAdjustmentDraft,
    currentStockMilli: Long,
    viewModel: InventoryViewModel,
    currentUser: UserEntity,
) {
    AlertDialog(
        onDismissRequest = viewModel::dismissStockAdjustment,
        title = { Text("Stock Ledger: ${draft.item.name}") },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 460.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = "Current Balance: ${MoneyAndQuantity.formatMilliUnits(currentStockMilli)} ${draft.item.quantityUnitCode}",
                    fontWeight = FontWeight.Bold,
                )
                Text("Movement Type (Immutable Append-Only)", style = MaterialTheme.typography.labelMedium)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    InventoryViewModel.MANUAL_MOVEMENT_TYPES.forEach { mt ->
                        FilterChip(
                            selected = draft.movementType == mt,
                            onClick = { viewModel.updateStockAdjustment { it.copy(movementType = mt) } },
                            label = { Text(mt.name) },
                        )
                    }
                }
                OutlinedTextField(
                    value = draft.quantityInput,
                    onValueChange = { v -> viewModel.updateStockAdjustment { it.copy(quantityInput = v) } },
                    label = { Text("Quantity (${draft.item.quantityUnitCode}, positive decimal)") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().trackManualInputFocus(),
                )
                OutlinedTextField(
                    value = draft.note,
                    onValueChange = { v -> viewModel.updateStockAdjustment { it.copy(note = v) } },
                    label = { Text("Note / Supplier Ref (Optional)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().trackManualInputFocus(),
                )
                draft.errorMessage?.let { err ->
                    Text(err, color = MaterialTheme.colorScheme.error, fontWeight = FontWeight.SemiBold)
                }
                Button(
                    onClick = { viewModel.submitStockAdjustment(currentUser) },
                    enabled = !draft.isSaving,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(if (draft.isSaving) "Recording..." else "Record Stock Movement")
                }

                Text("Recent Movements", style = MaterialTheme.typography.labelMedium)
                draft.movements.take(15).forEach { mv ->
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(modifier = Modifier.padding(8.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text(mv.movementType, fontWeight = FontWeight.SemiBold)
                                Text(
                                    text = "${if (mv.quantityMilli > 0) "+" else ""}${MoneyAndQuantity.formatMilliUnits(mv.quantityMilli)} ${draft.item.quantityUnitCode}",
                                    fontWeight = FontWeight.Bold,
                                )
                            }
                            Text(
                                text = "${mv.createdAt.take(19).replace('T', ' ')} • ${if (mv.kraReportedAt != null) "KRA Reported" else "Pending KRA Stock IO"}",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            mv.note?.let { n ->
                                Text(n, style = MaterialTheme.typography.bodyMedium)
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = viewModel::dismissStockAdjustment) {
                Text("Close")
            }
        },
    )
}
