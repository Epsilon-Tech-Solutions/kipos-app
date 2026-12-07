package com.kipos.app.ui.navigation

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Inventory2
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.PointOfSale
import androidx.compose.material.icons.filled.ReceiptLong
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import com.kipos.app.AppContainer
import com.kipos.app.BuildConfig
import com.kipos.app.data.DevSampleDataSeeder
import com.kipos.app.data.entity.UserEntity
import com.kipos.app.sync.SyncScheduler
import com.kipos.app.ui.auth.BootstrapScreen
import com.kipos.app.ui.auth.BootstrapViewModel
import com.kipos.app.ui.auth.PinLoginScreen
import com.kipos.app.ui.auth.PinLoginViewModel
import com.kipos.app.ui.components.LocalManualInputFocusRegistry
import com.kipos.app.ui.components.SyncStatusBanner
import com.kipos.app.ui.inventory.InventoryScreen
import com.kipos.app.ui.inventory.InventoryViewModel
import com.kipos.app.ui.onboarding.OnboardingSettingsScreen
import com.kipos.app.ui.onboarding.OnboardingSettingsViewModel
import com.kipos.app.ui.pos.PosScreen
import com.kipos.app.ui.pos.PosViewModel
import com.kipos.app.ui.sales.SalesHistoryScreen
import com.kipos.app.ui.sales.SalesHistoryViewModel
import com.kipos.app.ui.sync.SyncDashboardScreen
import com.kipos.app.ui.sync.SyncDashboardViewModel
import com.kipos.app.ui.theme.StatusBadge
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch

object KiposRoutes {
    const val LOADING = "loading"
    const val BOOTSTRAP = "bootstrap"
    const val PIN_LOGIN = "pin_login"
    const val MAIN_POS = "main_pos"
}

class KiposSessionViewModel : ViewModel() {
    var signedInUser by mutableStateOf<UserEntity?>(null)
        private set

    fun signIn(user: UserEntity) {
        signedInUser = user
    }

    fun lockSession() {
        signedInUser = null
    }
}

private inline fun <reified T : ViewModel> viewModelFactory(
    crossinline creator: () -> T,
): ViewModelProvider.Factory = object : ViewModelProvider.Factory {
    @Suppress("UNCHECKED_CAST")
    override fun <VM : ViewModel> create(modelClass: Class<VM>): VM = creator() as VM
}

enum class PosTab(
    val label: String,
    val icon: ImageVector,
) {
    CHECKOUT("Checkout", Icons.Default.PointOfSale),
    INVENTORY("Inventory", Icons.Default.Inventory2),
    SALES("Receipts", Icons.Default.ReceiptLong),
    SYNC("Sync", Icons.Default.Sync),
    SETTINGS("Settings", Icons.Default.Settings),
}

@Composable
fun KiposAppRoot(
    container: AppContainer,
    hidBarcodeFlow: Flow<String>,
    onRequestCameraPermission: (() -> Unit) -> Unit,
    onRequestBluetoothPermissions: (List<String>, () -> Unit) -> Unit,
) {
    val navController = rememberNavController()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val focusRegistry = LocalManualInputFocusRegistry.current

    val isBootstrappedState by container.bootstrapRepository.observeIsBootstrapped()
        .collectAsStateWithLifecycle(initialValue = null)
    val merchantConfig by container.bootstrapRepository.observeMerchantConfig()
        .collectAsStateWithLifecycle(initialValue = null)

    val sessionViewModel: KiposSessionViewModel = viewModel()
    val signedInUser = sessionViewModel.signedInUser

    LaunchedEffect(isBootstrappedState, signedInUser) {
        focusRegistry.clearAll()
        val currentEntry = navController.currentBackStackEntry
        val currentRoute = currentEntry?.destination?.route
        val currentUserIdArg = currentEntry?.arguments?.getString("userId")
        when {
            isBootstrappedState == null -> Unit
            isBootstrappedState == false -> {
                sessionViewModel.lockSession()
                if (currentRoute != KiposRoutes.BOOTSTRAP) {
                    navController.navigate(KiposRoutes.BOOTSTRAP) {
                        popUpTo(0) { inclusive = true }
                    }
                }
            }
            signedInUser == null -> {
                if (currentRoute != KiposRoutes.PIN_LOGIN) {
                    navController.navigate(KiposRoutes.PIN_LOGIN) {
                        popUpTo(0) { inclusive = true }
                    }
                }
            }
            else -> {
                val targetPattern = "${KiposRoutes.MAIN_POS}/{userId}"
                if (currentRoute != targetPattern || currentUserIdArg != signedInUser.userId) {
                    navController.navigate("${KiposRoutes.MAIN_POS}/${signedInUser.userId}") {
                        popUpTo(0) { inclusive = true }
                    }
                }
            }
        }
    }

    NavHost(
        navController = navController,
        startDestination = KiposRoutes.LOADING,
    ) {
        composable(KiposRoutes.LOADING) {
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center,
            ) {
                CircularProgressIndicator()
            }
        }

        composable(KiposRoutes.BOOTSTRAP) {
            val vm: BootstrapViewModel = viewModel(
                factory = viewModelFactory {
                    BootstrapViewModel(
                        bootstrapRepository = container.bootstrapRepository,
                        backendSettingsStore = container.backendSettingsStore,
                        devSampleDataSeeder = if (BuildConfig.DEBUG) {
                            DevSampleDataSeeder(
                                catalogRepository = container.catalogRepository,
                                inventoryRepository = container.inventoryRepository,
                            )
                        } else {
                            null
                        },
                    )
                },
            )
            BootstrapScreen(
                viewModel = vm,
                onBootstrapped = {
                    // Navigation reacts automatically via observeIsBootstrapped()
                },
            )
        }

        composable(KiposRoutes.PIN_LOGIN) {
            val vm: PinLoginViewModel = viewModel(
                factory = viewModelFactory {
                    PinLoginViewModel(
                        authRepository = container.authRepository,
                        lockoutTracker = container.pinLockoutTracker,
                    )
                },
            )
            PinLoginScreen(
                viewModel = vm,
                businessName = merchantConfig?.businessName,
                onAuthenticated = { user ->
                    sessionViewModel.signIn(user)
                },
            )
        }

        composable("${KiposRoutes.MAIN_POS}/{userId}") {
            val user = signedInUser
            if (user != null) {
                MainPosShell(
                    container = container,
                    currentUser = user,
                    businessName = merchantConfig?.businessName ?: "Kipos POS",
                    hidBarcodeFlow = hidBarcodeFlow,
                    onRequestCameraPermission = onRequestCameraPermission,
                    onRequestBluetoothPermissions = onRequestBluetoothPermissions,
                    onTriggerManualSync = {
                        scope.launch(Dispatchers.IO) {
                            runCatching { container.syncManager.syncAll() }
                        }
                        runCatching { SyncScheduler.triggerImmediateSync(context) }
                    },
                    onLockSession = {
                        sessionViewModel.lockSession()
                    },
                )
            }
        }
    }
}

@Composable
private fun MainPosShell(
    container: AppContainer,
    currentUser: UserEntity,
    businessName: String,
    hidBarcodeFlow: Flow<String>,
    onRequestCameraPermission: (() -> Unit) -> Unit,
    onRequestBluetoothPermissions: (List<String>, () -> Unit) -> Unit,
    onTriggerManualSync: () -> Unit,
    onLockSession: () -> Unit,
) {
    var activeTab by remember { mutableStateOf(PosTab.CHECKOUT) }
    val syncSummary by container.syncManager.statusSummary.collectAsStateWithLifecycle()
    val focusRegistry = LocalManualInputFocusRegistry.current

    val posViewModel: PosViewModel = viewModel(
        key = "pos_${currentUser.userId}",
        factory = viewModelFactory {
            PosViewModel(
                bootstrapRepository = container.bootstrapRepository,
                catalogRepository = container.catalogRepository,
                inventoryRepository = container.inventoryRepository,
                saleRepository = container.saleRepository,
                clockIntegrityGuard = container.clockIntegrityGuard,
                apiClient = container.apiClient,
                isOnlineConnected = container.isOnlineConnected,
            )
        },
    )
    val inventoryViewModel: InventoryViewModel = viewModel(
        key = "inventory_${currentUser.userId}",
        factory = viewModelFactory {
            InventoryViewModel(
                catalogRepository = container.catalogRepository,
                inventoryRepository = container.inventoryRepository,
                bootstrapRepository = container.bootstrapRepository,
                apiClient = container.apiClient,
            )
        },
    )
    val salesHistoryViewModel: SalesHistoryViewModel = viewModel(
        key = "sales_${currentUser.userId}",
        factory = viewModelFactory {
            SalesHistoryViewModel(
                saleRepository = container.saleRepository,
                saleDao = container.db.saleDao(),
                userDao = container.db.userDao(),
                bootstrapRepository = container.bootstrapRepository,
                catalogRepository = container.catalogRepository,
                isOnlineConnected = container.isOnlineConnected,
            )
        },
    )
    val syncDashboardViewModel: SyncDashboardViewModel = viewModel(
        key = "sync_${currentUser.userId}",
        factory = viewModelFactory {
            SyncDashboardViewModel(
                syncManager = container.syncManager,
                saleDao = container.db.saleDao(),
                paymentDao = container.db.paymentDao(),
                stockMovementDao = container.db.stockMovementDao(),
            )
        },
    )
    val onboardingSettingsViewModel: OnboardingSettingsViewModel = viewModel(
        key = "onboarding_${currentUser.userId}",
        factory = viewModelFactory {
            OnboardingSettingsViewModel(
                bootstrapRepository = container.bootstrapRepository,
                authRepository = container.authRepository,
                userDao = container.db.userDao(),
                deviceDao = container.db.deviceDao(),
                apiClient = container.apiClient,
                backendSettingsStore = container.backendSettingsStore,
                bluetoothPrinterManager = container.bluetoothPrinterManager,
                deviceIntegrityChecker = container.deviceIntegrityChecker,
                clockIntegrityGuard = container.clockIntegrityGuard,
            )
        },
    )

    LaunchedEffect(hidBarcodeFlow) {
        hidBarcodeFlow.collect { scannedBarcode ->
            if (activeTab == PosTab.CHECKOUT) {
                posViewModel.onBarcodeScanned(scannedBarcode)
            }
        }
    }

    LaunchedEffect(activeTab) {
        focusRegistry.clearAll()
        if (activeTab == PosTab.CHECKOUT) {
            posViewModel.refreshCheckoutGuard()
        } else if (activeTab == PosTab.SYNC) {
            syncDashboardViewModel.refreshStockMovementCount()
        }
    }

    Scaffold(
        topBar = {
            Column(modifier = Modifier.fillMaxWidth()) {
                Surface(
                    color = MaterialTheme.colorScheme.primary,
                    contentColor = MaterialTheme.colorScheme.onPrimary,
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = businessName,
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onPrimary,
                                fontWeight = FontWeight.Bold,
                            )
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Text(
                                    text = currentUser.fullName,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onPrimary,
                                )
                                StatusBadge(
                                    label = currentUser.role,
                                    backgroundColor = MaterialTheme.colorScheme.primaryContainer,
                                    contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                                )
                            }
                        }
                        TextButton(onClick = onLockSession) {
                            Icon(
                                imageVector = Icons.Default.Lock,
                                contentDescription = "Lock POS",
                                tint = MaterialTheme.colorScheme.onPrimary,
                            )
                            Text(
                                text = " Lock",
                                color = MaterialTheme.colorScheme.onPrimary,
                            )
                        }
                    }
                }
                SyncStatusBanner(
                    summary = syncSummary,
                    onSyncNow = onTriggerManualSync,
                )
            }
        },
        bottomBar = {
            NavigationBar {
                PosTab.entries.forEach { tab ->
                    NavigationBarItem(
                        selected = activeTab == tab,
                        onClick = { activeTab = tab },
                        icon = { Icon(tab.icon, contentDescription = tab.label) },
                        label = { Text(tab.label) },
                    )
                }
            }
        },
    ) { padding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
        ) {
            when (activeTab) {
                PosTab.CHECKOUT -> PosScreen(
                    viewModel = posViewModel,
                    currentUser = currentUser,
                    printerManager = container.bluetoothPrinterManager,
                    digitalReceiptSharer = container.digitalReceiptSharer,
                    settingsStore = container.backendSettingsStore,
                    onRequestCameraPermission = onRequestCameraPermission,
                    onRequestBluetoothPermissions = onRequestBluetoothPermissions,
                    onSaleCompletedSync = onTriggerManualSync,
                )
                PosTab.INVENTORY -> InventoryScreen(
                    viewModel = inventoryViewModel,
                    currentUser = currentUser,
                )
                PosTab.SALES -> SalesHistoryScreen(
                    viewModel = salesHistoryViewModel,
                    currentUser = currentUser,
                    printerManager = container.bluetoothPrinterManager,
                    digitalReceiptSharer = container.digitalReceiptSharer,
                    settingsStore = container.backendSettingsStore,
                    onRequestBluetoothPermissions = onRequestBluetoothPermissions,
                    onRefundCompletedSync = onTriggerManualSync,
                )
                PosTab.SYNC -> SyncDashboardScreen(
                    viewModel = syncDashboardViewModel,
                )
                PosTab.SETTINGS -> OnboardingSettingsScreen(
                    viewModel = onboardingSettingsViewModel,
                    currentUser = currentUser,
                    onRequestBluetoothPermissions = onRequestBluetoothPermissions,
                )
            }
        }
    }
}
