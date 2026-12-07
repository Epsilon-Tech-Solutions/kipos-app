package com.kipos.backend.fiscal

import com.kipos.shared.kra.KraApiResultResp
import com.kipos.shared.kra.KraDefaultCodeLists
import com.kipos.shared.kra.KraInsertStockIoReq
import com.kipos.shared.kra.KraSaveItemReq
import com.kipos.shared.kra.KraTrnsSalesSaveData
import com.kipos.shared.kra.KraTrnsSalesSaveReq
import com.kipos.shared.kra.KraTrnsSalesSaveResp
import com.kipos.shared.model.FiscalMode
import com.kipos.shared.model.KraCodeItem
import com.kipos.shared.model.MoneyAndQuantity
import com.kipos.shared.time.KraDateFormatter
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlinx.serialization.Serializable
import java.math.BigDecimal
import java.math.RoundingMode
import java.security.MessageDigest
import java.time.Clock
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs

sealed interface KraGatewaySaleOutcome {
    data class Success(
        val data: KraTrnsSalesSaveData,
        val fiscalMode: FiscalMode,
    ) : KraGatewaySaleOutcome

    data class RetryableFailure(
        val errorCode: String,
        val errorMessage: String,
    ) : KraGatewaySaleOutcome

    data class PermanentRejection(
        val errorCode: String,
        val errorMessage: String,
    ) : KraGatewaySaleOutcome
}

interface KraFiscalGateway {
    val mode: FiscalMode

    suspend fun submitSale(
        merchantTin: String,
        branchId: String,
        vscuBaseUrlOverride: String?,
        req: KraTrnsSalesSaveReq,
    ): KraGatewaySaleOutcome

    suspend fun registerItem(
        merchantTin: String,
        branchId: String,
        vscuBaseUrlOverride: String?,
        req: KraSaveItemReq,
    ): KraApiResultResp

    suspend fun insertStockIo(
        merchantTin: String,
        branchId: String,
        vscuBaseUrlOverride: String?,
        req: KraInsertStockIoReq,
    ): KraApiResultResp

    suspend fun fetchCodeLists(
        merchantTin: String,
        branchId: String,
        vscuBaseUrlOverride: String?,
    ): List<KraCodeItem>
}

@Serializable
private data class KraCodeListGatewayResponse(
    val resultCd: String,
    val resultMsg: String,
    val items: List<KraCodeItem> = emptyList(),
)

/**
 * Pattern A HTTP bridge to KRA's local/sidecar VSCU Java 16+ JAR service.
 * Supports per-merchant/branch `vscuBaseUrlOverride` or falls back to [defaultBaseUrl].
 */
class VscuGatewayAdapter(
    private val httpClient: HttpClient,
    private val defaultBaseUrl: String,
) : KraFiscalGateway {
    override val mode: FiscalMode = FiscalMode.VSCU

    override suspend fun submitSale(
        merchantTin: String,
        branchId: String,
        vscuBaseUrlOverride: String?,
        req: KraTrnsSalesSaveReq,
    ): KraGatewaySaleOutcome {
        val baseUrl = (vscuBaseUrlOverride ?: defaultBaseUrl).trimEnd('/')
        return try {
            val response = httpClient.post("$baseUrl/trnsSales/saveSales") {
                contentType(ContentType.Application.Json)
                header("tin", merchantTin)
                header("bhfId", branchId)
                setBody(req)
            }
            if (!response.status.isSuccess()) {
                return if (response.status.value >= 500 || response.status.value == 429) {
                    KraGatewaySaleOutcome.RetryableFailure(
                        errorCode = "VSCU_HTTP_${response.status.value}",
                        errorMessage = "VSCU transient HTTP ${response.status.value}",
                    )
                } else {
                    KraGatewaySaleOutcome.PermanentRejection(
                        errorCode = "VSCU_HTTP_${response.status.value}",
                        errorMessage = "VSCU rejected request with HTTP ${response.status.value}",
                    )
                }
            }
            val body = response.body<KraTrnsSalesSaveResp>()
            mapKraResponse(body, FiscalMode.VSCU)
        } catch (t: Throwable) {
            KraGatewaySaleOutcome.RetryableFailure(
                errorCode = "VSCU_TRANSPORT_ERROR",
                errorMessage = t.message ?: "VSCU transport failure",
            )
        }
    }

    override suspend fun registerItem(
        merchantTin: String,
        branchId: String,
        vscuBaseUrlOverride: String?,
        req: KraSaveItemReq,
    ): KraApiResultResp {
        val baseUrl = (vscuBaseUrlOverride ?: defaultBaseUrl).trimEnd('/')
        return try {
            val response = httpClient.post("$baseUrl/items/saveItems") {
                contentType(ContentType.Application.Json)
                header("tin", merchantTin)
                header("bhfId", branchId)
                setBody(req)
            }
            if (!response.status.isSuccess()) {
                KraApiResultResp("999", "VSCU HTTP ${response.status.value}", "")
            } else {
                response.body<KraApiResultResp>()
            }
        } catch (t: Throwable) {
            KraApiResultResp("999", t.message ?: "VSCU item registration error", "")
        }
    }

    override suspend fun insertStockIo(
        merchantTin: String,
        branchId: String,
        vscuBaseUrlOverride: String?,
        req: KraInsertStockIoReq,
    ): KraApiResultResp {
        val baseUrl = (vscuBaseUrlOverride ?: defaultBaseUrl).trimEnd('/')
        return try {
            val response = httpClient.post("$baseUrl/stock/saveStockItems") {
                contentType(ContentType.Application.Json)
                header("tin", merchantTin)
                header("bhfId", branchId)
                setBody(req)
            }
            if (!response.status.isSuccess()) {
                KraApiResultResp("999", "VSCU HTTP ${response.status.value}", "")
            } else {
                response.body<KraApiResultResp>()
            }
        } catch (t: Throwable) {
            KraApiResultResp("999", t.message ?: "VSCU stock IO error", "")
        }
    }

    override suspend fun fetchCodeLists(
        merchantTin: String,
        branchId: String,
        vscuBaseUrlOverride: String?,
    ): List<KraCodeItem> {
        val baseUrl = (vscuBaseUrlOverride ?: defaultBaseUrl).trimEnd('/')
        return try {
            val response = httpClient.get("$baseUrl/code/selectCodes") {
                header("tin", merchantTin)
                header("bhfId", branchId)
            }
            if (response.status.isSuccess()) {
                response.body<KraCodeListGatewayResponse>().items.ifEmpty { KraDefaultCodeLists.ALL_DEFAULTS }
            } else {
                KraDefaultCodeLists.ALL_DEFAULTS
            }
        } catch (_: Throwable) {
            KraDefaultCodeLists.ALL_DEFAULTS
        }
    }
}

/**
 * Pattern B HTTP client communicating directly with KRA's Online Sales Control Unit (OSCU) API.
 */
class OscuGatewayAdapter(
    private val httpClient: HttpClient,
    private val baseUrl: String,
    private val cmcKey: String,
) : KraFiscalGateway {
    override val mode: FiscalMode = FiscalMode.OSCU

    override suspend fun submitSale(
        merchantTin: String,
        branchId: String,
        vscuBaseUrlOverride: String?,
        req: KraTrnsSalesSaveReq,
    ): KraGatewaySaleOutcome {
        val root = baseUrl.trimEnd('/')
        return try {
            val response = httpClient.post("$root/saveTrnsSalesOsdc") {
                contentType(ContentType.Application.Json)
                header("tin", merchantTin)
                header("bhfId", branchId)
                header("cmcKey", cmcKey)
                setBody(req)
            }
            if (!response.status.isSuccess()) {
                return if (response.status.value >= 500 || response.status.value == 429) {
                    KraGatewaySaleOutcome.RetryableFailure(
                        errorCode = "OSCU_HTTP_${response.status.value}",
                        errorMessage = "OSCU transient HTTP ${response.status.value}",
                    )
                } else {
                    KraGatewaySaleOutcome.PermanentRejection(
                        errorCode = "OSCU_HTTP_${response.status.value}",
                        errorMessage = "OSCU rejected request with HTTP ${response.status.value}",
                    )
                }
            }
            val body = response.body<KraTrnsSalesSaveResp>()
            mapKraResponse(body, FiscalMode.OSCU)
        } catch (t: Throwable) {
            KraGatewaySaleOutcome.RetryableFailure(
                errorCode = "OSCU_TRANSPORT_ERROR",
                errorMessage = t.message ?: "OSCU transport failure",
            )
        }
    }

    override suspend fun registerItem(
        merchantTin: String,
        branchId: String,
        vscuBaseUrlOverride: String?,
        req: KraSaveItemReq,
    ): KraApiResultResp {
        val root = baseUrl.trimEnd('/')
        return try {
            val response = httpClient.post("$root/saveItem") {
                contentType(ContentType.Application.Json)
                header("tin", merchantTin)
                header("bhfId", branchId)
                header("cmcKey", cmcKey)
                setBody(req)
            }
            if (!response.status.isSuccess()) {
                KraApiResultResp("999", "OSCU HTTP ${response.status.value}", "")
            } else {
                response.body<KraApiResultResp>()
            }
        } catch (t: Throwable) {
            KraApiResultResp("999", t.message ?: "OSCU item registration error", "")
        }
    }

    override suspend fun insertStockIo(
        merchantTin: String,
        branchId: String,
        vscuBaseUrlOverride: String?,
        req: KraInsertStockIoReq,
    ): KraApiResultResp {
        val root = baseUrl.trimEnd('/')
        return try {
            val response = httpClient.post("$root/insertStockIO") {
                contentType(ContentType.Application.Json)
                header("tin", merchantTin)
                header("bhfId", branchId)
                header("cmcKey", cmcKey)
                setBody(req)
            }
            if (!response.status.isSuccess()) {
                KraApiResultResp("999", "OSCU HTTP ${response.status.value}", "")
            } else {
                response.body<KraApiResultResp>()
            }
        } catch (t: Throwable) {
            KraApiResultResp("999", t.message ?: "OSCU stock IO error", "")
        }
    }

    override suspend fun fetchCodeLists(
        merchantTin: String,
        branchId: String,
        vscuBaseUrlOverride: String?,
    ): List<KraCodeItem> {
        val root = baseUrl.trimEnd('/')
        return try {
            val response = httpClient.post("$root/selectCodeList") {
                contentType(ContentType.Application.Json)
                header("tin", merchantTin)
                header("bhfId", branchId)
                header("cmcKey", cmcKey)
                setBody(mapOf("lastReqDt" to "20200101000000"))
            }
            if (response.status.isSuccess()) {
                response.body<KraCodeListGatewayResponse>().items.ifEmpty { KraDefaultCodeLists.ALL_DEFAULTS }
            } else {
                KraDefaultCodeLists.ALL_DEFAULTS
            }
        } catch (_: Throwable) {
            KraDefaultCodeLists.ALL_DEFAULTS
        }
    }
}

internal fun mapKraResponse(resp: KraTrnsSalesSaveResp, mode: FiscalMode): KraGatewaySaleOutcome {
    val data = resp.data
    if (resp.resultCd == "000" && data != null) {
        return KraGatewaySaleOutcome.Success(data, mode)
    }
    return if (resp.resultCd in RETRYABLE_KRA_CODES) {
        KraGatewaySaleOutcome.RetryableFailure(
            errorCode = "KRA_${resp.resultCd}",
            errorMessage = resp.resultMsg,
        )
    } else {
        KraGatewaySaleOutcome.PermanentRejection(
            errorCode = "KRA_${resp.resultCd}",
            errorMessage = resp.resultMsg,
        )
    }
}

private val RETRYABLE_KRA_CODES = setOf("899", "999", "503", "504", "TIMEOUT")

/**
 * Deterministic in-process KRA eTIMS simulator for automated tests and offline development.
 * Enforces KRA credit-note `orgInvcNo`, rounding consistency (`ERR_TAX_ROUNDING`), item metadata,
 * and supports deterministic transient-failure injection for retry/pre-binding tests.
 */
class KraSandboxSimulator(
    private val clock: Clock = Clock.systemUTC(),
) : KraFiscalGateway {
    override val mode: FiscalMode = FiscalMode.SIMULATOR

    private val receiptCounterByBranch = ConcurrentHashMap<String, AtomicLong>()
    private val acceptedSalesByKey = ConcurrentHashMap<String, KraTrnsSalesSaveData>()
    private val queuedTransientOutcomes = ConcurrentLinkedQueue<KraGatewaySaleOutcome.RetryableFailure>()

    fun enqueueTransientFailure(
        errorCode: String = "KRA_503_TIMEOUT",
        errorMessage: String = "Simulated KRA eTIMS gateway timeout",
    ) {
        queuedTransientOutcomes.add(KraGatewaySaleOutcome.RetryableFailure(errorCode, errorMessage))
    }

    fun reset() {
        receiptCounterByBranch.clear()
        acceptedSalesByKey.clear()
        queuedTransientOutcomes.clear()
    }

    override suspend fun submitSale(
        merchantTin: String,
        branchId: String,
        vscuBaseUrlOverride: String?,
        req: KraTrnsSalesSaveReq,
    ): KraGatewaySaleOutcome {
        queuedTransientOutcomes.poll()?.let { return it }

        if (merchantTin.isBlank() || branchId.isBlank() || req.invcNo <= 0L) {
            return KraGatewaySaleOutcome.PermanentRejection(
                errorCode = "ERR_INVALID_HEADER",
                errorMessage = "tin, bhfId, and positive invcNo are required",
            )
        }
        if (req.salesTyCd !in VALID_SALE_TYPES || req.rcptTyCd !in VALID_RECEIPT_TYPES) {
            return KraGatewaySaleOutcome.PermanentRejection(
                errorCode = "ERR_INVALID_RECEIPT_TYPE",
                errorMessage = "Unsupported salesTyCd=${req.salesTyCd} or rcptTyCd=${req.rcptTyCd}",
            )
        }
        if (req.rcptTyCd == "R" && req.orgInvcNo <= 0L) {
            return KraGatewaySaleOutcome.PermanentRejection(
                errorCode = "ERR_MISSING_ORG_INVC",
                errorMessage = "Credit note (rcptTyCd=R) requires positive orgInvcNo",
            )
        }
        if (req.itemList.isEmpty() || req.totItemCnt != req.itemList.size) {
            return KraGatewaySaleOutcome.PermanentRejection(
                errorCode = "ERR_INVALID_ITEM_COUNT",
                errorMessage = "totItemCnt (${req.totItemCnt}) does not match itemList size (${req.itemList.size})",
            )
        }

        // Validate items and tax rounding
        var sumNetCents = 0L
        var sumTaxCents = 0L
        val bucketTaxblCents = mutableMapOf("A" to 0L, "B" to 0L, "C" to 0L, "D" to 0L, "E" to 0L)
        val bucketTaxCents = mutableMapOf("A" to 0L, "B" to 0L, "C" to 0L, "D" to 0L, "E" to 0L)

        for (item in req.itemList) {
            if (item.itemCd.isBlank() ||
                item.itemCd.startsWith("INVALID_", ignoreCase = true) ||
                item.itemNm.isBlank() ||
                !MoneyAndQuantity.isValidItemClassCode(item.itemClsCd)
            ) {
                return KraGatewaySaleOutcome.PermanentRejection(
                    errorCode = "ERR_INVALID_ITEM",
                    errorMessage = "Invalid item metadata at seq ${item.itemSeq} (${item.itemCd})",
                )
            }
            if (item.taxTyCd !in VALID_TAX_CODES) {
                return KraGatewaySaleOutcome.PermanentRejection(
                    errorCode = "ERR_INVALID_TAX_TYPE",
                    errorMessage = "Unknown taxTyCd '${item.taxTyCd}' at seq ${item.itemSeq}",
                )
            }

            val lineNetCents = toCents(item.taxblAmt)
            val lineTaxCents = toCents(item.taxAmt)
            val lineTotCents = toCents(item.totAmt)
            if (lineNetCents < 0L || lineTaxCents < 0L || lineNetCents + lineTaxCents != lineTotCents) {
                return KraGatewaySaleOutcome.PermanentRejection(
                    errorCode = "ERR_TAX_ROUNDING",
                    errorMessage = "Line ${item.itemSeq} taxblAmt ($lineNetCents) + taxAmt ($lineTaxCents) != totAmt ($lineTotCents)",
                )
            }

            val expectedRatePct = when (item.taxTyCd) {
                "B" -> 16L
                "E" -> 8L
                else -> 0L
            }
            val expectedLineTax = roundHalfUp(lineNetCents * expectedRatePct, 100L)
            if (abs(lineTaxCents - expectedLineTax) > 1L) {
                return KraGatewaySaleOutcome.PermanentRejection(
                    errorCode = "ERR_TAX_ROUNDING",
                    errorMessage = "Line ${item.itemSeq} taxAmt=$lineTaxCents diverges from expected $expectedLineTax for taxTyCd=${item.taxTyCd}",
                )
            }

            sumNetCents += lineNetCents
            sumTaxCents += lineTaxCents
            bucketTaxblCents[item.taxTyCd] = bucketTaxblCents.getValue(item.taxTyCd) + lineNetCents
            bucketTaxCents[item.taxTyCd] = bucketTaxCents.getValue(item.taxTyCd) + lineTaxCents
        }

        val headerTaxblCents = toCents(req.totTaxblAmt)
        val headerTaxCents = toCents(req.totTaxAmt)
        val headerTotCents = toCents(req.totAmt)

        if (sumNetCents != headerTaxblCents ||
            sumTaxCents != headerTaxCents ||
            headerTaxblCents + headerTaxCents != headerTotCents
        ) {
            return KraGatewaySaleOutcome.PermanentRejection(
                errorCode = "ERR_TAX_ROUNDING",
                errorMessage = "Invoice totals mismatch: sumNet=$sumNetCents vs $headerTaxblCents, sumTax=$sumTaxCents vs $headerTaxCents, tot=$headerTotCents",
            )
        }

        if (toCents(req.taxblAmtA) != bucketTaxblCents["A"] ||
            toCents(req.taxblAmtB) != bucketTaxblCents["B"] ||
            toCents(req.taxblAmtC) != bucketTaxblCents["C"] ||
            toCents(req.taxblAmtD) != bucketTaxblCents["D"] ||
            toCents(req.taxblAmtE) != bucketTaxblCents["E"] ||
            toCents(req.taxAmtA) != bucketTaxCents["A"] ||
            toCents(req.taxAmtB) != bucketTaxCents["B"] ||
            toCents(req.taxAmtC) != bucketTaxCents["C"] ||
            toCents(req.taxAmtD) != bucketTaxCents["D"] ||
            toCents(req.taxAmtE) != bucketTaxCents["E"]
        ) {
            return KraGatewaySaleOutcome.PermanentRejection(
                errorCode = "ERR_TAX_ROUNDING",
                errorMessage = "Tax bucket totals do not match line item sums",
            )
        }

        val branchKey = "$merchantTin:$branchId"
        val saleKey = "$branchKey:${req.invcNo}"
        acceptedSalesByKey[saleKey]?.let { existing ->
            return KraGatewaySaleOutcome.Success(existing, FiscalMode.SIMULATOR)
        }

        val counter = receiptCounterByBranch.computeIfAbsent(branchKey) { AtomicLong(0L) }
        val rcptNo = counter.incrementAndGet()
        val mrcNo = "SIM-${merchantTin.takeLast(4)}-$branchId"
        val now = Instant.now(clock)
        val sdcTime = KraDateFormatter.formatKraTimestamp(now)
        val digestHex = sha256Hex("$merchantTin|$branchId|${req.invcNo}|$rcptNo|${req.totAmt}|$sdcTime")
        val intrlData = digestHex.substring(0, 20).uppercase()
        val rcptSign = digestHex.substring(20, 44).uppercase()
        val qrUrl = "https://etims-sbx.kra.go.ke/common/link/etims/receipt/indexEtimsReceiptData?Data=$merchantTin$branchId$rcptSign"

        val data = KraTrnsSalesSaveData(
            curRcptNo = rcptNo,
            totRcptNo = rcptNo,
            intrlData = intrlData,
            rcptSign = rcptSign,
            sdcDateTime = sdcTime,
            mrcNo = mrcNo,
            qrCodeUrl = qrUrl,
        )
        acceptedSalesByKey[saleKey] = data
        return KraGatewaySaleOutcome.Success(data, FiscalMode.SIMULATOR)
    }

    override suspend fun registerItem(
        merchantTin: String,
        branchId: String,
        vscuBaseUrlOverride: String?,
        req: KraSaveItemReq,
    ): KraApiResultResp {
        val nowStr = KraDateFormatter.formatKraTimestamp(Instant.now(clock))
        if (!MoneyAndQuantity.isValidItemClassCode(req.itemClsCd) ||
            req.itemCd.isBlank() ||
            req.itemCd.startsWith("INVALID_", ignoreCase = true) ||
            req.itemNm.isBlank()
        ) {
            return KraApiResultResp(
                resultCd = "ERR_INVALID_ITEM",
                resultMsg = "Invalid item registration payload for ${req.itemCd}",
                resultDt = nowStr,
            )
        }
        return KraApiResultResp(
            resultCd = "000",
            resultMsg = "It is succeeded",
            resultDt = nowStr,
        )
    }

    override suspend fun insertStockIo(
        merchantTin: String,
        branchId: String,
        vscuBaseUrlOverride: String?,
        req: KraInsertStockIoReq,
    ): KraApiResultResp {
        val nowStr = KraDateFormatter.formatKraTimestamp(Instant.now(clock))
        if (req.itemList.isEmpty() || req.sarNo <= 0L) {
            return KraApiResultResp(
                resultCd = "ERR_INVALID_STOCK_IO",
                resultMsg = "Stock IO requires positive sarNo and non-empty itemList",
                resultDt = nowStr,
            )
        }
        if (req.itemList.any { it.qty <= 0.0 || !MoneyAndQuantity.isValidItemClassCode(it.itemClsCd) }) {
            return KraApiResultResp(
                resultCd = "ERR_INVALID_STOCK_ITEM",
                resultMsg = "Stock IO item requires positive qty and valid itemClsCd",
                resultDt = nowStr,
            )
        }
        return KraApiResultResp(
            resultCd = "000",
            resultMsg = "It is succeeded",
            resultDt = nowStr,
        )
    }

    override suspend fun fetchCodeLists(
        merchantTin: String,
        branchId: String,
        vscuBaseUrlOverride: String?,
    ): List<KraCodeItem> = KraDefaultCodeLists.ALL_DEFAULTS

    private fun toCents(amountKes: Double): Long =
        BigDecimal.valueOf(amountKes).movePointRight(2).setScale(0, RoundingMode.HALF_UP).longValueExact()

    private fun roundHalfUp(numerator: Long, denominator: Long): Long {
        val half = denominator / 2L
        return (numerator + half) / denominator
    }

    private fun sha256Hex(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { b -> ((b.toInt() and 0xFF) + 0x100).toString(16).substring(1) }
    }

    private companion object {
        val VALID_SALE_TYPES = setOf("N", "C", "T", "P")
        val VALID_RECEIPT_TYPES = setOf("S", "R")
        val VALID_TAX_CODES = setOf("A", "B", "C", "D", "E")
    }
}
