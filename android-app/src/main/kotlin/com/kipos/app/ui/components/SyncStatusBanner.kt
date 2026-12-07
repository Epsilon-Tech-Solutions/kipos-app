package com.kipos.app.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BatteryAlert
import androidx.compose.material.icons.filled.CloudDone
import androidx.compose.material.icons.filled.CloudOff
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.kipos.app.sync.BatteryOptimizationHelper
import com.kipos.app.sync.SyncStatusSummary
import com.kipos.app.ui.theme.LocalKiposStatusColors
import com.kipos.app.ui.theme.StatusBadge

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SyncStatusBanner(
    summary: SyncStatusSummary,
    onSyncNow: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val statusColors = LocalKiposStatusColors.current
    val context = LocalContext.current
    var showBatteryDialog by remember { mutableStateOf(false) }

    val batteryGuidance = remember(context) {
        BatteryOptimizationHelper.getGuidance(context)
    }
    val showBatteryPrompt = !batteryGuidance.isIgnoringBatteryOptimizations ||
        batteryGuidance.oemFamily.aggressiveBackgroundKill

    val containerColor = when {
        summary.offlineWindowExpired -> statusColors.offlineLockedBg
        summary.deadLetterCount > 0 -> statusColors.deadLetterBg
        summary.pendingCount > 0 || summary.unverifiedMpesaCount > 0 -> statusColors.pendingBg
        else -> statusColors.syncedBg
    }
    val contentColor = when {
        summary.offlineWindowExpired -> statusColors.offlineLockedFg
        summary.deadLetterCount > 0 -> statusColors.deadLetterFg
        summary.pendingCount > 0 || summary.unverifiedMpesaCount > 0 -> statusColors.pendingFg
        else -> statusColors.syncedFg
    }

    Surface(
        color = containerColor,
        contentColor = contentColor,
        tonalElevation = 2.dp,
        modifier = modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    val icon = when {
                        summary.offlineWindowExpired -> Icons.Default.CloudOff
                        summary.deadLetterCount > 0 -> Icons.Default.ErrorOutline
                        summary.pendingCount > 0 -> Icons.Default.Sync
                        else -> Icons.Default.CloudDone
                    }
                    Icon(
                        imageVector = icon,
                        contentDescription = null,
                        modifier = Modifier.size(20.dp),
                    )
                    val headline = when {
                        summary.offlineWindowExpired ->
                            "Offline window expired — Sync required before selling"
                        summary.pendingCount > 0 ->
                            "${summary.pendingCount} sales pending"
                        else ->
                            "eTIMS Sync up to date"
                    }
                    Text(
                        text = headline,
                        style = MaterialTheme.typography.titleMedium,
                        color = contentColor,
                        fontWeight = FontWeight.Bold,
                    )
                }

                FilledTonalButton(
                    onClick = onSyncNow,
                    enabled = !summary.isSyncing,
                ) {
                    if (summary.isSyncing) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp,
                        )
                    } else {
                        Icon(
                            imageVector = Icons.Default.Sync,
                            contentDescription = "Sync Now",
                            modifier = Modifier.size(16.dp),
                        )
                    }
                    Text(
                        text = if (summary.isSyncing) " Syncing..." else " Sync Now",
                        style = MaterialTheme.typography.labelMedium,
                    )
                }
            }

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                if (summary.deadLetterCount > 0) {
                    StatusBadge(
                        label = "${summary.deadLetterCount} dead-letter",
                        backgroundColor = statusColors.deadLetterFg,
                        contentColor = statusColors.offlineLockedFg,
                    )
                }
                if (summary.unverifiedMpesaCount > 0) {
                    StatusBadge(
                        label = "${summary.unverifiedMpesaCount} unverified M-Pesa",
                        backgroundColor = statusColors.infoBg,
                        contentColor = statusColors.infoFg,
                    )
                }
                if (showBatteryPrompt && !batteryGuidance.isIgnoringBatteryOptimizations) {
                    TextButton(
                        onClick = { showBatteryDialog = true },
                    ) {
                        Icon(
                            imageVector = Icons.Default.BatteryAlert,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                            tint = contentColor,
                        )
                        Text(
                            text = if (batteryGuidance.requiresOemAutoStartGuidance) {
                                " Fix ${batteryGuidance.oemFamily.displayName.substringBefore(' ')} Background Kill"
                            } else {
                                " Allow Background Sync"
                            },
                            color = contentColor,
                            style = MaterialTheme.typography.labelMedium,
                        )
                    }
                }
            }

            summary.lastErrorMessage?.takeIf { it.isNotBlank() }?.let { err ->
                Text(
                    text = "Last sync note: $err",
                    style = MaterialTheme.typography.bodyMedium,
                    color = contentColor,
                )
            }
        }
    }

    if (showBatteryDialog) {
        BatteryGuidanceDialog(
            onDismiss = { showBatteryDialog = false },
            context = context,
            guidance = batteryGuidance,
        )
    }
}
