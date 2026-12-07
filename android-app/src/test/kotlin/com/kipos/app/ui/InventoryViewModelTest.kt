package com.kipos.app.ui

import androidx.test.core.app.ApplicationProvider
import com.kipos.app.data.KiposDatabase
import com.kipos.app.data.entity.UserEntity
import com.kipos.app.data.repository.BootstrapParams
import com.kipos.app.data.repository.BootstrapRepository
import com.kipos.app.data.repository.CatalogRepository
import com.kipos.app.data.repository.InventoryRepository
import com.kipos.app.ui.inventory.InventoryViewModel
import com.kipos.shared.model.MovementType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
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

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class InventoryViewModelTest {

    private val testDispatcher = UnconfinedTestDispatcher()
    private lateinit var db: KiposDatabase
    private lateinit var ownerUser: UserEntity
    private lateinit var vm: InventoryViewModel

    @Before
    fun setUp() = runTest {
        Dispatchers.setMain(testDispatcher)
        db = UiTestFixtures.createTestDb(ApplicationProvider.getApplicationContext())
        val bootstrapRepo = BootstrapRepository(db)
        val catalogRepo = CatalogRepository(db)
        val inventoryRepo = InventoryRepository(db.stockMovementDao(), db.itemDao())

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

        vm = InventoryViewModel(
            catalogRepository = catalogRepo,
            inventoryRepository = inventoryRepo,
            bootstrapRepository = bootstrapRepo,
            apiClient = FakeUiBackendApiClient(),
            ioDispatcher = testDispatcher,
        )
        UiTestFixtures.awaitCondition { vm.uiState.value.unitCodes.isNotEmpty() }
    }

    @After
    fun tearDown() {
        db.close()
        Dispatchers.resetMain()
    }

    @Test
    fun `item creation validates 8-10 digit class code, manages multi-barcodes, and adjusts stock`() = runTest {
        vm.openCreateItemEditor()
        vm.updateItemEditor {
            it.copy(
                sku = "FLR-2KG",
                name = "Maize Flour 2kg",
                itemClassCode = "123", // invalid (<8 digits)
                unitPriceInput = "185.00",
                primaryBarcodeInput = "6161100099991",
            )
        }
        vm.saveItemEditor()
        assertNotNull(vm.uiState.value.itemEditor?.errorMessage)

        vm.updateItemEditor { it.copy(itemClassCode = "50221100") }
        vm.saveItemEditor()

        UiTestFixtures.awaitCondition { vm.uiState.value.items.size == 1 }
        val flour = vm.uiState.value.items.single()
        assertEquals(18500L, flour.unitPriceCents)

        // Add secondary barcode
        vm.openBarcodeManager(flour)
        UiTestFixtures.awaitCondition { vm.uiState.value.barcodeManager?.barcodes?.size == 1 }
        vm.updateBarcodeInput("036000291452")
        vm.addBarcode()
        UiTestFixtures.awaitCondition { vm.uiState.value.barcodeManager?.barcodes?.size == 2 }
        vm.dismissBarcodeManager()

        // Record PURCHASE +10.000 and DAMAGE_LOSS -1.500 -> net 8.500
        vm.openStockAdjustment(flour)
        vm.updateStockAdjustment {
            it.copy(movementType = MovementType.PURCHASE, quantityInput = "10", note = "Supplier delivery")
        }
        vm.submitStockAdjustment(ownerUser)

        vm.updateStockAdjustment {
            it.copy(movementType = MovementType.DAMAGE_LOSS, quantityInput = "1.5", note = "Torn bag")
        }
        vm.submitStockAdjustment(ownerUser)
        vm.dismissStockAdjustment()

        UiTestFixtures.awaitCondition { vm.uiState.value.stockBalancesMilli[flour.itemId] == 8_500L }
        assertEquals(8_500L, vm.uiState.value.stockBalancesMilli[flour.itemId])

        // KRA item registration updates kraRegistered flag
        vm.registerItemWithKra(flour, ownerUser)
        UiTestFixtures.awaitCondition { vm.uiState.value.items.single().kraRegistered }
        assertTrue(vm.uiState.value.items.single().kraRegistered)
    }
}
