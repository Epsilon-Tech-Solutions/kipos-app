package com.kipos.backend

import com.kipos.backend.config.BackendConfig
import com.kipos.backend.config.BootstrapMerchantDeviceConfig
import com.kipos.backend.fiscal.KraFiscalGateway
import com.kipos.backend.fiscal.KraGatewaySaleOutcome
import com.kipos.backend.fiscal.KraSandboxSimulator
import com.kipos.backend.mpesa.DarajaSandboxSimulator
import com.kipos.shared.hash.CanonicalPaymentInput
import com.kipos.shared.hash.CanonicalSaleInput
import com.kipos.shared.hash.CanonicalSaleItemInput
import com.kipos.shared.hash.CanonicalSaleSerializer
import com.kipos.shared.hash.HmacChainVerifier
import com.kipos.shared.hash.JvmHmacSigner
import com.kipos.shared.kra.KraApiResultResp
import com.kipos.shared.kra.KraInsertStockIoReq
import com.kipos.shared.kra.KraSaveItemReq
import com.kipos.shared.kra.KraTrnsSalesSaveReq
import com.kipos.shared.model.ChainAuditStatus
import com.kipos.shared.model.FiscalMode
import com.kipos.shared.model.FiscalPattern
import com.kipos.shared.model.KraCodeItem
import com.kipos.shared.model.MoneyAndQuantity
import com.kipos.shared.model.MovementType
import com.kipos.shared.model.OnboardingStepStatus
import com.kipos.shared.model.PaymentMethod
import com.kipos.shared.model.PaymentRecord
import com.kipos.shared.model.PaymentVerificationStatus
import com.kipos.shared.model.ReceiptType
import com.kipos.shared.model.SaleAggregate
import com.kipos.shared.model.SaleItemRecord
import com.kipos.shared.model.SaleRecord
import com.kipos.shared.model.SaleType
import com.kipos.shared.model.TaxRoundingMode
import com.kipos.shared.model.TaxType
import com.kipos.shared.model.TelemetrySeverity
import com.kipos.shared.protocol.ApiErrorResponse
import com.kipos.shared.protocol.CodeListsResponse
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
import com.kipos.shared.protocol.SaleSyncDisposition
import com.kipos.shared.protocol.ServerTimeResponse
import com.kipos.shared.protocol.StockMovementSyncDto
import com.kipos.shared.protocol.SyncPaymentDto
import com.kipos.shared.protocol.SyncSaleDto
import com.kipos.shared.protocol.SyncSaleItemDto
import com.kipos.shared.protocol.SyncSalesBatchRequest
import com.kipos.shared.protocol.SyncSalesBatchResponse
import com.kipos.shared.protocol.SyncStockMovementsRequest
import com.kipos.shared.protocol.SyncStockMovementsResponse
import com.kipos.shared.protocol.TelemetryBatchRequest
import com.kipos.shared.protocol.TelemetryBatchResponse
import com.kipos.shared.protocol.TelemetryEventDto
import com.kipos.shared.protocol.UpdateOnboardingStepRequest
import com.kipos.shared.tax.TaxCalculator
import com.kipos.shared.tax.TaxLineInput
import com.kipos.shared.time.KraDateFormatter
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
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

/**
 * Cross-module end-to-end test suite exercising `:shared` domain/tax/hash/time/mapper contracts
 * together with `:backend` Ktor HTTP endpoints, SQLite persistence, [KraSandboxSimulator], and
 * [DarajaSandboxSimulator].
 */
class EndToEndPosToKraE2ETest {

    private val fixedClock = Clock.fixed(Instant.parse("2026-12-04T11:30:00Z"), ZoneOffset.UTC)
    private val deviceSecret = "e2e-keystore-device-hmac-secret-key"
    private val signer = JvmHmacSigner.fromUtf8Secret(deviceSecret)

    private val e2eConfig = BackendConfig.forInMemoryTest(
        fiscalMode = FiscalMode.SIMULATOR,
        darajaCallbackSecret = "e2e-daraja-webhook-secret",
        bootstrap = BootstrapMerchantDeviceConfig(
            merchantId = "merchant-e2e-001",
            branchId = "00",
            kraPin = "P051998877Z",
            businessName = "Mama Zawadi Kiosk",
            branchName = "Kawangware Stall 4",
            deviceId = "device-e2e-001",
            deviceToken = "e2e-bearer-token-001",
            deviceSerial = "TECNO-CK6-001",
            hmacSecret = deviceSecret,
        ),
    )

    private val merchantId = e2eConfig.bootstrap.merchantId
    private val branchId = e2eConfig.bootstrap.branchId
    private val deviceId = e2eConfig.bootstrap.deviceId
    private val deviceToken = e2eConfig.bootstrap.deviceToken

    private class RecordingKraGateway(
        private val delegate: KraFiscalGateway,
    ) : KraFiscalGateway {
        val submittedSales = mutableListOf<KraTrnsSalesSaveReq>()
        val registeredItems = mutableListOf<KraSaveItemReq>()
        val submittedStockIo = mutableListOf<KraInsertStockIoReq>()

        override val mode: FiscalMode
            get() = delegate.mode

        override suspend fun submitSale(
            merchantTin: String,
            branchId: String,
            vscuBaseUrlOverride: String?,
            req: KraTrnsSalesSaveReq,
        ): KraGatewaySaleOutcome {
            submittedSales += req
            return delegate.submitSale(merchantTin, branchId, vscuBaseUrlOverride, req)
        }

        override suspend fun registerItem(
            merchantTin: String,
            branchId: String,
            vscuBaseUrlOverride: String?,
            req: KraSaveItemReq,
        ): KraApiResultResp {
            registeredItems += req
            return delegate.registerItem(merchantTin, branchId, vscuBaseUrlOverride, req)
        }

        override suspend fun insertStockIo(
            merchantTin: String,
            branchId: String,
            vscuBaseUrlOverride: String?,
            req: KraInsertStockIoReq,
        ): KraApiResultResp {
            submittedStockIo += req
            return delegate.insertStockIo(merchantTin, branchId, vscuBaseUrlOverride, req)
        }

        override suspend fun fetchCodeLists(
            merchantTin: String,
            branchId: String,
            vscuBaseUrlOverride: String?,
        ): List<KraCodeItem> = delegate.fetchCodeLists(merchantTin, branchId, vscuBaseUrlOverride)
    }

    private fun runE2E(
        kraSimulator: KraSandboxSimulator = KraSandboxSimulator(fixedClock),
        darajaSimulator: DarajaSandboxSimulator = DarajaSandboxSimulator(),
        block: suspend ApplicationTestBuilder.(RecordingKraGateway, DarajaSandboxSimulator) -> Unit,
    ) {
        val recordingGateway = RecordingKraGateway(kraSimulator)
        testApplication {
            environment {
                config = MapApplicationConfig()
            }
            application {
                configureKiposBackend(
                    config = e2eConfig,
                    kraGatewayOverride = recordingGateway,
                    darajaClientOverride = darajaSimulator,
                    clock = fixedClock,
                )
            }
            block(recordingGateway, darajaSimulator)
        }
    }

    private data class PosCartLineSpec(
        val lineNumber: Int,
        val itemId: String,
        val itemName: String,
        val kraItemCode: String,
        val itemClassCode: String,
        val packagingUnitCode: String = "NT",
        val quantityUnitCode: String = "U",
        val quantityMilli: Long,
        val unitPriceCents: Long,
        val taxType: TaxType,
        val taxInclusive: Boolean = true,
    )

    private data class PosPaymentSpec(
        val paymentId: String,
        val method: PaymentMethod,
        val amountCents: Long,
        val mpesaReference: String? = null,
        val mpesaPhone: String? = null,
        val verificationStatus: PaymentVerificationStatus = PaymentVerificationStatus.NOT_APPLICABLE,
        val checkoutRequestId: String? = null,
    )

    private fun buildPosSale(
        saleId: String,
        receiptSequence: Long,
        prevHash: String,
        lines: List<PosCartLineSpec>,
        roundingMode: TaxRoundingMode = TaxRoundingMode.PER_LINE_HALF_UP,
        saleTypeCode: SaleType = SaleType.NORMAL,
        receiptTypeCode: ReceiptType = ReceiptType.SALE,
        originalSaleId: String? = null,
        customerPin: String? = null,
        customerName: String? = null,
        payments: List<PosPaymentSpec>? = null,
        deviceTimestamp: String = "2026-12-04T11:25:00Z",
        corruptLineTaxDeltaCents: Long = 0L,
    ): SyncSaleDto {
        val summary = TaxCalculator.calculateInvoice(
            inputs = lines.map { spec ->
                TaxLineInput(
                    lineNumber = spec.lineNumber,
                    itemId = spec.itemId,
                    unitPriceCents = spec.unitPriceCents,
                    quantityMilli = spec.quantityMilli,
                    taxType = spec.taxType,
                    taxRateBps = spec.taxType.defaultRateBps,
                    taxInclusive = spec.taxInclusive,
                )
            },
            roundingMode = roundingMode,
        )

        val saleItems = lines.sortedBy { it.lineNumber }.zip(summary.lines).mapIndexed { idx, (spec, calc) ->
            val adjustedTax = if (idx == 0) calc.taxAmountCents + corruptLineTaxDeltaCents else calc.taxAmountCents
            val adjustedNet = if (idx == 0) calc.netAmountCents - corruptLineTaxDeltaCents else calc.netAmountCents
            val adjustedGross = adjustedNet + adjustedTax
            SyncSaleItemDto(
                saleItemId = "$saleId-item-${spec.lineNumber}",
                lineNumber = spec.lineNumber,
                itemId = spec.itemId,
                itemNameSnapshot = spec.itemName,
                kraItemCodeSnapshot = spec.kraItemCode,
                itemClassCodeSnapshot = spec.itemClassCode,
                packagingUnitCodeSnapshot = spec.packagingUnitCode,
                quantityUnitCodeSnapshot = spec.quantityUnitCode,
                quantityMilli = spec.quantityMilli,
                unitPriceCents = spec.unitPriceCents,
                taxTypeCode = spec.taxType,
                taxRateBps = spec.taxType.defaultRateBps,
                netAmountCents = adjustedNet,
                taxAmountCents = adjustedTax,
                grossAmountCents = adjustedGross,
            )
        }

        val totalNet = saleItems.sumOf { it.netAmountCents }
        val totalTax = saleItems.sumOf { it.taxAmountCents }
        val totalGross = saleItems.sumOf { it.grossAmountCents }

        val effectivePayments = payments ?: listOf(
            PosPaymentSpec(
                paymentId = "$saleId-pay-1",
                method = PaymentMethod.CASH,
                amountCents = totalGross,
                verificationStatus = PaymentVerificationStatus.NOT_APPLICABLE,
            ),
        )
        require(effectivePayments.sumOf { it.amountCents } == totalGross) {
            "Payments must sum to totalGross ($totalGross)"
        }

        val canonicalInput = CanonicalSaleInput(
            saleId = saleId,
            deviceId = deviceId,
            cashierId = "cashier-007",
            receiptSequence = receiptSequence,
            saleTypeCode = saleTypeCode,
            receiptTypeCode = receiptTypeCode,
            originalSaleId = originalSaleId,
            customerPin = customerPin,
            customerName = customerName,
            subtotalNetCents = totalNet,
            totalTaxCents = totalTax,
            totalGrossCents = totalGross,
            deviceTimestamp = deviceTimestamp,
            prevHash = prevHash,
            items = saleItems.map { item ->
                CanonicalSaleItemInput(
                    saleItemId = item.saleItemId,
                    lineNumber = item.lineNumber,
                    itemId = item.itemId,
                    itemNameSnapshot = item.itemNameSnapshot,
                    kraItemCodeSnapshot = item.kraItemCodeSnapshot,
                    quantityUnitCodeSnapshot = item.quantityUnitCodeSnapshot,
                    quantityMilli = item.quantityMilli,
                    unitPriceCents = item.unitPriceCents,
                    taxTypeCode = item.taxTypeCode,
                    taxRateBps = item.taxRateBps,
                    netAmountCents = item.netAmountCents,
                    taxAmountCents = item.taxAmountCents,
                    grossAmountCents = item.grossAmountCents,
                )
            },
            payments = effectivePayments.map { p ->
                CanonicalPaymentInput(
                    paymentId = p.paymentId,
                    method = p.method,
                    amountCents = p.amountCents,
                )
            },
        )
        val entryHash = HmacChainVerifier.computeEntryHash(canonicalInput, signer)

        return SyncSaleDto(
            saleId = saleId,
            deviceId = deviceId,
            cashierId = "cashier-007",
            cashierName = "Amina Otieno",
            receiptSequence = receiptSequence,
            saleTypeCode = saleTypeCode,
            receiptTypeCode = receiptTypeCode,
            originalSaleId = originalSaleId,
            customerPin = customerPin,
            customerName = customerName,
            subtotalNetCents = totalNet,
            totalTaxCents = totalTax,
            totalGrossCents = totalGross,
            deviceTimestamp = deviceTimestamp,
            prevHash = prevHash,
            entryHash = entryHash,
            items = saleItems,
            payments = effectivePayments.map { p ->
                SyncPaymentDto(
                    paymentId = p.paymentId,
                    method = p.method,
                    amountCents = p.amountCents,
                    mpesaReference = MoneyAndQuantity.normalizeMpesaReference(p.mpesaReference),
                    mpesaPhone = p.mpesaPhone,
                    verificationStatus = p.verificationStatus,
                    checkoutRequestId = p.checkoutRequestId,
                )
            },
        )
    }

    @Test
    fun `multi-item POS sales with PER_LINE_HALF_UP and PER_INVOICE_HALF_UP fiscalize, return QR and CU serial, and replay idempotently`() = runE2E { kraSpy, _ ->
        val client = createClient { install(ContentNegotiation) { json(KiposJson) } }

        val multiTaxCart = listOf(
            PosCartLineSpec(
                lineNumber = 1,
                itemId = "item-sugar-1kg",
                itemName = "Kabras Sugar 1kg",
                kraItemCode = "KE2BG000001",
                itemClassCode = "50161509",
                packagingUnitCode = "BG",
                quantityUnitCode = "KG",
                quantityMilli = MoneyAndQuantity.parseQuantityToMilli("1.500"),
                unitPriceCents = MoneyAndQuantity.parseKesToCents("185.00"),
                taxType = TaxType.B_VAT_16,
                taxInclusive = true,
            ),
            PosCartLineSpec(
                lineNumber = 2,
                itemId = "item-fuel-kerosene",
                itemName = "Paraffin 1L",
                kraItemCode = "KE2BO000002",
                itemClassCode = "15111500",
                packagingUnitCode = "BO",
                quantityUnitCode = "LTR",
                quantityMilli = 1_000L,
                unitPriceCents = 15_000L,
                taxType = TaxType.E_VAT_8,
                taxInclusive = true,
            ),
            PosCartLineSpec(
                lineNumber = 3,
                itemId = "item-milk-500ml",
                itemName = "Fresh Milk 500ml",
                kraItemCode = "KE2PK000003",
                itemClassCode = "50131700",
                packagingUnitCode = "PK",
                quantityUnitCode = "U",
                quantityMilli = 2_000L,
                unitPriceCents = 6_500L,
                taxType = TaxType.A_EXEMPT,
                taxInclusive = true,
            ),
        )

        // Sale 1: PER_LINE_HALF_UP with split payment (CASH + MPESA)
        val perLineSummary = TaxCalculator.calculateInvoice(
            inputs = multiTaxCart.map {
                TaxLineInput(it.lineNumber, it.itemId, it.unitPriceCents, it.quantityMilli, it.taxType, it.taxType.defaultRateBps, it.taxInclusive)
            },
            roundingMode = TaxRoundingMode.PER_LINE_HALF_UP,
        )
        val cashPortion = 30_000L
        val mpesaPortion = perLineSummary.totalGrossCents - cashPortion
        val sale1 = buildPosSale(
            saleId = "e2e-sale-per-line-1",
            receiptSequence = 1L,
            prevHash = HmacChainVerifier.GENESIS_HASH,
            lines = multiTaxCart,
            roundingMode = TaxRoundingMode.PER_LINE_HALF_UP,
            payments = listOf(
                PosPaymentSpec("pay-s1-cash", PaymentMethod.CASH, cashPortion),
                PosPaymentSpec(
                    paymentId = "pay-s1-mpesa",
                    method = PaymentMethod.MPESA,
                    amountCents = mpesaPortion,
                    mpesaReference = "QAB1234567",
                    mpesaPhone = "254712345678",
                    verificationStatus = PaymentVerificationStatus.UNVERIFIED_OFFLINE,
                ),
            ),
        )

        // Sale 2: PER_INVOICE_HALF_UP across 2 fractional VAT-16 lines (50.00 KES each) so largest-remainder cent allocation differs from PER_LINE_HALF_UP
        val fractionalCart = listOf(
            PosCartLineSpec(1, "item-candy-a", "Sweet A", "KE2NT000010", "50161800", quantityMilli = 1_000L, unitPriceCents = 5_000L, taxType = TaxType.B_VAT_16),
            PosCartLineSpec(2, "item-candy-b", "Sweet B", "KE2NT000011", "50161800", quantityMilli = 1_000L, unitPriceCents = 5_000L, taxType = TaxType.B_VAT_16),
        )
        val perLineFractional = TaxCalculator.calculateInvoice(
            inputs = fractionalCart.map { TaxLineInput(it.lineNumber, it.itemId, it.unitPriceCents, it.quantityMilli, it.taxType, it.taxType.defaultRateBps, it.taxInclusive) },
            roundingMode = TaxRoundingMode.PER_LINE_HALF_UP,
        )
        val perInvoiceFractional = TaxCalculator.calculateInvoice(
            inputs = fractionalCart.map { TaxLineInput(it.lineNumber, it.itemId, it.unitPriceCents, it.quantityMilli, it.taxType, it.taxType.defaultRateBps, it.taxInclusive) },
            roundingMode = TaxRoundingMode.PER_INVOICE_HALF_UP,
        )
        assertEquals(1_380L, perLineFractional.totalTaxCents)
        assertEquals(1_379L, perInvoiceFractional.totalTaxCents)
        assertEquals(690L, perInvoiceFractional.lines[0].taxAmountCents)
        assertEquals(689L, perInvoiceFractional.lines[1].taxAmountCents)
        assertEquals(perInvoiceFractional.totalTaxCents, perInvoiceFractional.lines.sumOf { it.taxAmountCents })
        assertEquals(10_000L, perInvoiceFractional.totalGrossCents)

        val sale2 = buildPosSale(
            saleId = "e2e-sale-per-inv-2",
            receiptSequence = 2L,
            prevHash = sale1.entryHash,
            lines = fractionalCart,
            roundingMode = TaxRoundingMode.PER_INVOICE_HALF_UP,
            deviceTimestamp = "2026-12-04T11:26:00Z",
        )

        val batchReq = SyncSalesBatchRequest(
            merchantId = merchantId,
            branchId = branchId,
            deviceId = deviceId,
            chainHeadHash = sale2.entryHash,
            fiscalPattern = FiscalPattern.PATTERN_A_VSCU,
            taxRoundingMode = TaxRoundingMode.PER_LINE_HALF_UP,
            sales = listOf(sale1, sale2),
        )

        val syncResp = client.post("/api/v1/sync/sales") {
            header(HttpHeaders.Authorization, "Bearer $deviceToken")
            contentType(ContentType.Application.Json)
            setBody(batchReq)
        }
        assertEquals(HttpStatusCode.OK, syncResp.status)
        val body = syncResp.body<SyncSalesBatchResponse>()
        assertEquals(ChainAuditStatus.GENESIS_ESTABLISHED, body.chainAuditStatus)
        assertEquals(2L, body.verifiedHeadSequence)
        assertEquals(sale2.entryHash, body.verifiedHeadHash)
        assertEquals(2, body.results.size)

        val res1 = body.results[0]
        val res2 = body.results[1]
        assertEquals(SaleSyncDisposition.SYNCED, res1.disposition)
        assertEquals(SaleSyncDisposition.SYNCED, res2.disposition)
        assertFalse(res1.idempotentReplay)

        val fiscal1 = requireNotNull(res1.fiscalResult)
        val fiscal2 = requireNotNull(res2.fiscalResult)
        assertEquals(1L, fiscal1.etimsInvcNo)
        assertEquals(1L, fiscal1.etimsRcptNo)
        assertEquals(2L, fiscal2.etimsInvcNo)
        assertEquals(2L, fiscal2.etimsRcptNo)
        assertEquals("SIM-877Z-00", fiscal1.etimsCuSerial)
        assertTrue(fiscal1.etimsIntrlData!!.isNotBlank())
        assertTrue(fiscal1.etimsReceiptSign!!.isNotBlank())
        assertTrue(fiscal1.etimsQrCodeUrl!!.startsWith("https://etims-sbx.kra.go.ke/"))
        assertTrue(fiscal1.etimsQrCodeUrl!!.contains(fiscal1.etimsReceiptSign!!))

        // Verify KRA payload used EAT (UTC+3) timestamps and mixed payment code "07"
        assertEquals(2, kraSpy.submittedSales.size)
        val kraReq1 = kraSpy.submittedSales[0]
        assertEquals("07", kraReq1.pmtTyCd) // split CASH + MPESA -> MULTIPLE ("07")
        assertEquals(KraDateFormatter.formatKraTimestamp("2026-12-04T11:25:00Z"), kraReq1.cfmDt)
        assertEquals("20261204142500", kraReq1.cfmDt) // UTC 11:25 -> EAT 14:25
        assertEquals("20261204", kraReq1.salesDt)
        assertEquals(3, kraReq1.totItemCnt)

        // Idempotent replay of the exact same batch -> zero extra KRA calls, identical fiscal metadata
        val replayResp = client.post("/api/v1/sync/sales") {
            header(HttpHeaders.Authorization, "Bearer $deviceToken")
            contentType(ContentType.Application.Json)
            setBody(batchReq)
        }
        assertEquals(HttpStatusCode.OK, replayResp.status)
        val replayBody = replayResp.body<SyncSalesBatchResponse>()
        assertEquals(ChainAuditStatus.REPLAY_IDEMPOTENT, replayBody.chainAuditStatus)
        assertEquals(2, kraSpy.submittedSales.size) // KRA not called again
        assertTrue(replayBody.results.all { it.idempotentReplay })
        assertEquals(fiscal1.etimsInvcNo, replayBody.results[0].fiscalResult?.etimsInvcNo)
        assertEquals(fiscal1.etimsQrCodeUrl, replayBody.results[0].fiscalResult?.etimsQrCodeUrl)
        assertEquals(fiscal1.etimsCuSerial, replayBody.results[0].fiscalResult?.etimsCuSerial)
    }

    @Test
    fun `offline sale and offline refund in same batch resolve orgInvcNo and reject excessive cumulative refunds`() = runE2E { kraSpy, _ ->
        val client = createClient { install(ContentNegotiation) { json(KiposJson) } }

        val saleLines = listOf(
            PosCartLineSpec(1, "item-flour-2kg", "Pembe Maize Flour 2kg", "KE2PK000020", "50221100", quantityMilli = 2_000L, unitPriceCents = 17_000L, taxType = TaxType.C_ZERO_RATED),
            PosCartLineSpec(2, "item-soap-bar", "Menengai Bar Soap", "KE2NT000021", "47131800", quantityMilli = 3_000L, unitPriceCents = 15_000L, taxType = TaxType.B_VAT_16),
        )
        val offlineSale = buildPosSale(
            saleId = "e2e-offline-sale-1",
            receiptSequence = 1L,
            prevHash = HmacChainVerifier.GENESIS_HASH,
            lines = saleLines,
        )

        // Offline partial refund referencing offlineSale (receipt_type_code = 'R')
        val refundLines = listOf(
            PosCartLineSpec(1, "item-soap-bar", "Menengai Bar Soap", "KE2NT000021", "47131800", quantityMilli = 1_000L, unitPriceCents = 15_000L, taxType = TaxType.B_VAT_16),
        )
        val offlineRefund = buildPosSale(
            saleId = "e2e-offline-refund-1",
            receiptSequence = 2L,
            prevHash = offlineSale.entryHash,
            lines = refundLines,
            saleTypeCode = SaleType.NORMAL,
            receiptTypeCode = ReceiptType.REFUND,
            originalSaleId = offlineSale.saleId,
            deviceTimestamp = "2026-12-04T11:28:00Z",
        )

        // Submit with refund listed BEFORE original sale to verify backend topological ordering
        val resp = client.post("/api/v1/sync/sales") {
            header(HttpHeaders.Authorization, "Bearer $deviceToken")
            contentType(ContentType.Application.Json)
            setBody(
                SyncSalesBatchRequest(
                    merchantId = merchantId,
                    branchId = branchId,
                    deviceId = deviceId,
                    chainHeadHash = offlineRefund.entryHash,
                    sales = listOf(offlineRefund, offlineSale),
                ),
            )
        }
        assertEquals(HttpStatusCode.OK, resp.status)
        val batch = resp.body<SyncSalesBatchResponse>()
        assertEquals(ChainAuditStatus.GENESIS_ESTABLISHED, batch.chainAuditStatus)

        val byId = batch.results.associateBy { it.saleId }
        val saleRes = byId.getValue(offlineSale.saleId)
        val refundRes = byId.getValue(offlineRefund.saleId)
        assertEquals(SaleSyncDisposition.SYNCED, saleRes.disposition)
        assertEquals(SaleSyncDisposition.SYNCED, refundRes.disposition)
        assertEquals(1L, saleRes.fiscalResult?.etimsInvcNo)
        assertEquals(2L, refundRes.fiscalResult?.etimsInvcNo)

        // Verify KRA received S before R and R carried orgInvcNo = 1
        assertEquals(2, kraSpy.submittedSales.size)
        assertEquals("S", kraSpy.submittedSales[0].rcptTyCd)
        assertEquals(0L, kraSpy.submittedSales[0].orgInvcNo)
        assertEquals("R", kraSpy.submittedSales[1].rcptTyCd)
        assertEquals(1L, kraSpy.submittedSales[1].orgInvcNo)

        // Subsequent refund exceeding original remaining soap quantity (3 total - 1 refunded = 2 left; ask for 3 -> rejected)
        val excessiveRefund = buildPosSale(
            saleId = "e2e-offline-refund-excess",
            receiptSequence = 3L,
            prevHash = offlineRefund.entryHash,
            lines = listOf(
                PosCartLineSpec(1, "item-soap-bar", "Menengai Bar Soap", "KE2NT000021", "47131800", quantityMilli = 3_000L, unitPriceCents = 15_000L, taxType = TaxType.B_VAT_16),
            ),
            receiptTypeCode = ReceiptType.REFUND,
            originalSaleId = offlineSale.saleId,
        )
        val excessResp = client.post("/api/v1/sync/sales") {
            header(HttpHeaders.Authorization, "Bearer $deviceToken")
            contentType(ContentType.Application.Json)
            setBody(
                SyncSalesBatchRequest(
                    merchantId = merchantId,
                    branchId = branchId,
                    deviceId = deviceId,
                    chainHeadHash = excessiveRefund.entryHash,
                    sales = listOf(excessiveRefund),
                ),
            )
        }
        assertEquals(HttpStatusCode.OK, excessResp.status)
        val excessBody = excessResp.body<SyncSalesBatchResponse>()
        assertEquals(ChainAuditStatus.VERIFIED, excessBody.chainAuditStatus)
        assertEquals(SaleSyncDisposition.REJECTED_DEAD_LETTER, excessBody.results.single().disposition)
        assertEquals("ERR_REFUND_EXCEEDS_ORIGINAL", excessBody.results.single().errorCode)
    }

    @Test
    fun `KRA rounding mismatch and invalid-item dead-letter rejections preserve hash chain continuity for seq + 1`() = runE2E { _, _ ->
        val client = createClient { install(ContentNegotiation) { json(KiposJson) } }

        val validLine = listOf(
            PosCartLineSpec(1, "item-tea-100g", "Ketepa Tea 100g", "KE2PK000030", "50201700", quantityMilli = 1_000L, unitPriceCents = 11_600L, taxType = TaxType.B_VAT_16),
        )

        // seq 1: valid sale -> SYNCED
        val sale1 = buildPosSale(
            saleId = "e2e-dlq-s1",
            receiptSequence = 1L,
            prevHash = HmacChainVerifier.GENESIS_HASH,
            lines = validLine,
        )

        // seq 2: KRA rounding mismatch -> REJECTED_DEAD_LETTER (ERR_TAX_ROUNDING)
        val sale2RoundingMismatch = buildPosSale(
            saleId = "e2e-dlq-s2-rounding",
            receiptSequence = 2L,
            prevHash = sale1.entryHash,
            lines = validLine,
            corruptLineTaxDeltaCents = 500L,
        )

        // seq 3: Invalid KRA item code -> REJECTED_DEAD_LETTER (ERR_INVALID_ITEM)
        val sale3InvalidItem = buildPosSale(
            saleId = "e2e-dlq-s3-invalid-item",
            receiptSequence = 3L,
            prevHash = sale2RoundingMismatch.entryHash,
            lines = listOf(
                PosCartLineSpec(1, "item-bad", "Broken SKU", "INVALID_ITEM_CODE", "50201700", quantityMilli = 1_000L, unitPriceCents = 5_000L, taxType = TaxType.A_EXEMPT),
            ),
        )

        val batch1Resp = client.post("/api/v1/sync/sales") {
            header(HttpHeaders.Authorization, "Bearer $deviceToken")
            contentType(ContentType.Application.Json)
            setBody(
                SyncSalesBatchRequest(
                    merchantId = merchantId,
                    branchId = branchId,
                    deviceId = deviceId,
                    chainHeadHash = sale3InvalidItem.entryHash,
                    sales = listOf(sale1, sale2RoundingMismatch, sale3InvalidItem),
                ),
            )
        }
        assertEquals(HttpStatusCode.OK, batch1Resp.status)
        val batch1 = batch1Resp.body<SyncSalesBatchResponse>()
        assertEquals(ChainAuditStatus.GENESIS_ESTABLISHED, batch1.chainAuditStatus)
        assertEquals(3L, batch1.verifiedHeadSequence)
        assertEquals(sale3InvalidItem.entryHash, batch1.verifiedHeadHash)
        assertEquals(SaleSyncDisposition.SYNCED, batch1.results[0].disposition)
        assertEquals(SaleSyncDisposition.REJECTED_DEAD_LETTER, batch1.results[1].disposition)
        assertEquals("ERR_TAX_ROUNDING", batch1.results[1].errorCode)
        assertEquals(SaleSyncDisposition.REJECTED_DEAD_LETTER, batch1.results[2].disposition)
        assertEquals("ERR_INVALID_ITEM", batch1.results[2].errorCode)

        // seq 4 (seq + 1 after dead-letters): valid sale chaining off sale3InvalidItem.entryHash -> SYNCED!
        val sale4Valid = buildPosSale(
            saleId = "e2e-dlq-s4-valid",
            receiptSequence = 4L,
            prevHash = sale3InvalidItem.entryHash,
            lines = validLine,
            deviceTimestamp = "2026-12-04T11:29:00Z",
        )
        val batch2Resp = client.post("/api/v1/sync/sales") {
            header(HttpHeaders.Authorization, "Bearer $deviceToken")
            contentType(ContentType.Application.Json)
            setBody(
                SyncSalesBatchRequest(
                    merchantId = merchantId,
                    branchId = branchId,
                    deviceId = deviceId,
                    chainHeadHash = sale4Valid.entryHash,
                    sales = listOf(sale4Valid),
                ),
            )
        }
        assertEquals(HttpStatusCode.OK, batch2Resp.status)
        val batch2 = batch2Resp.body<SyncSalesBatchResponse>()
        assertEquals(ChainAuditStatus.VERIFIED, batch2.chainAuditStatus)
        assertEquals(4L, batch2.verifiedHeadSequence)
        assertEquals(sale4Valid.entryHash, batch2.verifiedHeadHash)
        assertEquals(SaleSyncDisposition.SYNCED, batch2.results.single().disposition)
        assertNotNull(batch2.results.single().fiscalResult?.etimsQrCodeUrl)
    }

    @Test
    fun `offline M-Pesa reconcile preserves HMAC entryHash stability and online STK push transitions via authenticated callback`() = runE2E { _, darajaSim ->
        val client = createClient { install(ContentNegotiation) { json(KiposJson) } }
        darajaSim.registerVerifiedReceipt("RKT9988776", expectedAmountCents = 15_000L)

        // 1. Offline M-Pesa sale with manual receipt code ("  rkt9988776 ")
        val offlineMpesaSale = buildPosSale(
            saleId = "e2e-mpesa-offline-1",
            receiptSequence = 1L,
            prevHash = HmacChainVerifier.GENESIS_HASH,
            lines = listOf(
                PosCartLineSpec(1, "item-rice-1kg", "Pishori Rice 1kg", "KE2BG000040", "50221100", quantityMilli = 1_000L, unitPriceCents = 15_000L, taxType = TaxType.A_EXEMPT),
            ),
            payments = listOf(
                PosPaymentSpec(
                    paymentId = "pay-offline-rkt",
                    method = PaymentMethod.MPESA,
                    amountCents = 15_000L,
                    mpesaReference = "  rkt9988776 ",
                    mpesaPhone = "254722000111",
                    verificationStatus = PaymentVerificationStatus.UNVERIFIED_OFFLINE,
                ),
            ),
        )

        // Verify CanonicalSaleSerializer excludes mutable M-Pesa reconciliation fields so updating
        // verificationStatus/mpesaReference locally after reconcile never invalidates entryHash
        val offlineAggregateBeforeReconcile = SaleAggregate(
            sale = SaleRecord(
                saleId = offlineMpesaSale.saleId,
                deviceId = offlineMpesaSale.deviceId,
                cashierId = offlineMpesaSale.cashierId,
                receiptSequence = offlineMpesaSale.receiptSequence,
                saleTypeCode = offlineMpesaSale.saleTypeCode,
                receiptTypeCode = offlineMpesaSale.receiptTypeCode,
                subtotalNetCents = offlineMpesaSale.subtotalNetCents,
                totalTaxCents = offlineMpesaSale.totalTaxCents,
                totalGrossCents = offlineMpesaSale.totalGrossCents,
                deviceTimestamp = offlineMpesaSale.deviceTimestamp,
                createdAt = offlineMpesaSale.deviceTimestamp,
                prevHash = offlineMpesaSale.prevHash,
                entryHash = offlineMpesaSale.entryHash,
            ),
            items = offlineMpesaSale.items.map {
                SaleItemRecord(
                    saleItemId = it.saleItemId,
                    saleId = offlineMpesaSale.saleId,
                    lineNumber = it.lineNumber,
                    itemId = it.itemId,
                    itemNameSnapshot = it.itemNameSnapshot,
                    kraItemCodeSnapshot = it.kraItemCodeSnapshot,
                    quantityUnitCodeSnapshot = it.quantityUnitCodeSnapshot,
                    quantityMilli = it.quantityMilli,
                    unitPriceCents = it.unitPriceCents,
                    taxTypeCode = it.taxTypeCode,
                    taxRateBps = it.taxRateBps,
                    netAmountCents = it.netAmountCents,
                    taxAmountCents = it.taxAmountCents,
                    grossAmountCents = it.grossAmountCents,
                )
            },
            payments = offlineMpesaSale.payments.map {
                PaymentRecord(
                    paymentId = it.paymentId,
                    saleId = offlineMpesaSale.saleId,
                    method = it.method,
                    amountCents = it.amountCents,
                    mpesaReference = null,
                    verificationStatus = PaymentVerificationStatus.PENDING_STK,
                    createdAt = offlineMpesaSale.deviceTimestamp,
                )
            },
        )
        assertTrue(HmacChainVerifier.verifyEntry(offlineAggregateBeforeReconcile, signer))
        val afterReconcileAggregate = offlineAggregateBeforeReconcile.copy(
            payments = offlineAggregateBeforeReconcile.payments.map {
                it.copy(
                    mpesaReference = "RKT9988776",
                    verificationStatus = PaymentVerificationStatus.VERIFIED,
                )
            },
        )
        assertTrue(HmacChainVerifier.verifyEntry(afterReconcileAggregate, signer))

        // Sync sale first
        val syncResp = client.post("/api/v1/sync/sales") {
            header(HttpHeaders.Authorization, "Bearer $deviceToken")
            contentType(ContentType.Application.Json)
            setBody(
                SyncSalesBatchRequest(
                    merchantId = merchantId,
                    branchId = branchId,
                    deviceId = deviceId,
                    chainHeadHash = offlineMpesaSale.entryHash,
                    sales = listOf(offlineMpesaSale),
                ),
            )
        }
        assertEquals(HttpStatusCode.OK, syncResp.status)
        assertEquals(SaleSyncDisposition.SYNCED, syncResp.body<SyncSalesBatchResponse>().results.single().disposition)

        // Reconcile offline manual references (valid + invalid)
        val reconcileResp = client.post("/api/v1/mpesa/reconcile") {
            header(HttpHeaders.Authorization, "Bearer $deviceToken")
            contentType(ContentType.Application.Json)
            setBody(
                MpesaReconcileRequest(
                    merchantId = merchantId,
                    branchId = branchId,
                    deviceId = deviceId,
                    items = listOf(
                        MpesaReconcileItemDto(
                            paymentId = "pay-offline-rkt",
                            saleId = offlineMpesaSale.saleId,
                            mpesaReference = "rkt9988776",
                            amountCents = 15_000L,
                        ),
                        MpesaReconcileItemDto(
                            paymentId = "pay-offline-bad",
                            saleId = "sale-unmatched",
                            mpesaReference = "SIM_FAIL_001",
                            amountCents = 15_000L,
                        ),
                    ),
                ),
            )
        }
        assertEquals(HttpStatusCode.OK, reconcileResp.status)
        val recByPayment = reconcileResp.body<MpesaReconcileResponse>().results.associateBy { it.paymentId }
        assertEquals(PaymentVerificationStatus.VERIFIED, recByPayment.getValue("pay-offline-rkt").verificationStatus)
        assertEquals("RKT9988776", recByPayment.getValue("pay-offline-rkt").mpesaReference)
        assertEquals(PaymentVerificationStatus.FAILED, recByPayment.getValue("pay-offline-bad").verificationStatus)

        // 2. Online STK Push -> spoofed callback rejected -> authenticated callback -> reconcile verified
        val stkResp = client.post("/api/v1/mpesa/stk-push") {
            header(HttpHeaders.Authorization, "Bearer $deviceToken")
            contentType(ContentType.Application.Json)
            setBody(
                MpesaStkPushRequest(
                    merchantId = merchantId,
                    branchId = branchId,
                    deviceId = deviceId,
                    saleId = "e2e-mpesa-online-2",
                    paymentId = "pay-online-stk-2",
                    phoneNumber = "254712345678",
                    amountCents = 22_500L,
                    accountReference = "KIPOS-002",
                ),
            )
        }
        assertEquals(HttpStatusCode.OK, stkResp.status)
        val stkBody = stkResp.body<MpesaStkPushResponse>()
        assertEquals(PaymentVerificationStatus.PENDING_STK, stkBody.verificationStatus)
        assertTrue(stkBody.checkoutRequestId.startsWith("ws_CO_SIM_"))

        val badCb = client.post("/api/v1/mpesa/callback") {
            header("X-Daraja-Callback-Secret", "wrong-secret")
            contentType(ContentType.Application.Json)
            setBody(
                MpesaCallbackRequest(
                    checkoutRequestId = stkBody.checkoutRequestId,
                    resultCode = 0,
                    resultDesc = "Success",
                    mpesaReceiptNumber = "STK7788990",
                    amountCents = 22_500L,
                ),
            )
        }
        assertEquals(HttpStatusCode.Unauthorized, badCb.status)
        assertEquals("INVALID_CALLBACK_SECRET", badCb.body<ApiErrorResponse>().code)

        val goodCb = client.post("/api/v1/mpesa/callback") {
            header("X-Daraja-Callback-Secret", e2eConfig.darajaCallbackSecret)
            contentType(ContentType.Application.Json)
            setBody(
                MpesaCallbackRequest(
                    checkoutRequestId = stkBody.checkoutRequestId,
                    resultCode = 0,
                    resultDesc = "The service request is processed successfully.",
                    mpesaReceiptNumber = "stk7788990",
                    amountCents = 22_500L,
                ),
            )
        }
        assertEquals(HttpStatusCode.OK, goodCb.status)
        assertEquals(PaymentVerificationStatus.VERIFIED, goodCb.body<MpesaCallbackResponse>().verificationStatus)

        val stkReconcile = client.post("/api/v1/mpesa/reconcile") {
            header(HttpHeaders.Authorization, "Bearer $deviceToken")
            contentType(ContentType.Application.Json)
            setBody(
                MpesaReconcileRequest(
                    merchantId = merchantId,
                    branchId = branchId,
                    deviceId = deviceId,
                    items = listOf(
                        MpesaReconcileItemDto(
                            paymentId = "pay-online-stk-2",
                            saleId = "e2e-mpesa-online-2",
                            checkoutRequestId = stkBody.checkoutRequestId,
                            amountCents = 22_500L,
                        ),
                    ),
                ),
            )
        }
        assertEquals(HttpStatusCode.OK, stkReconcile.status)
        val stkRecResult = stkReconcile.body<MpesaReconcileResponse>().results.single()
        assertEquals(PaymentVerificationStatus.VERIFIED, stkRecResult.verificationStatus)
        assertEquals("STK7788990", stkRecResult.mpesaReference)
    }

    @Test
    fun `item registration, stock movement sync, onboarding progression, time anchor, codes, and telemetry work end to end`() = runE2E { kraSpy, _ ->
        val client = createClient { install(ContentNegotiation) { json(KiposJson) } }

        // 1. Server time anchor & code list refresh
        val timeResp = client.get("/api/v1/time")
        assertEquals(HttpStatusCode.OK, timeResp.status)
        assertEquals("2026-12-04T11:30:00Z", timeResp.body<ServerTimeResponse>().serverUtc)

        val codesResp = client.get("/api/v1/codes?refresh=true&group=UNIT") {
            header(HttpHeaders.Authorization, "Bearer $deviceToken")
        }
        assertEquals(HttpStatusCode.OK, codesResp.status)
        val unitCodes = codesResp.body<CodeListsResponse>().items
        assertTrue(unitCodes.any { it.code == "KG" })
        assertTrue(unitCodes.any { it.code == "U" })

        // 2. Item registration -> KRA saveItem
        val regResp = client.post("/api/v1/items/register") {
            header(HttpHeaders.Authorization, "Bearer $deviceToken")
            contentType(ContentType.Application.Json)
            setBody(
                RegisterItemRequest(
                    merchantId = merchantId,
                    branchId = branchId,
                    deviceId = deviceId,
                    itemId = "item-cooking-oil-1l",
                    sku = "OIL1L",
                    name = "Fresh Fri Cooking Oil 1L",
                    kraItemCode = "KE2BO000100",
                    itemTypeCode = "2",
                    itemClassCode = "50151500",
                    originCountryCode = "KE",
                    packagingUnitCode = "BO",
                    quantityUnitCode = "LTR",
                    taxTypeCode = TaxType.B_VAT_16,
                    unitPriceCents = 32_000L,
                    barcode = "6161100123456",
                    operatorId = "owner-001",
                    operatorName = "Zawadi Mwangi",
                ),
            )
        }
        assertEquals(HttpStatusCode.OK, regResp.status)
        val regBody = regResp.body<RegisterItemResponse>()
        assertTrue(regBody.registered)
        assertEquals("000", regBody.resultCode)
        assertEquals(1, kraSpy.registeredItems.size)
        assertEquals("6161100123456", kraSpy.registeredItems.single().bcd)

        // 3. Stock movements sync (OPENING +10.000, SALE -1.500, RETURN_IN +0.500) + replay idempotency
        val stockReq = SyncStockMovementsRequest(
            merchantId = merchantId,
            branchId = branchId,
            deviceId = deviceId,
            movements = listOf(
                StockMovementSyncDto(
                    movementId = "mov-open-oil",
                    itemId = "item-cooking-oil-1l",
                    kraItemCode = "KE2BO000100",
                    itemClassCode = "50151500",
                    itemName = "Fresh Fri Cooking Oil 1L",
                    packagingUnitCode = "BO",
                    quantityUnitCode = "LTR",
                    taxTypeCode = TaxType.B_VAT_16,
                    unitPriceCents = 32_000L,
                    movementType = MovementType.OPENING,
                    quantityMilli = 10_000L,
                    note = "Initial stock count",
                    cashierId = "owner-001",
                    cashierName = "Zawadi Mwangi",
                    createdAt = "2026-12-04T06:00:00Z",
                ),
                StockMovementSyncDto(
                    movementId = "mov-sale-oil",
                    itemId = "item-cooking-oil-1l",
                    kraItemCode = "KE2BO000100",
                    itemClassCode = "50151500",
                    itemName = "Fresh Fri Cooking Oil 1L",
                    packagingUnitCode = "BO",
                    quantityUnitCode = "LTR",
                    taxTypeCode = TaxType.B_VAT_16,
                    unitPriceCents = 32_000L,
                    movementType = MovementType.SALE,
                    quantityMilli = -1_500L,
                    referenceSaleId = "sale-001",
                    cashierId = "cashier-007",
                    cashierName = "Amina Otieno",
                    createdAt = "2026-12-04T09:15:00Z",
                ),
                StockMovementSyncDto(
                    movementId = "mov-return-oil",
                    itemId = "item-cooking-oil-1l",
                    kraItemCode = "KE2BO000100",
                    itemClassCode = "50151500",
                    itemName = "Fresh Fri Cooking Oil 1L",
                    packagingUnitCode = "BO",
                    quantityUnitCode = "LTR",
                    taxTypeCode = TaxType.B_VAT_16,
                    unitPriceCents = 32_000L,
                    movementType = MovementType.RETURN_IN,
                    quantityMilli = 500L,
                    referenceSaleId = "refund-001",
                    cashierId = "cashier-007",
                    cashierName = "Amina Otieno",
                    createdAt = "2026-12-04T10:00:00Z",
                ),
            ),
        )
        val stockResp = client.post("/api/v1/sync/stock-movements") {
            header(HttpHeaders.Authorization, "Bearer $deviceToken")
            contentType(ContentType.Application.Json)
            setBody(stockReq)
        }
        assertEquals(HttpStatusCode.OK, stockResp.status)
        val stockBody = stockResp.body<SyncStockMovementsResponse>()
        assertEquals(3, stockBody.results.size)
        assertTrue(stockBody.results.all { it.accepted && it.kraReportedAt != null })
        assertEquals(3, kraSpy.submittedStockIo.size)
        assertEquals("01", kraSpy.submittedStockIo[0].sarTyCd) // OPENING
        assertEquals("11", kraSpy.submittedStockIo[1].sarTyCd) // SALE
        assertEquals(1.5, kraSpy.submittedStockIo[1].itemList.single().qty)
        assertEquals("03", kraSpy.submittedStockIo[2].sarTyCd) // RETURN_IN

        // Replay stock sync -> idempotent (no duplicate KRA stock calls)
        val stockReplay = client.post("/api/v1/sync/stock-movements") {
            header(HttpHeaders.Authorization, "Bearer $deviceToken")
            contentType(ContentType.Application.Json)
            setBody(stockReq)
        }
        assertEquals(HttpStatusCode.OK, stockReplay.status)
        assertEquals(3, kraSpy.submittedStockIo.size)

        // 4. Onboarding checklist progression from NOT_STARTED -> IN_PROGRESS -> COMPLETED
        val initialOnboarding = client.get("/api/v1/onboarding/$merchantId") {
            header(HttpHeaders.Authorization, "Bearer $deviceToken")
        }.body<OnboardingStatusResponse>()
        assertEquals(OnboardingStepStatus.NOT_STARTED, initialOnboarding.overallStatus)
        assertEquals("Kipos Systems Ltd", initialOnboarding.integratorName)
        assertEquals(7, initialOnboarding.steps.size)

        for ((index, step) in initialOnboarding.steps.withIndex()) {
            val putResp = client.put("/api/v1/onboarding/$merchantId/step") {
                header(HttpHeaders.Authorization, "Bearer $deviceToken")
                contentType(ContentType.Application.Json)
                setBody(
                    UpdateOnboardingStepRequest(
                        stepKey = step.stepKey,
                        status = OnboardingStepStatus.COMPLETED,
                        notes = "Verified in E2E step ${index + 1}",
                    ),
                )
            }
            assertEquals(HttpStatusCode.OK, putResp.status)
            val updated = putResp.body<OnboardingStatusResponse>()
            val expectedOverall = if (index == initialOnboarding.steps.lastIndex) {
                OnboardingStepStatus.COMPLETED
            } else {
                OnboardingStepStatus.IN_PROGRESS
            }
            assertEquals(expectedOverall, updated.overallStatus)
        }

        // 5. Privacy-safe telemetry batch
        val telResp = client.post("/api/v1/telemetry") {
            header(HttpHeaders.Authorization, "Bearer $deviceToken")
            contentType(ContentType.Application.Json)
            setBody(
                TelemetryBatchRequest(
                    merchantId = merchantId,
                    branchId = branchId,
                    deviceId = deviceId,
                    events = listOf(
                        TelemetryEventDto(
                            eventId = "tel-e2e-1",
                            eventType = "DEAD_LETTER_COUNT",
                            severity = TelemetrySeverity.WARN,
                            payloadJson = """{"deadLetterCount":2,"queuePending":0}""",
                            createdAt = "2026-12-04T11:29:30Z",
                        ),
                        TelemetryEventDto(
                            eventId = "tel-e2e-2",
                            eventType = "CLOCK_DRIFT_CHECK",
                            severity = TelemetrySeverity.INFO,
                            payloadJson = """{"driftMs":120,"tamperFlagged":false}""",
                            createdAt = "2026-12-04T11:29:45Z",
                        ),
                    ),
                ),
            )
        }
        assertEquals(HttpStatusCode.OK, telResp.status)
        val telBody = telResp.body<TelemetryBatchResponse>()
        assertEquals(2, telBody.acceptedCount)
    }
}
