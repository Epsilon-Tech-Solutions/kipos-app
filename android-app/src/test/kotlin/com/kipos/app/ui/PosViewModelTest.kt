package com.kipos.app.ui

import androidx.test.core.app.ApplicationProvider
import com.kipos.app.data.KiposDatabase
import com.kipos.app.data.entity.UserEntity
import com.kipos.app.data.repository.BootstrapParams
import com.kipos.app.data.repository.BootstrapRepository
import com.kipos.app.data.repository.CatalogRepository
import com.kipos.app.data.repository.CreateItemParams
import com.kipos.app.data.repository.InventoryRepository
import com.kipos.app.data.repository.SaleRepository
import com.kipos.app.ui.pos.PosViewModel
import com.kipos.shared.barcode.BarcodeFormat
import com.kipos.shared.model.MovementType
import com.kipos.shared.model.PaymentMethod
import com.kipos.shared.model.PaymentVerificationStatus
import com.kipos.shared.model.SaleType
import com.kipos.shared.model.TaxType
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
import org.junit.Assert.assertNull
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
class PosViewModelTest {

    private val testDispatcher = UnconfinedTestDispatcher()
    private lateinit var db: KiposDatabase
    private lateinit var ownerUser: UserEntity
    private lateinit var deviceId: String
    private lateinit var sugarId: String
    private lateinit var milkId: String
    private var nowInstant = Instant.parse("2026-05-10T10:00:00Z")
    private var monoMs = 1_000_000L
    private lateinit var posVm: PosViewModel

    @Before
    fun setUp() = runTest {
        Dispatchers.setMain(testDispatcher)
        db = UiTestFixtures.createTestDb(ApplicationProvider.getApplicationContext())
        val clock = { nowInstant }
        val signer = UiTestFixtures.createSigner()
        val clockGuard = UiTestFixtures.createClockGuard(db, clock) { monoMs }
        val bootstrapRepo = BootstrapRepository(db, clock)
        val catalogRepo = CatalogRepository(db, clock)
        val inventoryRepo = InventoryRepository(db.stockMovementDao(), db.itemDao(), clock)
        val saleRepo = SaleRepository(db, signer, clockGuard, clock)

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
                maxOfflineWindowHours = 24,
            ),
        )
        ownerUser = boot.ownerUser
        deviceId = boot.device.deviceId

        val sugar = catalogRepo.createItem(
            CreateItemParams(
                sku = "SUG-1",
                name = "Sugar Loose",
                itemClassCode = "50161509",
                quantityUnitCode = "KG",
                taxType = TaxType.B_VAT_16,
                unitPriceCents = 16000L, // KES 160/kg
                isQuickAdd = true,
                primaryBarcode = "036000291452",
                primaryBarcodeFormat = BarcodeFormat.UPC_A,
            ),
        )
        sugarId = sugar.itemId

        val milk = catalogRepo.createItem(
            CreateItemParams(
                sku = "MLK-1",
                name = "Milk 500ml",
                itemClassCode = "50131700",
                quantityUnitCode = "U",
                taxType = TaxType.A_EXEMPT,
                unitPriceCents = 6500L,
                primaryBarcode = "6161100010018",
            ),
        )
        milkId = milk.itemId

        inventoryRepo.recordMovement(sugarId, MovementType.OPENING, 10_000L, ownerUser.userId)
        inventoryRepo.recordMovement(milkId, MovementType.OPENING, 20_000L, ownerUser.userId)

        posVm = PosViewModel(
            bootstrapRepository = bootstrapRepo,
            catalogRepository = catalogRepo,
            inventoryRepository = inventoryRepo,
            saleRepository = saleRepo,
            clockIntegrityGuard = clockGuard,
            apiClient = FakeUiBackendApiClient(clock),
            ioDispatcher = testDispatcher,
        )
        UiTestFixtures.awaitCondition { posVm.uiState.value.activeItems.size == 2 }
    }

    @After
    fun tearDown() {
        db.close()
        Dispatchers.resetMain()
    }

    @Test
    fun `barcode scan, milli-unit decimal qty, split CASH plus offline MPESA checkout and change math`() = runTest {
        // Scan UPC-A (stored canonically as 0036000291452) and EAN-13 milk
        posVm.onBarcodeScanned("036000291452")
        UiTestFixtures.awaitCondition { posVm.uiState.value.cartLines.size == 1 }
        posVm.onBarcodeScanned("6161100010018")
        UiTestFixtures.awaitCondition { posVm.uiState.value.cartLines.size == 2 }
        advanceUntilIdle()
        assertEquals(2, posVm.uiState.value.cartLines.size)

        // Set sugar to 1.500 kg -> 1.5 * 160.00 = 240.00 KES (24000 cents)
        // Milk is 1.000 unit -> 65.00 KES (6500 cents); total = 305.00 KES (30500 cents)
        assertTrue(posVm.setLineQuantityFromDecimal(sugarId, "1.500"))
        assertEquals(30500L, posVm.uiState.value.totalGrossCents)

        posVm.openCheckoutSheet()
        // Split payment: 105.00 CASH (tendered 150.00 -> change 45.00) + 200.00 MPESA offline ref
        val firstRowId = posVm.uiState.value.paymentRows.single().id
        posVm.updatePaymentRow(firstRowId) { it.copy(amountInput = "105.00") }
        posVm.updateCashTenderedInput("150.00")
        posVm.addSplitPaymentRow(PaymentMethod.MPESA)
        val mpesaRowId = posVm.uiState.value.paymentRows[1].id
        assertEquals(0L, posVm.uiState.value.remainingPaymentCents)
        assertEquals(4500L, posVm.uiState.value.computedChangeCents)

        // Attempting checkout without M-Pesa ref or STK must fail validation
        posVm.completeSale(ownerUser)
        assertNotNull(posVm.uiState.value.errorMessage)
        assertNull(posVm.uiState.value.completedReceipt)

        // Supply manual M-Pesa ref -> succeeds and produces provisional receipt
        posVm.updatePaymentRow(mpesaRowId) { it.copy(mpesaReference = "qab987xyz1") }
        posVm.completeSale(ownerUser)
        UiTestFixtures.awaitCondition {
            !posVm.uiState.value.isSubmittingSale && posVm.uiState.value.completedReceipt != null
        }
        advanceUntilIdle()

        val receipt = posVm.uiState.value.completedReceipt
        assertNotNull(receipt)
        assertNull(receipt!!.fiscalResult)
        assertEquals(30500L, receipt.saleAggregate.sale.totalGrossCents)
        assertEquals(4500L, receipt.saleAggregate.sale.changeCents)
        assertEquals("QAB987XYZ1", receipt.saleAggregate.payments[1].mpesaReference)
        assertEquals(
            PaymentVerificationStatus.UNVERIFIED_OFFLINE,
            receipt.saleAggregate.payments[1].verificationStatus,
        )
        assertTrue(posVm.uiState.value.cartLines.isEmpty())
    }

    @Test
    fun `offline window expiration blocks Normal checkout while Training mode remains unblocked`() = runTest {
        // Advance 25 hours without server sync (> 24h maxOfflineWindowHours)
        nowInstant = nowInstant.plusSeconds(25 * 3600L)
        monoMs += 25 * 3600_000L

        posVm.refreshCheckoutGuard()
        UiTestFixtures.awaitCondition { posVm.uiState.value.checkoutBlockedReason != null }
        assertNotNull(posVm.uiState.value.checkoutBlockedReason)

        val sugarItem = posVm.uiState.value.activeItems.first { it.itemId == sugarId }
        posVm.addItemToCart(sugarItem)
        posVm.openCheckoutSheet()
        posVm.completeSale(ownerUser)

        // Normal sale blocked
        assertNull(posVm.uiState.value.completedReceipt)
        assertNotNull(posVm.uiState.value.errorMessage)

        // Training sale allowed even when offline window expired
        posVm.setSaleType(SaleType.TRAINING)
        posVm.completeSale(ownerUser)
        UiTestFixtures.awaitCondition {
            !posVm.uiState.value.isSubmittingSale && posVm.uiState.value.completedReceipt != null
        }
        advanceUntilIdle()
        assertNotNull(posVm.uiState.value.completedReceipt)
        assertEquals(SaleType.TRAINING, posVm.uiState.value.completedReceipt!!.saleAggregate.sale.saleTypeCode)
    }
}
