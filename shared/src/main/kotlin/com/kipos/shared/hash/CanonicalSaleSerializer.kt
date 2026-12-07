package com.kipos.shared.hash

import com.kipos.shared.model.PaymentMethod
import com.kipos.shared.model.PaymentRecord
import com.kipos.shared.model.ReceiptType
import com.kipos.shared.model.SaleAggregate
import com.kipos.shared.model.SaleItemRecord
import com.kipos.shared.model.SaleRecord
import com.kipos.shared.model.SaleType
import com.kipos.shared.model.TaxType
import java.io.ByteArrayOutputStream

data class CanonicalSaleItemInput(
    val saleItemId: String,
    val lineNumber: Int,
    val itemId: String,
    val itemNameSnapshot: String,
    val kraItemCodeSnapshot: String?,
    val quantityUnitCodeSnapshot: String,
    val quantityMilli: Long,
    val unitPriceCents: Long,
    val taxTypeCode: TaxType,
    val taxRateBps: Int,
    val netAmountCents: Long,
    val taxAmountCents: Long,
    val grossAmountCents: Long,
)

data class CanonicalPaymentInput(
    val paymentId: String,
    val method: PaymentMethod,
    val amountCents: Long,
)

data class CanonicalSaleInput(
    val saleId: String,
    val deviceId: String,
    val cashierId: String,
    val receiptSequence: Long,
    val saleTypeCode: SaleType,
    val receiptTypeCode: ReceiptType,
    val originalSaleId: String?,
    val customerPin: String?,
    val customerName: String?,
    val subtotalNetCents: Long,
    val totalTaxCents: Long,
    val totalGrossCents: Long,
    val deviceTimestamp: String,
    val prevHash: String,
    val items: List<CanonicalSaleItemInput>,
    val payments: List<CanonicalPaymentInput>,
)

/**
 * Unambiguous UTF-8 length-prefixed serializer (`"<byteLen>:<utf8>"`, `NULL` -> `"-1:"`, `""` -> `"0:"`)
 * over immutable sale, line-item, and payment core fields ONLY.
 *
 * Mutable M-Pesa reconciliation columns (`verificationStatus`, `mpesaReference`, `mpesaPhone`,
 * `checkoutRequestId`) are intentionally excluded so post-sale M-Pesa reconciliation never
 * invalidates `entryHash`.
 */
object CanonicalSaleSerializer {
    fun serialize(aggregate: SaleAggregate): ByteArray =
        serialize(aggregate.toCanonicalInput())

    fun serialize(input: CanonicalSaleInput): ByteArray {
        val out = ByteArrayOutputStream(512)

        // 1. Sale header (fixed order)
        writeField(out, input.saleId)
        writeField(out, input.deviceId)
        writeField(out, input.cashierId)
        writeLong(out, input.receiptSequence)
        writeField(out, input.saleTypeCode.code)
        writeField(out, input.receiptTypeCode.code)
        writeNullableField(out, input.originalSaleId)
        writeNullableField(out, input.customerPin)
        writeNullableField(out, input.customerName)
        writeLong(out, input.subtotalNetCents)
        writeLong(out, input.totalTaxCents)
        writeLong(out, input.totalGrossCents)
        writeField(out, input.deviceTimestamp)
        writeField(out, input.prevHash)

        // 2. Line items sorted by lineNumber ASC
        val sortedItems = input.items.sortedBy { it.lineNumber }
        writeInt(out, sortedItems.size)
        for (item in sortedItems) {
            writeField(out, item.saleItemId)
            writeInt(out, item.lineNumber)
            writeField(out, item.itemId)
            writeField(out, item.itemNameSnapshot)
            writeNullableField(out, item.kraItemCodeSnapshot)
            writeField(out, item.quantityUnitCodeSnapshot)
            writeLong(out, item.quantityMilli)
            writeLong(out, item.unitPriceCents)
            writeField(out, item.taxTypeCode.code)
            writeInt(out, item.taxRateBps)
            writeLong(out, item.netAmountCents)
            writeLong(out, item.taxAmountCents)
            writeLong(out, item.grossAmountCents)
        }

        // 3. Payments sorted by paymentId ASC (immutable columns only)
        val sortedPayments = input.payments.sortedBy { it.paymentId }
        writeInt(out, sortedPayments.size)
        for (payment in sortedPayments) {
            writeField(out, payment.paymentId)
            writeField(out, payment.method.name)
            writeLong(out, payment.amountCents)
        }

        return out.toByteArray()
    }

    fun SaleAggregate.toCanonicalInput(): CanonicalSaleInput =
        CanonicalSaleInput(
            saleId = sale.saleId,
            deviceId = sale.deviceId,
            cashierId = sale.cashierId,
            receiptSequence = sale.receiptSequence,
            saleTypeCode = sale.saleTypeCode,
            receiptTypeCode = sale.receiptTypeCode,
            originalSaleId = sale.originalSaleId,
            customerPin = sale.customerPin,
            customerName = sale.customerName,
            subtotalNetCents = sale.subtotalNetCents,
            totalTaxCents = sale.totalTaxCents,
            totalGrossCents = sale.totalGrossCents,
            deviceTimestamp = sale.deviceTimestamp,
            prevHash = sale.prevHash,
            items = items.map { it.toCanonicalInput() },
            payments = payments.map { it.toCanonicalInput() },
        )

    fun SaleRecord.toCanonicalInput(
        items: List<SaleItemRecord>,
        payments: List<PaymentRecord>,
    ): CanonicalSaleInput =
        SaleAggregate(this, items, payments).toCanonicalInput()

    fun SaleItemRecord.toCanonicalInput(): CanonicalSaleItemInput =
        CanonicalSaleItemInput(
            saleItemId = saleItemId,
            lineNumber = lineNumber,
            itemId = itemId,
            itemNameSnapshot = itemNameSnapshot,
            kraItemCodeSnapshot = kraItemCodeSnapshot,
            quantityUnitCodeSnapshot = quantityUnitCodeSnapshot,
            quantityMilli = quantityMilli,
            unitPriceCents = unitPriceCents,
            taxTypeCode = taxTypeCode,
            taxRateBps = taxRateBps,
            netAmountCents = netAmountCents,
            taxAmountCents = taxAmountCents,
            grossAmountCents = grossAmountCents,
        )

    fun PaymentRecord.toCanonicalInput(): CanonicalPaymentInput =
        CanonicalPaymentInput(
            paymentId = paymentId,
            method = method,
            amountCents = amountCents,
        )

    private fun writeInt(out: ByteArrayOutputStream, value: Int) =
        writeField(out, value.toString())

    private fun writeLong(out: ByteArrayOutputStream, value: Long) =
        writeField(out, value.toString())

    private fun writeNullableField(out: ByteArrayOutputStream, value: String?) {
        if (value == null) {
            out.write(NULL_TOKEN)
        } else {
            writeField(out, value)
        }
    }

    private fun writeField(out: ByteArrayOutputStream, value: String) {
        val bytes = value.toByteArray(Charsets.UTF_8)
        val prefix = "${bytes.size}:".toByteArray(Charsets.US_ASCII)
        out.write(prefix)
        out.write(bytes)
    }

    private val NULL_TOKEN = "-1:".toByteArray(Charsets.US_ASCII)
}
