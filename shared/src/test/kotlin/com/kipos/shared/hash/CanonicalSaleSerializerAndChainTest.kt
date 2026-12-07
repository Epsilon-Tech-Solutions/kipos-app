package com.kipos.shared.hash

import com.kipos.shared.model.PaymentMethod
import com.kipos.shared.model.PaymentRecord
import com.kipos.shared.model.PaymentVerificationStatus
import com.kipos.shared.model.ReceiptType
import com.kipos.shared.model.SaleAggregate
import com.kipos.shared.model.SaleItemRecord
import com.kipos.shared.model.SaleRecord
import com.kipos.shared.model.SaleType
import com.kipos.shared.model.TaxType
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class CanonicalSaleSerializerAndChainTest {

    private val signer = JvmHmacSigner.fromUtf8Secret("test-keystore-hmac-secret-key-256")

    private fun sampleAggregate(
        saleId: String = "sale-1",
        seq: Long = 1L,
        prevHash: String = HmacChainVerifier.GENESIS_HASH,
        customerName: String? = "Jane Wanjiku",
        mpesaStatus: PaymentVerificationStatus = PaymentVerificationStatus.UNVERIFIED_OFFLINE,
        mpesaRef: String? = null,
        mpesaPhone: String? = "254712345678",
        checkoutReqId: String? = null,
    ): SaleAggregate {
        val items = listOf(
            SaleItemRecord(
                saleItemId = "$saleId-item-1",
                saleId = saleId,
                lineNumber = 1,
                itemId = "item-sugar",
                itemNameSnapshot = "Sugar 1kg",
                kraItemCodeSnapshot = "KE2NT0001",
                quantityUnitCodeSnapshot = "KG",
                quantityMilli = 1_000L,
                unitPriceCents = 18_000L,
                taxTypeCode = TaxType.B_VAT_16,
                taxRateBps = 1600,
                netAmountCents = 15_517L,
                taxAmountCents = 2_483L,
                grossAmountCents = 18_000L,
            ),
        )
        val payments = listOf(
            PaymentRecord(
                paymentId = "$saleId-pay-1",
                saleId = saleId,
                method = PaymentMethod.MPESA,
                amountCents = 18_000L,
                mpesaReference = mpesaRef,
                mpesaPhone = mpesaPhone,
                verificationStatus = mpesaStatus,
                checkoutRequestId = checkoutReqId,
                createdAt = "2026-12-04T12:00:00.000Z",
            ),
        )
        val draftSale = SaleRecord(
            saleId = saleId,
            deviceId = "dev-1",
            cashierId = "user-1",
            receiptSequence = seq,
            saleTypeCode = SaleType.NORMAL,
            receiptTypeCode = ReceiptType.SALE,
            originalSaleId = null,
            customerPin = null,
            customerName = customerName,
            subtotalNetCents = 15_517L,
            totalTaxCents = 2_483L,
            totalGrossCents = 18_000L,
            deviceTimestamp = "2026-12-04T12:00:00.000Z",
            createdAt = "2026-12-04T12:00:00.000Z",
            prevHash = prevHash,
            entryHash = "placeholder",
        )
        val tempAggregate = SaleAggregate(draftSale, items, payments)
        val hash = HmacChainVerifier.computeEntryHash(tempAggregate, signer)
        return tempAggregate.copy(sale = draftSale.copy(entryHash = hash))
    }

    @Test
    fun `mutating M-Pesa reconciliation fields does not change canonical bytes or entryHash`() {
        val offline = sampleAggregate(
            mpesaStatus = PaymentVerificationStatus.UNVERIFIED_OFFLINE,
            mpesaRef = null,
            mpesaPhone = null,
            checkoutReqId = null,
        )
        val reconciled = sampleAggregate(
            mpesaStatus = PaymentVerificationStatus.VERIFIED,
            mpesaRef = "SLK89XYZ12",
            mpesaPhone = "254700000001",
            checkoutReqId = "ws_CO_123456",
        )

        assertArrayEquals(
            CanonicalSaleSerializer.serialize(offline),
            CanonicalSaleSerializer.serialize(reconciled),
        )
        assertEquals(offline.sale.entryHash, reconciled.sale.entryHash)
        assertTrue(HmacChainVerifier.verifyEntry(reconciled, signer))
    }

    @Test
    fun `length-prefixed serialization distinguishes null vs empty and resists delimiter injection`() {
        val withNull = sampleAggregate(customerName = null)
        val withEmpty = sampleAggregate(customerName = "")
        assertNotEquals(withNull.sale.entryHash, withEmpty.sale.entryHash)

        val injectionA = sampleAggregate(customerName = "Alice:5:Bob|-1:")
        val injectionB = sampleAggregate(customerName = "Alice")
        assertNotEquals(injectionA.sale.entryHash, injectionB.sale.entryHash)
        assertTrue(HmacChainVerifier.verifyEntry(injectionA, signer))
    }

    @Test
    fun `hash chain verifier validates contiguous chain and detects gaps or tampering`() {
        val sale1 = sampleAggregate(saleId = "s1", seq = 1L, prevHash = HmacChainVerifier.GENESIS_HASH)
        val sale2 = sampleAggregate(saleId = "s2", seq = 2L, prevHash = sale1.sale.entryHash)
        val sale3 = sampleAggregate(saleId = "s3", seq = 3L, prevHash = sale2.sale.entryHash)

        val validResult = HmacChainVerifier.verifyChain(listOf(sale1, sale2, sale3), signer = signer)
        assertTrue(validResult.valid)
        assertEquals(3, validResult.verifiedCount)
        assertEquals(sale3.sale.entryHash, validResult.finalHeadHash)
        assertEquals(3L, validResult.finalSequence)

        // Sequence gap
        val gapResult = HmacChainVerifier.verifyChain(listOf(sale1, sale3), signer = signer)
        assertFalse(gapResult.valid)
        assertEquals("s3", gapResult.failedSaleId)

        // Tampered amount + payment (consistent totals, invalid HMAC)
        val tamperedSale2 = sale2.copy(
            sale = sale2.sale.copy(
                subtotalNetCents = sale2.sale.subtotalNetCents + 100L,
                totalGrossCents = sale2.sale.totalGrossCents + 100L,
            ),
            payments = listOf(
                sale2.payments.single().copy(amountCents = sale2.payments.single().amountCents + 100L),
            ),
        )
        val tamperedResult = HmacChainVerifier.verifyChain(listOf(sale1, tamperedSale2), signer = signer)
        assertFalse(tamperedResult.valid)
        assertEquals("s2", tamperedResult.failedSaleId)

        // Tampered customer name (non-financial field)
        val tamperedCustomer = sale2.copy(
            sale = sale2.sale.copy(customerName = "Evil Attacker"),
        )
        val tamperedCustomerResult = HmacChainVerifier.verifyChain(listOf(sale1, tamperedCustomer), signer = signer)
        assertFalse(tamperedCustomerResult.valid)
        assertEquals("s2", tamperedCustomerResult.failedSaleId)
    }
}
