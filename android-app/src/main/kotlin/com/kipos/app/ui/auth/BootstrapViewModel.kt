package com.kipos.app.ui.auth

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.kipos.app.BackendSettings
import com.kipos.app.BackendSettingsStore
import com.kipos.app.BuildConfig
import com.kipos.app.data.DevSampleDataSeeder
import com.kipos.app.data.repository.BootstrapParams
import com.kipos.app.data.repository.BootstrapRepository
import com.kipos.app.security.CertificatePinningConfig
import com.kipos.shared.model.FiscalPattern
import com.kipos.shared.model.MoneyAndQuantity
import com.kipos.shared.model.TaxRoundingMode
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID

data class BootstrapUiState(
    val merchantId: String = "",
    val branchId: String = "00",
    val kraPin: String = "",
    val businessName: String = "",
    val branchName: String = "Main Branch",
    val deviceSerial: String = "POS-001",
    val deviceId: String = "",
    val ownerFullName: String = "",
    val ownerPin: String = "",
    val confirmPin: String = "",
    val fiscalPattern: FiscalPattern = FiscalPattern.PATTERN_A_VSCU,
    val maxOfflineWindowHours: String = "24",
    val taxRoundingMode: TaxRoundingMode = TaxRoundingMode.PER_LINE_HALF_UP,
    val backendBaseUrl: String = BackendSettings.DEFAULT_BACKEND_URL,
    val deviceToken: String = "",
    val isSubmitting: Boolean = false,
    val errorMessage: String? = null,
    val isCompleted: Boolean = false,
)

class BootstrapViewModel(
    private val bootstrapRepository: BootstrapRepository,
    private val backendSettingsStore: BackendSettingsStore,
    private val devSampleDataSeeder: DevSampleDataSeeder? = null,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : ViewModel() {

    private val _uiState = MutableStateFlow(
        if (BuildConfig.DEBUG) {
            val storedUrl = backendSettingsStore.current.baseUrl
            BootstrapUiState(
                merchantId = "merchant-demo-001",
                branchId = "00",
                kraPin = "P051234567X",
                businessName = "Mama Mboga Kiosk Ltd",
                branchName = "Main Kiosk",
                deviceSerial = "POS-DEMO-001",
                deviceId = "device-demo-001",
                ownerFullName = "Kiosk Owner",
                ownerPin = "1234",
                confirmPin = "1234",
                backendBaseUrl = if (storedUrl == BackendSettings.DEFAULT_BACKEND_URL) {
                    "http://10.0.2.2:8080"
                } else {
                    storedUrl
                },
                deviceToken = backendSettingsStore.current.deviceToken.ifBlank { "kipos-dev-token-001" },
            )
        } else {
            BootstrapUiState(
                backendBaseUrl = backendSettingsStore.current.baseUrl,
                deviceToken = backendSettingsStore.current.deviceToken,
            )
        },
    )
    val uiState: StateFlow<BootstrapUiState> = _uiState.asStateFlow()

    fun updateMerchantId(value: String) = _uiState.update { it.copy(merchantId = value, errorMessage = null) }
    fun updateBranchId(value: String) = _uiState.update { it.copy(branchId = value, errorMessage = null) }
    fun updateKraPin(value: String) = _uiState.update { it.copy(kraPin = value.uppercase(), errorMessage = null) }
    fun updateBusinessName(value: String) = _uiState.update { it.copy(businessName = value, errorMessage = null) }
    fun updateBranchName(value: String) = _uiState.update { it.copy(branchName = value, errorMessage = null) }
    fun updateDeviceSerial(value: String) = _uiState.update { it.copy(deviceSerial = value, errorMessage = null) }
    fun updateDeviceId(value: String) = _uiState.update { it.copy(deviceId = value, errorMessage = null) }
    fun updateOwnerFullName(value: String) = _uiState.update { it.copy(ownerFullName = value, errorMessage = null) }
    fun updateOwnerPin(value: String) = _uiState.update {
        it.copy(ownerPin = value.filter { ch -> ch.isDigit() }, errorMessage = null)
    }

    fun updateConfirmPin(value: String) = _uiState.update {
        it.copy(confirmPin = value.filter { ch -> ch.isDigit() }, errorMessage = null)
    }

    fun updateFiscalPattern(pattern: FiscalPattern) =
        _uiState.update { it.copy(fiscalPattern = pattern, errorMessage = null) }

    fun updateMaxOfflineWindowHours(value: String) =
        _uiState.update { it.copy(maxOfflineWindowHours = value.filter { ch -> ch.isDigit() }, errorMessage = null) }

    fun updateTaxRoundingMode(mode: TaxRoundingMode) =
        _uiState.update { it.copy(taxRoundingMode = mode, errorMessage = null) }

    fun updateBackendBaseUrl(value: String) =
        _uiState.update { it.copy(backendBaseUrl = value, errorMessage = null) }

    fun updateDeviceToken(value: String) =
        _uiState.update { it.copy(deviceToken = value, errorMessage = null) }

    fun submit(onSuccess: () -> Unit = {}) {
        val state = _uiState.value
        val validationError = validate(state)
        if (validationError != null) {
            _uiState.update { it.copy(errorMessage = validationError) }
            return
        }

        val offlineHours = state.maxOfflineWindowHours.toInt()
        _uiState.update { it.copy(isSubmitting = true, errorMessage = null) }

        viewModelScope.launch {
            try {
                withContext(ioDispatcher) {
                    backendSettingsStore.updateBackendConnection(
                        baseUrl = state.backendBaseUrl.trim(),
                        deviceToken = state.deviceToken.trim(),
                    )
                    val result = bootstrapRepository.bootstrap(
                        BootstrapParams(
                            merchantId = state.merchantId.trim(),
                            branchId = state.branchId.trim(),
                            kraPin = state.kraPin.trim().uppercase(),
                            businessName = state.businessName.trim(),
                            branchName = state.branchName.trim(),
                            deviceId = state.deviceId.trim().ifEmpty { UUID.randomUUID().toString() },
                            deviceSerial = state.deviceSerial.trim(),
                            ownerFullName = state.ownerFullName.trim(),
                            ownerPin = state.ownerPin,
                            fiscalPattern = state.fiscalPattern,
                            maxOfflineWindowHours = offlineHours,
                            taxRoundingMode = state.taxRoundingMode,
                        ),
                    )
                    if (BuildConfig.DEBUG) {
                        devSampleDataSeeder?.seedIfEmpty(result.ownerUser.userId)
                    }
                }
                _uiState.update { it.copy(isSubmitting = false, isCompleted = true) }
                onSuccess()
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(
                        isSubmitting = false,
                        errorMessage = e.message ?: "Failed to initialize POS device",
                    )
                }
            }
        }
    }

    private fun validate(state: BootstrapUiState): String? {
        if (state.merchantId.isBlank()) return "Merchant ID is required"
        if (state.branchId.isBlank()) return "Branch ID is required"
        if (!MoneyAndQuantity.isValidKraPin(state.kraPin)) {
            return "Invalid KRA PIN format (expected e.g. P051234567A)"
        }
        if (state.businessName.isBlank()) return "Business name is required"
        if (state.branchName.isBlank()) return "Branch name is required"
        if (state.deviceSerial.isBlank()) return "Device serial is required"
        if (state.ownerFullName.isBlank()) return "Owner full name is required"
        if (state.ownerPin.length < 4) return "Owner PIN must be at least 4 digits"
        if (state.ownerPin != state.confirmPin) return "PINs do not match"
        val hours = state.maxOfflineWindowHours.toIntOrNull()
        if (hours == null || hours <= 0) return "Offline window hours must be > 0"
        if (state.backendBaseUrl.isBlank()) return "Backend URL is required"
        val urlErr = runCatching {
            CertificatePinningConfig.validateHostForPinning(state.backendBaseUrl)
        }.exceptionOrNull()
        if (urlErr != null) return urlErr.message ?: "Invalid backend URL"
        return null
    }
}
