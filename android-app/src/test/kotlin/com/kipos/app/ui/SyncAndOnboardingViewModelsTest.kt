package com.kipos.app.ui

import androidx.test.core.app.ApplicationProvider
import com.kipos.app.data.KiposDatabase
import com.kipos.app.data.entity.UserEntity
import com.kipos.app.data.repository.AuthRepository
import com.kipos.app.data.repository.BootstrapParams
import com.kipos.app.data.repository.BootstrapRepository
import com.kipos.app.data.repository.CatalogRepository
import com.kipos.app.data.repository.CheckoutLineRequest
import com.kipos.app.data.repository.CheckoutPaymentRequest
import com.kipos.app.data.repository.CheckoutRequest
import com.kipos.app.data.repository.CreateItemParams
import com.kipos.app.data.repository.SaleRepository
import com.kipos.app.printing.BluetoothPrinterManager
import com.kipos.app.security.FakeDeviceIntegrityChecker
import com.kipos.app.sync.SyncManager
import com.kipos.app.ui.onboarding.OnboardingSettingsViewModel
import com.kipos.app.ui.sync.QueueFilter
import com.kipos.app.ui.sync.SyncDashboardViewModel
import com.kipos.shared.model.OnboardingStepStatus
import com.kipos.shared.model.PaymentMethod
import com.kipos.shared.model.PaymentVerificationStatus
import com.kipos.shared.model.QueueStatus
import com.kipos.shared.model.TaxType
import com.kipos.shared.model.UserRole
import com.kipos.shared.protocol.MpesaReconcileResponse
import com.kipos.shared.protocol.MpesaReconcileResultDto
import com.kipos.shared.protocol.SaleSyncDisposition
import com.kipos.shared.protocol.SyncSaleResultDto
import com.kipos.shared.protocol.SyncSalesBatchResponse
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SyncAndOnboardingViewModelsTest {

    private val testDispatcher = UnconfinedTestDispatcher()
    private lateinit var db: KiposDatabase
    private lateinit var ownerUser: UserEntity
    private lateinit var deviceId: String
    private lateinit var itemId: String
    private lateinit var fakeApi: FakeUiBackendApiClient
    private lateinit var saleRepo: SaleRepository
    private lateinit var syncManager: SyncManager
    private lateinit var syncVm: SyncDashboardViewModel
    private lateinit var onboardingVm: OnboardingSettingsViewModel
    private var nowInstant = Instant.parse("2026-05-10T10:00:00Z")

    @Before
    fun setUp() = runTest {
        Dispatchers.setMain(testDispatcher)
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        db = UiTestFixtures.createTestDb(context)
        val clock = { nowInstant }
        val signer = UiTestFixtures.createSigner()
        val clockGuard = UiTestFixtures.createClockGuard(db, clock) { 1_000_000L }
        val bootstrapRepo = BootstrapRepository(db, clock)
        val catalogRepo = CatalogRepository(db, clock)
        saleRepo = SaleRepository(db, signer, clockGuard, clock)
        fakeApi = FakeUiBackendApiClient(clock)

        val boot = bootstrapRepo.bootstrap(
            BootstrapParams(
                merchantId = "m-1",
                branchId = "00",
                kraPin = "P051234567A",
                businessName = "Kipos Kiosk",
                branchName = "Main",
                deviceSerial = "POS-01",
                ownerFullName = "Amina",
                ownerPin = "1234",
            ),
        )
        ownerUser = boot.ownerUser
        deviceId = boot.device.deviceId

        itemId = catalogRepo.createItem(
            CreateItemParams(
                sku = "ITEM-1",
                name = "Tea Leaves",
                itemClassCode = "50201700",
                taxType = TaxType.B_VAT_16,
                unitPriceCents = 10000L,
            ),
        ).itemId

        syncManager = SyncManager(
            db = db,
            apiClient = fakeApi,
            hmacSigner = signer,
            clockIntegrityGuard = clockGuard,
            utcClock = clock,
            observeScope = null,
        )

        syncVm = SyncDashboardViewModel(
            syncManager = syncManager,
            saleDao = db.saleDao(),
            paymentDao = db.paymentDao(),
            stockMovementDao = db.stockMovementDao(),
            utcClock = clock,
            ioDispatcher = testDispatcher,
        )

        onboardingVm = OnboardingSettingsViewModel(
            bootstrapRepository = bootstrapRepo,
            authRepository = AuthRepository(db.userDao()),
            userDao = db.userDao(),
            deviceDao = db.deviceDao(),
            apiClient = fakeApi,
            backendSettingsStore = UiTestFixtures.createSettingsStore(context),
            bluetoothPrinterManager = BluetoothPrinterManager(),
            deviceIntegrityChecker = FakeDeviceIntegrityChecker(),
            clockIntegrityGuard = clockGuard,
            ioDispatcher = testDispatcher,
        )
    }

    @After
    fun tearDown() {
        db.close()
        Dispatchers.resetMain()
    }

    @Test
    fun `sync dashboard inspects dead-letter, retries it, and reconciles offline M-Pesa`() = runTest {
        val sale = saleRepo.createSale(
            CheckoutRequest(
                deviceId = deviceId,
                cashierId = ownerUser.userId,
                lines = listOf(CheckoutLineRequest(itemId, 1000L)),
                payments = listOf(
                    CheckoutPaymentRequest(
                        method = PaymentMethod.MPESA,
                        amountCents = 10000L,
                        mpesaReference = "QXY1112223",
                        verificationStatus = PaymentVerificationStatus.UNVERIFIED_OFFLINE,
                    ),
                ),
            ),
        )

        UiTestFixtures.awaitCondition {
            syncVm.uiState.value.queueSales.size == 1 &&
                syncVm.uiState.value.pendingMpesaPayments.size == 1
        }

        // First sync rejects sale to DEAD_LETTER
        fakeApi.onSyncSales = { req ->
            SyncSalesBatchResponse(
                serverUtc = nowInstant.toString(),
                chainAuditStatus = com.kipos.shared.model.ChainAuditStatus.VERIFIED,
                verifiedHeadSequence = 1L,
                verifiedHeadHash = req.chainHeadHash,
                results = listOf(
                    SyncSaleResultDto(
                        saleId = sale.sale.saleId,
                        receiptSequence = 1L,
                        disposition = SaleSyncDisposition.REJECTED_DEAD_LETTER,
                        errorCode = "KRA_ERR",
                        errorMessage = "Rejected",
                    ),
                ),
            )
        }
        syncVm.syncAllNow()
        UiTestFixtures.awaitCondition {
            !syncVm.uiState.value.isBusy && syncVm.uiState.value.summary.deadLetterCount == 1
        }
        advanceUntilIdle()

        syncVm.setFilter(QueueFilter.DEAD_LETTER)
        assertEquals(1, syncVm.uiState.value.filteredQueueSales.size)

        // Retry dead-letter with succeeding backend
        fakeApi.onSyncSales = null
        syncVm.retryDeadLetterSale(sale.sale.saleId)
        UiTestFixtures.awaitCondition {
            !syncVm.uiState.value.isBusy &&
                syncVm.uiState.value.summary.deadLetterCount == 0 &&
                db.saleDao().getSyncQueueBySaleId(sale.sale.saleId)?.queueStatus == QueueStatus.SYNCED.name
        }
        advanceUntilIdle()

        // Reconcile pending M-Pesa
        fakeApi.onReconcileMpesa = { req ->
            MpesaReconcileResponse(
                serverUtc = nowInstant.toString(),
                results = req.items.map {
                    MpesaReconcileResultDto(
                        paymentId = it.paymentId,
                        verificationStatus = PaymentVerificationStatus.VERIFIED,
                        mpesaReference = it.mpesaReference,
                    )
                },
            )
        }
        syncVm.reconcilePendingMpesa()
        UiTestFixtures.awaitCondition {
            !syncVm.uiState.value.isBusy && syncVm.uiState.value.pendingMpesaPayments.isEmpty()
        }
        advanceUntilIdle()
        assertTrue(syncVm.uiState.value.pendingMpesaPayments.isEmpty())
    }

    @Test
    fun `onboarding checklist updates steps, creates cashier, and runs integrity diagnostics`() = runTest {
        UiTestFixtures.awaitCondition {
            onboardingVm.uiState.value.merchantConfig != null &&
                onboardingVm.uiState.value.users.size == 1
        }
        advanceUntilIdle()

        onboardingVm.loadOnboardingChecklist()
        UiTestFixtures.awaitCondition {
            !onboardingVm.uiState.value.isLoadingOnboarding &&
                onboardingVm.uiState.value.onboardingResponse != null
        }
        advanceUntilIdle()
        assertNotNull(onboardingVm.uiState.value.onboardingResponse)
        assertEquals(2, onboardingVm.uiState.value.onboardingResponse!!.steps.size)

        onboardingVm.updateOnboardingStep("kra_sandbox_signup", OnboardingStepStatus.COMPLETED)
        UiTestFixtures.awaitCondition {
            !onboardingVm.uiState.value.isLoadingOnboarding &&
                onboardingVm.uiState.value.onboardingResponse?.steps
                    ?.firstOrNull { it.stepKey == "kra_sandbox_signup" }
                    ?.status == OnboardingStepStatus.COMPLETED
        }
        onboardingVm.updateOnboardingStep("integrator_naming", OnboardingStepStatus.COMPLETED)
        UiTestFixtures.awaitCondition {
            !onboardingVm.uiState.value.isLoadingOnboarding &&
                onboardingVm.uiState.value.onboardingResponse?.overallStatus == OnboardingStepStatus.COMPLETED
        }
        advanceUntilIdle()
        assertEquals(
            OnboardingStepStatus.COMPLETED,
            onboardingVm.uiState.value.onboardingResponse!!.overallStatus,
        )

        onboardingVm.updateNewUserFullName("Jane Cashier")
        onboardingVm.updateNewUserPin("4321")
        onboardingVm.updateNewUserRole(UserRole.CASHIER)
        onboardingVm.createUser()
        UiTestFixtures.awaitCondition { onboardingVm.uiState.value.users.size == 2 }
        advanceUntilIdle()
        assertEquals(2, onboardingVm.uiState.value.users.size)

        onboardingVm.runDiagnostics()
        UiTestFixtures.awaitCondition {
            !onboardingVm.uiState.value.isRunningDiagnostics &&
                onboardingVm.uiState.value.integrityResult != null &&
                onboardingVm.uiState.value.clockEvaluation != null
        }
        advanceUntilIdle()
        assertNotNull(onboardingVm.uiState.value.integrityResult)
        assertNotNull(onboardingVm.uiState.value.clockEvaluation)
        assertTrue(onboardingVm.uiState.value.clockEvaluation!!.isSaleAllowed)
    }
}
