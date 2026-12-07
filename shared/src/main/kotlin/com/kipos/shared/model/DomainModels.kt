package com.kipos.shared.model

import kotlinx.serialization.Serializable

@Serializable
data class SaleRecord(
    val saleId: String,
    val deviceId: String,
    val cashierId: String,
    val receiptSequence: Long,
    val saleTypeCode: SaleType,
    val receiptTypeCode: ReceiptType,
    val originalSaleId: String? = null,
    val customerPin: String? = null,
    val customerName: String? = null,
    val subtotalNetCents: Long,
    val totalTaxCents: Long,
    val totalGrossCents: Long,
    val cashTenderedCents: Long? = null,
    val changeCents: Long? = null,
    val deviceTimestamp: String,
    val createdAt: String,
    val prevHash: String,
    val entryHash: String,
) {
    init {
        require(receiptSequence > 0L) { "receiptSequence must be > 0" }
        require(subtotalNetCents >= 0L) { "subtotalNetCents must be >= 0" }
        require(totalTaxCents >= 0L) { "totalTaxCents must be >= 0" }
        require(totalGrossCents >= 0L) { "totalGrossCents must be >= 0" }
        require(subtotalNetCents + totalTaxCents == totalGrossCents) {
            "subtotalNetCents ($subtotalNetCents) + totalTaxCents ($totalTaxCents) must equal totalGrossCents ($totalGrossCents)"
        }
        require(receiptTypeCode != ReceiptType.REFUND || !originalSaleId.isNullOrBlank()) {
            "Refund receipts require originalSaleId"
        }
    }

    fun kraCombinedReceiptCode(): String = toKraCombinedReceiptCode(saleTypeCode, receiptTypeCode)
}

@Serializable
data class SaleItemRecord(
    val saleItemId: String,
    val saleId: String,
    val lineNumber: Int,
    val itemId: String,
    val itemNameSnapshot: String,
    val kraItemCodeSnapshot: String? = null,
    val quantityUnitCodeSnapshot: String,
    val quantityMilli: Long,
    val unitPriceCents: Long,
    val taxTypeCode: TaxType,
    val taxRateBps: Int,
    val netAmountCents: Long,
    val taxAmountCents: Long,
    val grossAmountCents: Long,
) {
    init {
        require(lineNumber > 0) { "lineNumber must be > 0" }
        require(quantityMilli > 0L) { "quantityMilli must be > 0" }
        require(unitPriceCents >= 0L) { "unitPriceCents must be >= 0" }
        require(taxRateBps >= 0) { "taxRateBps must be >= 0" }
        require(netAmountCents >= 0L && taxAmountCents >= 0L && grossAmountCents >= 0L) {
            "Line amounts must be non-negative"
        }
        require(netAmountCents + taxAmountCents == grossAmountCents) {
            "netAmountCents + taxAmountCents must equal grossAmountCents"
        }
    }
}

@Serializable
data class PaymentRecord(
    val paymentId: String,
    val saleId: String,
    val method: PaymentMethod,
    val amountCents: Long,
    val mpesaReference: String? = null,
    val mpesaPhone: String? = null,
    val verificationStatus: PaymentVerificationStatus = PaymentVerificationStatus.NOT_APPLICABLE,
    val checkoutRequestId: String? = null,
    val createdAt: String,
) {
    init {
        require(amountCents >= 0L) { "payment amountCents must be >= 0" }
        require(mpesaReference == null || mpesaReference.trim().isNotEmpty()) {
            "mpesaReference must be null or non-blank"
        }
    }
}

@Serializable
data class SaleAggregate(
    val sale: SaleRecord,
    val items: List<SaleItemRecord>,
    val payments: List<PaymentRecord>,
) {
    init {
        require(items.isNotEmpty()) { "SaleAggregate must contain at least one item" }
        require(payments.isNotEmpty()) { "SaleAggregate must contain at least one payment" }
        val paymentSum = payments.sumOf { it.amountCents }
        require(paymentSum == sale.totalGrossCents) {
            "Sum of payments ($paymentSum) must equal sale totalGrossCents (${sale.totalGrossCents})"
        }
        if (sale.totalGrossCents > 0L) {
            require(payments.all { it.amountCents > 0L }) {
                "Each payment row on a positive-total sale must have amountCents > 0"
            }
        }
    }
}

@Serializable
data class FiscalResultRecord(
    val saleId: String,
    val etimsRcptNo: Long? = null,
    val etimsInvcNo: Long? = null,
    val etimsCuSerial: String? = null,
    val etimsIntrlData: String? = null,
    val etimsReceiptSign: String? = null,
    val etimsQrCodeUrl: String? = null,
    val fiscalMode: FiscalMode,
    val receivedAt: String,
)

@Serializable
data class ItemRecord(
    val itemId: String,
    val sku: String,
    val name: String,
    val kraItemCode: String? = null,
    val itemTypeCode: ItemType,
    val itemClassCode: String,
    val originCountryCode: String = "KE",
    val packagingUnitCode: String = "NT",
    val quantityUnitCode: String = "U",
    val taxTypeCode: TaxType,
    val taxRateBps: Int,
    val unitPriceCents: Long,
    val taxInclusive: Boolean = true,
    val isQuickAdd: Boolean = false,
    val quickAddOrder: Int = 0,
    val active: Boolean = true,
    val kraRegistered: Boolean = false,
    val createdAt: String,
    val updatedAt: String,
) {
    init {
        require(MoneyAndQuantity.isValidItemClassCode(itemClassCode)) {
            "itemClassCode must be 8-10 numeric digits, got: '$itemClassCode'"
        }
        require(unitPriceCents >= 0L) { "unitPriceCents must be >= 0" }
        require(taxRateBps >= 0) { "taxRateBps must be >= 0" }
    }
}

@Serializable
data class StockMovementRecord(
    val movementId: String,
    val itemId: String,
    val movementType: MovementType,
    val quantityMilli: Long,
    val referenceSaleId: String? = null,
    val note: String? = null,
    val cashierId: String,
    val createdAt: String,
    val kraReportedAt: String? = null,
) {
    init {
        require(movementType.isValidQuantity(quantityMilli)) {
            "Invalid quantityMilli ($quantityMilli) for movementType $movementType"
        }
    }
}

@Serializable
data class KraCodeItem(
    val codeGroup: String,
    val code: String,
    val name: String,
    val description: String? = null,
    val sortOrder: Int = 0,
)
