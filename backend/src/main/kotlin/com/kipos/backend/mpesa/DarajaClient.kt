package com.kipos.backend.mpesa

import com.kipos.shared.model.PaymentVerificationStatus
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Base64

data class DarajaStkPushResult(
    val accepted: Boolean,
    val checkoutRequestId: String,
    val merchantRequestId: String,
    val customerMessage: String,
)

data class DarajaStatusQueryResult(
    val status: PaymentVerificationStatus,
    val mpesaReference: String? = null,
    val message: String? = null,
)

interface DarajaClient {
    suspend fun initiateStkPush(
        phoneNumber: String,
        amountCents: Long,
        accountReference: String,
        callbackUrl: String,
    ): DarajaStkPushResult

    suspend fun queryTransactionStatus(
        checkoutRequestId: String?,
        mpesaReference: String?,
        amountCents: Long,
    ): DarajaStatusQueryResult
}

@Serializable
private data class DarajaOAuthResp(
    @SerialName("access_token") val accessToken: String,
)

@Serializable
private data class DarajaStkPushApiReq(
    @SerialName("BusinessShortCode") val businessShortCode: String,
    @SerialName("Password") val password: String,
    @SerialName("Timestamp") val timestamp: String,
    @SerialName("TransactionType") val transactionType: String = "CustomerPayBillOnline",
    @SerialName("Amount") val amount: Long,
    @SerialName("PartyA") val partyA: String,
    @SerialName("PartyB") val partyB: String,
    @SerialName("PhoneNumber") val phoneNumber: String,
    @SerialName("CallBackURL") val callBackUrl: String,
    @SerialName("AccountReference") val accountReference: String,
    @SerialName("TransactionDesc") val transactionDesc: String = "Kipos POS Sale",
)

@Serializable
private data class DarajaStkPushApiResp(
    @SerialName("MerchantRequestID") val merchantRequestId: String,
    @SerialName("CheckoutRequestID") val checkoutRequestId: String,
    @SerialName("ResponseCode") val responseCode: String,
    @SerialName("ResponseDescription") val responseDescription: String,
    @SerialName("CustomerMessage") val customerMessage: String,
)

@Serializable
private data class DarajaStkQueryApiReq(
    @SerialName("BusinessShortCode") val businessShortCode: String,
    @SerialName("Password") val password: String,
    @SerialName("Timestamp") val timestamp: String,
    @SerialName("CheckoutRequestID") val checkoutRequestId: String,
)

@Serializable
private data class DarajaStkQueryApiResp(
    @SerialName("ResultCode") val resultCode: String,
    @SerialName("ResultDesc") val resultDesc: String,
)

class DarajaHttpClient(
    private val httpClient: HttpClient,
    private val baseUrl: String,
    private val consumerKey: String,
    private val consumerSecret: String,
    private val shortcode: String,
    private val passkey: String,
    private val clock: Clock = Clock.systemUTC(),
) : DarajaClient {

    private val nairobi = ZoneId.of("Africa/Nairobi")
    private val tsFormatter = DateTimeFormatter.ofPattern("yyyyMMddHHmmss")

    private suspend fun fetchAccessToken(): String {
        val basic = Base64.getEncoder()
            .encodeToString("$consumerKey:$consumerSecret".toByteArray(Charsets.UTF_8))
        val resp = httpClient.get("${baseUrl.trimEnd('/')}/oauth/v1/generate?grant_type=client_credentials") {
            header("Authorization", "Basic $basic")
        }
        if (!resp.status.isSuccess()) {
            throw IllegalStateException("Daraja OAuth request failed with HTTP ${resp.status.value}")
        }
        return resp.body<DarajaOAuthResp>().accessToken
    }

    override suspend fun initiateStkPush(
        phoneNumber: String,
        amountCents: Long,
        accountReference: String,
        callbackUrl: String,
    ): DarajaStkPushResult {
        require(amountCents > 0L) { "amountCents must be > 0" }
        val token = fetchAccessToken()
        val ts = tsFormatter.format(Instant.now(clock).atZone(nairobi))
        val password = Base64.getEncoder()
            .encodeToString("$shortcode$passkey$ts".toByteArray(Charsets.UTF_8))
        val wholeKes = ((amountCents + 50L) / 100L).coerceAtLeast(1L)
        val req = DarajaStkPushApiReq(
            businessShortCode = shortcode,
            password = password,
            timestamp = ts,
            amount = wholeKes,
            partyA = phoneNumber,
            partyB = shortcode,
            phoneNumber = phoneNumber,
            callBackUrl = callbackUrl,
            accountReference = accountReference,
        )
        val resp = httpClient.post("${baseUrl.trimEnd('/')}/mpesa/stkpush/v1/processrequest") {
            header("Authorization", "Bearer $token")
            contentType(ContentType.Application.Json)
            setBody(req)
        }
        if (!resp.status.isSuccess()) {
            throw IllegalStateException("Daraja STK push request failed with HTTP ${resp.status.value}")
        }
        val body = resp.body<DarajaStkPushApiResp>()
        return DarajaStkPushResult(
            accepted = body.responseCode == "0",
            checkoutRequestId = body.checkoutRequestId,
            merchantRequestId = body.merchantRequestId,
            customerMessage = body.customerMessage,
        )
    }

    override suspend fun queryTransactionStatus(
        checkoutRequestId: String?,
        mpesaReference: String?,
        amountCents: Long,
    ): DarajaStatusQueryResult {
        if (checkoutRequestId.isNullOrBlank()) {
            return DarajaStatusQueryResult(
                status = PaymentVerificationStatus.UNVERIFIED_OFFLINE,
                mpesaReference = mpesaReference,
                message = "CheckoutRequestID unavailable for Daraja STK query",
            )
        }
        return try {
            val token = fetchAccessToken()
            val ts = tsFormatter.format(Instant.now(clock).atZone(nairobi))
            val password = Base64.getEncoder()
                .encodeToString("$shortcode$passkey$ts".toByteArray(Charsets.UTF_8))
            val resp = httpClient.post("${baseUrl.trimEnd('/')}/mpesa/stkpushquery/v1/query") {
                header("Authorization", "Bearer $token")
                contentType(ContentType.Application.Json)
                setBody(
                    DarajaStkQueryApiReq(
                        businessShortCode = shortcode,
                        password = password,
                        timestamp = ts,
                        checkoutRequestId = checkoutRequestId,
                    ),
                )
            }
            if (!resp.status.isSuccess()) {
                return DarajaStatusQueryResult(
                    status = PaymentVerificationStatus.PENDING_STK,
                    mpesaReference = mpesaReference,
                    message = "Daraja query HTTP ${resp.status.value}",
                )
            }
            val body = resp.body<DarajaStkQueryApiResp>()
            if (body.resultCode == "0") {
                DarajaStatusQueryResult(
                    status = PaymentVerificationStatus.VERIFIED,
                    mpesaReference = mpesaReference,
                    message = body.resultDesc,
                )
            } else {
                DarajaStatusQueryResult(
                    status = PaymentVerificationStatus.FAILED,
                    mpesaReference = mpesaReference,
                    message = body.resultDesc,
                )
            }
        } catch (t: Throwable) {
            DarajaStatusQueryResult(
                status = PaymentVerificationStatus.UNVERIFIED_OFFLINE,
                mpesaReference = mpesaReference,
                message = t.message,
            )
        }
    }
}
