package com.kipos.backend

import com.kipos.shared.hash.CanonicalSaleItemInput
import com.kipos.shared.hash.CanonicalSaleSerializer
import com.kipos.shared.hash.HmacChainVerifier
import com.kipos.shared.hash.HmacSigner
import com.kipos.shared.hash.JvmHmacSigner
import com.kipos.shared.model.PaymentMethod
import com.kipos.shared.model.PaymentVerificationStatus
import com.kipos.shared.model.ReceiptType
import com.kipos.shared.model.SaleType
import com.kipos.shared.model.TaxRoundingMode
import com.kipos.shared.model.TaxType
import com.kipos.shared.protocol.SyncPaymentDto
import com.kipos.shared.protocol.SyncSaleDto
import com.kipos.shared.protocol.SyncSaleItemDto
import com.kipos.shared.tax.TaxCalculator
import com.kipos.shared.tax.TaxLineInput

object TestFixtures {
    const val TEST_HMAC_SECRET = "test-device-keystore-hmac-secret-32b"
    val TEST_SIGNER: HmacSigner = JvmHmacSigner.fromUtf8Secret(TEST_HMAC_SECRET)

    fun buildSignedSale(
        saleId: String,
        deviceId: String = "device-demo-001",
        cashierId: String = "cashier-001",
        cashierName: String = "Jane Wanjiku",
        receiptSequence: Long,
        prevHash: String = HmacChainVerifier.GENESIS_HASH,
        saleTypeCode: SaleType = SaleType.NORMAL,
        receiptTypeCode: ReceiptType = ReceiptType.SALE,
        originalSaleId: String? = null,
        itemId: String = "item-sugar-1kg",
        itemName: String = "Kabras Sugar 1kg",
        kraItemCode: String = "KE2NT000001",
        itemClassCode: String = "50161509",
        quantityMilli: Long = 1000L,
        unitPriceCents: Long = 18_500L,
        taxType: TaxType = TaxType.B_VAT_16,
        taxInclusive: Boolean = true,
        paymentMethod: PaymentMethod = PaymentMethod.CASH,
        deviceTimestamp: String = "2026-12-04T10:15:30Z",
        signer: HmacSigner = TEST_SIGNER,
        overrideTaxCents: Long? = null,
    ): SyncSaleDto {
        val calc = TaxCalculator.calculateInvoice(
            inputs = listOf(
                TaxLineInput(
                    lineNumber = 1,
                    itemId = itemId,
                    unitPriceCents = unitPriceCents,
                    quantityMilli = quantityMilli,
                    taxType = taxType,
                    taxRateBps = taxType.defaultRateBps,
                    taxInclusive = taxInclusive,
                ),
            ),
            roundingMode = TaxRoundingMode.PER_LINE_HALF_UP,
        )
        val line = calc.lines.single()
        val lineTax = overrideTaxCents ?: line.taxAmountCents
        val lineNet = if (overrideTaxCents != null) line.grossAmountCents - overrideTaxCents else line.netAmountCents
        val lineGross = lineNet + lineTax

        val saleItemId = "$saleId-line-1"
        val paymentId = "$saleId-pay-1"

        val canonicalInput = com.kipos.shared.hash.CanonicalSaleInput(
            saleId = saleId,
            deviceId = deviceId,
            cashierId = cashierId,
            receiptSequence = receiptSequence,
            saleTypeCode = saleTypeCode,
            receiptTypeCode = receiptTypeCode,
            originalSaleId = originalSaleId,
            customerPin = null,
            customerName = null,
            subtotalNetCents = lineNet,
            totalTaxCents = lineTax,
            totalGrossCents = lineGross,
            deviceTimestamp = deviceTimestamp,
            prevHash = prevHash,
            items = listOf(
                CanonicalSaleItemInput(
                    saleItemId = saleItemId,
                    lineNumber = 1,
                    itemId = itemId,
                    itemNameSnapshot = itemName,
                    kraItemCodeSnapshot = kraItemCode,
                    quantityUnitCodeSnapshot = "U",
                    quantityMilli = quantityMilli,
                    unitPriceCents = unitPriceCents,
                    taxTypeCode = taxType,
                    taxRateBps = taxType.defaultRateBps,
                    netAmountCents = lineNet,
                    taxAmountCents = lineTax,
                    grossAmountCents = lineGross,
                ),
            ),
            payments = listOf(
                com.kipos.shared.hash.CanonicalPaymentInput(
                    paymentId = paymentId,
                    method = paymentMethod,
                    amountCents = lineGross,
                ),
            ),
        )
        val entryHash = HmacChainVerifier.computeEntryHash(canonicalInput, signer)

        return SyncSaleDto(
            saleId = saleId,
            deviceId = deviceId,
            cashierId = cashierId,
            cashierName = cashierName,
            receiptSequence = receiptSequence,
            saleTypeCode = saleTypeCode,
            receiptTypeCode = receiptTypeCode,
            originalSaleId = originalSaleId,
            subtotalNetCents = lineNet,
            totalTaxCents = lineTax,
            totalGrossCents = lineGross,
            deviceTimestamp = deviceTimestamp,
            prevHash = prevHash,
            entryHash = entryHash,
            items = listOf(
                SyncSaleItemDto(
                    saleItemId = saleItemId,
                    lineNumber = 1,
                    itemId = itemId,
                    itemNameSnapshot = itemName,
                    kraItemCodeSnapshot = kraItemCode,
                    itemClassCodeSnapshot = itemClassCode,
                    packagingUnitCodeSnapshot = "NT",
                    quantityUnitCodeSnapshot = "U",
                    quantityMilli = quantityMilli,
                    unitPriceCents = unitPriceCents,
                    taxTypeCode = taxType,
                    taxRateBps = taxType.defaultRateBps,
                    netAmountCents = lineNet,
                    taxAmountCents = lineTax,
                    grossAmountCents = lineGross,
                ),
            ),
            payments = listOf(
                SyncPaymentDto(
                    paymentId = paymentId,
                    method = paymentMethod,
                    amountCents = lineGross,
                    verificationStatus = if (paymentMethod == PaymentMethod.CASH) {
                        PaymentVerificationStatus.NOT_APPLICABLE
                    } else {
                        PaymentVerificationStatus.UNVERIFIED_OFFLINE
                    },
                ),
            ),
        )
    }
}
