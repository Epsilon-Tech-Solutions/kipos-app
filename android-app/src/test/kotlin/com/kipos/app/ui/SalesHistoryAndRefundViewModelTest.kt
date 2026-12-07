package com.kipos.app.ui

import androidx.test.core.app.ApplicationProvider
import com.kipos.app.data.KiposDatabase
import com.kipos.app.data.entity.UserEntity
import com.kipos.app.data.repository.BootstrapParams
import com.kipos.app.data.repository.BootstrapRepository
import com.kipos.app.data.repository.CatalogRepository
import com.kipos.app.data.repository.CheckoutLineRequest
import com.kipos.app.data.repository.CheckoutPaymentRequest
import com.kipos.app.data.repository.CheckoutRequest
import com.kipos.app.data.repository.CreateItemParams
import com.kipos.app.data.repository.InventoryRepository
import com.kipos.app.data.repository.SaleRepository
import com.kipos.app.printing.EscPosReceiptBuilder
import com.kipos.app.ui.sales.SalesFilter
import com.kipos.app.ui.sales.SalesHistoryViewModel
import com.kipos.shared.model.MovementType
import com.kipos.shared.model.PaymentMethod
import com.kipos.shared.model.ReceiptType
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
class SalesHistoryAndRefundViewModelTest {

    private val testDispatcher = UnconfinedTestDispatcher()
    private lateinit var db: KiposDatabase
    private lateinit var ownerUser: UserEntity
    private lateinit var deviceId: String
    private lateinit var milkId: String
    private lateinit var saleRepo: SaleRepository
    private lateinit var inventoryRepo: InventoryRepository
    private lateinit var vm: SalesHistoryViewModel
    private var nowInstant = Instant.parse("2026-05-10T10:00:00Z")

    @Before
    fun setUp() = runTest {
        Dispatchers.setMain(testDispatcher)
        db = UiTestFixtures.createTestDb(ApplicationProvider.getApplicationContext())
        val clock = { nowInstant }
        val bootstrapRepo = BootstrapRepository(db, clock)
        val catalogRepo = CatalogRepository(db, clock)
        inventoryRepo = InventoryRepository(db.stockMovementDao(), db.itemDao(), clock)
        saleRepo = SaleRepository(db, UiTestFixtures.createSigner(), null, clock)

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

        val milk = catalogRepo.createItem(
            CreateItemParams(
                sku = "MLK-1",
                name = "Fresh Milk",
                itemClassCode = "50131700",
                quantityUnitCode = "U",
                taxType = TaxType.A_EXEMPT,
                unitPriceCents = 6500L,
            ),
        )
        milkId = milk.itemId
        inventoryRepo.recordMovement(milkId, MovementType.OPENING, 10_000L, ownerUser.userId)

        vm = SalesHistoryViewModel(
            saleRepository = saleRepo,
            saleDao = db.saleDao(),
            userDao = db.userDao(),
            bootstrapRepository = bootstrapRepo,
            ioDispatcher = testDispatcher,
        )
    }

    @After
    fun tearDown() {
        db.close()
        Dispatchers.resetMain()
    }

    @Test
    fun `receipt preview preserves provisional and copy banners and refund enforces cumulative bounds`() = runTest {
        val sale = saleRepo.createSale(
            CheckoutRequest(
                deviceId = deviceId,
                cashierId = ownerUser.userId,
                lines = listOf(CheckoutLineRequest(milkId, 3000L)), // 3 units = 195.00 KES
                payments = listOf(CheckoutPaymentRequest(PaymentMethod.CASH, 19500L)),
            ),
        )

        UiTestFixtures.awaitCondition { vm.uiState.value.allSales.size == 1 }

        // Open reprint preview on unfiscalized sale -> must show PROVISIONAL and COPY RECEIPT banners
        vm.openReceiptPreview(sale.sale.saleId, isReprint = true)
        UiTestFixtures.awaitCondition { vm.uiState.value.selectedReceipt != null }
        advanceUntilIdle()
        val previewInput = vm.uiState.value.selectedReceipt
        assertNotNull(previewInput)
        assertNull(previewInput!!.fiscalResult)
        assertTrue(previewInput.isReprint)
        val rendered = EscPosReceiptBuilder().build(previewInput).plainText
        assertTrue(rendered.contains(EscPosReceiptBuilder.PROVISIONAL_BANNER))
        assertTrue(rendered.contains(EscPosReceiptBuilder.COPY_BANNER))
        vm.dismissReceiptPreview()

        // Partial refund of 2.000 units
        val saleView = vm.uiState.value.allSales.single()
        vm.startRefundFlow(saleView)
        UiTestFixtures.awaitCondition { vm.uiState.value.refundDraft != null }
        vm.updateRefundLineQty(milkId, "2")
        assertEquals(13000L, vm.uiState.value.refundDraft!!.computedRefundGrossCents)

        nowInstant = nowInstant.plusSeconds(10)
        vm.submitRefund(ownerUser)
        UiTestFixtures.awaitCondition {
            vm.uiState.value.refundDraft == null && vm.uiState.value.selectedReceipt != null
        }
        advanceUntilIdle()
        assertNull(vm.uiState.value.refundDraft)
        assertNotNull(vm.uiState.value.selectedReceipt)
        assertEquals(ReceiptType.REFUND, vm.uiState.value.selectedReceipt!!.saleAggregate.sale.receiptTypeCode)
        assertEquals(9_000L, inventoryRepo.getStockBalanceMilli(milkId))
        vm.dismissReceiptPreview()

        // Filter to refunds shows only the credit note
        UiTestFixtures.awaitCondition { vm.uiState.value.allSales.size == 2 }
        vm.setFilter(SalesFilter.REFUNDS)
        assertEquals(1, vm.uiState.value.filteredSales.size)

        // Second refund attempting 2 units when only 1 unit remains must fail cumulative bound
        vm.startRefundFlow(saleView)
        UiTestFixtures.awaitCondition { vm.uiState.value.refundDraft != null }
        assertEquals(1000L, vm.uiState.value.refundDraft!!.lines.single().maxRefundableQtyMilli)
        vm.updateRefundLineQty(milkId, "2")
        vm.submitRefund(ownerUser)
        assertNotNull(vm.uiState.value.refundDraft?.errorMessage)
    }
}
