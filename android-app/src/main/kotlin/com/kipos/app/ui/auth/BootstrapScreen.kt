package com.kipos.app.ui.auth

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.kipos.app.ui.components.trackManualInputFocus
import com.kipos.shared.model.FiscalPattern
import com.kipos.shared.model.TaxRoundingMode

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun BootstrapScreen(
    viewModel: BootstrapViewModel,
    onBootstrapped: () -> Unit,
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()

    Scaffold { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = "Kipos POS Initial Setup",
                style = MaterialTheme.typography.headlineSmall,
            )
            Text(
                text = "Configure your merchant KRA eTIMS profile, device identity, backend URL, and Owner PIN before processing sales.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        text = "Merchant & Branch",
                        style = MaterialTheme.typography.titleMedium,
                    )
                    OutlinedTextField(
                        value = state.businessName,
                        onValueChange = viewModel::updateBusinessName,
                        label = { Text("Business Name") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth().trackManualInputFocus(),
                    )
                    OutlinedTextField(
                        value = state.kraPin,
                        onValueChange = viewModel::updateKraPin,
                        label = { Text("KRA PIN (e.g. P051234567A)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth().trackManualInputFocus(),
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutlinedTextField(
                            value = state.merchantId,
                            onValueChange = viewModel::updateMerchantId,
                            label = { Text("Merchant ID") },
                            singleLine = true,
                            modifier = Modifier.weight(1f).trackManualInputFocus(),
                        )
                        OutlinedTextField(
                            value = state.branchId,
                            onValueChange = viewModel::updateBranchId,
                            label = { Text("Branch ID") },
                            singleLine = true,
                            modifier = Modifier.weight(0.6f).trackManualInputFocus(),
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutlinedTextField(
                            value = state.branchName,
                            onValueChange = viewModel::updateBranchName,
                            label = { Text("Branch Name") },
                            singleLine = true,
                            modifier = Modifier.weight(1f).trackManualInputFocus(),
                        )
                        OutlinedTextField(
                            value = state.deviceSerial,
                            onValueChange = viewModel::updateDeviceSerial,
                            label = { Text("Device Serial") },
                            singleLine = true,
                            modifier = Modifier.weight(1f).trackManualInputFocus(),
                        )
                    }
                    OutlinedTextField(
                        value = state.deviceId,
                        onValueChange = viewModel::updateDeviceId,
                        label = { Text("Device ID (optional; auto-generated if blank)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth().trackManualInputFocus(),
                    )
                }
            }

            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        text = "Fiscal Mode & Backend Connection",
                        style = MaterialTheme.typography.titleMedium,
                    )
                    Text(
                        text = "Fiscal Pattern",
                        style = MaterialTheme.typography.labelMedium,
                    )
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(
                            selected = state.fiscalPattern == FiscalPattern.PATTERN_A_VSCU,
                            onClick = { viewModel.updateFiscalPattern(FiscalPattern.PATTERN_A_VSCU) },
                            label = { Text("Pattern A (Offline Queue + VSCU)") },
                        )
                        FilterChip(
                            selected = state.fiscalPattern == FiscalPattern.PATTERN_B_OSCU,
                            onClick = { viewModel.updateFiscalPattern(FiscalPattern.PATTERN_B_OSCU) },
                            label = { Text("Pattern B (Online OSCU)") },
                        )
                    }
                    Text(
                        text = "Tax Rounding Mode",
                        style = MaterialTheme.typography.labelMedium,
                    )
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(
                            selected = state.taxRoundingMode == TaxRoundingMode.PER_LINE_HALF_UP,
                            onClick = { viewModel.updateTaxRoundingMode(TaxRoundingMode.PER_LINE_HALF_UP) },
                            label = { Text("Per-Line Half-Up") },
                        )
                        FilterChip(
                            selected = state.taxRoundingMode == TaxRoundingMode.PER_INVOICE_HALF_UP,
                            onClick = { viewModel.updateTaxRoundingMode(TaxRoundingMode.PER_INVOICE_HALF_UP) },
                            label = { Text("Per-Invoice Half-Up") },
                        )
                    }
                    OutlinedTextField(
                        value = state.maxOfflineWindowHours,
                        onValueChange = viewModel::updateMaxOfflineWindowHours,
                        label = { Text("Max Offline Window (Hours)") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth().trackManualInputFocus(),
                    )
                    OutlinedTextField(
                        value = state.backendBaseUrl,
                        onValueChange = viewModel::updateBackendBaseUrl,
                        label = { Text("Kipos Backend URL (Never *.kra.go.ke)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth().trackManualInputFocus(),
                    )
                    OutlinedTextField(
                        value = state.deviceToken,
                        onValueChange = viewModel::updateDeviceToken,
                        label = { Text("Device Auth Token (Bearer)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth().trackManualInputFocus(),
                    )
                }
            }

            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        text = "Initial Owner Account",
                        style = MaterialTheme.typography.titleMedium,
                    )
                    OutlinedTextField(
                        value = state.ownerFullName,
                        onValueChange = viewModel::updateOwnerFullName,
                        label = { Text("Owner Full Name") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth().trackManualInputFocus(),
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutlinedTextField(
                            value = state.ownerPin,
                            onValueChange = viewModel::updateOwnerPin,
                            label = { Text("Owner PIN (4+ digits)") },
                            visualTransformation = PasswordVisualTransformation(),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                            singleLine = true,
                            modifier = Modifier.weight(1f).trackManualInputFocus(),
                        )
                        OutlinedTextField(
                            value = state.confirmPin,
                            onValueChange = viewModel::updateConfirmPin,
                            label = { Text("Confirm PIN") },
                            visualTransformation = PasswordVisualTransformation(),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                            singleLine = true,
                            modifier = Modifier.weight(1f).trackManualInputFocus(),
                        )
                    }
                }
            }

            state.errorMessage?.let { err ->
                Text(
                    text = err,
                    color = MaterialTheme.colorScheme.error,
                    fontWeight = FontWeight.SemiBold,
                )
            }

            Button(
                onClick = { viewModel.submit(onBootstrapped) },
                enabled = !state.isSubmitting,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(52.dp),
            ) {
                if (state.isSubmitting) {
                    CircularProgressIndicator()
                } else {
                    Text("Complete Setup & Continue")
                }
            }

            Spacer(modifier = Modifier.height(16.dp))
        }
    }
}
