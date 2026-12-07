package com.kipos.app.ui.onboarding

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.kipos.app.BackendSettings
import com.kipos.app.BackendSettingsStore
import com.kipos.app.data.ClockIntegrityGuard
import com.kipos.app.data.dao.DeviceDao
import com.kipos.app.data.dao.UserDao
import com.kipos.app.data.entity.DeviceEntity
import com.kipos.app.data.entity.MerchantConfigEntity
import com.kipos.app.data.entity.UserEntity
import com.kipos.app.data.repository.AuthRepository
import com.kipos.app.data.repository.BootstrapRepository
import com.kipos.app.network.BackendApiClient
import com.kipos.app.printing.BluetoothPrinterInfo
import com.kipos.app.printing.BluetoothPrinterManager
import com.kipos.app.printing.PrinterDiscoveryResult
import com.kipos.app.printing.PrinterPaperWidth
import com.kipos.app.security.DeviceIntegrityChecker
import com.kipos.app.security.DeviceIntegrityResult
import com.kipos.shared.model.FiscalPattern
import com.kipos.shared.model.OnboardingStepStatus
import com.kipos.shared.model.TaxRoundingMode
import com.kipos.shared.model.UserRole
import com.kipos.shared.protocol.OnboardingStatusResponse
import com.kipos.shared.protocol.UpdateOnboardingStepRequest
import com.kipos.shared.time.ClockEvaluationResult
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID

data class OnboardingSettingsUiState(
    val merchantConfig: MerchantConfigEntity? = null,
    val primaryDevice: DeviceEntity? = null,
    val backendSettings: BackendSettings = BackendSettings(),
    val onboardingResponse: OnboardingStatusResponse? = null,
    val users: List<UserEntity> = emptyList(),
    val pairedPrinters: List<BluetoothPrinterInfo> = emptyList(),
    val printerStatusMessage: String? = null,
    val integrityResult: DeviceIntegrityResult? = null,
    val clockEvaluation: ClockEvaluationResult? = null,
    val backendUrlInput: String = "",
    val deviceTokenInput: String = "",
    val offlineWindowInput: String = "24",
    val newUserFullName: String = "",
    val newUserPin: String = "",
    val newUserRole: UserRole = UserRole.CASHIER,
    val isLoadingOnboarding: Boolean = false,
    val isRunningDiagnostics: Boolean = false,
    val feedbackMessage: String? = null,
    val errorMessage: String? = null,
)

class OnboardingSettingsViewModel(
    private val bootstrapRepository: BootstrapRepository,
    private val authRepository: AuthRepository,
    private val userDao: UserDao,
    private val deviceDao: DeviceDao,
    private val apiClient: BackendApiClient,
    private val backendSettingsStore: BackendSettingsStore,
    private val bluetoothPrinterManager: BluetoothPrinterManager,
    private val deviceIntegrityChecker: DeviceIntegrityChecker,
    private val clockIntegrityGuard: ClockIntegrityGuard,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : ViewModel() {

    private val _uiState = MutableStateFlow(
        OnboardingSettingsUiState(
            backendSettings = backendSettingsStore.current,
            backendUrlInput = backendSettingsStore.current.baseUrl,
            deviceTokenInput = backendSettingsStore.current.deviceToken,
        ),
    )
    val uiState: StateFlow<OnboardingSettingsUiState> = _uiState.asStateFlow()

    init {
        viewModelScope.launch {
            bootstrapRepository.observeMerchantConfig().collect { cfg ->
                _uiState.update { state ->
                    state.copy(
                        merchantConfig = cfg,
                        offlineWindowInput = cfg?.maxOfflineWindowHours?.toString() ?: state.offlineWindowInput,
                    )
                }
            }
        }
        viewModelScope.launch {
            bootstrapRepository.observePrimaryDevice().collect { dev ->
                _uiState.update { it.copy(primaryDevice = dev) }
            }
        }
        viewModelScope.launch {
            backendSettingsStore.settings.collect { settings ->
                _uiState.update { it.copy(backendSettings = settings) }
            }
        }
        refreshUsers()
    }

    fun refreshUsers() {
        viewModelScope.launch {
            val all = withContext(ioDispatcher) { userDao.getAllUsers() }
            _uiState.update { it.copy(users = all) }
        }
    }

    fun loadOnboardingChecklist() {
        val merchantId = _uiState.value.merchantConfig?.merchantId ?: return
        _uiState.update { it.copy(isLoadingOnboarding = true, errorMessage = null) }
        viewModelScope.launch {
            try {
                val res = withContext(ioDispatcher) {
                    val status = apiClient.getOnboardingStatus(merchantId)
                    bootstrapRepository.updateOnboardingStatus(status.overallStatus)
                    status
                }
                _uiState.update {
                    it.copy(
                        onboardingResponse = res,
                        isLoadingOnboarding = false,
                        feedbackMessage = "Loaded KRA onboarding checklist (${res.overallStatus})",
                    )
                }
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(
                        isLoadingOnboarding = false,
                        errorMessage = "Could not load onboarding checklist: ${e.message}",
                    )
                }
            }
        }
    }

    fun updateOnboardingStep(
        stepKey: String,
        status: OnboardingStepStatus,
        notes: String? = null,
    ) {
        val merchantId = _uiState.value.merchantConfig?.merchantId ?: return
        _uiState.update { it.copy(isLoadingOnboarding = true, errorMessage = null) }
        viewModelScope.launch {
            try {
                val res = withContext(ioDispatcher) {
                    val updated = apiClient.updateOnboardingStep(
                        merchantId = merchantId,
                        request = UpdateOnboardingStepRequest(
                            stepKey = stepKey,
                            status = status,
                            notes = notes,
                        ),
                    )
                    bootstrapRepository.updateOnboardingStatus(updated.overallStatus)
                    updated
                }
                _uiState.update {
                    it.copy(
                        onboardingResponse = res,
                        isLoadingOnboarding = false,
                        feedbackMessage = "Updated '$stepKey' -> $status",
                    )
                }
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(
                        isLoadingOnboarding = false,
                        errorMessage = "Onboarding update failed: ${e.message}",
                    )
                }
            }
        }
    }

    fun updateBackendUrlInput(url: String) =
        _uiState.update { it.copy(backendUrlInput = url, errorMessage = null) }

    fun updateDeviceTokenInput(token: String) =
        _uiState.update { it.copy(deviceTokenInput = token, errorMessage = null) }

    fun updateOfflineWindowInput(hours: String) =
        _uiState.update { it.copy(offlineWindowInput = hours.filter { c -> c.isDigit() }, errorMessage = null) }

    fun saveBackendConnection() {
        val state = _uiState.value
        try {
            backendSettingsStore.updateBackendConnection(
                baseUrl = state.backendUrlInput,
                deviceToken = state.deviceTokenInput,
            )
            _uiState.update { it.copy(feedbackMessage = "Backend connection saved", errorMessage = null) }
        } catch (e: Exception) {
            _uiState.update { it.copy(errorMessage = e.message ?: "Invalid backend settings") }
        }
    }

    fun updateFiscalSettings(
        fiscalPattern: FiscalPattern,
        taxRoundingMode: TaxRoundingMode,
    ) {
        val hours = _uiState.value.offlineWindowInput.toIntOrNull()
        if (hours == null || hours <= 0) {
            _uiState.update { it.copy(errorMessage = "Max offline window hours must be > 0") }
            return
        }
        viewModelScope.launch {
            try {
                withContext(ioDispatcher) {
                    bootstrapRepository.updateFiscalSettings(
                        fiscalPattern = fiscalPattern,
                        maxOfflineWindowHours = hours,
                        taxRoundingMode = taxRoundingMode,
                    )
                }
                _uiState.update { it.copy(feedbackMessage = "Fiscal settings updated", errorMessage = null) }
            } catch (e: Exception) {
                _uiState.update { it.copy(errorMessage = e.message ?: "Failed to save fiscal settings") }
            }
        }
    }

    fun updateNewUserFullName(name: String) =
        _uiState.update { it.copy(newUserFullName = name, errorMessage = null) }

    fun updateNewUserPin(pin: String) =
        _uiState.update { it.copy(newUserPin = pin.filter { c -> c.isDigit() }, errorMessage = null) }

    fun updateNewUserRole(role: UserRole) =
        _uiState.update { it.copy(newUserRole = role, errorMessage = null) }

    fun createUser() {
        val state = _uiState.value
        val cfg = state.merchantConfig
        if (cfg == null) {
            _uiState.update { it.copy(errorMessage = "Device not initialized") }
            return
        }
        if (state.newUserFullName.isBlank()) {
            _uiState.update { it.copy(errorMessage = "User full name is required") }
            return
        }
        if (state.newUserPin.length < 4) {
            _uiState.update { it.copy(errorMessage = "PIN must be at least 4 digits") }
            return
        }

        viewModelScope.launch {
            try {
                withContext(ioDispatcher) {
                    authRepository.createUser(
                        merchantId = cfg.merchantId,
                        branchId = cfg.branchId,
                        fullName = state.newUserFullName,
                        pin = state.newUserPin,
                        role = state.newUserRole,
                    )
                }
                refreshUsers()
                _uiState.update {
                    it.copy(
                        newUserFullName = "",
                        newUserPin = "",
                        feedbackMessage = "Created user '${state.newUserFullName.trim()}'",
                        errorMessage = null,
                    )
                }
            } catch (e: Exception) {
                _uiState.update { it.copy(errorMessage = e.message ?: "Failed to create user") }
            }
        }
    }

    fun toggleUserActive(user: UserEntity) {
        viewModelScope.launch {
            try {
                withContext(ioDispatcher) {
                    authRepository.setUserActive(user.userId, !user.active)
                }
                refreshUsers()
            } catch (e: Exception) {
                _uiState.update { it.copy(errorMessage = e.message ?: "Failed to update user") }
            }
        }
    }

    fun resetUserPin(userId: String, newPin: String) {
        viewModelScope.launch {
            try {
                withContext(ioDispatcher) {
                    authRepository.resetUserPin(userId, newPin)
                }
                _uiState.update { it.copy(feedbackMessage = "User PIN reset", errorMessage = null) }
            } catch (e: Exception) {
                _uiState.update { it.copy(errorMessage = e.message ?: "Failed to reset PIN") }
            }
        }
    }

    fun discoverPrinters(
        context: Context,
        onRequestBluetoothPermissions: (List<String>, () -> Unit) -> Unit,
    ) {
        when (val result = bluetoothPrinterManager.listPairedPrinters(context)) {
            is PrinterDiscoveryResult.Success -> {
                _uiState.update {
                    it.copy(
                        pairedPrinters = result.printers,
                        printerStatusMessage = if (result.printers.isEmpty()) {
                            "No paired Bluetooth printers found. Pair in Android Bluetooth settings first."
                        } else {
                            "Found ${result.printers.size} paired printer(s)"
                        },
                    )
                }
            }
            is PrinterDiscoveryResult.MissingPermissions -> {
                onRequestBluetoothPermissions(result.permissions) {
                    discoverPrinters(context, onRequestBluetoothPermissions)
                }
            }
            PrinterDiscoveryResult.BluetoothDisabled -> {
                _uiState.update { it.copy(printerStatusMessage = "Bluetooth is turned off") }
            }
            PrinterDiscoveryResult.BluetoothUnsupported -> {
                _uiState.update { it.copy(printerStatusMessage = "Bluetooth unsupported on this device") }
            }
        }
    }

    fun selectPrinter(printer: BluetoothPrinterInfo) {
        backendSettingsStore.updateSelectedPrinter(printer.address, printer.name)
        _uiState.update { it.copy(printerStatusMessage = "Selected ${printer.name} (${printer.address})") }
    }

    fun selectPaperWidth(width: PrinterPaperWidth) {
        backendSettingsStore.updatePaperWidth(width)
    }

    fun runDiagnostics() {
        val device = _uiState.value.primaryDevice ?: return
        _uiState.update { it.copy(isRunningDiagnostics = true, errorMessage = null) }
        viewModelScope.launch {
            try {
                val (integrity, clockEval) = withContext(ioDispatcher) {
                    val intRes = deviceIntegrityChecker.checkIntegrity(UUID.randomUUID().toString())
                    deviceDao.updatePlayIntegrityStatus(device.deviceId, intRes.status.name)
                    val clk = clockIntegrityGuard.evaluateForSale(device.deviceId)
                    intRes to clk
                }
                _uiState.update {
                    it.copy(
                        integrityResult = integrity,
                        clockEvaluation = clockEval,
                        isRunningDiagnostics = false,
                        feedbackMessage = "Diagnostics refreshed",
                    )
                }
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(
                        isRunningDiagnostics = false,
                        errorMessage = "Diagnostics failed: ${e.message}",
                    )
                }
            }
        }
    }
}
