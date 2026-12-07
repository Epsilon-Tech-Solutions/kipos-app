package com.kipos.app

import android.app.Application
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import androidx.annotation.VisibleForTesting
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import com.kipos.app.data.ClockIntegrityGuard
import com.kipos.app.data.KiposDatabase
import com.kipos.app.data.KiposDatabaseFactory
import com.kipos.app.data.repository.AuthRepository
import com.kipos.app.data.repository.BootstrapRepository
import com.kipos.app.data.repository.CatalogRepository
import com.kipos.app.data.repository.InventoryRepository
import com.kipos.app.data.repository.SaleRepository
import com.kipos.app.network.BackendApiClient
import com.kipos.app.network.BackendApiConfig
import com.kipos.app.network.OkHttpBackendApiClient
import com.kipos.app.printing.BluetoothPrinterManager
import com.kipos.app.printing.DigitalReceiptSharer
import com.kipos.app.printing.EscPosReceiptBuilder
import com.kipos.app.printing.PrinterPaperWidth
import com.kipos.app.security.CertificatePinningConfig
import com.kipos.app.security.DeviceIntegrityChecker
import com.kipos.app.security.KeystoreKeyManager
import com.kipos.app.security.PinLockoutTracker
import com.kipos.app.security.PlayIntegrityDeviceIntegrityChecker
import com.kipos.app.sync.SyncManager
import com.kipos.app.sync.SyncManagerProvider
import com.kipos.app.sync.SyncScheduler
import com.kipos.app.telemetry.TelemetryReporter
import com.kipos.shared.hash.HmacSigner
import com.kipos.shared.protocol.CodeListsResponse
import com.kipos.shared.protocol.HealthResponse
import com.kipos.shared.protocol.MpesaReconcileRequest
import com.kipos.shared.protocol.MpesaReconcileResponse
import com.kipos.shared.protocol.MpesaStkPushRequest
import com.kipos.shared.protocol.MpesaStkPushResponse
import com.kipos.shared.protocol.OnboardingStatusResponse
import com.kipos.shared.protocol.RegisterItemRequest
import com.kipos.shared.protocol.RegisterItemResponse
import com.kipos.shared.protocol.ServerTimeResponse
import com.kipos.shared.protocol.SyncSalesBatchRequest
import com.kipos.shared.protocol.SyncSalesBatchResponse
import com.kipos.shared.protocol.SyncStockMovementsRequest
import com.kipos.shared.protocol.SyncStockMovementsResponse
import com.kipos.shared.protocol.TelemetryBatchRequest
import com.kipos.shared.protocol.TelemetryBatchResponse
import com.kipos.shared.protocol.UpdateOnboardingStepRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

data class BackendSettings(
    val baseUrl: String = DEFAULT_BACKEND_URL,
    val deviceToken: String = "",
    val pinnedSha256s: List<String> = emptyList(),
    val selectedPrinterAddress: String? = null,
    val selectedPrinterName: String? = null,
    val paperWidth: PrinterPaperWidth = PrinterPaperWidth.MM_58,
) {
    companion object {
        const val DEFAULT_BACKEND_URL = "https://api.kipos.local"
    }
}

/**
 * Persists non-secret backend URL, device token, TLS pin list, and printer preference.
 * Enforces [CertificatePinningConfig.validateHostForPinning] so KRA hosts are never accepted.
 */
class BackendSettingsStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val _settings = MutableStateFlow(loadFromPrefs())
    val settings: StateFlow<BackendSettings> = _settings.asStateFlow()

    val current: BackendSettings
        get() = _settings.value

    fun updateBackendConnection(
        baseUrl: String,
        deviceToken: String,
        pinnedSha256s: List<String> = _settings.value.pinnedSha256s,
    ) {
        val trimmedUrl = baseUrl.trim().trimEnd('/')
        require(trimmedUrl.isNotEmpty()) { "Backend URL must not be blank" }
        CertificatePinningConfig.validateHostForPinning(trimmedUrl)
        val cleanPins = pinnedSha256s.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (cleanPins.isNotEmpty()) {
            CertificatePinningConfig.buildCertificatePinner(
                backendHostOrUrl = trimmedUrl,
                pins = cleanPins,
                requireBackupPin = true,
            )
        }

        prefs.edit()
            .putString(KEY_BASE_URL, trimmedUrl)
            .putString(KEY_DEVICE_TOKEN, deviceToken.trim())
            .putString(KEY_PINNED_SHA256S, cleanPins.joinToString(","))
            .apply()

        _settings.value = _settings.value.copy(
            baseUrl = trimmedUrl,
            deviceToken = deviceToken.trim(),
            pinnedSha256s = cleanPins,
        )
    }

    fun updateSelectedPrinter(address: String?, name: String?) {
        prefs.edit()
            .putString(KEY_PRINTER_ADDRESS, address)
            .putString(KEY_PRINTER_NAME, name)
            .apply()
        _settings.value = _settings.value.copy(
            selectedPrinterAddress = address,
            selectedPrinterName = name,
        )
    }

    fun updatePaperWidth(paperWidth: PrinterPaperWidth) {
        prefs.edit()
            .putString(KEY_PAPER_WIDTH, paperWidth.name)
            .apply()
        _settings.value = _settings.value.copy(paperWidth = paperWidth)
    }

    private fun loadFromPrefs(): BackendSettings {
        val url = prefs.getString(KEY_BASE_URL, null)?.takeIf { it.isNotBlank() }
            ?: BackendSettings.DEFAULT_BACKEND_URL
        val token = prefs.getString(KEY_DEVICE_TOKEN, "").orEmpty()
        val pinsRaw = prefs.getString(KEY_PINNED_SHA256S, "").orEmpty()
        val pins = pinsRaw.split(',').map { it.trim() }.filter { it.isNotEmpty() }
        val printerAddr = prefs.getString(KEY_PRINTER_ADDRESS, null)
        val printerName = prefs.getString(KEY_PRINTER_NAME, null)
        val paperWidth = prefs.getString(KEY_PAPER_WIDTH, null)
            ?.let { runCatching { PrinterPaperWidth.valueOf(it) }.getOrNull() }
            ?: PrinterPaperWidth.MM_58

        return BackendSettings(
            baseUrl = url,
            deviceToken = token,
            pinnedSha256s = pins,
            selectedPrinterAddress = printerAddr,
            selectedPrinterName = printerName,
            paperWidth = paperWidth,
        )
    }

    companion object {
        private const val PREFS_NAME = "kipos_backend_settings"
        private const val KEY_BASE_URL = "backend_base_url"
        private const val KEY_DEVICE_TOKEN = "device_token"
        private const val KEY_PINNED_SHA256S = "pinned_sha256s"
        private const val KEY_PRINTER_ADDRESS = "printer_address"
        private const val KEY_PRINTER_NAME = "printer_name"
        private const val KEY_PAPER_WIDTH = "paper_width"
    }
}

/**
 * Delegating [BackendApiClient] that rebuilds its [OkHttpBackendApiClient] whenever
 * [BackendSettingsStore] updates the backend URL or certificate pins.
 */
class DynamicBackendApiClient(
    private val settingsStore: BackendSettingsStore,
) : BackendApiClient {

    private val lock = Any()
    private var cachedKey: Pair<String, List<String>>? = null
    private var cachedClient: OkHttpBackendApiClient? = null

    private fun delegate(): OkHttpBackendApiClient = synchronized(lock) {
        val current = settingsStore.current
        val key = current.baseUrl to current.pinnedSha256s
        val existing = cachedClient
        if (existing != null && cachedKey == key) {
            return@synchronized existing
        }
        val created = OkHttpBackendApiClient(
            config = BackendApiConfig(
                baseUrl = current.baseUrl,
                deviceTokenProvider = { settingsStore.current.deviceToken },
                pinnedSha256s = current.pinnedSha256s,
                requireBackupPin = current.pinnedSha256s.isNotEmpty(),
            ),
        )
        cachedKey = key
        cachedClient = created
        created
    }

    override suspend fun health(): HealthResponse = delegate().health()

    override suspend fun serverTime(): ServerTimeResponse = delegate().serverTime()

    override suspend fun fetchCodeLists(group: String?, refresh: Boolean): CodeListsResponse =
        delegate().fetchCodeLists(group, refresh)

    override suspend fun syncSales(request: SyncSalesBatchRequest): SyncSalesBatchResponse =
        delegate().syncSales(request)

    override suspend fun syncStockMovements(request: SyncStockMovementsRequest): SyncStockMovementsResponse =
        delegate().syncStockMovements(request)

    override suspend fun registerItem(request: RegisterItemRequest): RegisterItemResponse =
        delegate().registerItem(request)

    override suspend fun initiateMpesaStkPush(request: MpesaStkPushRequest): MpesaStkPushResponse =
        delegate().initiateMpesaStkPush(request)

    override suspend fun reconcileMpesa(request: MpesaReconcileRequest): MpesaReconcileResponse =
        delegate().reconcileMpesa(request)

    override suspend fun getOnboardingStatus(merchantId: String): OnboardingStatusResponse =
        delegate().getOnboardingStatus(merchantId)

    override suspend fun updateOnboardingStep(
        merchantId: String,
        request: UpdateOnboardingStepRequest,
    ): OnboardingStatusResponse = delegate().updateOnboardingStep(merchantId, request)

    override suspend fun uploadTelemetry(request: TelemetryBatchRequest): TelemetryBatchResponse =
        delegate().uploadTelemetry(request)
}

interface AppContainer {
    val db: KiposDatabase
    val hmacSigner: HmacSigner
    val clockIntegrityGuard: ClockIntegrityGuard
    val pinLockoutTracker: PinLockoutTracker
    val bootstrapRepository: BootstrapRepository
    val authRepository: AuthRepository
    val catalogRepository: CatalogRepository
    val inventoryRepository: InventoryRepository
    val saleRepository: SaleRepository
    val backendSettingsStore: BackendSettingsStore
    val apiClient: BackendApiClient
    val telemetryReporter: TelemetryReporter
    val syncManager: SyncManager
    val bluetoothPrinterManager: BluetoothPrinterManager
    val digitalReceiptSharer: DigitalReceiptSharer
    val deviceIntegrityChecker: DeviceIntegrityChecker
    val isOnlineConnected: () -> Boolean

    fun receiptBuilder(paperWidth: PrinterPaperWidth = backendSettingsStore.current.paperWidth): EscPosReceiptBuilder =
        EscPosReceiptBuilder(paperWidth)
}

class DefaultAppContainer(
    context: Context,
    observeScope: CoroutineScope,
    override val db: KiposDatabase,
    override val hmacSigner: HmacSigner,
    override val apiClient: BackendApiClient,
    override val deviceIntegrityChecker: DeviceIntegrityChecker,
    override val backendSettingsStore: BackendSettingsStore = BackendSettingsStore(context),
    override val isOnlineConnected: () -> Boolean = { checkNetworkConnected(context) },
) : AppContainer {
    override val clockIntegrityGuard = ClockIntegrityGuard(
        deviceDao = db.deviceDao(),
        merchantConfigDao = db.merchantConfigDao(),
        telemetryDao = db.telemetryDao(),
    )
    override val pinLockoutTracker = PinLockoutTracker()
    override val bootstrapRepository = BootstrapRepository(db)
    override val authRepository = AuthRepository(
        userDao = db.userDao(),
        lockoutTracker = pinLockoutTracker,
    )
    override val catalogRepository = CatalogRepository(db)
    override val inventoryRepository = InventoryRepository(
        stockMovementDao = db.stockMovementDao(),
        itemDao = db.itemDao(),
    )
    override val saleRepository = SaleRepository(
        db = db,
        hmacSigner = hmacSigner,
        clockIntegrityGuard = clockIntegrityGuard,
    )
    override val telemetryReporter = TelemetryReporter(
        telemetryDao = db.telemetryDao(),
        backendApiClient = apiClient,
    )
    override val syncManager = SyncManager(
        db = db,
        apiClient = apiClient,
        hmacSigner = hmacSigner,
        clockIntegrityGuard = clockIntegrityGuard,
        telemetryReporter = telemetryReporter,
        observeScope = observeScope,
    )
    override val bluetoothPrinterManager = BluetoothPrinterManager()
    override val digitalReceiptSharer = DigitalReceiptSharer()
}

private fun checkNetworkConnected(context: Context): Boolean {
    val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        ?: return false
    val network = cm.activeNetwork ?: return false
    val caps = cm.getNetworkCapabilities(network) ?: return false
    return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
}

class KiposApplication : Application(), SyncManagerProvider {

    private val applicationScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    val appContainer: AppContainer by lazy {
        overrideContainer ?: buildProductionContainer()
    }

    private val foregroundLifecycleObserver = object : DefaultLifecycleObserver {
        override fun onStart(owner: LifecycleOwner) {
            applicationScope.launch(Dispatchers.IO) {
                runCatching {
                    if (appContainer.bootstrapRepository.isBootstrapped()) {
                        appContainer.syncManager.syncAll()
                    }
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        if (!isRobolectricEnvironment()) {
            applicationScope.launch(Dispatchers.IO) {
                runCatching {
                    appContainer.syncManager.recoverCrashInFlightState()
                }
            }
            runCatching {
                SyncScheduler.schedulePeriodicSync(this)
            }
            runCatching {
                ProcessLifecycleOwner.get().lifecycle.addObserver(foregroundLifecycleObserver)
            }
        }
    }

    override fun provideSyncManager(): SyncManager = appContainer.syncManager

    private fun buildProductionContainer(): AppContainer {
        val keyManager = KeystoreKeyManager(this)
        val database = KiposDatabaseFactory.createEncryptedDatabase(
            context = this,
            masterKeyProvider = keyManager,
        )
        val settingsStore = BackendSettingsStore(this)
        val apiClient = DynamicBackendApiClient(settingsStore)
        val integrityChecker = PlayIntegrityDeviceIntegrityChecker(this)
        return DefaultAppContainer(
            context = this,
            observeScope = applicationScope,
            db = database,
            hmacSigner = keyManager,
            apiClient = apiClient,
            deviceIntegrityChecker = integrityChecker,
            backendSettingsStore = settingsStore,
        )
    }

    companion object {
        @Volatile
        @VisibleForTesting
        internal var overrideContainer: AppContainer? = null

        private fun isRobolectricEnvironment(): Boolean =
            Build.FINGERPRINT.equals("robolectric", ignoreCase = true)
    }
}
