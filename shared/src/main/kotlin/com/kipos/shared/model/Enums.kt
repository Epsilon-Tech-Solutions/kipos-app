package com.kipos.shared.model

import kotlinx.serialization.Serializable

@Serializable
enum class FiscalPattern {
    PATTERN_A_VSCU,
    PATTERN_B_OSCU,
}

@Serializable
enum class FiscalMode {
    VSCU,
    OSCU,
    SIMULATOR,
}

@Serializable
enum class SaleType(val code: String, val label: String) {
    NORMAL("N", "Normal"),
    COPY("C", "Copy"),
    TRAINING("T", "Training"),
    PROFORMA("P", "Proforma");

    val affectsInventoryAndRevenue: Boolean
        get() = this == NORMAL

    companion object {
        fun fromCode(code: String): SaleType =
            entries.firstOrNull { it.code == code }
                ?: throw IllegalArgumentException("Unknown SaleType code: $code")
    }
}

@Serializable
enum class ReceiptType(val code: String, val label: String) {
    SALE("S", "Sale"),
    REFUND("R", "Refund / Credit Note");

    companion object {
        fun fromCode(code: String): ReceiptType =
            entries.firstOrNull { it.code == code }
                ?: throw IllegalArgumentException("Unknown ReceiptType code: $code")
    }
}

fun toKraCombinedReceiptCode(saleType: SaleType, receiptType: ReceiptType): String =
    "${saleType.code}${receiptType.code}"

@Serializable
enum class TaxType(
    val code: String,
    val label: String,
    val defaultRateBps: Int,
) {
    A_EXEMPT("A", "Exempt (0%)", 0),
    B_VAT_16("B", "VAT Standard (16%)", 1600),
    C_ZERO_RATED("C", "Zero-Rated (0%)", 0),
    D_NON_VAT("D", "Non-VAT (0%)", 0),
    E_VAT_8("E", "VAT Reduced (8%)", 800);

    companion object {
        fun fromCode(code: String): TaxType =
            entries.firstOrNull { it.code == code }
                ?: throw IllegalArgumentException("Unknown TaxType code: $code")
    }
}

@Serializable
enum class TaxRoundingMode {
    PER_LINE_HALF_UP,
    PER_INVOICE_HALF_UP,
}

@Serializable
enum class PaymentMethod {
    CASH,
    MPESA,
    CREDIT,
}

@Serializable
enum class PaymentVerificationStatus {
    NOT_APPLICABLE,
    PENDING_STK,
    UNVERIFIED_OFFLINE,
    VERIFIED,
    FAILED,
}

@Serializable
enum class MovementType(val isInbound: Boolean, val kraSarTyCd: String) {
    OPENING(true, "01"),
    PURCHASE(true, "02"),
    RETURN_IN(true, "03"),
    ADJUSTMENT_IN(true, "06"),
    SALE(false, "11"),
    RETURN_OUT(false, "12"),
    ADJUSTMENT_OUT(false, "16"),
    DAMAGE_LOSS(false, "15");

    fun isValidQuantity(quantityMilli: Long): Boolean =
        quantityMilli != 0L && (if (isInbound) quantityMilli > 0L else quantityMilli < 0L)
}

@Serializable
enum class QueueStatus {
    PENDING,
    IN_FLIGHT,
    SYNCED,
    FAILED_RETRYABLE,
    DEAD_LETTER,
}

@Serializable
enum class UserRole {
    OWNER,
    MANAGER,
    CASHIER,
}

@Serializable
enum class ItemType(val code: String, val label: String) {
    RAW_MATERIAL("1", "Raw Material"),
    FINISHED_PRODUCT("2", "Finished Product"),
    SERVICE("3", "Service");

    companion object {
        fun fromCode(code: String): ItemType =
            entries.firstOrNull { it.code == code }
                ?: throw IllegalArgumentException("Unknown ItemType code: $code")
    }
}

@Serializable
enum class OnboardingStepStatus {
    NOT_STARTED,
    IN_PROGRESS,
    COMPLETED,
}

@Serializable
enum class ChainAuditStatus {
    VERIFIED,
    GENESIS_ESTABLISHED,
    REPLAY_IDEMPOTENT,
    CHAIN_TAMPER_DETECTED,
    SEQUENCE_GAP_DETECTED,
}

@Serializable
enum class TelemetrySeverity {
    INFO,
    WARN,
    ERROR,
    CRITICAL,
}

@Serializable
enum class DeviceIntegrityStatus {
    UNKNOWN,
    MEETS_DEVICE_INTEGRITY,
    MEETS_BASIC_INTEGRITY,
    FAILED_OR_ROOTED,
    UNAVAILABLE,
}
