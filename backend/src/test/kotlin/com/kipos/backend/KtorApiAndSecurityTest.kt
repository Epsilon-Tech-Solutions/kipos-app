package com.kipos.backend

import com.kipos.backend.config.BackendConfig
import com.kipos.backend.config.BootstrapMerchantDeviceConfig
import com.kipos.backend.db.BackendDeviceRow
import com.kipos.backend.db.BackendMerchantRow
import com.kipos.shared.model.FiscalMode
import com.kipos.shared.model.MovementType
import com.kipos.shared.model.OnboardingStepStatus
import com.kipos.shared.model.PaymentVerificationStatus
import com.kipos.shared.model.TaxType
import com.kipos.shared.model.TelemetrySeverity
import com.kipos.shared.protocol.ApiErrorResponse
import com.kipos.shared.protocol.CodeListsResponse
import com.kipos.shared.protocol.HealthResponse
import com.kipos.shared.protocol.MpesaCallbackRequest
import com.kipos.shared.protocol.MpesaCallbackResponse
import com.kipos.shared.protocol.MpesaReconcileItemDto
import com.kipos.shared.protocol.MpesaReconcileRequest
import com.kipos.shared.protocol.MpesaReconcileResponse
import com.kipos.shared.protocol.MpesaStkPushRequest
import com.kipos.shared.protocol.MpesaStkPushResponse
import com.kipos.shared.protocol.OnboardingStatusResponse
import com.kipos.shared.protocol.RegisterItemRequest
import com.kipos.shared.protocol.RegisterItemResponse
import com.kipos.shared.protocol.ServerTimeResponse
import com.kipos.shared.protocol.StockMovementSyncDto
import com.kipos.shared.protocol.SyncSalesBatchRequest
import com.kipos.shared.protocol.SyncSalesBatchResponse
import com.kipos.shared.protocol.SyncStockMovementsRequest
import com.kipos.shared.protocol.SyncStockMovementsResponse
import com.kipos.shared.protocol.TelemetryBatchRequest
import com.kipos.shared.protocol.TelemetryBatchResponse
import com.kipos.shared.protocol.TelemetryEventDto
import com.kipos.shared.protocol.UpdateOnboardingStepRequest
import io.ktor.client.call.body
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.config.MapApplicationConfig
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class KtorApiAndSecurityTest {

    private val testConfig = BackendConfig.forInMemoryTest(
        darajaCallbackSecret = "super-secret-callback-token",
        bootstrap = BootstrapMerchantDeviceConfig(
            hmacSecret = TestFixtures.TEST_HMAC_SECRET,
        ),
    )

    private val devToken = testConfig.bootstrap.deviceToken
    private val merchantId = testConfig.bootstrap.merchantId
    private val branchId = testConfig.bootstrap.branchId
    private val deviceId = testConfig.bootstrap.deviceId

    private fun testWithBackend(block: suspend ApplicationTestBuilder.() -> Unit) = testApplication {
        environment {
            config = MapApplicationConfig()
        }
        application {
            configureKiposBackend(testConfig)
        }
        block()
    }

    @Test
    fun `health, time, auth 401 and tenant isolation 403`() = testWithBackend {
        val client = createClient { install(ContentNegotiation) { json(KiposJson) } }

        val health = client.get("/api/v1/health")
        assertEquals(HttpStatusCode.OK, health.status)
        assertEquals("OK", health.body<HealthResponse>().status)

        val time = client.get("/api/v1/time")
        assertEquals(HttpStatusCode.OK, time.status)
        assertTrue(time.body<ServerTimeResponse>().serverUtc.endsWith("Z"))

        // Missing auth -> 401
        val unauthCodes = client.get("/api/v1/codes")
        assertEquals(HttpStatusCode.Unauthorized, unauthCodes.status)
        assertEquals("UNAUTHORIZED", unauthCodes.body<ApiErrorResponse>().code)

        // Wrong token -> 401
        val badToken = client.get("/api/v1/codes") {
            header(HttpHeaders.Authorization, "Bearer wrong-token")
        }
        assertEquals(HttpStatusCode.Unauthorized, badToken.status)

        // Tenant mismatch -> 403
        val sale = TestFixtures.buildSignedSale(saleId = "s-forbidden", receiptSequence = 1L)
        val forbiddenResp = client.post("/api/v1/sync/sales") {
            header(HttpHeaders.Authorization, "Bearer $devToken")
            contentType(ContentType.Application.Json)
            setBody(
                SyncSalesBatchRequest(
                    merchantId = "other-merchant",
                    branchId = branchId,
                    deviceId = deviceId,
                    chainHeadHash = sale.entryHash,
                    sales = listOf(sale),
                ),
            )
        }
        assertEquals(HttpStatusCode.Forbidden, forbiddenResp.status)
        assertEquals("FORBIDDEN_TENANT_MISMATCH", forbiddenResp.body<ApiErrorResponse>().code)

        // Valid auth -> 200 codes & sync
        val codesResp = client.get("/api/v1/codes?group=TAX_TYPE") {
            header(HttpHeaders.Authorization, "Bearer $devToken")
        }
        assertEquals(HttpStatusCode.OK, codesResp.status)
        assertEquals(5, codesResp.body<CodeListsResponse>().items.size)

        val syncResp = client.post("/api/v1/sync/sales") {
            header(HttpHeaders.Authorization, "Bearer $devToken")
            contentType(ContentType.Application.Json)
            setBody(
                SyncSalesBatchRequest(
                    merchantId = merchantId,
                    branchId = branchId,
                    deviceId = deviceId,
                    chainHeadHash = sale.entryHash,
                    sales = listOf(sale),
                ),
            )
        }
        assertEquals(HttpStatusCode.OK, syncResp.status)
        assertEquals(1, syncResp.body<SyncSalesBatchResponse>().results.size)
    }

    @Test
    fun `daraja stk push, authenticated callback, spoofed callback rejection, and offline reconciliation`() = testWithBackend {
        val client = createClient { install(ContentNegotiation) { json(KiposJson) } }

        // Initiate STK Push
        val stkResp = client.post("/api/v1/mpesa/stk-push") {
            header(HttpHeaders.Authorization, "Bearer $devToken")
            contentType(ContentType.Application.Json)
            setBody(
                MpesaStkPushRequest(
                    merchantId = merchantId,
                    branchId = branchId,
                    deviceId = deviceId,
                    saleId = "sale-mpesa-1",
                    paymentId = "pay-mpesa-1",
                    phoneNumber = "254712345678",
                    amountCents = 25_000L,
                    accountReference = "INV001",
                ),
            )
        }
        assertEquals(HttpStatusCode.OK, stkResp.status)
        val stkBody = stkResp.body<MpesaStkPushResponse>()
        assertEquals(PaymentVerificationStatus.PENDING_STK, stkBody.verificationStatus)

        // Spoofed callback (wrong secret) -> 401
        val spoofed = client.post("/api/v1/mpesa/callback") {
            header("X-Daraja-Callback-Secret", "spoofed-secret")
            contentType(ContentType.Application.Json)
            setBody(
                MpesaCallbackRequest(
                    checkoutRequestId = stkBody.checkoutRequestId,
                    resultCode = 0,
                    resultDesc = "Success",
                    mpesaReceiptNumber = "QAB9999999",
                    amountCents = 25_000L,
                ),
            )
        }
        assertEquals(HttpStatusCode.Unauthorized, spoofed.status)

        // Authentic callback -> 200 VERIFIED
        val validCb = client.post("/api/v1/mpesa/callback") {
            header("X-Daraja-Callback-Secret", testConfig.darajaCallbackSecret)
            contentType(ContentType.Application.Json)
            setBody(
                MpesaCallbackRequest(
                    checkoutRequestId = stkBody.checkoutRequestId,
                    resultCode = 0,
                    resultDesc = "The service request is processed successfully.",
                    mpesaReceiptNumber = "qab9999999",
                    amountCents = 25_000L,
                ),
            )
        }
        assertEquals(HttpStatusCode.OK, validCb.status)
        assertEquals(PaymentVerificationStatus.VERIFIED, validCb.body<MpesaCallbackResponse>().verificationStatus)

        // Offline reconciliation for STK payment + manual offline valid/failed receipts
        val recResp = client.post("/api/v1/mpesa/reconcile") {
            header(HttpHeaders.Authorization, "Bearer $devToken")
            contentType(ContentType.Application.Json)
            setBody(
                MpesaReconcileRequest(
                    merchantId = merchantId,
                    branchId = branchId,
                    deviceId = deviceId,
                    items = listOf(
                        MpesaReconcileItemDto("pay-mpesa-1", "sale-mpesa-1", null, stkBody.checkoutRequestId, 25_000L),
                        MpesaReconcileItemDto("pay-offline-ok", "sale-mpesa-2", "SIM_OK_001", null, 10_000L),
                        MpesaReconcileItemDto("pay-offline-bad", "sale-mpesa-3", "SIM_FAIL_001", null, 10_000L),
                    ),
                ),
            )
        }
        assertEquals(HttpStatusCode.OK, recResp.status)
        val recBody = recResp.body<MpesaReconcileResponse>().results.associateBy { it.paymentId }
        assertEquals(PaymentVerificationStatus.VERIFIED, recBody.getValue("pay-mpesa-1").verificationStatus)
        assertEquals("QAB9999999", recBody.getValue("pay-mpesa-1").mpesaReference)
        assertEquals(PaymentVerificationStatus.VERIFIED, recBody.getValue("pay-offline-ok").verificationStatus)
        assertEquals(PaymentVerificationStatus.FAILED, recBody.getValue("pay-offline-bad").verificationStatus)
    }

    @Test
    fun `item registration, stock movements, onboarding steps, and telemetry endpoints`() = testWithBackend {
        val client = createClient { install(ContentNegotiation) { json(KiposJson) } }

        // Register valid item
        val regResp = client.post("/api/v1/items/register") {
            header(HttpHeaders.Authorization, "Bearer $devToken")
            contentType(ContentType.Application.Json)
            setBody(
                RegisterItemRequest(
                    merchantId = merchantId,
                    branchId = branchId,
                    deviceId = deviceId,
                    itemId = "item-milk-500",
                    sku = "MILK500",
                    name = "Fresh Milk 500ml",
                    kraItemCode = "KE2NT000099",
                    itemTypeCode = "2",
                    itemClassCode = "50131700",
                    taxTypeCode = TaxType.A_EXEMPT,
                    unitPriceCents = 6_500L,
                    operatorId = "owner-1",
                    operatorName = "Owner",
                ),
            )
        }
        assertEquals(HttpStatusCode.OK, regResp.status)
        assertTrue(regResp.body<RegisterItemResponse>().registered)

        // Stock movements (valid + invalid sign)
        val stockResp = client.post("/api/v1/sync/stock-movements") {
            header(HttpHeaders.Authorization, "Bearer $devToken")
            contentType(ContentType.Application.Json)
            setBody(
                SyncStockMovementsRequest(
                    merchantId = merchantId,
                    branchId = branchId,
                    deviceId = deviceId,
                    movements = listOf(
                        StockMovementSyncDto(
                            movementId = "mov-open-1",
                            itemId = "item-milk-500",
                            kraItemCode = "KE2NT000099",
                            itemClassCode = "50131700",
                            itemName = "Fresh Milk 500ml",
                            packagingUnitCode = "NT",
                            quantityUnitCode = "U",
                            taxTypeCode = TaxType.A_EXEMPT,
                            unitPriceCents = 6_500L,
                            movementType = MovementType.OPENING,
                            quantityMilli = 20_000L,
                            cashierId = "owner-1",
                            cashierName = "Owner",
                            createdAt = "2026-12-04T09:00:00Z",
                        ),
                        StockMovementSyncDto(
                            movementId = "mov-bad-sign",
                            itemId = "item-milk-500",
                            kraItemCode = "KE2NT000099",
                            itemClassCode = "50131700",
                            itemName = "Fresh Milk 500ml",
                            packagingUnitCode = "NT",
                            quantityUnitCode = "U",
                            taxTypeCode = TaxType.A_EXEMPT,
                            unitPriceCents = 6_500L,
                            movementType = MovementType.DAMAGE_LOSS,
                            quantityMilli = 1_000L, // invalid positive for outbound!
                            cashierId = "owner-1",
                            cashierName = "Owner",
                            createdAt = "2026-12-04T09:01:00Z",
                        ),
                    ),
                ),
            )
        }
        assertEquals(HttpStatusCode.OK, stockResp.status)
        val stockResults = stockResp.body<SyncStockMovementsResponse>().results.associateBy { it.movementId }
        assertTrue(stockResults.getValue("mov-open-1").accepted)
        assertFalse(stockResults.getValue("mov-bad-sign").accepted)

        // Onboarding checklist GET + PUT
        val obGet = client.get("/api/v1/onboarding/$merchantId") {
            header(HttpHeaders.Authorization, "Bearer $devToken")
        }
        assertEquals(HttpStatusCode.OK, obGet.status)
        assertEquals(OnboardingStepStatus.NOT_STARTED, obGet.body<OnboardingStatusResponse>().overallStatus)

        val obPut = client.put("/api/v1/onboarding/$merchantId/step") {
            header(HttpHeaders.Authorization, "Bearer $devToken")
            contentType(ContentType.Application.Json)
            setBody(
                UpdateOnboardingStepRequest(
                    stepKey = "KRA_SANDBOX_REGISTRATION",
                    status = OnboardingStepStatus.COMPLETED,
                    notes = "Sandbox TIN approved",
                ),
            )
        }
        assertEquals(HttpStatusCode.OK, obPut.status)
        assertEquals(OnboardingStepStatus.IN_PROGRESS, obPut.body<OnboardingStatusResponse>().overallStatus)

        // Telemetry
        val telResp = client.post("/api/v1/telemetry") {
            header(HttpHeaders.Authorization, "Bearer $devToken")
            contentType(ContentType.Application.Json)
            setBody(
                TelemetryBatchRequest(
                    merchantId = merchantId,
                    branchId = branchId,
                    deviceId = deviceId,
                    events = listOf(
                        TelemetryEventDto(
                            eventId = "evt-1",
                            eventType = "SYNC_RETRY",
                            severity = TelemetrySeverity.WARN,
                            payloadJson = "{\"pendingCount\":2}",
                            createdAt = "2026-12-04T10:00:00Z",
                        ),
                    ),
                ),
            )
        }
        assertEquals(HttpStatusCode.OK, telResp.status)
        assertEquals(1, telResp.body<TelemetryBatchResponse>().acceptedCount)
    }

    @Test
    fun `malformed JSON returns HTTP 400 INVALID_JSON instead of 500`() = testWithBackend {
        val client = createClient { install(ContentNegotiation) { json(KiposJson) } }

        val badJsonSync = client.post("/api/v1/sync/sales") {
            header(HttpHeaders.Authorization, "Bearer $devToken")
            contentType(ContentType.Application.Json)
            setBody("""{"merchantId": "broken-json""")
        }
        assertEquals(HttpStatusCode.BadRequest, badJsonSync.status)
        assertEquals("INVALID_JSON", badJsonSync.body<ApiErrorResponse>().code)

        val missingFieldsCallback = client.post("/api/v1/mpesa/callback") {
            header("X-Daraja-Callback-Secret", testConfig.darajaCallbackSecret)
            contentType(ContentType.Application.Json)
            setBody("""{"resultCode": 0}""")
        }
        assertEquals(HttpStatusCode.BadRequest, missingFieldsCallback.status)
        assertEquals("INVALID_JSON", missingFieldsCallback.body<ApiErrorResponse>().code)
    }

    @Test
    fun `cross-tenant M-Pesa reconcile, receipt reuse, and wrong amount are rejected`() = testApplication {
        lateinit var container: BackendContainer
        environment {
            config = MapApplicationConfig()
        }
        application {
            container = configureKiposBackend(testConfig)
        }
        startApplication()
        val client = createClient { install(ContentNegotiation) { json(KiposJson) } }

        // Register a second distinct merchant/device
        container.db.registerMerchantAndDevice(
            merchant = BackendMerchantRow(
                merchantId = "merchant-other-002",
                branchId = "00",
                kraPin = "P059999999Y",
                businessName = "Other Kiosk",
                branchName = "Branch 00",
                vscuBaseUrl = null,
                integratorName = "Kipos",
            ),
            device = BackendDeviceRow(
                deviceId = "device-other-002",
                merchantId = "merchant-other-002",
                branchId = "00",
                deviceToken = "other-token-002",
                deviceSerial = "SER-OTHER",
                hmacSecret = null,
                active = true,
            ),
        )

        // Merchant 1 initiates STK push and completes callback for 25,000 cents with receipt QAB8888888
        val stk = client.post("/api/v1/mpesa/stk-push") {
            header(HttpHeaders.Authorization, "Bearer $devToken")
            contentType(ContentType.Application.Json)
            setBody(
                MpesaStkPushRequest(
                    merchantId = merchantId,
                    branchId = branchId,
                    deviceId = deviceId,
                    saleId = "sale-m1",
                    paymentId = "pay-m1-stk",
                    phoneNumber = "254712345678",
                    amountCents = 25_000L,
                    accountReference = "INV-M1",
                ),
            )
        }.body<MpesaStkPushResponse>()

        client.post("/api/v1/mpesa/callback") {
            header("X-Daraja-Callback-Secret", testConfig.darajaCallbackSecret)
            contentType(ContentType.Application.Json)
            setBody(
                MpesaCallbackRequest(
                    checkoutRequestId = stk.checkoutRequestId,
                    resultCode = 0,
                    resultDesc = "Success",
                    mpesaReceiptNumber = "QAB8888888",
                    amountCents = 25_000L,
                ),
            )
        }

        // Same merchant reconciling with wrong amountCents -> FAILED
        val wrongAmountResp = client.post("/api/v1/mpesa/reconcile") {
            header(HttpHeaders.Authorization, "Bearer $devToken")
            contentType(ContentType.Application.Json)
            setBody(
                MpesaReconcileRequest(
                    merchantId = merchantId,
                    branchId = branchId,
                    deviceId = deviceId,
                    items = listOf(
                        MpesaReconcileItemDto("pay-m1-stk", "sale-m1", "QAB8888888", stk.checkoutRequestId, 10_000L),
                    ),
                ),
            )
        }.body<MpesaReconcileResponse>()
        assertEquals(PaymentVerificationStatus.FAILED, wrongAmountResp.results.single().verificationStatus)

        // Same merchant attempting to reuse QAB8888888 on a different paymentId -> FAILED
        val reuseResp = client.post("/api/v1/mpesa/reconcile") {
            header(HttpHeaders.Authorization, "Bearer $devToken")
            contentType(ContentType.Application.Json)
            setBody(
                MpesaReconcileRequest(
                    merchantId = merchantId,
                    branchId = branchId,
                    deviceId = deviceId,
                    items = listOf(
                        MpesaReconcileItemDto("pay-m1-reuse", "sale-m1-b", "QAB8888888", null, 25_000L),
                    ),
                ),
            )
        }.body<MpesaReconcileResponse>()
        assertEquals(PaymentVerificationStatus.FAILED, reuseResp.results.single().verificationStatus)

        // Merchant 2 attempting to reconcile Merchant 1's paymentId / checkoutRequestId / receipt -> FAILED
        val crossTenantResp = client.post("/api/v1/mpesa/reconcile") {
            header(HttpHeaders.Authorization, "Bearer other-token-002")
            contentType(ContentType.Application.Json)
            setBody(
                MpesaReconcileRequest(
                    merchantId = "merchant-other-002",
                    branchId = "00",
                    deviceId = "device-other-002",
                    items = listOf(
                        MpesaReconcileItemDto("pay-m1-stk", "sale-m2", null, null, 25_000L),
                        MpesaReconcileItemDto("pay-m2-co", "sale-m2b", null, stk.checkoutRequestId, 25_000L),
                        MpesaReconcileItemDto("pay-m2-ref", "sale-m2c", "QAB8888888", null, 25_000L),
                    ),
                ),
            )
        }.body<MpesaReconcileResponse>()
        assertTrue(crossTenantResp.results.all { it.verificationStatus == PaymentVerificationStatus.FAILED })
    }

    @Test
    fun `BackendConfig fromApplicationConfig parses fiscal mode, daraja, and bootstrap config`() {
        val mapConfig = MapApplicationConfig(
            "kipos.databasePath" to "custom.db",
            "kipos.fiscalMode" to "VSCU",
            "kipos.vscuBaseUrl" to "http://127.0.0.1:9090/vscu",
            "kipos.oscuBaseUrl" to "https://oscu.example/api",
            "kipos.oscuCmcKey" to "cmc-999",
            "kipos.darajaBaseUrl" to "https://daraja.example",
            "kipos.darajaCallbackSecret" to "cb-sec",
            "kipos.darajaConsumerKey" to "ck",
            "kipos.darajaConsumerSecret" to "cs",
            "kipos.darajaShortcode" to "600123",
            "kipos.darajaPasskey" to "pk",
            "kipos.darajaCallbackUrl" to "https://kipos.example/cb",
            "kipos.integratorName" to "Kipos Integrator",
            "kipos.bootstrap.enabled" to "false",
            "kipos.bootstrap.merchantId" to "m-cfg",
            "kipos.bootstrap.branchId" to "01",
            "kipos.bootstrap.kraPin" to "P051112223A",
            "kipos.bootstrap.businessName" to "Cfg Shop",
            "kipos.bootstrap.branchName" to "Westlands",
            "kipos.bootstrap.deviceId" to "dev-cfg",
            "kipos.bootstrap.deviceToken" to "tok-cfg",
            "kipos.bootstrap.deviceSerial" to "SER-CFG",
            "kipos.bootstrap.vscuBaseUrl" to "http://127.0.0.1:9099/vscu",
            "kipos.bootstrap.hmacSecret" to "hmac-cfg",
        )

        val parsed = BackendConfig.fromApplicationConfig(mapConfig)
        assertEquals("custom.db", parsed.databasePath)
        assertEquals(FiscalMode.VSCU, parsed.fiscalMode)
        assertEquals("http://127.0.0.1:9090/vscu", parsed.vscuBaseUrl)
        assertEquals("cmc-999", parsed.oscuCmcKey)
        assertEquals("cb-sec", parsed.darajaCallbackSecret)
        assertEquals("600123", parsed.darajaShortcode)
        assertFalse(parsed.bootstrap.enabled)
        assertEquals("m-cfg", parsed.bootstrap.merchantId)
        assertEquals("01", parsed.bootstrap.branchId)
        assertEquals("http://127.0.0.1:9099/vscu", parsed.bootstrap.vscuBaseUrl)
        assertEquals("hmac-cfg", parsed.bootstrap.hmacSecret)
    }
}
