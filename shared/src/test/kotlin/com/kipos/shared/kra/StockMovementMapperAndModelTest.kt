package com.kipos.shared.kra

import com.kipos.shared.model.ItemRecord
import com.kipos.shared.model.ItemType
import com.kipos.shared.model.MoneyAndQuantity
import com.kipos.shared.model.MovementType
import com.kipos.shared.model.StockMovementRecord
import com.kipos.shared.model.TaxType
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class StockMovementMapperAndModelTest {

    private val sampleItem = ItemRecord(
        itemId = "item-1",
        sku = "SKU-001",
        name = "Sugar 1kg",
        kraItemCode = "KE2NT0001",
        itemTypeCode = ItemType.FINISHED_PRODUCT,
        itemClassCode = "50161509",
        originCountryCode = "KE",
        packagingUnitCode = "NT",
        quantityUnitCode = "KG",
        taxTypeCode = TaxType.B_VAT_16,
        taxRateBps = 1600,
        unitPriceCents = 18_000L,
        createdAt = "2026-12-04T10:00:00Z",
        updatedAt = "2026-12-04T10:00:00Z",
    )

    @Test
    fun `enforces positive and negative milli-unit sign conventions per movement type`() {
        for (type in MovementType.entries) {
            assertFalse(type.isValidQuantity(0L))
            if (type.isInbound) {
                assertTrue(type.isValidQuantity(1500L))
                assertFalse(type.isValidQuantity(-1500L))
            } else {
                assertTrue(type.isValidQuantity(-1500L))
                assertFalse(type.isValidQuantity(1500L))
            }
        }

        assertThrows(IllegalArgumentException::class.java) {
            StockMovementRecord(
                movementId = "m-bad",
                itemId = "item-1",
                movementType = MovementType.SALE,
                quantityMilli = 1_000L, // invalid positive for SALE
                cashierId = "u1",
                createdAt = "2026-12-04T10:00:00Z",
            )
        }
    }

    @Test
    fun `maps stock movement to KRA insertStockIO with EAT date and positive magnitude`() {
        val movement = StockMovementRecord(
            movementId = "m-1",
            itemId = "item-1",
            movementType = MovementType.SALE,
            quantityMilli = -2_500L,
            referenceSaleId = "sale-1",
            note = "POS Sale",
            cashierId = "cashier-1",
            createdAt = "2026-12-04T21:15:00Z", // 2026-12-05 00:15 EAT
        )

        val kraReq = StockMovementMapper.toKraStockIoRequest(
            tin = "P051234567X",
            bhfId = "00",
            sarNo = 42L,
            movement = movement,
            item = sampleItem,
            operatorName = "Amina",
        )

        assertEquals("11", kraReq.sarTyCd)
        assertEquals("20261205", kraReq.ocrnDt)
        assertEquals(2.5, kraReq.itemList.single().qty)
        assertEquals(180.0, kraReq.itemList.single().prc)
    }

    @Test
    fun `money quantity and KRA code list helpers validate cleanly`() {
        assertEquals(18_550L, MoneyAndQuantity.parseKesToCents("185.50"))
        assertEquals("185.50", MoneyAndQuantity.formatKes(18_550L))
        assertEquals(1_500L, MoneyAndQuantity.parseQuantityToMilli("1.5"))
        assertEquals("1.5", MoneyAndQuantity.formatMilliUnits(1_500L))
        assertEquals("ABC123", MoneyAndQuantity.normalizeMpesaReference("  abc123 "))
        assertEquals(null, MoneyAndQuantity.normalizeMpesaReference("   "))
        assertTrue(MoneyAndQuantity.isValidItemClassCode("50161509"))
        assertFalse(MoneyAndQuantity.isValidItemClassCode("5016150"))
        assertTrue(MoneyAndQuantity.isValidKraPin("P051234567X"))
        assertTrue(KraDefaultCodeLists.ALL_DEFAULTS.isNotEmpty())
    }
}
