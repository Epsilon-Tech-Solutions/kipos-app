package com.kipos.app.sync

import androidx.test.core.app.ApplicationProvider
import com.kipos.app.data.ClockIntegrityGuard
import com.kipos.app.data.KiposDatabase
import com.kipos.app.data.KiposDatabaseFactory
import com.kipos.app.data.repository.BootstrapParams
import com.kipos.app.data.repository.BootstrapRepository
import com.kipos.app.data.repository.CatalogRepository
import com.kipos.app.data.repository.CheckoutLineRequest
import com.kipos.app.data.repository.CheckoutPaymentRequest
import com.kipos.app.data.repository.CheckoutRequest
import com.kipos.app.data.repository.CreateItemParams
import com.kipos.app.data.repository.InventoryRepository
import com.kipos.app.data.repository.RefundLineRequest
import com.kipos.app.data.repository.RefundRequest
import com.kipos.app.data.repository.SaleRepository
import com.kipos.app.network.BackendApiClient
import com.kipos.app.network.BackendApiConfig
import com.kipos.app.network.BackendApiException
import com.kipos.app.network.OkHttpBackendApiClient
import com.kipos.app.security.InMemoryHmacSigner
import com.kipos.app.telemetry.TelemetryReporter
import com.kipos.shared.hash.HmacChainVerifier
import com.kipos.shared.model.ChainAuditStatus
import com.kipos.shared.model.FiscalMode
import com.kipos.shared.model.KraCodeItem
import com.kipos.shared.model.MovementType
import com.kipos.shared.model.OnboardingStepStatus
import com.kipos.shared.model.PaymentMethod
import com.kipos.shared.model.PaymentVerificationStatus
import com.kipos.shared.model.QueueStatus
import com.kipos.shared.model.TaxType
import com.kipos.shared.protocol.CodeListsResponse
import com.kipos.shared.protocol.FiscalResultDto
import com.kipos.shared.protocol.HealthResponse
import com.kipos.shared.protocol.MpesaReconcileRequest
import com.kipos.shared.protocol.MpesaReconcileResponse
import com.kipos.shared.protocol.MpesaReconcileResultDto
import com.kipos.shared.protocol.MpesaStkPushRequest
import com.kipos.shared.protocol.MpesaStkPushResponse
import com.kipos.shared.protocol.OnboardingStatusResponse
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
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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
class SyncManagerTest {

    private lateinit var db: KiposDatabase
    private lateinit var hmacSigner: InMemoryHmacSigner
    private lateinit var clockGuard: ClockIntegrityGuard
    private lateinit var telemetryReporter: TelemetryReporter
    private lateinit var saleRepo: SaleRepository
    private lateinit var fakeApi: FakeBackendApiClient
    private lateinit var syncManager: SyncManager

    private lateinit var deviceId: String
    private lateinit var cashierId: String
    private lateinit var sugarItemId: String
    private var nowInstant = Instant.parse("2026-05-10T10:00:00Z")
    private var monoMs = 1_000_000L

    @Before
    fun setUp() = runTest {
        db = KiposDatabaseFactory.createInMemoryTestDatabase(
            context = ApplicationProvider.getApplicationContext(),
            allowMainThreadQueries = true,
        )
        hmacSigner = InMemoryHmacSigner()
        val clock = { nowInstant }
        fakeApi = FakeBackendApiClient(clock = clock)
        clockGuard = ClockIntegrityGuard(
            deviceDao = db.deviceDao(),
            merchantConfigDao = db.merchantConfigDao(),
            telemetryDao = db.telemetryDao(),
            utcClock = clock,
            monotonicClockMs = { monoMs },
        )
        telemetryReporter = TelemetryReporter(
            telemetryDao = db.telemetryDao(),
            backendApiClient = fakeApi,
            utcClock = clock,
        )
        val bootstrapRepo = BootstrapRepository(db, clock)
        val catalogRepo = CatalogRepository(db, clock)
        val inventoryRepo = InventoryRepository(db.stockMovementDao(), db.itemDao(), clock)
        saleRepo = SaleRepository(db, hmacSigner, clockIntegrityGuard = clockGuard, utcClock = clock)

        val boot = bootstrapRepo.bootstrap(
            BootstrapParams(
                merchantId = "m-1",
                branchId = "00",
                kraPin = "P051234567A",
                businessName = "Kipos Kiosk",
                branchName = "Main",
                deviceSerial = "POS-001",
                ownerFullName = "Amina Wanjiku",
                ownerPin = "1234",
            ),
        )
        deviceId = boot.device.deviceId
        cashierId = boot.ownerUser.userId

        val sugar = catalogRepo.createItem(
            CreateItemParams(
                sku = "SUG-1",
                name = "Sugar 1kg",
                kraItemCode = "KE1NTXU0001",
                itemClassCode = "50161509",
                quantityUnitCode = "KG",
                taxType = TaxType.B_VAT_16,
                unitPriceCents = 16000L,
            ),
        )
        sugarItemId = sugar.itemId
        inventoryRepo.recordMovement(sugarItemId, MovementType.OPENING, 20_000L, cashierId, "Opening")

        syncManager = SyncManager(
            db = db,
            apiClient = fakeApi,
            hmacSigner = hmacSigner,
            clockIntegrityGuard = clockGuard,
            telemetryReporter = telemetryReporter,
            utcClock = clock,
        )
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun `recoverCrashInFlightState resets attempt 0 to PENDING and attempt gt 0 to FAILED_RETRYABLE`() = runTest {
        val sale1 = saleRepo.createSale(
            CheckoutRequest(
                deviceId = deviceId,
                cashierId = cashierId,
                lines = listOf(CheckoutLineRequest(sugarItemId, 1000L)),
                payments = listOf(CheckoutPaymentRequest(PaymentMethod.CASH, 16000L)),
            ),
        )
        nowInstant = nowInstant.plusSeconds(5)
        val sale2 = saleRepo.createSale(
            CheckoutRequest(
                deviceId = deviceId,
                cashierId = cashierId,
                lines = listOf(CheckoutLineRequest(sugarItemId, 1000L)),
                payments = listOf(CheckoutPaymentRequest(PaymentMethod.CASH, 16000L)),
            ),
        )

        val ts = nowInstant.toString()
        db.saleDao().updateSyncQueueStatus(sale1.sale.saleId, QueueStatus.IN_FLIGHT.name, 0, null, null, null, null, ts)
        db.saleDao().updateSyncQueueStatus(sale2.sale.saleId, QueueStatus.IN_FLIGHT.name, 2, null, null, "NET", "timeout", ts)

        syncManager.recoverCrashInFlightState()

        assertEquals(QueueStatus.PENDING.name, db.saleDao().getSyncQueueBySaleId(sale1.sale.saleId)!!.queueStatus)
        assertEquals(QueueStatus.FAILED_RETRYABLE.name, db.saleDao().getSyncQueueBySaleId(sale2.sale.saleId)!!.queueStatus)
        assertEquals(2, syncManager.statusSummary.value.pendingCount)
    }

    @Test
    fun `syncPendingSales submits S before dependent R, persists fiscal result, and anchors ClockIntegrityGuard`() = runTest {
        val sale = saleRepo.createSale(
            CheckoutRequest(
                deviceId = deviceId,
                cashierId = cashierId,
                lines = listOf(CheckoutLineRequest(sugarItemId, 2000L)),
                payments = listOf(CheckoutPaymentRequest(PaymentMethod.CASH, 32000L)),
            ),
        )
        nowInstant = nowInstant.plusSeconds(10)
        val refund = saleRepo.createRefund(
            RefundRequest(
                deviceId = deviceId,
                cashierId = cashierId,
                originalSaleId = sale.sale.saleId,
                lines = listOf(RefundLineRequest(sugarItemId, 1000L)),
                payments = listOf(CheckoutPaymentRequest(PaymentMethod.CASH, 16000L)),
            ),
        )

        nowInstant = nowInstant.plusSeconds(60)
        monoMs += 60_000L
        fakeApi.onSyncSales = { req ->
            // Verify S precedes R in submitted payload
            assertEquals(listOf(sale.sale.saleId, refund.sale.saleId), req.sales.map { it.saleId })
            assertEquals(refund.sale.entryHash, req.chainHeadHash)
            SyncSalesBatchResponse(
                serverUtc = nowInstant.toString(),
                chainAuditStatus = ChainAuditStatus.VERIFIED,
                verifiedHeadSequence = 2L,
                verifiedHeadHash = refund.sale.entryHash,
                results = listOf(
                    SyncSaleResultDto(
                        saleId = sale.sale.saleId,
                        receiptSequence = 1L,
                        disposition = SaleSyncDisposition.SYNCED,
                        fiscalResult = FiscalResultDto(
                            etimsRcptNo = 101L,
                            etimsInvcNo = 1L,
                            etimsCuSerial = "KRA-CU-01",
                            etimsIntrlData = "INTRL-1",
                            etimsReceiptSign = "SIGN-1",
                            etimsQrCodeUrl = "https://etims.kra.go.ke/qr/1",
                            fiscalMode = FiscalMode.SIMULATOR,
                            receivedAt = nowInstant.toString(),
                        ),
                    ),
                    SyncSaleResultDto(
                        saleId = refund.sale.saleId,
                        receiptSequence = 2L,
                        disposition = SaleSyncDisposition.SYNCED,
                        fiscalResult = FiscalResultDto(
                            etimsRcptNo = 102L,
                            etimsInvcNo = 2L,
                            etimsCuSerial = "KRA-CU-01",
                            etimsIntrlData = "INTRL-2",
                            etimsReceiptSign = "SIGN-2",
                            etimsQrCodeUrl = "https://etims.kra.go.ke/qr/2",
                            fiscalMode = FiscalMode.SIMULATOR,
                            receivedAt = nowInstant.toString(),
                        ),
                    ),
                ),
            )
        }

        val outcome = syncManager.syncPendingSales()

        assertEquals(2, outcome.syncedCount)
        assertEquals(0, outcome.retryableCount)
        assertEquals(0, outcome.deadLetterCount)
        assertNotNull(db.saleDao().getFiscalResult(sale.sale.saleId))
        assertNotNull(db.saleDao().getFiscalResult(refund.sale.saleId))
        assertEquals(QueueStatus.SYNCED.name, db.saleDao().getSyncQueueBySaleId(sale.sale.saleId)!!.queueStatus)
        assertEquals(0, syncManager.statusSummary.value.pendingCount)
        assertEquals(nowInstant.toString(), db.deviceDao().getById(deviceId)!!.lastServerSyncedAt)
    }

    @Test
    fun `dead-letter original sale marks dependent refund DEAD_LETTER without blocking subsequent sales`() = runTest {
        val sale = saleRepo.createSale(
            CheckoutRequest(
                deviceId = deviceId,
                cashierId = cashierId,
                customerName = "John Kamau",
                customerPin = "A009876543Z",
                lines = listOf(CheckoutLineRequest(sugarItemId, 1000L)),
                payments = listOf(CheckoutPaymentRequest(PaymentMethod.CASH, 16000L)),
            ),
        )
        nowInstant = nowInstant.plusSeconds(10)
        val refund = saleRepo.createRefund(
            RefundRequest(
                deviceId = deviceId,
                cashierId = cashierId,
                originalSaleId = sale.sale.saleId,
                lines = listOf(RefundLineRequest(sugarItemId, 1000L)),
                payments = listOf(CheckoutPaymentRequest(PaymentMethod.CASH, 16000L)),
            ),
        )

        // Batch 1: sale permanently rejected -> DEAD_LETTER, refund marked retryable
        fakeApi.onSyncSales = { req ->
            SyncSalesBatchResponse(
                serverUtc = nowInstant.toString(),
                chainAuditStatus = ChainAuditStatus.VERIFIED,
                verifiedHeadSequence = req.sales.last().receiptSequence,
                verifiedHeadHash = req.chainHeadHash,
                results = listOf(
                    SyncSaleResultDto(
                        saleId = sale.sale.saleId,
                        receiptSequence = 1L,
                        disposition = SaleSyncDisposition.REJECTED_DEAD_LETTER,
                        errorCode = "KRA_999",
                        errorMessage = "Rejected for A009876543Z",
                    ),
                    SyncSaleResultDto(
                        saleId = refund.sale.saleId,
                        receiptSequence = 2L,
                        disposition = SaleSyncDisposition.FAILED_RETRYABLE,
                        errorCode = "ORG_NOT_SYNCED",
                        errorMessage = "Original sale failed",
                    ),
                ),
            )
        }
        val firstOutcome = syncManager.syncPendingSales()
        assertEquals(1, firstOutcome.deadLetterCount)
        assertEquals(1, firstOutcome.retryableCount)
        assertEquals(1, syncManager.statusSummary.value.deadLetterCount)

        // Create an unrelated sale (seq = 3) behind the refund
        nowInstant = nowInstant.plusSeconds(10)
        val unrelatedSale = saleRepo.createSale(
            CheckoutRequest(
                deviceId = deviceId,
                cashierId = cashierId,
                lines = listOf(CheckoutLineRequest(sugarItemId, 1000L)),
                payments = listOf(CheckoutPaymentRequest(PaymentMethod.CASH, 16000L)),
            ),
        )

        // Advance past 30s backoff: refund is marked DEAD_LETTER locally without calling backend for it,
        // and unrelated seq = 3 proceeds without being blocked.
        nowInstant = nowInstant.plusSeconds(31)
        val submittedSaleIds = mutableListOf<String>()
        fakeApi.onSyncSales = { req ->
            submittedSaleIds.addAll(req.sales.map { it.saleId })
            SyncSalesBatchResponse(
                serverUtc = nowInstant.toString(),
                chainAuditStatus = ChainAuditStatus.VERIFIED,
                verifiedHeadSequence = req.sales.last().receiptSequence,
                verifiedHeadHash = req.chainHeadHash,
                results = req.sales.map { s ->
                    SyncSaleResultDto(
                        saleId = s.saleId,
                        receiptSequence = s.receiptSequence,
                        disposition = SaleSyncDisposition.SYNCED,
                        fiscalResult = FiscalResultDto(
                            etimsRcptNo = s.receiptSequence,
                            etimsInvcNo = s.receiptSequence,
                            etimsCuSerial = "KRA-CU-01",
                            fiscalMode = FiscalMode.SIMULATOR,
                            receivedAt = nowInstant.toString(),
                        ),
                    )
                },
            )
        }
        val secondOutcome = syncManager.syncPendingSales()
        assertEquals(1, secondOutcome.deadLetterCount)
        assertEquals(1, secondOutcome.syncedCount)
        assertEquals(listOf(unrelatedSale.sale.saleId), submittedSaleIds)
        assertEquals(QueueStatus.DEAD_LETTER.name, db.saleDao().getSyncQueueBySaleId(refund.sale.saleId)!!.queueStatus)
        assertEquals(QueueStatus.SYNCED.name, db.saleDao().getSyncQueueBySaleId(unrelatedSale.sale.saleId)!!.queueStatus)
        assertEquals(2, syncManager.statusSummary.value.deadLetterCount)

        // Verify dead-letter telemetry redacted KRA PIN
        val telemetry = db.telemetryDao().getPendingUpload()
        assertTrue(telemetry.any { it.eventType == "SALE_DEAD_LETTER" })
        val dlqEvent = telemetry.first { it.eventType == "SALE_DEAD_LETTER" }
        assertFalse(dlqEvent.payloadJson.contains("A009876543Z"))
        assertTrue(dlqEvent.payloadJson.contains(TelemetryReporter.REDACTED_MARKER))
    }

    @Test
    fun `head-of-line backoff on seq 1 blocks pending seq 2 from out-of-order sync until seq 1 is ready`() = runTest {
        val sale1 = saleRepo.createSale(
            CheckoutRequest(
                deviceId = deviceId,
                cashierId = cashierId,
                lines = listOf(CheckoutLineRequest(sugarItemId, 1000L)),
                payments = listOf(CheckoutPaymentRequest(PaymentMethod.CASH, 16000L)),
            ),
        )

        // seq 1 fails with retryable error (nextRetryAt = now + 30s)
        fakeApi.onSyncSales = { req ->
            SyncSalesBatchResponse(
                serverUtc = nowInstant.toString(),
                chainAuditStatus = ChainAuditStatus.VERIFIED,
                verifiedHeadSequence = 1L,
                verifiedHeadHash = req.chainHeadHash,
                results = listOf(
                    SyncSaleResultDto(
                        saleId = sale1.sale.saleId,
                        receiptSequence = 1L,
                        disposition = SaleSyncDisposition.FAILED_RETRYABLE,
                        errorCode = "VSCU_BUSY",
                        errorMessage = "Retry later",
                    ),
                ),
            )
        }
        val initialOutcome = syncManager.syncPendingSales()
        assertEquals(1, initialOutcome.retryableCount)

        // Create seq 2 (PENDING, nextRetryAt == null) while seq 1 is still in backoff
        nowInstant = nowInstant.plusSeconds(5)
        val sale2 = saleRepo.createSale(
            CheckoutRequest(
                deviceId = deviceId,
                cashierId = cashierId,
                lines = listOf(CheckoutLineRequest(sugarItemId, 1000L)),
                payments = listOf(CheckoutPaymentRequest(PaymentMethod.CASH, 16000L)),
            ),
        )

        var syncRequestsMade = 0
        fakeApi.onSyncSales = { req ->
            syncRequestsMade += 1
            SyncSalesBatchResponse(
                serverUtc = nowInstant.toString(),
                chainAuditStatus = ChainAuditStatus.VERIFIED,
                verifiedHeadSequence = req.sales.last().receiptSequence,
                verifiedHeadHash = req.chainHeadHash,
                results = req.sales.map { s ->
                    SyncSaleResultDto(
                        saleId = s.saleId,
                        receiptSequence = s.receiptSequence,
                        disposition = SaleSyncDisposition.SYNCED,
                        fiscalResult = FiscalResultDto(
                            etimsRcptNo = s.receiptSequence,
                            etimsInvcNo = s.receiptSequence,
                            etimsCuSerial = "KRA-CU-01",
                            fiscalMode = FiscalMode.SIMULATOR,
                            receivedAt = nowInstant.toString(),
                        ),
                    )
                },
            )
        }

        // Before backoff expires (+5s < +30s): zero backend requests made; seq 2 is NOT sent out of order
        val blockedOutcome = syncManager.syncPendingSales()
        assertEquals(0, syncRequestsMade)
        assertEquals(0, blockedOutcome.syncedCount)
        assertEquals(QueueStatus.PENDING.name, db.saleDao().getSyncQueueBySaleId(sale2.sale.saleId)!!.queueStatus)

        // Advance past seq 1's 30s backoff: both seq 1 and seq 2 sync together in strict sequence order
        nowInstant = nowInstant.plusSeconds(30)
        val unblockedOutcome = syncManager.syncPendingSales()
        assertEquals(1, syncRequestsMade)
        assertEquals(2, unblockedOutcome.syncedCount)
        assertEquals(QueueStatus.SYNCED.name, db.saleDao().getSyncQueueBySaleId(sale1.sale.saleId)!!.queueStatus)
        assertEquals(QueueStatus.SYNCED.name, db.saleDao().getSyncQueueBySaleId(sale2.sale.saleId)!!.queueStatus)
    }

    @Test
    fun `verifyLocalChainPaged verifies chains spanning multiple 100-sale pages`() = runTest {
        val totalSales = SyncManager.CHAIN_VERIFY_PAGE_SIZE + 5
        repeat(totalSales) { idx ->
            nowInstant = nowInstant.plusSeconds(1)
            saleRepo.createSale(
                CheckoutRequest(
                    deviceId = deviceId,
                    cashierId = cashierId,
                    lines = listOf(CheckoutLineRequest(sugarItemId, 100L)),
                    payments = listOf(CheckoutPaymentRequest(PaymentMethod.CASH, 1600L)),
                    enforceClockGuard = false,
                ),
            )
        }

        val result = syncManager.verifyLocalChainPaged(deviceId)
        assertTrue(result.valid)
        assertEquals(totalSales, result.verifiedCount)
        assertEquals(totalSales.toLong(), result.finalSequence)
    }

    @Test
    fun `calculateBackoffSeconds follows min(60m, 30s times 2^attempt)`() {
        assertEquals(30L, SyncManager.calculateBackoffSeconds(0))
        assertEquals(60L, SyncManager.calculateBackoffSeconds(1))
        assertEquals(120L, SyncManager.calculateBackoffSeconds(2))
        assertEquals(240L, SyncManager.calculateBackoffSeconds(3))
        assertEquals(3600L, SyncManager.calculateBackoffSeconds(7))
        assertEquals(3600L, SyncManager.calculateBackoffSeconds(20))
    }

    @Test
    fun `reconcilePendingMpesa updates UNVERIFIED_OFFLINE to VERIFIED preserving entryHash`() = runTest {
        val sale = saleRepo.createSale(
            CheckoutRequest(
                deviceId = deviceId,
                cashierId = cashierId,
                lines = listOf(CheckoutLineRequest(sugarItemId, 1000L)),
                payments = listOf(
                    CheckoutPaymentRequest(
                        method = PaymentMethod.MPESA,
                        amountCents = 16000L,
                        mpesaReference = "QAB123XYZ9",
                        mpesaPhone = "254712345678",
                        verificationStatus = PaymentVerificationStatus.UNVERIFIED_OFFLINE,
                    ),
                ),
            ),
        )
        syncManager.refreshStatus()
        assertEquals(1, syncManager.statusSummary.value.unverifiedMpesaCount)

        fakeApi.onReconcileMpesa = { req ->
            MpesaReconcileResponse(
                serverUtc = nowInstant.plusSeconds(15).toString(),
                results = req.items.map {
                    MpesaReconcileResultDto(
                        paymentId = it.paymentId,
                        verificationStatus = PaymentVerificationStatus.VERIFIED,
                        mpesaReference = it.mpesaReference,
                        message = "Confirmed",
                    )
                },
            )
        }

        val count = syncManager.reconcilePendingMpesa()
        assertEquals(1, count)
        assertEquals(0, syncManager.statusSummary.value.unverifiedMpesaCount)

        val reloaded = saleRepo.getSaleAggregate(sale.sale.saleId)!!
        assertEquals(PaymentVerificationStatus.VERIFIED, reloaded.payments.single().verificationStatus)
        assertTrue(HmacChainVerifier.verifyEntry(reloaded, hmacSigner))
    }

    @Test
    fun `syncStockMovements and refreshKraCodeLists and uploadTelemetry succeed`() = runTest {
        saleRepo.createSale(
            CheckoutRequest(
                deviceId = deviceId,
                cashierId = cashierId,
                lines = listOf(CheckoutLineRequest(sugarItemId, 1000L)),
                payments = listOf(CheckoutPaymentRequest(PaymentMethod.CASH, 16000L)),
            ),
        )
        telemetryReporter.recordSyncFailure("test", "E01", "transient error", retryable = true, saleCount = 1)

        val outcome = syncManager.syncAll(refreshKraCodes = true)
        assertTrue(outcome.timeAnchored)
        assertEquals(2, outcome.stockMovementsReported) // OPENING + SALE
        assertTrue(outcome.kraCodesRefreshed >= 1)
        assertEquals(1, outcome.telemetryUploadedCount)
        assertEquals(0, db.stockMovementDao().getUnreportedMovements().size)
        assertEquals(0, db.telemetryDao().countPendingUpload())
    }

    @Test
    fun `OkHttpBackendApiClient sends Bearer token, parses responses, and rejects KRA hosts`() = runTest {
        try {
            BackendApiConfig(
                baseUrl = "https://etims-api-sbx.kra.go.ke",
                deviceTokenProvider = { "token" },
            )
            fail("Expected BackendApiConfig to reject KRA host")
        } catch (_: IllegalArgumentException) {
            // Expected
        }

        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody("""{"serverUtc":"2026-05-10T12:00:00Z"}"""),
            )
            server.enqueue(
                MockResponse()
                    .setResponseCode(503)
                    .setBody("""{"code":"VSCU_DOWN","message":"VSCU unavailable"}"""),
            )

            val client = OkHttpBackendApiClient(
                config = BackendApiConfig(
                    baseUrl = server.url("/").toString(),
                    deviceTokenProvider = { "dev-secret-token" },
                ),
            )

            val time = client.serverTime()
            assertEquals("2026-05-10T12:00:00Z", time.serverUtc)
            val req1 = server.takeRequest()
            assertEquals("/api/v1/time", req1.path)
            assertNull(req1.getHeader("Authorization"))

            try {
                client.fetchCodeLists(group = "UNIT", refresh = true)
                fail("Expected BackendApiException on 503")
            } catch (e: BackendApiException) {
                assertEquals(503, e.statusCode)
                assertEquals("VSCU_DOWN", e.errorCode)
                assertTrue(e.isRetryable)
            }
            val req2 = server.takeRequest()
            assertEquals("/api/v1/codes?group=UNIT&refresh=true", req2.path)
            assertEquals("Bearer dev-secret-token", req2.getHeader("Authorization"))
        } finally {
            server.shutdown()
        }
    }

    private class FakeBackendApiClient(
        private val clock: () -> Instant,
    ) : BackendApiClient {
        var onSyncSales: ((SyncSalesBatchRequest) -> SyncSalesBatchResponse)? = null
        var onReconcileMpesa: ((MpesaReconcileRequest) -> MpesaReconcileResponse)? = null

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
                items = listOf(KraCodeItem("UNIT", "BOX", "Box", "Box packaging", 10)),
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
                            etimsRcptNo = s.receiptSequence,
                            etimsInvcNo = s.receiptSequence,
                            etimsCuSerial = "SIM-CU-1",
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
                resultMessage = "Succeeded",
                serverUtc = clock().toString(),
            )

        override suspend fun initiateMpesaStkPush(request: MpesaStkPushRequest): MpesaStkPushResponse =
            MpesaStkPushResponse(
                paymentId = request.paymentId,
                checkoutRequestId = "ws_CO_123",
                merchantRequestId = "mr_123",
                verificationStatus = PaymentVerificationStatus.PENDING_STK,
                customerMessage = "Sent",
            )

        override suspend fun reconcileMpesa(request: MpesaReconcileRequest): MpesaReconcileResponse {
            onReconcileMpesa?.let { return it(request) }
            return MpesaReconcileResponse(serverUtc = clock().toString(), results = emptyList())
        }

        override suspend fun getOnboardingStatus(merchantId: String): OnboardingStatusResponse =
            OnboardingStatusResponse(
                merchantId = merchantId,
                overallStatus = OnboardingStepStatus.IN_PROGRESS,
                integratorName = "Kipos",
                steps = emptyList(),
            )

        override suspend fun updateOnboardingStep(
            merchantId: String,
            request: UpdateOnboardingStepRequest,
        ): OnboardingStatusResponse = getOnboardingStatus(merchantId)

        override suspend fun uploadTelemetry(request: TelemetryBatchRequest): TelemetryBatchResponse =
            TelemetryBatchResponse(
                acceptedCount = request.events.size,
                serverUtc = clock().toString(),
            )
    }
}
