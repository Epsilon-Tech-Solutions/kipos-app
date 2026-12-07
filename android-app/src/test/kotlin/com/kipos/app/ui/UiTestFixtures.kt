package com.kipos.app.ui

import android.content.Context
import android.os.Looper
import com.kipos.app.BackendSettingsStore
import com.kipos.app.data.ClockIntegrityGuard
import com.kipos.app.data.KiposDatabase
import com.kipos.app.data.KiposDatabaseFactory
import com.kipos.app.network.BackendApiClient
import com.kipos.app.security.InMemoryHmacSigner
import com.kipos.shared.model.ChainAuditStatus
import com.kipos.shared.model.FiscalMode
import com.kipos.shared.model.KraCodeItem
import com.kipos.shared.model.OnboardingStepStatus
import com.kipos.shared.model.PaymentVerificationStatus
import com.kipos.shared.protocol.CodeListsResponse
import com.kipos.shared.protocol.FiscalResultDto
import com.kipos.shared.protocol.HealthResponse
import com.kipos.shared.protocol.MpesaReconcileRequest
import com.kipos.shared.protocol.MpesaReconcileResponse
import com.kipos.shared.protocol.MpesaStkPushRequest
import com.kipos.shared.protocol.MpesaStkPushResponse
import com.kipos.shared.protocol.OnboardingStatusResponse
import com.kipos.shared.protocol.OnboardingStepDto
import com.kipos.shared.protocol.RegisterItemRequest
import com.kipos.shared.protocol.RegisterItemResponse
import com.kipos.shared.protocol.SaleSyncDisposition
import com.kipos.shared.protocol.ServerTimeResponse
import com.kipos.shared.protocol.StockMovementSyncResultDto
import com.kipos.shared.protocol.SyncSaleResultDto
import com.kipos.shared.protocol.SyncSalesBatchRequest
import com.kipos.shared.protocol.SyncSalesBatchResponse
import com.kipos.shared.protocol.SyncStockMovementsRequest
import com.kipos.shared.protocol.SyncStockMovementsResponse
import com.kipos.shared.protocol.TelemetryBatchRequest
import com.kipos.shared.protocol.TelemetryBatchResponse
import com.kipos.shared.protocol.UpdateOnboardingStepRequest
import kotlinx.coroutines.yield
import org.robolectric.Shadows
import java.time.Instant

internal object UiTestFixtures {
    fun createTestDb(context: Context): KiposDatabase =
        KiposDatabaseFactory.createInMemoryTestDatabase(
            context = context,
            allowMainThreadQueries = true,
        )

    fun createClockGuard(
        db: KiposDatabase,
        clock: () -> Instant,
        monoMs: () -> Long,
    ): ClockIntegrityGuard = ClockIntegrityGuard(
        deviceDao = db.deviceDao(),
        merchantConfigDao = db.merchantConfigDao(),
        telemetryDao = db.telemetryDao(),
        utcClock = clock,
        monotonicClockMs = monoMs,
    )

    fun createSettingsStore(context: Context): BackendSettingsStore {
        context.getSharedPreferences("kipos_backend_settings", Context.MODE_PRIVATE).edit().clear().commit()
        return BackendSettingsStore(context)
    }

    fun createSigner(): InMemoryHmacSigner = InMemoryHmacSigner()

    suspend fun awaitCondition(timeoutMs: Long = 15_000L, condition: suspend () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition()) {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            if (condition() || System.currentTimeMillis() >= deadline) {
                break
            }
            yield()
            Thread.sleep(5L)
        }
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }
}

internal class FakeUiBackendApiClient(
    private val clock: () -> Instant = { Instant.parse("2026-05-10T10:00:00Z") },
) : BackendApiClient {
    var onSyncSales: ((SyncSalesBatchRequest) -> SyncSalesBatchResponse)? = null
    var onReconcileMpesa: ((MpesaReconcileRequest) -> MpesaReconcileResponse)? = null
    var onStkPush: ((MpesaStkPushRequest) -> MpesaStkPushResponse)? = null

    private val onboardingSteps = mutableListOf(
        OnboardingStepDto(
            stepKey = "kra_sandbox_signup",
            title = "KRA eTIMS Sandbox Signup",
            description = "Register integrator developer account",
            status = OnboardingStepStatus.IN_PROGRESS,
        ),
        OnboardingStepDto(
            stepKey = "integrator_naming",
            title = "Integrator Naming Approval",
            description = "Confirm Kipos POS integrator identity",
            status = OnboardingStepStatus.NOT_STARTED,
        ),
    )

    override suspend fun health(): HealthResponse = HealthResponse(
        status = "OK",
        fiscalMode = FiscalMode.SIMULATOR,
        serverUtc = clock().toString(),
    )

    override suspend fun serverTime(): ServerTimeResponse =
        ServerTimeResponse(serverUtc = clock().toString())

    override suspend fun fetchCodeLists(group: String?, refresh: Boolean): CodeListsResponse =
        CodeListsResponse(
            serverUtc = clock().toString(),
            items = listOf(KraCodeItem("UNIT", "PKT", "Packet", "Packet", 10)),
        )

    override suspend fun syncSales(request: SyncSalesBatchRequest): SyncSalesBatchResponse {
        onSyncSales?.let { return it(request) }
        return SyncSalesBatchResponse(
            serverUtc = clock().toString(),
            chainAuditStatus = ChainAuditStatus.VERIFIED,
            verifiedHeadSequence = request.sales.maxOfOrNull { it.receiptSequence } ?: 0L,
            verifiedHeadHash = request.chainHeadHash,
            results = request.sales.map { s ->
                SyncSaleResultDto(
                    saleId = s.saleId,
                    receiptSequence = s.receiptSequence,
                    disposition = SaleSyncDisposition.SYNCED,
                    fiscalResult = FiscalResultDto(
                        etimsRcptNo = 100L + s.receiptSequence,
                        etimsInvcNo = s.receiptSequence,
                        etimsCuSerial = "SIM-CU-01",
                        etimsIntrlData = "INTRL-${s.receiptSequence}",
                        etimsReceiptSign = "SIGN-${s.receiptSequence}",
                        etimsQrCodeUrl = "https://etims.kra.go.ke/qr/${s.receiptSequence}",
                        fiscalMode = FiscalMode.SIMULATOR,
                        receivedAt = clock().toString(),
                    ),
                )
            },
        )
    }

    override suspend fun syncStockMovements(request: SyncStockMovementsRequest): SyncStockMovementsResponse =
        SyncStockMovementsResponse(
            serverUtc = clock().toString(),
            results = request.movements.map {
                StockMovementSyncResultDto(
                    movementId = it.movementId,
                    accepted = true,
                    kraReportedAt = clock().toString(),
                )
            },
        )

    override suspend fun registerItem(request: RegisterItemRequest): RegisterItemResponse =
        RegisterItemResponse(
            itemId = request.itemId,
            kraItemCode = request.kraItemCode,
            registered = true,
            resultCode = "000",
            resultMessage = "Registered",
            serverUtc = clock().toString(),
        )

    override suspend fun initiateMpesaStkPush(request: MpesaStkPushRequest): MpesaStkPushResponse {
        onStkPush?.let { return it(request) }
        return MpesaStkPushResponse(
            paymentId = request.paymentId,
            checkoutRequestId = "ws_CO_TEST_001",
            merchantRequestId = "mr_TEST_001",
            verificationStatus = PaymentVerificationStatus.PENDING_STK,
            customerMessage = "STK Prompt Sent",
        )
    }

    override suspend fun reconcileMpesa(request: MpesaReconcileRequest): MpesaReconcileResponse {
        onReconcileMpesa?.let { return it(request) }
        return MpesaReconcileResponse(serverUtc = clock().toString(), results = emptyList())
    }

    override suspend fun getOnboardingStatus(merchantId: String): OnboardingStatusResponse =
        OnboardingStatusResponse(
            merchantId = merchantId,
            overallStatus = if (onboardingSteps.all { it.status == OnboardingStepStatus.COMPLETED }) {
                OnboardingStepStatus.COMPLETED
            } else {
                OnboardingStepStatus.IN_PROGRESS
            },
            integratorName = "Kipos POS",
            steps = onboardingSteps.toList(),
        )

    override suspend fun updateOnboardingStep(
        merchantId: String,
        request: UpdateOnboardingStepRequest,
    ): OnboardingStatusResponse {
        val idx = onboardingSteps.indexOfFirst { it.stepKey == request.stepKey }
        if (idx >= 0) {
            onboardingSteps[idx] = onboardingSteps[idx].copy(
                status = request.status,
                notes = request.notes,
                updatedAt = clock().toString(),
            )
        }
        return getOnboardingStatus(merchantId)
    }

    override suspend fun uploadTelemetry(request: TelemetryBatchRequest): TelemetryBatchResponse =
        TelemetryBatchResponse(acceptedCount = request.events.size, serverUtc = clock().toString())
}
