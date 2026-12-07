package com.kipos.app.ui.pos

import android.Manifest
import android.content.pm.PackageManager
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.ShoppingCartCheckout
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.kipos.app.BackendSettingsStore
import com.kipos.app.data.entity.ItemEntity
import com.kipos.app.data.entity.UserEntity
import com.kipos.app.printing.BluetoothPrinterManager
import com.kipos.app.printing.DigitalReceiptSharer
import com.kipos.app.scanner.CameraBarcodeAnalyzer
import com.kipos.app.scanner.CameraScanFormat
import com.kipos.app.ui.components.ReceiptPreviewDialog
import com.kipos.app.ui.components.trackManualInputFocus
import com.kipos.app.ui.theme.LocalKiposStatusColors
import com.kipos.app.ui.theme.StatusBadge
import com.kipos.shared.model.MoneyAndQuantity
import com.kipos.shared.model.PaymentMethod
import com.kipos.shared.model.SaleType
import java.util.concurrent.Executors

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun PosScreen(
    viewModel: PosViewModel,
    currentUser: UserEntity,
    printerManager: BluetoothPrinterManager,
    digitalReceiptSharer: DigitalReceiptSharer,
    settingsStore: BackendSettingsStore,
    onRequestCameraPermission: (() -> Unit) -> Unit,
    onRequestBluetoothPermissions: (List<String>, () -> Unit) -> Unit,
    onSaleCompletedSync: () -> Unit,
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val statusColors = LocalKiposStatusColors.current

    var qtyEditLine by remember { mutableStateOf<CartLine?>(null) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (state.checkoutBlockedReason != null && state.saleType == SaleType.NORMAL) {
            Surface(
                color = statusColors.offlineLockedBg,
                contentColor = statusColors.offlineLockedFg,
                shape = MaterialTheme.shapes.small,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = state.checkoutBlockedReason!!,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(10.dp),
                )
            }
        }

        // Search / manual barcode entry + Camera toggle
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedTextField(
                value = state.searchQuery,
                onValueChange = viewModel::updateSearchQuery,
                label = { Text("Search name / SKU / Barcode") },
                leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                trailingIcon = {
                    if (state.searchQuery.isNotEmpty()) {
                        IconButton(onClick = { viewModel.updateSearchQuery("") }) {
                            Icon(Icons.Default.Close, contentDescription = "Clear")
                        }
                    }
                },
                singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(
                    onSearch = {
                        if (state.searchQuery.isNotBlank()) {
                            viewModel.onBarcodeScanned(state.searchQuery)
                        }
                    },
                ),
                modifier = Modifier
                    .weight(1f)
                    .trackManualInputFocus(),
            )
            OutlinedButton(
                onClick = {
                    if (state.isCameraScannerOpen) {
                        viewModel.setCameraScannerOpen(false)
                    } else {
                        val granted = ContextCompat.checkSelfPermission(
                            context,
                            Manifest.permission.CAMERA,
                        ) == PackageManager.PERMISSION_GRANTED
                        if (granted) {
                            viewModel.setCameraScannerOpen(true)
                        } else {
                            onRequestCameraPermission { viewModel.setCameraScannerOpen(true) }
                        }
                    }
                },
            ) {
                Icon(
                    imageVector = if (state.isCameraScannerOpen) Icons.Default.Close else Icons.Default.CameraAlt,
                    contentDescription = "Camera Scanner",
                    modifier = Modifier.size(18.dp),
                )
                Spacer(modifier = Modifier.width(4.dp))
                Text(if (state.isCameraScannerOpen) "Close" else "Scan")
            }
        }

        // CameraX Preview
        if (state.isCameraScannerOpen) {
            CameraBarcodePreviewCard(
                onBarcodeConfirmed = { barcode ->
                    viewModel.onBarcodeScanned(barcode)
                    viewModel.setCameraScannerOpen(false)
                },
                onClose = { viewModel.setCameraScannerOpen(false) },
            )
        }

        // SaleType selector
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            listOf(SaleType.NORMAL, SaleType.TRAINING, SaleType.PROFORMA).forEach { type ->
                FilterChip(
                    selected = state.saleType == type,
                    onClick = { viewModel.setSaleType(type) },
                    label = { Text("${type.label} (${type.code})") },
                )
            }
        }

        state.errorMessage?.let { err ->
            Text(
                text = err,
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.SemiBold,
            )
        }

        // Quick-add loose items strip
        if (state.quickAddItems.isNotEmpty()) {
            Text(
                text = "Quick Add (Loose / Frequent)",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            LazyRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                contentPadding = PaddingValues(vertical = 2.dp),
            ) {
                items(state.quickAddItems, key = { it.itemId }) { item ->
                    val bal = state.stockBalancesMilli[item.itemId] ?: 0L
                    Card(
                        onClick = { viewModel.addItemToCart(item) },
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.primaryContainer,
                        ),
                    ) {
                        Column(modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp)) {
                            Text(
                                text = item.name,
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.Bold,
                            )
                            Text(
                                text = "KES ${MoneyAndQuantity.formatKes(item.unitPriceCents)}/${item.quantityUnitCode} • ${MoneyAndQuantity.formatMilliUnits(bal)}",
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                    }
                }
            }
        }

        // Catalog search matches (when searching or quick-tapping)
        if (state.searchQuery.isNotBlank() || state.cartLines.isEmpty()) {
            Text(
                text = if (state.searchQuery.isNotBlank()) "Matching Items" else "Catalog Items (tap to add)",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(if (state.cartLines.isEmpty()) 1f else 0.4f),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                items(state.filteredItems.take(25), key = { it.itemId }) { item ->
                    CatalogPickRow(
                        item = item,
                        balanceMilli = state.stockBalancesMilli[item.itemId] ?: 0L,
                        onAdd = { viewModel.addItemToCart(item) },
                    )
                }
            }
        }

        // Cart lines + totals
        if (state.cartLines.isNotEmpty()) {
            HorizontalDivider()
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "Cart (${state.cartLines.size} lines)",
                    style = MaterialTheme.typography.titleMedium,
                )
                TextButton(onClick = viewModel::clearCart) {
                    Text("Clear Cart")
                }
            }

            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(0.6f),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                items(state.cartLines, key = { it.item.itemId }) { line ->
                    val calcLine = state.taxSummary?.lines?.firstOrNull { it.itemId == line.item.itemId }
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(
                            modifier = Modifier.padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = line.item.name,
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                    Text(
                                        text = "@ KES ${MoneyAndQuantity.formatKes(line.item.unitPriceCents)} / ${line.item.quantityUnitCode} • Tax ${line.item.taxTypeCode}",
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                Text(
                                    text = "KES ${MoneyAndQuantity.formatKes(calcLine?.grossAmountCents ?: 0L)}",
                                    fontWeight = FontWeight.Bold,
                                )
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                IconButton(
                                    onClick = { viewModel.adjustLineQuantity(line.item.itemId, -1_000L) },
                                ) {
                                    Icon(Icons.Default.Remove, contentDescription = "Decrease")
                                }
                                OutlinedButton(onClick = { qtyEditLine = line }) {
                                    Text("${MoneyAndQuantity.formatMilliUnits(line.quantityMilli)} ${line.item.quantityUnitCode}")
                                }
                                IconButton(
                                    onClick = { viewModel.adjustLineQuantity(line.item.itemId, 1_000L) },
                                ) {
                                    Icon(Icons.Default.Add, contentDescription = "Increase")
                                }
                                TextButton(
                                    onClick = { viewModel.adjustLineQuantity(line.item.itemId, 500L) },
                                ) {
                                    Text("+0.5")
                                }
                                Spacer(modifier = Modifier.weight(1f))
                                IconButton(onClick = { viewModel.removeCartLine(line.item.itemId) }) {
                                    Icon(Icons.Default.Delete, contentDescription = "Remove")
                                }
                            }
                        }
                    }
                }
            }
        }

        // Totals & Checkout Button
        state.taxSummary?.let { summary ->
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text("Net: KES ${MoneyAndQuantity.formatKes(summary.subtotalNetCents)}")
                        Text("Tax: KES ${MoneyAndQuantity.formatKes(summary.totalTaxCents)}")
                    }
                    if (state.taxBreakdownByType.isNotEmpty()) {
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            state.taxBreakdownByType.entries.sortedBy { it.key.code }.forEach { (taxType, pair) ->
                                StatusBadge(
                                    label = "${taxType.code}: Tax ${MoneyAndQuantity.formatKes(pair.second)}",
                                    backgroundColor = MaterialTheme.colorScheme.secondaryContainer,
                                    contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                                )
                            }
                        }
                    }
                    Button(
                        onClick = { viewModel.openCheckoutSheet() },
                        enabled = !(state.saleType == SaleType.NORMAL && state.checkoutBlockedReason != null),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(52.dp),
                    ) {
                        Icon(Icons.Default.ShoppingCartCheckout, contentDescription = null)
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = "Checkout KES ${MoneyAndQuantity.formatKes(summary.totalGrossCents)}",
                            fontWeight = FontWeight.Bold,
                        )
                    }
                }
            }
        }
    }

    qtyEditLine?.let { line ->
        QuantityEditDialog(
            line = line,
            onDismiss = { qtyEditLine = null },
            onConfirm = { qtyStr ->
                if (viewModel.setLineQuantityFromDecimal(line.item.itemId, qtyStr)) {
                    qtyEditLine = null
                }
            },
        )
    }

    if (state.isCheckoutSheetOpen) {
        CheckoutPaymentDialog(
            state = state,
            viewModel = viewModel,
            currentUser = currentUser,
            onDismiss = viewModel::closeCheckoutSheet,
            onSaleCreated = onSaleCompletedSync,
        )
    }

    state.completedReceipt?.let { receipt ->
        ReceiptPreviewDialog(
            input = receipt,
            printerManager = printerManager,
            digitalReceiptSharer = digitalReceiptSharer,
            settingsStore = settingsStore,
            onRequestBluetoothPermissions = onRequestBluetoothPermissions,
            onDismiss = viewModel::dismissReceiptDialog,
        )
    }
}

@Composable
private fun CatalogPickRow(
    item: ItemEntity,
    balanceMilli: Long,
    onAdd: () -> Unit,
) {
    Card(
        onClick = onAdd,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(item.name, fontWeight = FontWeight.SemiBold)
                Text(
                    text = "SKU: ${item.sku} • Stock: ${MoneyAndQuantity.formatMilliUnits(balanceMilli)} ${item.quantityUnitCode}",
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
    }
}

@Composable
private fun CameraBarcodePreviewCard(
    onBarcodeConfirmed: (String) -> Unit,
    onClose: () -> Unit,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val executor = remember { Executors.newSingleThreadExecutor() }
    val analyzer = remember {
        CameraBarcodeAnalyzer(
            allowedFormats = CameraScanFormat.DEFAULT_RETAIL_FORMATS,
            requiredConsecutiveFrames = 2,
            onBarcodeConfirmed = { normalized ->
                onBarcodeConfirmed(normalized.canonicalValue)
            },
        )
    }

    DisposableEffect(Unit) {
        onDispose {
            analyzer.close()
            executor.shutdown()
        }
    }

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.QrCodeScanner, contentDescription = null)
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Camera Barcode Scanner", fontWeight = FontWeight.SemiBold)
                }
                IconButton(onClick = onClose) {
                    Icon(Icons.Default.Close, contentDescription = "Close scanner")
                }
            }
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(180.dp),
            ) {
                AndroidView(
                    factory = { ctx ->
                        val previewView = PreviewView(ctx)
                        val cameraProviderFuture = ProcessCameraProvider.getInstance(ctx)
                        cameraProviderFuture.addListener(
                            {
                                runCatching {
                                    val cameraProvider = cameraProviderFuture.get()
                                    val preview = Preview.Builder().build().also {
                                        it.surfaceProvider = previewView.surfaceProvider
                                    }
                                    val analysis = ImageAnalysis.Builder()
                                        .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                                        .build()
                                        .also {
                                            it.setAnalyzer(executor, analyzer)
                                        }
                                    cameraProvider.unbindAll()
                                    cameraProvider.bindToLifecycle(
                                        lifecycleOwner,
                                        CameraSelector.DEFAULT_BACK_CAMERA,
                                        preview,
                                        analysis,
                                    )
                                }
                            },
                            ContextCompat.getMainExecutor(ctx),
                        )
                        previewView
                    },
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
    }
}

@Composable
private fun QuantityEditDialog(
    line: CartLine,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    var qtyText by remember(line) {
        mutableStateOf(MoneyAndQuantity.formatMilliUnits(line.quantityMilli))
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Quantity (${line.item.quantityUnitCode})") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(line.item.name, fontWeight = FontWeight.SemiBold)
                OutlinedTextField(
                    value = qtyText,
                    onValueChange = { qtyText = it },
                    label = { Text("Quantity (up to 3 decimals, e.g. 0.500)") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .trackManualInputFocus(),
                )
            }
        },
        confirmButton = {
            Button(onClick = { onConfirm(qtyText) }) {
                Text("Update")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CheckoutPaymentDialog(
    state: PosUiState,
    viewModel: PosViewModel,
    currentUser: UserEntity,
    onDismiss: () -> Unit,
    onSaleCreated: () -> Unit,
) {
    val statusColors = LocalKiposStatusColors.current

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text("Complete ${state.saleType.label} • KES ${MoneyAndQuantity.formatKes(state.totalGrossCents)}")
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 460.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text("Quick Payment Mode", style = MaterialTheme.typography.labelMedium)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    FilterChip(
                        selected = state.paymentRows.size == 1 && state.paymentRows.first().method == PaymentMethod.CASH,
                        onClick = { viewModel.selectSinglePaymentMethod(PaymentMethod.CASH) },
                        label = { Text("CASH") },
                    )
                    FilterChip(
                        selected = state.paymentRows.size == 1 && state.paymentRows.first().method == PaymentMethod.MPESA,
                        onClick = { viewModel.selectSinglePaymentMethod(PaymentMethod.MPESA) },
                        label = { Text("M-PESA") },
                    )
                    FilterChip(
                        selected = state.paymentRows.size == 1 && state.paymentRows.first().method == PaymentMethod.CREDIT,
                        onClick = { viewModel.selectSinglePaymentMethod(PaymentMethod.CREDIT) },
                        label = { Text("CREDIT") },
                    )
                    OutlinedButton(onClick = { viewModel.addSplitPaymentRow(PaymentMethod.MPESA) }) {
                        Text("+ Split Row")
                    }
                }

                // Customer optional info
                OutlinedTextField(
                    value = state.customerName,
                    onValueChange = viewModel::updateCustomerName,
                    label = { Text("Customer Name (Optional)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().trackManualInputFocus(),
                )
                OutlinedTextField(
                    value = state.customerPin,
                    onValueChange = viewModel::updateCustomerPin,
                    label = { Text("Customer KRA PIN (Optional)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().trackManualInputFocus(),
                )

                // Payment rows
                state.paymentRows.forEachIndexed { idx, row ->
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(
                            modifier = Modifier.padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text("Payment #${idx + 1}", fontWeight = FontWeight.SemiBold)
                                if (state.paymentRows.size > 1) {
                                    TextButton(onClick = { viewModel.removeSplitPaymentRow(row.id) }) {
                                        Text("Remove")
                                    }
                                }
                            }
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                PaymentMethod.entries.forEach { method ->
                                    FilterChip(
                                        selected = row.method == method,
                                        onClick = {
                                            viewModel.updatePaymentRow(row.id) { it.copy(method = method) }
                                        },
                                        label = { Text(method.name) },
                                    )
                                }
                            }
                            OutlinedTextField(
                                value = row.amountInput,
                                onValueChange = { amt ->
                                    viewModel.updatePaymentRow(row.id) { it.copy(amountInput = amt) }
                                },
                                label = { Text("Amount (KES)") },
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth().trackManualInputFocus(),
                            )

                            if (row.method == PaymentMethod.MPESA) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text("Online STK Push")
                                    Switch(
                                        checked = row.isOnlineStk,
                                        onCheckedChange = { checked ->
                                            viewModel.updatePaymentRow(row.id) { it.copy(isOnlineStk = checked) }
                                        },
                                    )
                                }
                                OutlinedTextField(
                                    value = row.mpesaPhone,
                                    onValueChange = { phone ->
                                        viewModel.updatePaymentRow(row.id) { it.copy(mpesaPhone = phone) }
                                    },
                                    label = { Text("M-Pesa Phone (e.g. 2547XXXXXXXX)") },
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone),
                                    singleLine = true,
                                    modifier = Modifier.fillMaxWidth().trackManualInputFocus(),
                                )
                                if (row.isOnlineStk) {
                                    OutlinedButton(
                                        onClick = { viewModel.initiateStkPushForRow(row.id) },
                                        enabled = !state.isSendingStk,
                                        modifier = Modifier.fillMaxWidth(),
                                    ) {
                                        Text(
                                            if (state.isSendingStk) "Sending STK Push..."
                                            else if (row.checkoutRequestId != null) "STK Sent (${row.checkoutRequestId})"
                                            else "Send Daraja STK Push",
                                        )
                                    }
                                    row.stkMessage?.let { msg ->
                                        Text(msg, style = MaterialTheme.typography.bodyMedium)
                                    }
                                }
                                OutlinedTextField(
                                    value = row.mpesaReference,
                                    onValueChange = { ref ->
                                        viewModel.updatePaymentRow(row.id) { it.copy(mpesaReference = ref.uppercase()) }
                                    },
                                    label = { Text("M-Pesa Receipt Code (Offline/Manual)") },
                                    singleLine = true,
                                    modifier = Modifier.fillMaxWidth().trackManualInputFocus(),
                                )
                            }
                        }
                    }
                }

                // Cash tendered & change
                if (state.paymentRows.any { it.method == PaymentMethod.CASH }) {
                    OutlinedTextField(
                        value = state.cashTenderedInput,
                        onValueChange = viewModel::updateCashTenderedInput,
                        label = { Text("Cash Tendered (KES)") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth().trackManualInputFocus(),
                    )
                    state.computedChangeCents?.let { change ->
                        StatusBadge(
                            label = "Change Due: KES ${MoneyAndQuantity.formatKes(change)}",
                            backgroundColor = statusColors.syncedBg,
                            contentColor = statusColors.syncedFg,
                        )
                    }
                }

                val remaining = state.remainingPaymentCents
                Text(
                    text = "Remaining balance: KES ${MoneyAndQuantity.formatKes(remaining)}",
                    fontWeight = FontWeight.SemiBold,
                    color = if (remaining == 0L) statusColors.syncedFg else statusColors.pendingFg,
                )

                state.errorMessage?.let { err ->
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
                onClick = { viewModel.completeSale(currentUser, onSaleCreated) },
                enabled = !state.isSubmittingSale && state.remainingPaymentCents == 0L,
            ) {
                Text(if (state.isSubmittingSale) "Saving..." else "Confirm & Issue Receipt")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        },
    )
}
