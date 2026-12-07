package com.kipos.app.data

import com.kipos.app.data.repository.CatalogRepository
import com.kipos.app.data.repository.CreateItemParams
import com.kipos.app.data.repository.InventoryRepository
import com.kipos.shared.barcode.BarcodeFormat
import com.kipos.shared.kra.KraDefaultCodeLists
import com.kipos.shared.model.ItemType
import com.kipos.shared.model.MovementType
import com.kipos.shared.model.TaxType
import com.kipos.shared.time.KraDateFormatter
import java.time.Instant

/**
 * Debug-only sample Kenyan kiosk catalog, barcodes, opening stock, and KRA code lists
 * seeded idempotently after initial dev bootstrap so the POS can be tested immediately.
 */
class DevSampleDataSeeder(
    private val catalogRepository: CatalogRepository,
    private val inventoryRepository: InventoryRepository,
    private val utcClock: () -> Instant = { Instant.now() },
) {
    private data class SeedSpec(
        val params: CreateItemParams,
        val openingStockMilli: Long,
    )

    suspend fun seedIfEmpty(ownerUserId: String): Int {
        require(ownerUserId.isNotBlank()) { "ownerUserId must not be blank" }
        val nowIso = KraDateFormatter.formatUtcIso(utcClock())

        if (catalogRepository.getKraCodeList(KraDefaultCodeLists.GROUP_UNIT).isEmpty()) {
            catalogRepository.refreshKraCodeLists(KraDefaultCodeLists.ALL_DEFAULTS, nowIso)
        }

        if (catalogRepository.getActiveItems().isNotEmpty()) {
            return 0
        }

        val items = sampleItems()
        for (spec in items) {
            val created = catalogRepository.createItem(spec.params)
            inventoryRepository.recordMovement(
                itemId = created.itemId,
                movementType = MovementType.OPENING,
                quantityMilli = spec.openingStockMilli,
                cashierId = ownerUserId,
                note = "Dev seed opening stock",
            )
        }
        return items.size
    }

    private fun sampleItems(): List<SeedSpec> = listOf(
        SeedSpec(
            params = CreateItemParams(
                sku = "SKU-TOMATO-KG",
                name = "Fresh Tomatoes (Loose / kg)",
                kraItemCode = "KE2NT0000009",
                itemType = ItemType.FINISHED_PRODUCT,
                itemClassCode = "50400000",
                originCountryCode = "KE",
                packagingUnitCode = "NT",
                quantityUnitCode = "KG",
                taxType = TaxType.A_EXEMPT,
                unitPriceCents = 12_000L,
                isQuickAdd = true,
                quickAddOrder = 1,
            ),
            openingStockMilli = 25_000L,
        ),
        SeedSpec(
            params = CreateItemParams(
                sku = "SKU-SUKUMA",
                name = "Sukuma Wiki Bunch",
                kraItemCode = "KE2NT0000010",
                itemType = ItemType.FINISHED_PRODUCT,
                itemClassCode = "50400000",
                originCountryCode = "KE",
                packagingUnitCode = "NT",
                quantityUnitCode = "U",
                taxType = TaxType.A_EXEMPT,
                unitPriceCents = 5_000L,
                isQuickAdd = true,
                quickAddOrder = 2,
            ),
            openingStockMilli = 40_000L,
        ),
        SeedSpec(
            params = CreateItemParams(
                sku = "SKU-MILK-500",
                name = "Fresh Milk 500ml",
                kraItemCode = "KE2PK0000001",
                itemType = ItemType.FINISHED_PRODUCT,
                itemClassCode = "50131700",
                originCountryCode = "KE",
                packagingUnitCode = "PK",
                quantityUnitCode = "U",
                taxType = TaxType.C_ZERO_RATED,
                unitPriceCents = 6_500L,
                isQuickAdd = true,
                quickAddOrder = 3,
                primaryBarcode = "6161100100015",
                primaryBarcodeFormat = BarcodeFormat.EAN_13,
            ),
            openingStockMilli = 30_000L,
        ),
        SeedSpec(
            params = CreateItemParams(
                sku = "SKU-BREAD-400",
                name = "White Bread 400g",
                kraItemCode = "KE2PK0000002",
                itemType = ItemType.FINISHED_PRODUCT,
                itemClassCode = "50181900",
                originCountryCode = "KE",
                packagingUnitCode = "PK",
                quantityUnitCode = "U",
                taxType = TaxType.C_ZERO_RATED,
                unitPriceCents = 6_500L,
                isQuickAdd = true,
                quickAddOrder = 4,
                primaryBarcode = "6161100100022",
                primaryBarcodeFormat = BarcodeFormat.EAN_13,
            ),
            openingStockMilli = 24_000L,
        ),
        SeedSpec(
            params = CreateItemParams(
                sku = "SKU-SUGAR-1KG",
                name = "Granulated Sugar 1kg",
                kraItemCode = "KE2PK0000003",
                itemType = ItemType.FINISHED_PRODUCT,
                itemClassCode = "50161509",
                originCountryCode = "KE",
                packagingUnitCode = "PK",
                quantityUnitCode = "KG",
                taxType = TaxType.B_VAT_16,
                unitPriceCents = 17_500L,
                isQuickAdd = true,
                quickAddOrder = 5,
                primaryBarcode = "6161100100039",
                primaryBarcodeFormat = BarcodeFormat.EAN_13,
            ),
            openingStockMilli = 50_000L,
        ),
        SeedSpec(
            params = CreateItemParams(
                sku = "SKU-SODA-500",
                name = "Soda 500ml",
                kraItemCode = "KE2BO0000006",
                itemType = ItemType.FINISHED_PRODUCT,
                itemClassCode = "50202300",
                originCountryCode = "KE",
                packagingUnitCode = "BO",
                quantityUnitCode = "U",
                taxType = TaxType.B_VAT_16,
                unitPriceCents = 7_000L,
                isQuickAdd = true,
                quickAddOrder = 6,
                primaryBarcode = "6161100100060",
                primaryBarcodeFormat = BarcodeFormat.EAN_13,
            ),
            openingStockMilli = 48_000L,
        ),
        SeedSpec(
            params = CreateItemParams(
                sku = "SKU-UNGA-2KG",
                name = "Maize Flour 2kg",
                kraItemCode = "KE2PK0000004",
                itemType = ItemType.FINISHED_PRODUCT,
                itemClassCode = "50221100",
                originCountryCode = "KE",
                packagingUnitCode = "PK",
                quantityUnitCode = "U",
                taxType = TaxType.C_ZERO_RATED,
                unitPriceCents = 16_000L,
                isQuickAdd = false,
                primaryBarcode = "6161100100046",
                primaryBarcodeFormat = BarcodeFormat.EAN_13,
            ),
            openingStockMilli = 40_000L,
        ),
        SeedSpec(
            params = CreateItemParams(
                sku = "SKU-OIL-1L",
                name = "Cooking Oil 1L",
                kraItemCode = "KE2BO0000005",
                itemType = ItemType.FINISHED_PRODUCT,
                itemClassCode = "50151500",
                originCountryCode = "KE",
                packagingUnitCode = "BO",
                quantityUnitCode = "LTR",
                taxType = TaxType.B_VAT_16,
                unitPriceCents = 32_000L,
                isQuickAdd = false,
                primaryBarcode = "6161100100053",
                primaryBarcodeFormat = BarcodeFormat.EAN_13,
            ),
            openingStockMilli = 20_000L,
        ),
        SeedSpec(
            params = CreateItemParams(
                sku = "SKU-TEA-250",
                name = "Tea Leaves 250g",
                kraItemCode = "KE2PK0000007",
                itemType = ItemType.FINISHED_PRODUCT,
                itemClassCode = "50201700",
                originCountryCode = "KE",
                packagingUnitCode = "PK",
                quantityUnitCode = "U",
                taxType = TaxType.B_VAT_16,
                unitPriceCents = 14_500L,
                isQuickAdd = false,
                primaryBarcode = "6161100100077",
                primaryBarcodeFormat = BarcodeFormat.EAN_13,
            ),
            openingStockMilli = 30_000L,
        ),
        SeedSpec(
            params = CreateItemParams(
                sku = "SKU-SOAP-800",
                name = "Washing Bar Soap 800g",
                kraItemCode = "KE2NT0000008",
                itemType = ItemType.FINISHED_PRODUCT,
                itemClassCode = "47131800",
                originCountryCode = "KE",
                packagingUnitCode = "NT",
                quantityUnitCode = "U",
                taxType = TaxType.B_VAT_16,
                unitPriceCents = 18_000L,
                isQuickAdd = false,
                primaryBarcode = "6161100100084",
                primaryBarcodeFormat = BarcodeFormat.EAN_13,
            ),
            openingStockMilli = 36_000L,
        ),
    )
}
