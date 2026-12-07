package com.kipos.shared.protocol

import com.kipos.shared.model.ChainAuditStatus
import com.kipos.shared.model.FiscalMode
import com.kipos.shared.model.FiscalPattern
import com.kipos.shared.model.KraCodeItem
import com.kipos.shared.model.MovementType
import com.kipos.shared.model.OnboardingStepStatus
import com.kipos.shared.model.PaymentMethod
import com.kipos.shared.model.PaymentVerificationStatus
import com.kipos.shared.model.ReceiptType
import com.kipos.shared.model.SaleType
import com.kipos.shared.model.TaxRoundingMode
import com.kipos.shared.model.TaxType
import com.kipos.shared.model.TelemetrySeverity
import kotlinx.serialization.Serializable

// -----------------------------------------------------------------------------
// Common Error / Health / Time / Codes
// -----------------------------------------------------------------------------

@Serializable
data class ApiErrorResponse(
    val code: String,
    val message: String,
    val details: String? = null,
)

@Serializable
data class HealthResponse(
    val status: String,
    val fiscalMode: FiscalMode,
    val serverUtc: String,
    val version: String = "1.0.0",
)

@Serializable
data class ServerTimeResponse(
    val serverUtc: String,
)

@Serializable
data class CodeListsResponse(
    val serverUtc: String,
    val items: List<KraCodeItem>,
)

// -----------------------------------------------------------------------------
// Sales Sync (/api/v1/sync/sales)
// -----------------------------------------------------------------------------

@Serializable
data class SyncSalesBatchRequest(
    val merchantId: String,
    val branchId: String,
    val deviceId: String,
    val chainHeadHash: String,
    val fiscalPattern: FiscalPattern = FiscalPattern.PATTERN_A_VSCU,
    val taxRoundingMode: TaxRoundingMode = TaxRoundingMode.PER_LINE_HALF_UP,
    val sales: List<SyncSaleDto>,
)

@Serializable
data class SyncSaleDto(
    val saleId: String,
    val deviceId: String,
    val cashierId: String,
    val cashierName: String,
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
    val prevHash: String,
    val entryHash: String,
    val items: List<SyncSaleItemDto>,
    val payments: List<SyncPaymentDto>,
)

@Serializable
data class SyncSaleItemDto(
    val saleItemId: String,
    val lineNumber: Int,
    val itemId: String,
    val itemNameSnapshot: String,
    val kraItemCodeSnapshot: String? = null,
    val itemClassCodeSnapshot: String,
    val packagingUnitCodeSnapshot: String = "NT",
    val quantityUnitCodeSnapshot: String,
    val quantityMilli: Long,
    val unitPriceCents: Long,
    val taxTypeCode: TaxType,
    val taxRateBps: Int,
    val netAmountCents: Long,
    val taxAmountCents: Long,
    val grossAmountCents: Long,
)

@Serializable
data class SyncPaymentDto(
    val paymentId: String,
    val method: PaymentMethod,
    val amountCents: Long,
    val mpesaReference: String? = null,
    val mpesaPhone: String? = null,
    val verificationStatus: PaymentVerificationStatus,
    val checkoutRequestId: String? = null,
)

@Serializable
enum class SaleSyncDisposition {
    SYNCED,
    FAILED_RETRYABLE,
    REJECTED_DEAD_LETTER,
}

@Serializable
data class FiscalResultDto(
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
data class SyncSaleResultDto(
    val saleId: String,
    val receiptSequence: Long,
    val disposition: SaleSyncDisposition,
    val fiscalResult: FiscalResultDto? = null,
    val errorCode: String? = null,
    val errorMessage: String? = null,
    val idempotentReplay: Boolean = false,
)

@Serializable
data class SyncSalesBatchResponse(
    val serverUtc: String,
    val chainAuditStatus: ChainAuditStatus,
    val chainAuditMessage: String? = null,
    val verifiedHeadSequence: Long,
    val verifiedHeadHash: String,
    val results: List<SyncSaleResultDto>,
)

// -----------------------------------------------------------------------------
// Stock Movements Sync (/api/v1/sync/stock-movements)
// -----------------------------------------------------------------------------

@Serializable
data class SyncStockMovementsRequest(
    val merchantId: String,
    val branchId: String,
    val deviceId: String,
    val movements: List<StockMovementSyncDto>,
)

@Serializable
data class StockMovementSyncDto(
    val movementId: String,
    val itemId: String,
    val kraItemCode: String? = null,
    val itemClassCode: String,
    val itemName: String,
    val packagingUnitCode: String,
    val quantityUnitCode: String,
    val taxTypeCode: TaxType,
    val unitPriceCents: Long,
    val movementType: MovementType,
    val quantityMilli: Long,
    val referenceSaleId: String? = null,
    val note: String? = null,
    val cashierId: String,
    val cashierName: String,
    val createdAt: String,
)

@Serializable
data class StockMovementSyncResultDto(
    val movementId: String,
    val accepted: Boolean,
    val kraReportedAt: String? = null,
    val errorCode: String? = null,
    val errorMessage: String? = null,
)

@Serializable
data class SyncStockMovementsResponse(
    val serverUtc: String,
    val results: List<StockMovementSyncResultDto>,
)

// -----------------------------------------------------------------------------
// Item Registration (/api/v1/items/register)
// -----------------------------------------------------------------------------

@Serializable
data class RegisterItemRequest(
    val merchantId: String,
    val branchId: String,
    val deviceId: String,
    val itemId: String,
    val sku: String,
    val name: String,
    val kraItemCode: String,
    val itemTypeCode: String,
    val itemClassCode: String,
    val originCountryCode: String = "KE",
    val packagingUnitCode: String = "NT",
    val quantityUnitCode: String = "U",
    val taxTypeCode: TaxType,
    val unitPriceCents: Long,
    val barcode: String? = null,
    val operatorId: String,
    val operatorName: String,
)

@Serializable
data class RegisterItemResponse(
    val itemId: String,
    val kraItemCode: String,
    val registered: Boolean,
    val resultCode: String,
    val resultMessage: String,
    val serverUtc: String,
)

// -----------------------------------------------------------------------------
// M-Pesa Daraja (/api/v1/mpesa/*)
// -----------------------------------------------------------------------------

@Serializable
data class MpesaStkPushRequest(
    val merchantId: String,
    val branchId: String,
    val deviceId: String,
    val saleId: String,
    val paymentId: String,
    val phoneNumber: String,
    val amountCents: Long,
    val accountReference: String,
)

@Serializable
data class MpesaStkPushResponse(
    val paymentId: String,
    val checkoutRequestId: String,
    val merchantRequestId: String,
    val verificationStatus: PaymentVerificationStatus,
    val customerMessage: String,
)

@Serializable
data class MpesaCallbackRequest(
    val checkoutRequestId: String,
    val resultCode: Int,
    val resultDesc: String,
    val mpesaReceiptNumber: String? = null,
    val amountCents: Long? = null,
    val phoneNumber: String? = null,
)

@Serializable
data class MpesaCallbackResponse(
    val accepted: Boolean,
    val checkoutRequestId: String,
    val verificationStatus: PaymentVerificationStatus,
)

@Serializable
data class MpesaReconcileRequest(
    val merchantId: String,
    val branchId: String,
    val deviceId: String,
    val items: List<MpesaReconcileItemDto>,
)

@Serializable
data class MpesaReconcileItemDto(
    val paymentId: String,
    val saleId: String,
    val mpesaReference: String? = null,
    val checkoutRequestId: String? = null,
    val amountCents: Long,
)

@Serializable
data class MpesaReconcileResultDto(
    val paymentId: String,
    val verificationStatus: PaymentVerificationStatus,
    val mpesaReference: String? = null,
    val message: String? = null,
)

@Serializable
data class MpesaReconcileResponse(
    val serverUtc: String,
    val results: List<MpesaReconcileResultDto>,
)

// -----------------------------------------------------------------------------
// Merchant Onboarding (/api/v1/onboarding/*)
// -----------------------------------------------------------------------------

@Serializable
data class OnboardingStepDto(
    val stepKey: String,
    val title: String,
    val description: String,
    val status: OnboardingStepStatus,
    val notes: String? = null,
    val updatedAt: String? = null,
)

@Serializable
data class OnboardingStatusResponse(
    val merchantId: String,
    val overallStatus: OnboardingStepStatus,
    val integratorName: String,
    val steps: List<OnboardingStepDto>,
)

@Serializable
data class UpdateOnboardingStepRequest(
    val stepKey: String,
    val status: OnboardingStepStatus,
    val notes: String? = null,
)

// -----------------------------------------------------------------------------
// Privacy-Safe Telemetry (/api/v1/telemetry)
// -----------------------------------------------------------------------------

@Serializable
data class TelemetryEventDto(
    val eventId: String,
    val eventType: String,
    val severity: TelemetrySeverity,
    val payloadJson: String,
    val createdAt: String,
)

@Serializable
data class TelemetryBatchRequest(
    val merchantId: String,
    val branchId: String,
    val deviceId: String,
    val events: List<TelemetryEventDto>,
)

@Serializable
data class TelemetryBatchResponse(
    val acceptedCount: Int,
    val serverUtc: String,
)
