package com.kipos.app.network

import com.kipos.app.security.CertificatePinningConfig
import com.kipos.shared.protocol.ApiErrorResponse
import com.kipos.shared.protocol.CodeListsResponse
import com.kipos.shared.protocol.HealthResponse
import com.kipos.shared.protocol.MpesaReconcileRequest
import com.kipos.shared.protocol.MpesaReconcileResponse
import com.kipos.shared.protocol.MpesaStkPushRequest
import com.kipos.shared.protocol.MpesaStkPushResponse
import com.kipos.shared.protocol.OnboardingStatusResponse
import com.kipos.shared.protocol.RegisterItemRequest
import com.kipos.shared.protocol.RegisterItemResponse
import com.kipos.shared.protocol.ServerTimeResponse
import com.kipos.shared.protocol.SyncSalesBatchRequest
import com.kipos.shared.protocol.SyncSalesBatchResponse
import com.kipos.shared.protocol.SyncStockMovementsRequest
import com.kipos.shared.protocol.SyncStockMovementsResponse
import com.kipos.shared.protocol.TelemetryBatchRequest
import com.kipos.shared.protocol.TelemetryBatchResponse
import com.kipos.shared.protocol.UpdateOnboardingStepRequest
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

class BackendApiException(
    val statusCode: Int,
    val errorCode: String?,
    override val message: String,
    val isRetryable: Boolean,
) : IOException(message)

data class BackendApiConfig(
    val baseUrl: String,
    val deviceTokenProvider: () -> String?,
    val pinnedSha256s: List<String> = emptyList(),
    val requireBackupPin: Boolean = true,
    val connectTimeoutSeconds: Long = 15L,
    val readTimeoutSeconds: Long = 30L,
    val writeTimeoutSeconds: Long = 30L,
) {
    init {
        require(baseUrl.isNotBlank()) { "baseUrl must not be blank" }
        CertificatePinningConfig.validateHostForPinning(baseUrl)
    }
}

interface BackendApiClient {
    suspend fun health(): HealthResponse

    suspend fun serverTime(): ServerTimeResponse

    suspend fun fetchCodeLists(group: String? = null, refresh: Boolean = false): CodeListsResponse

    suspend fun syncSales(request: SyncSalesBatchRequest): SyncSalesBatchResponse

    suspend fun syncStockMovements(request: SyncStockMovementsRequest): SyncStockMovementsResponse

    suspend fun registerItem(request: RegisterItemRequest): RegisterItemResponse

    suspend fun initiateMpesaStkPush(request: MpesaStkPushRequest): MpesaStkPushResponse

    suspend fun reconcileMpesa(request: MpesaReconcileRequest): MpesaReconcileResponse

    suspend fun getOnboardingStatus(merchantId: String): OnboardingStatusResponse

    suspend fun updateOnboardingStep(
        merchantId: String,
        request: UpdateOnboardingStepRequest,
    ): OnboardingStatusResponse

    suspend fun uploadTelemetry(request: TelemetryBatchRequest): TelemetryBatchResponse
}

/**
 * OkHttp-backed client for the Kipos Ktor backend.
 *
 * Security policy:
 * - Pins ONLY the Kipos backend TLS certificates via [CertificatePinningConfig] (when pins are supplied).
 * - Never pins KRA endpoints (`*.kra.go.ke`), because KRA communication flows through the backend.
 */
class OkHttpBackendApiClient(
    private val config: BackendApiConfig,
    baseHttpClient: OkHttpClient? = null,
    private val json: Json = DEFAULT_JSON,
) : BackendApiClient {

    private val normalizedBaseUrl: String = config.baseUrl.trim().trimEnd('/')

    val okHttpClient: OkHttpClient = buildHttpClient(baseHttpClient)

    private fun buildHttpClient(baseClient: OkHttpClient?): OkHttpClient {
        val builder = (baseClient?.newBuilder() ?: OkHttpClient.Builder())
            .connectTimeout(config.connectTimeoutSeconds, TimeUnit.SECONDS)
            .readTimeout(config.readTimeoutSeconds, TimeUnit.SECONDS)
            .writeTimeout(config.writeTimeoutSeconds, TimeUnit.SECONDS)

        if (config.pinnedSha256s.isNotEmpty()) {
            val pinner = CertificatePinningConfig.buildCertificatePinner(
                backendHostOrUrl = normalizedBaseUrl,
                pins = config.pinnedSha256s,
                requireBackupPin = config.requireBackupPin,
            )
            CertificatePinningConfig.assertPinnerExcludesKraHosts(pinner)
            builder.certificatePinner(pinner)
        } else if (baseClient != null) {
            baseClient.certificatePinner.let { existing ->
                CertificatePinningConfig.assertPinnerExcludesKraHosts(existing)
            }
        }
        return builder.build()
    }

    override suspend fun health(): HealthResponse =
        executeGet(path = "/api/v1/health", requiresAuth = false)

    override suspend fun serverTime(): ServerTimeResponse =
        executeGet(path = "/api/v1/time", requiresAuth = false)

    override suspend fun fetchCodeLists(group: String?, refresh: Boolean): CodeListsResponse {
        val urlBuilder = "$normalizedBaseUrl/api/v1/codes".toHttpUrl().newBuilder()
        if (!group.isNullOrBlank()) {
            urlBuilder.addQueryParameter("group", group.trim())
        }
        if (refresh) {
            urlBuilder.addQueryParameter("refresh", "true")
        }
        val req = buildRequest(url = urlBuilder.build().toString(), requiresAuth = true).get().build()
        return execute(req)
    }

    override suspend fun syncSales(request: SyncSalesBatchRequest): SyncSalesBatchResponse =
        executePost("/api/v1/sync/sales", request)

    override suspend fun syncStockMovements(request: SyncStockMovementsRequest): SyncStockMovementsResponse =
        executePost("/api/v1/sync/stock-movements", request)

    override suspend fun registerItem(request: RegisterItemRequest): RegisterItemResponse =
        executePost("/api/v1/items/register", request)

    override suspend fun initiateMpesaStkPush(request: MpesaStkPushRequest): MpesaStkPushResponse =
        executePost("/api/v1/mpesa/stk-push", request)

    override suspend fun reconcileMpesa(request: MpesaReconcileRequest): MpesaReconcileResponse =
        executePost("/api/v1/mpesa/reconcile", request)

    override suspend fun getOnboardingStatus(merchantId: String): OnboardingStatusResponse {
        require(merchantId.isNotBlank()) { "merchantId must not be blank" }
        val url = "$normalizedBaseUrl/api/v1/onboarding".toHttpUrl().newBuilder()
            .addPathSegment(merchantId.trim())
            .build()
            .toString()
        return execute(buildRequest(url, requiresAuth = true).get().build())
    }

    override suspend fun updateOnboardingStep(
        merchantId: String,
        request: UpdateOnboardingStepRequest,
    ): OnboardingStatusResponse {
        require(merchantId.isNotBlank()) { "merchantId must not be blank" }
        val url = "$normalizedBaseUrl/api/v1/onboarding".toHttpUrl().newBuilder()
            .addPathSegment(merchantId.trim())
            .addPathSegment("step")
            .build()
            .toString()
        val body = json.encodeToString(request).toRequestBody(JSON_MEDIA_TYPE)
        return execute(buildRequest(url, requiresAuth = true).put(body).build())
    }

    override suspend fun uploadTelemetry(request: TelemetryBatchRequest): TelemetryBatchResponse =
        executePost("/api/v1/telemetry", request)

    private suspend inline fun <reified Res> executeGet(
        path: String,
        requiresAuth: Boolean,
    ): Res {
        val request = buildRequest("$normalizedBaseUrl$path", requiresAuth).get().build()
        return execute(request)
    }

    private suspend inline fun <reified Req, reified Res> executePost(
        path: String,
        payload: Req,
    ): Res {
        val body = json.encodeToString(payload).toRequestBody(JSON_MEDIA_TYPE)
        val request = buildRequest("$normalizedBaseUrl$path", requiresAuth = true).post(body).build()
        return execute(request)
    }

    private fun buildRequest(url: String, requiresAuth: Boolean): Request.Builder {
        val builder = Request.Builder()
            .url(url)
            .header("Accept", "application/json")
        if (requiresAuth) {
            val token = config.deviceTokenProvider()?.trim()?.takeIf { it.isNotEmpty() }
                ?: throw BackendApiException(
                    statusCode = 401,
                    errorCode = "MISSING_DEVICE_TOKEN",
                    message = "Device authentication token is missing",
                    isRetryable = false,
                )
            builder.header("Authorization", "Bearer $token")
        }
        return builder
    }

    private suspend inline fun <reified Res> execute(request: Request): Res {
        val responseBody = awaitResponseBody(request)
        return json.decodeFromString(responseBody)
    }

    private suspend fun awaitResponseBody(request: Request): String =
        suspendCancellableCoroutine { continuation ->
            val call = okHttpClient.newCall(request)
            continuation.invokeOnCancellation {
                call.cancel()
            }
            call.enqueue(
                object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        if (continuation.isActive) {
                            continuation.resumeWithException(e)
                        }
                    }

                    override fun onResponse(call: Call, response: Response) {
                        response.use { res ->
                            val rawBody = try {
                                res.body?.string().orEmpty()
                            } catch (e: IOException) {
                                if (continuation.isActive) {
                                    continuation.resumeWithException(e)
                                }
                                return
                            }

                            if (!res.isSuccessful) {
                                val parsedError = runCatching {
                                    if (rawBody.isNotBlank()) {
                                        json.decodeFromString<ApiErrorResponse>(rawBody)
                                    } else {
                                        null
                                    }
                                }.getOrNull()
                                val status = res.code
                                val retryable = status == 408 || status == 429 || status >= 500
                                val message = parsedError?.message
                                    ?: "HTTP $status ${res.message}".trim()
                                if (continuation.isActive) {
                                    continuation.resumeWithException(
                                        BackendApiException(
                                            statusCode = status,
                                            errorCode = parsedError?.code,
                                            message = message,
                                            isRetryable = retryable,
                                        ),
                                    )
                                }
                                return
                            }

                            if (continuation.isActive) {
                                continuation.resume(rawBody)
                            }
                        }
                    }
                },
            )
        }

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        val DEFAULT_JSON: Json = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
        }
    }
}
