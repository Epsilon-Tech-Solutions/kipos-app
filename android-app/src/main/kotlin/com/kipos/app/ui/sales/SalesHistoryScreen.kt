package com.kipos.app.ui.sales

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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.kipos.app.BackendSettingsStore
import com.kipos.app.data.entity.SalesWithSyncStatusView
import com.kipos.app.data.entity.UserEntity
import com.kipos.app.printing.BluetoothPrinterManager
import com.kipos.app.printing.DigitalReceiptSharer
import com.kipos.app.ui.components.ReceiptPreviewDialog
import com.kipos.app.ui.components.trackManualInputFocus
import com.kipos.app.ui.theme.LocalKiposStatusColors
import com.kipos.app.ui.theme.StatusBadge
import com.kipos.shared.model.MoneyAndQuantity
import com.kipos.shared.model.PaymentMethod
import com.kipos.shared.model.QueueStatus
import com.kipos.shared.model.ReceiptType
import com.kipos.shared.model.SaleType

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SalesHistoryScreen(
    viewModel: SalesHistoryViewModel,
    currentUser: UserEntity,
    printerManager: BluetoothPrinterManager,
    digitalReceiptSharer: DigitalReceiptSharer,
    settingsStore: BackendSettingsStore,
    onRequestBluetoothPermissions: (List<String>, () -> Unit) -> Unit,
    onRefundCompletedSync: () -> Unit,
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val statusColors = LocalKiposStatusColors.current

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = "Sales, Receipts & Refunds",
            style = MaterialTheme.typography.titleMedium,
        )

        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            SalesFilter.entries.forEach { f ->
                FilterChip(
                    selected = state.filter == f,
                    onClick = { viewModel.setFilter(f) },
                    label = { Text(f.name.replace('_', ' ')) },
                )
            }
        }

        state.errorMessage?.let { err ->
            Text(
                text = err,
                color = MaterialTheme.colorScheme.error,
                fontWeight = FontWeight.SemiBold,
            )
        }

        if (state.filteredSales.isEmpty()) {
            Text(
                text = "No receipts match this filter yet.",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 16.dp),
            )
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(state.filteredSales, key = { it.saleId }) { sale ->
                    SaleHistoryCard(
                        sale = sale,
                        onViewReceipt = { viewModel.openReceiptPreview(sale.saleId, isReprint = true) },
                        onRefund = { viewModel.startRefundFlow(sale) },
                        statusColors = statusColors,
                    )
                }
            }
        }
    }

    state.selectedReceipt?.let { receipt ->
        ReceiptPreviewDialog(
            input = receipt,
            printerManager = printerManager,
            digitalReceiptSharer = digitalReceiptSharer,
            settingsStore = settingsStore,
            onRequestBluetoothPermissions = onRequestBluetoothPermissions,
            onDismiss = viewModel::dismissReceiptPreview,
        )
    }

    state.refundDraft?.let { draft ->
        RefundDialog(
            draft = draft,
            viewModel = viewModel,
            currentUser = currentUser,
            onDismiss = viewModel::dismissRefundFlow,
            onRefundCreated = onRefundCompletedSync,
        )
    }
}

@Composable
private fun SaleHistoryCard(
    sale: SalesWithSyncStatusView,
    onViewReceipt: () -> Unit,
    onRefund: () -> Unit,
    statusColors: com.kipos.app.ui.theme.KiposStatusColors,
) {
    val isRefund = sale.receiptTypeCode == ReceiptType.REFUND.code
    val canRefund = !isRefund && sale.saleTypeCode == SaleType.NORMAL.code

    val (badgeBg, badgeFg) = when (sale.queueStatus) {
        QueueStatus.SYNCED.name -> statusColors.syncedBg to statusColors.syncedFg
        QueueStatus.DEAD_LETTER.name -> statusColors.deadLetterBg to statusColors.deadLetterFg
        else -> statusColors.pendingBg to statusColors.pendingFg
    }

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
                Text(
                    text = "Seq #${sale.receiptSequence} (${sale.saleTypeCode}${sale.receiptTypeCode})",
                    fontWeight = FontWeight.Bold,
                )
                StatusBadge(
                    label = sale.queueStatus ?: "PENDING",
                    backgroundColor = badgeBg,
                    contentColor = badgeFg,
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = if (isRefund) {
                        "Credit Note: -KES ${MoneyAndQuantity.formatKes(sale.totalGrossCents)}"
                    } else {
                        "Total: KES ${MoneyAndQuantity.formatKes(sale.totalGrossCents)}"
                    },
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = sale.deviceTimestamp.take(19).replace('T', ' '),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            if (sale.etimsInvcNo != null) {
                Text(
                    text = "eTIMS Invc #${sale.etimsInvcNo} • CU ${sale.etimsCuSerial.orEmpty()}",
                    style = MaterialTheme.typography.bodyMedium,
                    color = statusColors.syncedFg,
                )
            } else {
                Text(
                    text = "Provisional (awaiting KRA eTIMS sync)",
                    style = MaterialTheme.typography.bodyMedium,
                    color = statusColors.pendingFg,
                )
            }

            sale.lastErrorMessage?.takeIf { it.isNotBlank() }?.let { err ->
                Text(
                    text = "${sale.lastErrorCode ?: "ERR"}: $err",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error,
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedButton(
                    onClick = onViewReceipt,
                    modifier = Modifier.weight(1f),
                ) {
                    Text("Receipt / Reprint / Share")
                }
                if (canRefund) {
                    OutlinedButton(onClick = onRefund) {
                        Text("Refund")
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RefundDialog(
    draft: RefundDraftState,
    viewModel: SalesHistoryViewModel,
    currentUser: UserEntity,
    onDismiss: () -> Unit,
    onRefundCreated: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text("Credit Note / Refund for Seq #${draft.originalSale.receiptSequence}")
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 440.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = "Remaining refundable gross: KES ${MoneyAndQuantity.formatKes(draft.remainingRefundableGrossCents)}",
                    style = MaterialTheme.typography.labelMedium,
                )

                draft.lines.forEach { line ->
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(
                            modifier = Modifier.padding(8.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text(line.itemName, fontWeight = FontWeight.SemiBold)
                            Text(
                                text = "Sold: ${MoneyAndQuantity.formatMilliUnits(line.originalQtyMilli)} ${line.quantityUnitCode} • Refundable: ${MoneyAndQuantity.formatMilliUnits(line.maxRefundableQtyMilli)}",
                                style = MaterialTheme.typography.bodyMedium,
                            )
                            OutlinedTextField(
                                value = line.refundQtyInput,
                                onValueChange = { viewModel.updateRefundLineQty(line.itemId, it) },
                                label = { Text("Refund Qty (${line.quantityUnitCode})") },
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth().trackManualInputFocus(),
                            )
                        }
                    }
                }

                Text(
                    text = "Refund Total: KES ${MoneyAndQuantity.formatKes(draft.computedRefundGrossCents)}",
                    fontWeight = FontWeight.Bold,
                )

                Text("Refund Payment Method", style = MaterialTheme.typography.labelMedium)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    PaymentMethod.entries.forEach { method ->
                        FilterChip(
                            selected = draft.refundPaymentMethod == method,
                            onClick = { viewModel.updateRefundPaymentMethod(method) },
                            label = { Text(method.name) },
                        )
                    }
                }

                if (draft.refundPaymentMethod == PaymentMethod.MPESA) {
                    OutlinedTextField(
                        value = draft.mpesaReference,
                        onValueChange = viewModel::updateRefundMpesaReference,
                        label = { Text("M-Pesa Reversal/Refund Ref") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth().trackManualInputFocus(),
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
                onClick = { viewModel.submitRefund(currentUser, onRefundCreated) },
                enabled = !draft.isSubmitting && draft.computedRefundGrossCents > 0L,
            ) {
                Text(if (draft.isSubmitting) "Issuing..." else "Issue Credit Note")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        },
    )
}
