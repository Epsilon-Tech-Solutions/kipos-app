package com.kipos.app.ui.onboarding

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.KeyboardOptions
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.kipos.app.data.entity.UserEntity
import com.kipos.app.printing.PrinterPaperWidth
import com.kipos.app.ui.components.trackManualInputFocus
import com.kipos.app.ui.theme.LocalKiposStatusColors
import com.kipos.app.ui.theme.StatusBadge
import com.kipos.shared.model.FiscalPattern
import com.kipos.shared.model.OnboardingStepStatus
import com.kipos.shared.model.TaxRoundingMode
import com.kipos.shared.model.UserRole

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun OnboardingSettingsScreen(
    viewModel: OnboardingSettingsViewModel,
    currentUser: UserEntity,
    onRequestBluetoothPermissions: (List<String>, () -> Unit) -> Unit,
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val statusColors = LocalKiposStatusColors.current
    val isPrivileged = currentUser.role == UserRole.OWNER.name || currentUser.role == UserRole.MANAGER.name
    var resetPinTarget by remember { mutableStateOf<UserEntity?>(null) }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Text(
                text = "Onboarding, Printers & Diagnostics",
                style = MaterialTheme.typography.titleMedium,
            )
            state.feedbackMessage?.let { msg ->
                Text(msg, color = statusColors.syncedFg, fontWeight = FontWeight.SemiBold)
            }
            state.errorMessage?.let { err ->
                Text(err, color = MaterialTheme.colorScheme.error, fontWeight = FontWeight.SemiBold)
            }
        }

        // 1. KRA Certification & Integrator Naming Checklist
        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("KRA Certification Checklist", style = MaterialTheme.typography.titleMedium)
                        OutlinedButton(
                            onClick = viewModel::loadOnboardingChecklist,
                            enabled = !state.isLoadingOnboarding,
                        ) {
                            Text(if (state.isLoadingOnboarding) "Loading..." else "Sync Checklist")
                        }
                    }

                    val resp = state.onboardingResponse
                    if (resp == null) {
                        Text(
                            text = "Local onboarding status: ${state.merchantConfig?.onboardingStatus ?: "NOT_STARTED"}. Tap 'Sync Checklist' to load KRA certification & integrator-naming steps.",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    } else {
                        Text(
                            text = "Integrator: ${resp.integratorName} • Overall: ${resp.overallStatus}",
                            fontWeight = FontWeight.SemiBold,
                        )
                        resp.steps.forEach { step ->
                            Card(modifier = Modifier.fillMaxWidth()) {
                                Column(
                                    modifier = Modifier.padding(8.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    Text(step.title, fontWeight = FontWeight.SemiBold)
                                    Text(step.description, style = MaterialTheme.typography.bodyMedium)
                                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        OnboardingStepStatus.entries.forEach { targetStatus ->
                                            FilterChip(
                                                selected = step.status == targetStatus,
                                                onClick = {
                                                    viewModel.updateOnboardingStep(step.stepKey, targetStatus)
                                                },
                                                label = { Text(targetStatus.name) },
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        // 2. Bluetooth Printer Selection
        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text("Bluetooth Thermal Printer", style = MaterialTheme.typography.titleMedium)
                    Text(
                        text = "Selected: ${state.backendSettings.selectedPrinterName ?: "None"} ${state.backendSettings.selectedPrinterAddress?.let { "($it)" } ?: ""}",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(
                            selected = state.backendSettings.paperWidth == PrinterPaperWidth.MM_58,
                            onClick = { viewModel.selectPaperWidth(PrinterPaperWidth.MM_58) },
                            label = { Text("58mm (32 cols)") },
                        )
                        FilterChip(
                            selected = state.backendSettings.paperWidth == PrinterPaperWidth.MM_80,
                            onClick = { viewModel.selectPaperWidth(PrinterPaperWidth.MM_80) },
                            label = { Text("80mm (48 cols)") },
                        )
                    }
                    OutlinedButton(
                        onClick = { viewModel.discoverPrinters(context, onRequestBluetoothPermissions) },
                    ) {
                        Text("Find Paired Bluetooth Printers")
                    }
                    state.printerStatusMessage?.let { msg ->
                        Text(msg, style = MaterialTheme.typography.bodyMedium)
                    }
                    state.pairedPrinters.forEach { printer ->
                        OutlinedButton(
                            onClick = { viewModel.selectPrinter(printer) },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text("${printer.name} (${printer.address})")
                        }
                    }
                }
            }
        }

        // 3. Fiscal & Backend Settings (Owner/Manager)
        if (isPrivileged) {
            item {
                val cfg = state.merchantConfig
                val currentPattern = cfg?.fiscalPattern?.let {
                    runCatching { FiscalPattern.valueOf(it) }.getOrNull()
                } ?: FiscalPattern.PATTERN_A_VSCU
                val currentRounding = cfg?.taxRoundingMode?.let {
                    runCatching { TaxRoundingMode.valueOf(it) }.getOrNull()
                } ?: TaxRoundingMode.PER_LINE_HALF_UP

                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text("Fiscal & Backend Settings", style = MaterialTheme.typography.titleMedium)
                        OutlinedTextField(
                            value = state.backendUrlInput,
                            onValueChange = viewModel::updateBackendUrlInput,
                            label = { Text("Kipos Backend URL (Never *.kra.go.ke)") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth().trackManualInputFocus(),
                        )
                        OutlinedTextField(
                            value = state.deviceTokenInput,
                            onValueChange = viewModel::updateDeviceTokenInput,
                            label = { Text("Device Auth Token") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth().trackManualInputFocus(),
                        )
                        Button(onClick = viewModel::saveBackendConnection) {
                            Text("Save Backend Connection")
                        }

                        OutlinedTextField(
                            value = state.offlineWindowInput,
                            onValueChange = viewModel::updateOfflineWindowInput,
                            label = { Text("Max Offline Window (Hours)") },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth().trackManualInputFocus(),
                        )
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            FiscalPattern.entries.forEach { p ->
                                FilterChip(
                                    selected = currentPattern == p,
                                    onClick = { viewModel.updateFiscalSettings(p, currentRounding) },
                                    label = { Text(p.name) },
                                )
                            }
                        }
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            TaxRoundingMode.entries.forEach { m ->
                                FilterChip(
                                    selected = currentRounding == m,
                                    onClick = { viewModel.updateFiscalSettings(currentPattern, m) },
                                    label = { Text(m.name) },
                                )
                            }
                        }
                    }
                }
            }

            // 4. Cashier User Management
            item {
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text("Cashier & Staff Accounts", style = MaterialTheme.typography.titleMedium)
                        OutlinedTextField(
                            value = state.newUserFullName,
                            onValueChange = viewModel::updateNewUserFullName,
                            label = { Text("New Staff Full Name") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth().trackManualInputFocus(),
                        )
                        OutlinedTextField(
                            value = state.newUserPin,
                            onValueChange = viewModel::updateNewUserPin,
                            label = { Text("Initial PIN (4+ digits)") },
                            visualTransformation = PasswordVisualTransformation(),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth().trackManualInputFocus(),
                        )
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            UserRole.entries.forEach { role ->
                                FilterChip(
                                    selected = state.newUserRole == role,
                                    onClick = { viewModel.updateNewUserRole(role) },
                                    label = { Text(role.name) },
                                )
                            }
                        }
                        Button(onClick = viewModel::createUser) {
                            Text("Create Staff Account")
                        }

                        state.users.forEach { user ->
                            Card(modifier = Modifier.fillMaxWidth()) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(8.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text("${user.fullName} (${user.role})", fontWeight = FontWeight.SemiBold)
                                        Text(
                                            text = if (user.active) "Active" else "Inactive",
                                            style = MaterialTheme.typography.bodyMedium,
                                        )
                                    }
                                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                        TextButton(onClick = { resetPinTarget = user }) {
                                            Text("Reset PIN")
                                        }
                                        if (user.userId != currentUser.userId) {
                                            TextButton(onClick = { viewModel.toggleUserActive(user) }) {
                                                Text(if (user.active) "Disable" else "Enable")
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        // 5. Device Integrity & Clock Diagnostics
        item {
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
                        Text("Device Integrity & Clock Guard", style = MaterialTheme.typography.titleMedium)
                        OutlinedButton(
                            onClick = viewModel::runDiagnostics,
                            enabled = !state.isRunningDiagnostics,
                        ) {
                            Text(if (state.isRunningDiagnostics) "Checking..." else "Run Check")
                        }
                    }
                    state.primaryDevice?.let { dev ->
                        Text("Device ID: ${dev.deviceId}")
                        Text("Serial: ${dev.deviceSerial}")
                        Text("Last Receipt Seq: #${dev.lastReceiptSequence}")
                        Text("Chain Head: ${dev.lastChainHash.take(16)}...")
                        Text("Last Server Synced: ${dev.lastServerSyncedAt ?: "Never"}")
                        StatusBadge(
                            label = if (dev.clockTamperFlagged) "CLOCK TAMPER FLAGGED" else "Clock Integrity OK",
                            backgroundColor = if (dev.clockTamperFlagged) statusColors.deadLetterBg else statusColors.syncedBg,
                            contentColor = if (dev.clockTamperFlagged) statusColors.deadLetterFg else statusColors.syncedFg,
                        )
                    }
                    state.integrityResult?.let { res ->
                        Text("Integrity Status: ${res.status}")
                        res.detail?.let { d -> Text(d, style = MaterialTheme.typography.bodyMedium) }
                    }
                    state.clockEvaluation?.let { clk ->
                        Text("Sales Allowed: ${clk.isSaleAllowed} ${clk.salesBlockedReason ?: ""}")
                    }
                }
            }
        }
    }

    resetPinTarget?.let { target ->
        var newPin by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { resetPinTarget = null },
            title = { Text("Reset PIN for ${target.fullName}") },
            text = {
                OutlinedTextField(
                    value = newPin,
                    onValueChange = { newPin = it.filter { c -> c.isDigit() } },
                    label = { Text("New PIN (4+ digits)") },
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().trackManualInputFocus(),
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        viewModel.resetUserPin(target.userId, newPin)
                        resetPinTarget = null
                    },
                    enabled = newPin.length >= 4,
                ) {
                    Text("Save PIN")
                }
            },
            dismissButton = {
                TextButton(onClick = { resetPinTarget = null }) {
                    Text("Cancel")
                }
            },
        )
    }
}
