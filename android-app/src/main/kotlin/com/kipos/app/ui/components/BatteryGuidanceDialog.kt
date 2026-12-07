package com.kipos.app.ui.components

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.kipos.app.sync.BatteryOptimizationGuidance
import com.kipos.app.sync.BatteryOptimizationHelper

@Composable
fun BatteryGuidanceDialog(
    onDismiss: () -> Unit,
    context: Context = LocalContext.current,
    guidance: BatteryOptimizationGuidance = remember(context) {
        BatteryOptimizationHelper.getGuidance(context)
    },
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = guidance.headline,
                style = MaterialTheme.typography.titleMedium,
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "Device OEM: ${guidance.oemFamily.displayName}",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                )
                Text(
                    text = if (guidance.isIgnoringBatteryOptimizations) {
                        "Android battery exemption: Enabled"
                    } else {
                        "Android battery exemption: Not enabled yet"
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                )
                Spacer(modifier = Modifier.height(4.dp))
                guidance.steps.forEachIndexed { idx, step ->
                    Text(
                        text = "${idx + 1}. $step",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }
        },
        confirmButton = {
            Column(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (!guidance.isIgnoringBatteryOptimizations &&
                    guidance.requestIgnoreBatteryOptimizationIntent != null
                ) {
                    Button(
                        onClick = {
                            runCatching {
                                context.startActivity(guidance.requestIgnoreBatteryOptimizationIntent)
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("Allow Background Sync")
                    }
                }
                if (guidance.oemAutoStartIntent != null) {
                    OutlinedButton(
                        onClick = {
                            runCatching {
                                context.startActivity(guidance.oemAutoStartIntent)
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("Open OEM Auto-Start Manager")
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    TextButton(
                        onClick = {
                            runCatching {
                                context.startActivity(guidance.appSettingsIntent)
                            }
                        },
                    ) {
                        Text("App Settings")
                    }
                    TextButton(onClick = onDismiss) {
                        Text("Close")
                    }
                }
            }
        },
    )
}
