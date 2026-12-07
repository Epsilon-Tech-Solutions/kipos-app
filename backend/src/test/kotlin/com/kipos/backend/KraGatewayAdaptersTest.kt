package com.kipos.backend

import com.kipos.backend.config.BootstrapMerchantDeviceConfig
import com.kipos.backend.db.BackendDatabase
import com.kipos.backend.fiscal.KraFiscalGateway
import com.kipos.backend.fiscal.KraGatewaySaleOutcome
import com.kipos.backend.fiscal.OscuGatewayAdapter
import com.kipos.backend.fiscal.VscuGatewayAdapter
import com.kipos.backend.mpesa.DarajaHttpClient
import com.kipos.backend.stock.KraStockSyncService
import com.kipos.shared.kra.KraApiResultResp
import com.kipos.shared.kra.KraInsertStockIoReq
import com.kipos.shared.kra.KraSaveItemReq
import com.kipos.shared.kra.KraTrnsSalesItem
import com.kipos.shared.kra.KraTrnsSalesSaveReq
import com.kipos.shared.model.FiscalMode
import com.kipos.shared.model.KraCodeItem
import com.kipos.shared.model.MovementType
import com.kipos.shared.model.PaymentVerificationStatus
import com.kipos.shared.model.TaxType
import com.kipos.shared.protocol.StockMovementSyncDto
import com.kipos.shared.protocol.SyncStockMovementsRequest
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class KraGatewayAdaptersTest {

    private fun sampleReq(): KraTrnsSalesSaveReq = KraTrnsSalesSaveReq(
        tin = "P051234567X",
        bhfId = "00",
        invcNo = 1L,
        salesTyCd = "N",
        rcptTyCd = "S",
        pmtTyCd = "01",
        cfmDt = "20261204131530",
        salesDt = "20261204",
        totItemCnt = 1,
        taxblAmtB = 100.0,
        taxAmtB = 16.0,
        totTaxblAmt = 100.0,
        totTaxAmt = 16.0,
        totAmt = 116.0,
        regrId = "c-1",
        regrNm = "Cashier",
        modrId = "c-1",
        modrNm = "Cashier",
        itemList = listOf(
            KraTrnsSalesItem(
                itemSeq = 1,
                itemCd = "KE2NT001",
                itemClsCd = "50161509",
                itemNm = "Sugar",
                pkgUnitCd = "NT",
                qtyUnitCd = "U",
                qty = 1.0,
                prc = 116.0,
                splyAmt = 116.0,
                taxTyCd = "B",
                taxblAmt = 100.0,
                taxAmt = 16.0,
                totAmt = 116.0,
            ),
        ),
    )

    @Test
    fun `VscuGatewayAdapter routes to per-branch vscuBaseUrlOverride and parses success and 503 retryable`() = runBlocking {
        val seenUrls = mutableListOf<String>()
        var callIndex = 0
        val engine = MockEngine { request ->
            seenUrls += request.url.toString()
            callIndex += 1
            if (callIndex == 1) {
                respond(
                    content = """{"resultCd":"000","resultMsg":"It is succeeded","resultDt":"20261204131530","data":{"curRcptNo":7,"totRcptNo":7,"intrlData":"INT","rcptSign":"SIGN","sdcDateTime":"20261204131530","mrcNo":"MRC01","qrCodeUrl":"https://qr"}}""",
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, "application/json"),
                )
            } else {
                respond(
                    content = "Service Unavailable",
                    status = HttpStatusCode.ServiceUnavailable,
                )
            }
        }
        val client = HttpClient(engine) { install(ContentNegotiation) { json(KiposJson) } }
        val adapter = VscuGatewayAdapter(client, "http://shared-vscu:8088/vscu")

        val ok = adapter.submitSale("P051234567X", "00", "http://branch-sidecar:9001/vscu", sampleReq())
        assertTrue(ok is KraGatewaySaleOutcome.Success)
        assertEquals(FiscalMode.VSCU, (ok as KraGatewaySaleOutcome.Success).fiscalMode)
        assertEquals(7L, ok.data.curRcptNo)
        assertEquals("http://branch-sidecar:9001/vscu/trnsSales/saveSales", seenUrls.first())

        val retryable = adapter.submitSale("P051234567X", "00", null, sampleReq())
        assertTrue(retryable is KraGatewaySaleOutcome.RetryableFailure)
        assertEquals("http://shared-vscu:8088/vscu/trnsSales/saveSales", seenUrls[1])
    }

    @Test
    fun `OscuGatewayAdapter sends cmcKey header and distinguishes permanent KRA rejection`() = runBlocking {
        val engine = MockEngine { request ->
            assertEquals("my-cmc-key", request.headers["cmcKey"])
            assertEquals("P051234567X", request.headers["tin"])
            respond(
                content = """{"resultCd":"910","resultMsg":"Invalid tax amount","resultDt":"20261204131530"}""",
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, "application/json"),
            )
        }
        val client = HttpClient(engine) { install(ContentNegotiation) { json(KiposJson) } }
        val adapter = OscuGatewayAdapter(client, "https://etims-sbx.example/api", "my-cmc-key")

        val outcome = adapter.submitSale("P051234567X", "00", null, sampleReq())
        assertTrue(outcome is KraGatewaySaleOutcome.PermanentRejection)
        assertEquals("KRA_910", (outcome as KraGatewaySaleOutcome.PermanentRejection).errorCode)
    }

    @Test
    fun `DarajaHttpClient fetches OAuth token and initiates STK push and status query`() = runBlocking {
        val engine = MockEngine { request ->
            when {
                request.url.encodedPath.contains("/oauth/v1/generate") -> respond(
                    content = """{"access_token":"tok-123"}""",
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, "application/json"),
                )
                request.url.encodedPath.contains("/mpesa/stkpush/v1/processrequest") -> respond(
                    content = """{"MerchantRequestID":"mr-1","CheckoutRequestID":"co-1","ResponseCode":"0","ResponseDescription":"Success","CustomerMessage":"Accept prompt"}""",
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, "application/json"),
                )
                else -> respond(
                    content = """{"ResultCode":"0","ResultDesc":"The service request is processed successfully."}""",
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, "application/json"),
                )
            }
        }
        val client = HttpClient(engine) { install(ContentNegotiation) { json(KiposJson) } }
        val daraja = DarajaHttpClient(
            httpClient = client,
            baseUrl = "https://sandbox.safaricom.co.ke",
            consumerKey = "ck",
            consumerSecret = "cs",
            shortcode = "174379",
            passkey = "pk",
        )

        val stk = daraja.initiateStkPush("254712345678", 50_000L, "INV1", "https://cb")
        assertTrue(stk.accepted)
        assertEquals("co-1", stk.checkoutRequestId)

        val status = daraja.queryTransactionStatus("co-1", null, 50_000L)
        assertEquals(PaymentVerificationStatus.VERIFIED, status.status)
    }

    @Test
    fun `DarajaHttpClient uses HALF_UP KES rounding and throws explicit error on HTTP failure`() = runBlocking {
        val capturedAmounts = mutableListOf<Long>()
        var failStk = false
        var failOAuth = false
        val engine = MockEngine { request ->
            when {
                request.url.encodedPath.contains("/oauth/v1/generate") -> {
                    if (failOAuth) {
                        respond("OAuth Error", HttpStatusCode.InternalServerError)
                    } else {
                        respond(
                            content = """{"access_token":"tok-123"}""",
                            status = HttpStatusCode.OK,
                            headers = headersOf(HttpHeaders.ContentType, "application/json"),
                        )
                    }
                }
                request.url.encodedPath.contains("/mpesa/stkpush/v1/processrequest") -> {
                    val bodyText = when (val b = request.body) {
                        is io.ktor.http.content.TextContent -> b.text
                        is io.ktor.http.content.OutgoingContent.ByteArrayContent -> b.bytes().decodeToString()
                        else -> b.toString()
                    }
                    val match = Regex(""""Amount"\s*:\s*(\d+)""").find(bodyText)
                    if (match != null) capturedAmounts += match.groupValues[1].toLong()
                    if (failStk) {
                        respond("Bad Gateway", HttpStatusCode.BadGateway)
                    } else {
                        respond(
                            content = """{"MerchantRequestID":"mr-1","CheckoutRequestID":"co-1","ResponseCode":"0","ResponseDescription":"Success","CustomerMessage":"Accept"}""",
                            status = HttpStatusCode.OK,
                            headers = headersOf(HttpHeaders.ContentType, "application/json"),
                        )
                    }
                }
                else -> respond("Not Found", HttpStatusCode.NotFound)
            }
        }
        val client = HttpClient(engine) { install(ContentNegotiation) { json(KiposJson) } }
        val daraja = DarajaHttpClient(client, "https://sandbox.safaricom.co.ke", "ck", "cs", "174379", "pk")

        // 150 cents -> 2 KES (HALF_UP), 149 cents -> 1 KES
        daraja.initiateStkPush("254712345678", 150L, "INV-150", "https://cb")
        daraja.initiateStkPush("254712345678", 149L, "INV-149", "https://cb")
        assertEquals(listOf(2L, 1L), capturedAmounts)

        failStk = true
        assertThrows(IllegalStateException::class.java) {
            runBlocking { daraja.initiateStkPush("254712345678", 1000L, "INV-ERR", "https://cb") }
        }

        failStk = false
        failOAuth = true
        assertThrows(IllegalStateException::class.java) {
            runBlocking { daraja.initiateStkPush("254712345678", 1000L, "INV-ERR2", "https://cb") }
        }
    }

    @Test
    fun `KraStockSyncService durably binds sarNo before KRA call and reuses sarNo on retry`() = runBlocking {
        val seenSarNos = mutableListOf<Long>()
        var failNext = true
        val gateway = object : KraFiscalGateway {
            override val mode: FiscalMode = FiscalMode.SIMULATOR
            override suspend fun submitSale(merchantTin: String, branchId: String, vscuBaseUrlOverride: String?, req: KraTrnsSalesSaveReq): KraGatewaySaleOutcome =
                error("unused")
            override suspend fun registerItem(merchantTin: String, branchId: String, vscuBaseUrlOverride: String?, req: KraSaveItemReq): KraApiResultResp =
                error("unused")
            override suspend fun fetchCodeLists(merchantTin: String, branchId: String, vscuBaseUrlOverride: String?): List<KraCodeItem> =
                emptyList()
            override suspend fun insertStockIo(merchantTin: String, branchId: String, vscuBaseUrlOverride: String?, req: KraInsertStockIoReq): KraApiResultResp {
                seenSarNos += req.sarNo
                return if (failNext) {
                    failNext = false
                    KraApiResultResp("999", "Transient KRA error", "20261204120000")
                } else {
                    KraApiResultResp("000", "It is succeeded", "20261204120000")
                }
            }
        }

        BackendDatabase(":memory:").use { db ->
            val bootstrap = BootstrapMerchantDeviceConfig()
            db.bootstrapDefaults(bootstrap, "Kipos")
            val stockService = KraStockSyncService(db, gateway)

            val mov1 = StockMovementSyncDto(
                movementId = "mov-retry-1",
                itemId = "item-1",
                kraItemCode = "KE2NT001",
                itemClassCode = "50161509",
                itemName = "Sugar",
                packagingUnitCode = "NT",
                quantityUnitCode = "U",
                taxTypeCode = TaxType.B_VAT_16,
                unitPriceCents = 10_000L,
                movementType = MovementType.OPENING,
                quantityMilli = 5_000L,
                cashierId = "u-1",
                cashierName = "Owner",
                createdAt = "2026-12-04T10:00:00Z",
            )
            val mov2 = mov1.copy(movementId = "mov-next-2")

            val req1 = SyncStockMovementsRequest(bootstrap.merchantId, bootstrap.branchId, bootstrap.deviceId, listOf(mov1))
            val firstResp = stockService.syncStockMovements(req1)
            assertFalse(firstResp.results.single().accepted)

            val retryResp = stockService.syncStockMovements(req1)
            assertTrue(retryResp.results.single().accepted)

            val nextResp = stockService.syncStockMovements(
                SyncStockMovementsRequest(bootstrap.merchantId, bootstrap.branchId, bootstrap.deviceId, listOf(mov2)),
            )
            assertTrue(nextResp.results.single().accepted)
            // mov-retry-1 reused sarNo=1 across failure+retry, and mov-next-2 got sarNo=2 (no gap!)
            assertEquals(listOf(1L, 1L, 2L), seenSarNos)
        }
    }
}
