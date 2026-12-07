package com.kipos.app.data

import androidx.test.core.app.ApplicationProvider
import com.kipos.app.data.repository.BootstrapParams
import com.kipos.app.data.repository.BootstrapRepository
import com.kipos.app.data.repository.CatalogRepository
import com.kipos.app.data.repository.InventoryRepository
import com.kipos.app.ui.UiTestFixtures
import com.kipos.shared.kra.KraDefaultCodeLists
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DevSampleDataSeederTest {

    private lateinit var db: KiposDatabase
    private lateinit var bootstrapRepo: BootstrapRepository
    private lateinit var catalogRepo: CatalogRepository
    private lateinit var inventoryRepo: InventoryRepository
    private lateinit var seeder: DevSampleDataSeeder

    @Before
    fun setUp() {
        db = UiTestFixtures.createTestDb(ApplicationProvider.getApplicationContext())
        bootstrapRepo = BootstrapRepository(db)
        catalogRepo = CatalogRepository(db)
        inventoryRepo = InventoryRepository(db.stockMovementDao(), db.itemDao())
        seeder = DevSampleDataSeeder(catalogRepo, inventoryRepo)
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun `seedIfEmpty seeds 10 sample items, barcodes, opening stock, and KRA code lists idempotently`() = runTest {
        val boot = bootstrapRepo.bootstrap(
            BootstrapParams(
                merchantId = "merchant-demo-001",
                branchId = "00",
                kraPin = "P051234567X",
                businessName = "Mama Mboga Kiosk Ltd",
                branchName = "Main Kiosk",
                deviceId = "device-demo-001",
                deviceSerial = "POS-DEMO-001",
                ownerFullName = "Kiosk Owner",
                ownerPin = "1234",
            ),
        )

        val seededCount = seeder.seedIfEmpty(boot.ownerUser.userId)
        assertEquals(10, seededCount)
        assertEquals(10, catalogRepo.getActiveItems().size)
        assertEquals(6, catalogRepo.getQuickAddItems().size)

        for (group in KraDefaultCodeLists.ALL_GROUPS) {
            assertEquals(
                "Expected default KRA code list for group $group",
                KraDefaultCodeLists.forGroup(group).size,
                catalogRepo.getKraCodeList(group).size,
            )
        }

        val milk = catalogRepo.findItemByBarcode("6161100100015")
        assertNotNull(milk)
        assertEquals("SKU-MILK-500", milk!!.sku)
        assertEquals(30_000L, inventoryRepo.getStockBalanceMilli(milk.itemId))

        val sugar = catalogRepo.findItemByBarcode("6161100100039")
        assertNotNull(sugar)
        assertEquals("SKU-SUGAR-1KG", sugar!!.sku)
        assertEquals(50_000L, inventoryRepo.getStockBalanceMilli(sugar.itemId))

        val tomatoes = catalogRepo.getActiveItems().first { it.sku == "SKU-TOMATO-KG" }
        assertEquals(25_000L, inventoryRepo.getStockBalanceMilli(tomatoes.itemId))

        // Second invocation must be a no-op and must not duplicate stock movements.
        val secondRun = seeder.seedIfEmpty(boot.ownerUser.userId)
        assertEquals(0, secondRun)
        assertEquals(10, catalogRepo.getActiveItems().size)
        assertEquals(30_000L, inventoryRepo.getStockBalanceMilli(milk.itemId))
        assertEquals(25_000L, inventoryRepo.getStockBalanceMilli(tomatoes.itemId))
    }
}
