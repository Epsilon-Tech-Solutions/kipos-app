package com.kipos.app.data

import androidx.test.core.app.ApplicationProvider
import com.kipos.app.data.repository.BootstrapParams
import com.kipos.app.data.repository.BootstrapRepository
import com.kipos.app.data.repository.CatalogRepository
import com.kipos.app.data.repository.CheckoutLineRequest
import com.kipos.app.data.repository.CheckoutPaymentRequest
import com.kipos.app.data.repository.CheckoutRequest
import com.kipos.app.data.repository.ClockIntegrityBlockedException
import com.kipos.app.data.repository.CreateItemParams
import com.kipos.app.data.repository.SaleRepository
import com.kipos.app.network.BackendApiClient
import com.kipos.app.security.InMemoryHmacSigner
import com.kipos.app.sync.SyncManager
import com.kipos.app.telemetry.TelemetryReporter
import com.kipos.shared.model.ChainAuditStatus
import com.kipos.shared.model.FiscalMode
import com.kipos.shared.model.PaymentMethod
import com.kipos.shared.model.QueueStatus
import com.kipos.shared.model.TaxType
import com.kipos.shared.protocol.CodeListsResponse
import com.kipos.shared.protocol.FiscalResultDto
import com.kipos.shared.protocol.HealthResponse
import com.kipos.shared.protocol.MpesaReconcileRequest
import com.kipos.shared.protocol.MpesaReconcileResponse
import com.kipos.shared.protocol.MpesaStkPushRequest
import com.kipos.shared.protocol.MpesaStkPushResponse
import com.kipos.shared.protocol.OnboardingStatusResponse
import com.kipos.shared.protocol.RegisterItemRequest
import com.kipos.shared.protocol.RegisterItemResponse
import com.kipos.shared.protocol.SaleSyncDisposition
import com.kipos.shared.protocol.ServerTimeResponse
import com.kipos.shared.protocol.SyncSaleResultDto
import com.kipos.shared.protocol.SyncSalesBatchRequest
import com.kipos.shared.protocol.SyncSalesBatchResponse
import com.kipos.shared.protocol.SyncStockMovementsRequest
import com.kipos.shared.protocol.SyncStockMovementsResponse
import com.kipos.shared.protocol.TelemetryBatchRequest
import com.kipos.shared.protocol.TelemetryBatchResponse
import com.kipos.shared.protocol.UpdateOnboardingStepRequest
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class OfflineWindowAndCrashRecoveryBoundaryTest {

    private lateinit var db: KiposDatabase
    private lateinit var guard: ClockIntegrityGuard
    private lateinit var saleRepo: SaleRepository
    private lateinit var deviceId: String
    private lateinit var cashierId: String
    private lateinit var itemId: String

    private val anchorInstant: Instant = Instant.parse("2026-06-01T08:00:00Z")
    private var nowUtc: Instant = anchorInstant
    private var monoMs: Long = 5_000_000L

    @Before
    fun setUp() = runTest {
        db = KiposDatabaseFactory.createInMemoryTestDatabase(
            context = ApplicationProvider.getApplicationContext(),
            allowMainThreadQueries = true,
        )
        val utcClock = { nowUtc }
        guard = ClockIntegrityGuard(
            deviceDao = db.deviceDao(),
            merchantConfigDao = db.merchantConfigDao(),
            telemetryDao = db.telemetryDao(),
            utcClock = utcClock,
            monotonicClockMs = { monoMs },
        )
        val bootstrapRepo = BootstrapRepository(db, utcClock)
        val catalogRepo = CatalogRepository(db, utcClock)
        saleRepo = SaleRepository(db, InMemoryHmacSigner(), guard, utcClock)

        val boot = bootstrapRepo.bootstrap(
            BootstrapParams(
                merchantId = "m-boundary",
                branchId = "00",
                kraPin = "P051234567B",
                businessName = "Boundary Kiosk",
                branchName = "Main",
                deviceSerial = "TECNO-01",
                ownerFullName = "Owner",
                ownerPin = "1234",
            ),
        )
        deviceId = boot.device.deviceId
        cashierId = boot.ownerUser.userId
        guard.recordServerTimeAnchor(deviceId, anchorInstant)

        val item = catalogRepo.createItem(
            CreateItemParams(
                sku = "BRD-1",
                name = "Bread 400g",
                itemClassCode = "50181900",
                taxType = TaxType.A_EXEMPT,
                unitPriceCents = 6500L,
            ),
        )
        itemId = item.itemId
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun `exact 24h offline window boundary allows 23h59m59s and blocks 24h00m01s`() = runTest {
        // 23h59m59s = 86,399s -> ALLOWED
        val justBefore24hMs = 86_399_000L
        nowUtc = anchorInstant.plusMillis(justBefore24hMs)
        monoMs += justBefore24hMs

        val beforeEval = guard.evaluateForSale(deviceId)
        assertFalse(beforeEval.offlineWindowExceeded)
        assertTrue(beforeEval.isSaleAllowed)

        val saleAllowed = saleRepo.createSale(
            CheckoutRequest(
                deviceId = deviceId,
                cashierId = cashierId,
                lines = listOf(CheckoutLineRequest(itemId, 1_000L)),
                payments = listOf(CheckoutPaymentRequest(PaymentMethod.CASH, 6500L)),
            ),
        )
        assertEquals(1L, saleAllowed.sale.receiptSequence)

        // 24h00m01s = 86,401s (2s later) -> BLOCKED
        nowUtc = anchorInstant.plusMillis(86_401_000L)
        monoMs += 2_000L

        val afterEval = guard.evaluateForSale(deviceId)
        assertTrue(afterEval.offlineWindowExceeded)
        assertFalse(afterEval.isSaleAllowed)

        try {
            saleRepo.createSale(
                CheckoutRequest(
                    deviceId = deviceId,
                    cashierId = cashierId,
                    lines = listOf(CheckoutLineRequest(itemId, 1_000L)),
                    payments = listOf(CheckoutPaymentRequest(PaymentMethod.CASH, 6500L)),
                ),
            )
            fail("Expected ClockIntegrityBlockedException at 24h00m01s offline")
        } catch (_: ClockIntegrityBlockedException) {
            // Expected
        }
    }

    @Test
    fun `backward clock jump boundary allows -59s and permanently flags -61s until server anchor`() = runTest {
        // -59s relative to lastDeviceTimestamp (anchorInstant) -> ALLOWED (within 60s tolerance and 300s drift)
        nowUtc = anchorInstant.minusSeconds(59)
        val okEval = guard.evaluateForSale(deviceId)
        assertFalse(okEval.backwardJumpDetected)
        assertFalse(okEval.clockTamperFlagged)
        assertTrue(okEval.isSaleAllowed)

        // -61s relative to lastDeviceTimestamp -> BLOCKED + flagged in DB + telemetry emitted
        nowUtc = anchorInstant.minusSeconds(61)
        val blockedEval = guard.evaluateForSale(deviceId)
        assertTrue(blockedEval.backwardJumpDetected)
        assertTrue(blockedEval.clockTamperFlagged)
        assertFalse(blockedEval.isSaleAllowed)
        assertTrue(db.deviceDao().getById(deviceId)!!.clockTamperFlagged)
        assertTrue(db.telemetryDao().countPendingUpload() >= 1)

        // Even if user corrects wall clock forward back to anchorInstant, persisted tamper flag still blocks checkout
        nowUtc = anchorInstant
        val stillFlagged = guard.evaluateForSale(deviceId)
        assertTrue(stillFlagged.clockTamperFlagged)
        assertFalse(stillFlagged.isSaleAllowed)

        // Server time anchor clears the persisted tamper flag
        guard.recordServerTimeAnchor(deviceId, anchorInstant)
        val cleared = guard.evaluateForSale(deviceId)
        assertFalse(cleared.clockTamperFlagged)
        assertTrue(cleared.isSaleAllowed)
    }

    @Test
    fun `stale IN_FLIGHT crash recovery followed by head-of-line FAILED_RETRYABLE backoff blocks out-of-order sync`() = runTest {
        val signer = InMemoryHmacSigner()
        val apiRequests = mutableListOf<List<Long>>()
        val fakeApi = object : BackendApiClient {
            override suspend fun health() = HealthResponse("OK", FiscalMode.SIMULATOR, nowUtc.toString())
            override suspend fun serverTime() = ServerTimeResponse(nowUtc.toString())
            override suspend fun fetchCodeLists(group: String?, refresh: Boolean) = CodeListsResponse(nowUtc.toString(), emptyList())
            override suspend fun syncSales(request: SyncSalesBatchRequest): SyncSalesBatchResponse {
                apiRequests += request.sales.map { it.receiptSequence }
                return SyncSalesBatchResponse(
                    serverUtc = nowUtc.toString(),
                    chainAuditStatus = ChainAuditStatus.VERIFIED,
                    verifiedHeadSequence = request.sales.maxOf { it.receiptSequence },
                    verifiedHeadHash = request.chainHeadHash,
                    results = request.sales.map { s ->
                        SyncSaleResultDto(
                            saleId = s.saleId,
                            receiptSequence = s.receiptSequence,
                            disposition = SaleSyncDisposition.SYNCED,
                            fiscalResult = FiscalResultDto(
                                etimsRcptNo = s.receiptSequence,
                                etimsInvcNo = s.receiptSequence,
                                etimsCuSerial = "CU-SIM",
                                fiscalMode = FiscalMode.SIMULATOR,
                                receivedAt = nowUtc.toString(),
                            ),
                        )
                    },
                )
            }
            override suspend fun syncStockMovements(request: SyncStockMovementsRequest) = SyncStockMovementsResponse(nowUtc.toString(), emptyList())
            override suspend fun registerItem(request: RegisterItemRequest) = RegisterItemResponse(request.itemId, request.kraItemCode, true, "000", "OK", nowUtc.toString())
            override suspend fun initiateMpesaStkPush(request: MpesaStkPushRequest): MpesaStkPushResponse = error("unused")
            override suspend fun reconcileMpesa(request: MpesaReconcileRequest) = MpesaReconcileResponse(nowUtc.toString(), emptyList())
            override suspend fun getOnboardingStatus(merchantId: String): OnboardingStatusResponse = error("unused")
            override suspend fun updateOnboardingStep(merchantId: String, request: UpdateOnboardingStepRequest): OnboardingStatusResponse = error("unused")
            override suspend fun uploadTelemetry(request: TelemetryBatchRequest) = TelemetryBatchResponse(request.events.size, nowUtc.toString())
        }

        val telemetryReporter = TelemetryReporter(db.telemetryDao(), fakeApi, utcClock = { nowUtc })
        val syncManager = SyncManager(
            db = db,
            apiClient = fakeApi,
            hmacSigner = signer,
            clockIntegrityGuard = guard,
            telemetryReporter = telemetryReporter,
            utcClock = { nowUtc },
        )

        // Create 3 sequential offline sales
        val s1 = saleRepo.createSale(
            CheckoutRequest(deviceId, cashierId, lines = listOf(CheckoutLineRequest(itemId, 1_000L)), payments = listOf(CheckoutPaymentRequest(PaymentMethod.CASH, 6500L))),
        )
        nowUtc = nowUtc.plusSeconds(2)
        monoMs += 2_000L
        val s2 = saleRepo.createSale(
            CheckoutRequest(deviceId, cashierId, lines = listOf(CheckoutLineRequest(itemId, 1_000L)), payments = listOf(CheckoutPaymentRequest(PaymentMethod.CASH, 6500L))),
        )
        nowUtc = nowUtc.plusSeconds(2)
        monoMs += 2_000L
        val s3 = saleRepo.createSale(
            CheckoutRequest(deviceId, cashierId, lines = listOf(CheckoutLineRequest(itemId, 1_000L)), payments = listOf(CheckoutPaymentRequest(PaymentMethod.CASH, 6500L))),
        )

        // Simulate Transsion OEM process kill while s1 (attempt=1, nextRetryAt = now + 20s) and s2 (attempt=0) were IN_FLIGHT, and s3 is PENDING
        val futureRetryIso = nowUtc.plusSeconds(20).toString()
        val updatedIso = nowUtc.toString()
        db.saleDao().updateSyncQueueStatus(s1.sale.saleId, QueueStatus.IN_FLIGHT.name, 1, futureRetryIso, null, "KRA_503", "Timeout", updatedIso)
        db.saleDao().updateSyncQueueStatus(s2.sale.saleId, QueueStatus.IN_FLIGHT.name, 0, null, null, null, null, updatedIso)

        // 1. Crash recovery resets IN_FLIGHT rows: s1 -> FAILED_RETRYABLE, s2 -> PENDING
        syncManager.recoverCrashInFlightState()
        assertEquals(QueueStatus.FAILED_RETRYABLE.name, db.saleDao().getSyncQueueBySaleId(s1.sale.saleId)!!.queueStatus)
        assertEquals(QueueStatus.PENDING.name, db.saleDao().getSyncQueueBySaleId(s2.sale.saleId)!!.queueStatus)
        assertEquals(QueueStatus.PENDING.name, db.saleDao().getSyncQueueBySaleId(s3.sale.saleId)!!.queueStatus)

        // 2. Immediate sync before s1's nextRetryAt (+20s) expires MUST be gated by head-of-line backoff:
        //    s2 and s3 MUST NOT leapfrog s1.
        val gatedOutcome = syncManager.syncPendingSales()
        assertEquals(0, apiRequests.size)
        assertEquals(0, gatedOutcome.syncedCount)

        // 3. Advance past s1's nextRetryAt (+21s) -> all three sync in strict [1, 2, 3] sequence order
        nowUtc = nowUtc.plusSeconds(21)
        monoMs += 21_000L
        val recoveredOutcome = syncManager.syncPendingSales()
        assertEquals(3, recoveredOutcome.syncedCount)
        assertEquals(listOf(listOf(1L, 2L, 3L)), apiRequests)
        assertEquals(QueueStatus.SYNCED.name, db.saleDao().getSyncQueueBySaleId(s1.sale.saleId)!!.queueStatus)
        assertEquals(QueueStatus.SYNCED.name, db.saleDao().getSyncQueueBySaleId(s2.sale.saleId)!!.queueStatus)
        assertEquals(QueueStatus.SYNCED.name, db.saleDao().getSyncQueueBySaleId(s3.sale.saleId)!!.queueStatus)
    }
}
