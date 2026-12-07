package com.kipos.app.ui.sync

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.kipos.app.ui.components.BatteryGuidanceDialog
import com.kipos.app.ui.theme.LocalKiposStatusColors
import com.kipos.app.ui.theme.StatusBadge
import com.kipos.shared.model.MoneyAndQuantity
import com.kipos.shared.model.QueueStatus

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SyncDashboardScreen(
    viewModel: SyncDashboardViewModel,
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val statusColors = LocalKiposStatusColors.current
    var showBatteryDialog by remember { mutableStateOf(false) }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item {
            Text(
                text = "eTIMS Queue, M-Pesa Reconciliation & DLQ",
                style = MaterialTheme.typography.titleMedium,
            )
        }

        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        StatusBadge(
                            label = "Pending: ${state.summary.pendingCount}",
                            backgroundColor = statusColors.pendingBg,
                            contentColor = statusColors.pendingFg,
                        )
                        StatusBadge(
                            label = "Dead-Letter: ${state.summary.deadLetterCount}",
                            backgroundColor = statusColors.deadLetterBg,
                            contentColor = statusColors.deadLetterFg,
                        )
                        StatusBadge(
                            label = "Unverified M-Pesa: ${state.pendingMpesaPayments.size}",
                            backgroundColor = statusColors.infoBg,
                            contentColor = statusColors.infoFg,
                        )
                        StatusBadge(
                            label = "Unreported Stock IO: ${state.unreportedStockMovementsCount}",
                            backgroundColor = statusColors.pendingBg,
                            contentColor = statusColors.pendingFg,
                        )
                    }

                    state.summary.lastSyncedAt?.let { synced ->
                        Text(
                            text = "Last server anchor: $synced",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }

                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Button(
                            onClick = viewModel::syncAllNow,
                            enabled = !state.isBusy,
                        ) {
                            Text("Run Full Sync")
                        }
                        OutlinedButton(
                            onClick = viewModel::reconcilePendingMpesa,
                            enabled = !state.isBusy,
                        ) {
                            Text("Reconcile M-Pesa (${state.pendingMpesaPayments.size})")
                        }
                        OutlinedButton(
                            onClick = viewModel::syncStockMovementsNow,
                            enabled = !state.isBusy,
                        ) {
                            Text("Report Stock IO (${state.unreportedStockMovementsCount})")
                        }
                        OutlinedButton(
                            onClick = viewModel::refreshKraCodeLists,
                            enabled = !state.isBusy,
                        ) {
                            Text("Refresh KRA Codes")
                        }
                        OutlinedButton(onClick = { showBatteryDialog = true }) {
                            Text("Transsion / Battery Exemption")
                        }
                    }

                    state.feedbackMessage?.let { msg ->
                        Text(msg, color = statusColors.syncedFg, fontWeight = FontWeight.SemiBold)
                    }
                    state.errorMessage?.let { err ->
                        Text(err, color = MaterialTheme.colorScheme.error, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }

        if (state.pendingMpesaPayments.isNotEmpty()) {
            item {
                Text(
                    text = "Pending / Offline M-Pesa Verification (${state.pendingMpesaPayments.size})",
                    style = MaterialTheme.typography.titleMedium,
                )
            }
            items(state.pendingMpesaPayments, key = { it.paymentId }) { p ->
                Card(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(10.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Ref: ${p.mpesaReference ?: p.checkoutRequestId ?: "N/A"}",
                                fontWeight = FontWeight.SemiBold,
                            )
                            Text(
                                text = "KES ${MoneyAndQuantity.formatKes(p.amountCents)} • ${p.mpesaPhone ?: "No phone"}",
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                        StatusBadge(
                            label = p.verificationStatus,
                            backgroundColor = statusColors.pendingBg,
                            contentColor = statusColors.pendingFg,
                        )
                    }
                }
            }
        }

        item {
            Text(
                text = "eTIMS Queue Inspector",
                style = MaterialTheme.typography.titleMedium,
            )
            Spacer(modifier = Modifier.padding(top = 4.dp))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                QueueFilter.entries.forEach { f ->
                    FilterChip(
                        selected = state.selectedFilter == f,
                        onClick = { viewModel.setFilter(f) },
                        label = { Text(f.name.replace('_', ' ')) },
                    )
                }
            }
        }

        items(state.filteredQueueSales, key = { it.saleId }) { item ->
            val (bg, fg) = when (item.queueStatus) {
                QueueStatus.SYNCED.name -> statusColors.syncedBg to statusColors.syncedFg
                QueueStatus.DEAD_LETTER.name -> statusColors.deadLetterBg to statusColors.deadLetterFg
                else -> statusColors.pendingBg to statusColors.pendingFg
            }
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
                        Text(
                            text = "Seq #${item.receiptSequence} (${item.saleTypeCode}${item.receiptTypeCode}) • KES ${MoneyAndQuantity.formatKes(item.totalGrossCents)}",
                            fontWeight = FontWeight.Bold,
                        )
                        StatusBadge(
                            label = item.queueStatus ?: "PENDING",
                            backgroundColor = bg,
                            contentColor = fg,
                        )
                    }
                    Text(
                        text = "Attempts: ${item.attemptCount ?: 0}${item.nextRetryAt?.let { " • Next retry: $it" } ?: ""}",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    item.lastErrorMessage?.takeIf { it.isNotBlank() }?.let { err ->
                        Text(
                            text = "Error [${item.lastErrorCode ?: "ERR"}]: $err",
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Medium,
                        )
                    }
                    if (item.queueStatus == QueueStatus.DEAD_LETTER.name) {
                        OutlinedButton(
                            onClick = { viewModel.retryDeadLetterSale(item.saleId) },
                            enabled = !state.isBusy,
                        ) {
                            Text("Retry Dead-Letter Sale")
                        }
                    }
                }
            }
        }
    }

    if (showBatteryDialog) {
        BatteryGuidanceDialog(onDismiss = { showBatteryDialog = false })
    }
}
