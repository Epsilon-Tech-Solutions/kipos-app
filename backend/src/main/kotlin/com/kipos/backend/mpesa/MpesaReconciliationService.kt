package com.kipos.backend.mpesa

import com.kipos.backend.db.BackendDatabase
import com.kipos.backend.db.BackendMpesaTxRow
import com.kipos.shared.model.MoneyAndQuantity
import com.kipos.shared.model.PaymentVerificationStatus
import com.kipos.shared.protocol.MpesaCallbackRequest
import com.kipos.shared.protocol.MpesaCallbackResponse
import com.kipos.shared.protocol.MpesaReconcileRequest
import com.kipos.shared.protocol.MpesaReconcileResponse
import com.kipos.shared.protocol.MpesaReconcileResultDto
import com.kipos.shared.protocol.MpesaStkPushRequest
import com.kipos.shared.protocol.MpesaStkPushResponse
import java.security.MessageDigest
import java.time.Clock
import java.time.Instant

class InvalidCallbackSecretException(message: String) : RuntimeException(message)

class MpesaNotFoundException(message: String) : RuntimeException(message)

class MpesaReconciliationService(
    private val db: BackendDatabase,
    private val darajaClient: DarajaClient,
    private val callbackSecret: String,
    private val defaultCallbackUrl: String,
    private val clock: Clock = Clock.systemUTC(),
) {
    suspend fun initiateStkPush(request: MpesaStkPushRequest): MpesaStkPushResponse {
        val stkResult = darajaClient.initiateStkPush(
            phoneNumber = request.phoneNumber,
            amountCents = request.amountCents,
            accountReference = request.accountReference,
            callbackUrl = defaultCallbackUrl,
        )
        val status = if (stkResult.accepted) {
            PaymentVerificationStatus.PENDING_STK
        } else {
            PaymentVerificationStatus.FAILED
        }
        val now = Instant.now(clock).toString()
        db.upsertMpesaTransaction(
            BackendMpesaTxRow(
                paymentId = request.paymentId,
                merchantId = request.merchantId,
                branchId = request.branchId,
                deviceId = request.deviceId,
                saleId = request.saleId,
                checkoutRequestId = stkResult.checkoutRequestId,
                merchantRequestId = stkResult.merchantRequestId,
                mpesaReference = null,
                phoneNumber = request.phoneNumber,
                amountCents = request.amountCents,
                verificationStatus = status,
                resultDesc = stkResult.customerMessage,
                createdAt = now,
                updatedAt = now,
            ),
        )
        return MpesaStkPushResponse(
            paymentId = request.paymentId,
            checkoutRequestId = stkResult.checkoutRequestId,
            merchantRequestId = stkResult.merchantRequestId,
            verificationStatus = status,
            customerMessage = stkResult.customerMessage,
        )
    }

    suspend fun handleCallback(
        providedSecret: String?,
        request: MpesaCallbackRequest,
    ): MpesaCallbackResponse {
        if (!constantTimeEquals(providedSecret, callbackSecret)) {
            throw InvalidCallbackSecretException("Invalid or missing X-Daraja-Callback-Secret header")
        }

        val existing = db.findMpesaByCheckoutRequestId(request.checkoutRequestId)
            ?: throw MpesaNotFoundException("Unknown checkoutRequestId: ${request.checkoutRequestId}")

        if (existing.verificationStatus == PaymentVerificationStatus.VERIFIED ||
            existing.verificationStatus == PaymentVerificationStatus.FAILED
        ) {
            return MpesaCallbackResponse(
                accepted = true,
                checkoutRequestId = request.checkoutRequestId,
                verificationStatus = existing.verificationStatus,
            )
        }

        val amountMatches = request.amountCents == null || request.amountCents == existing.amountCents
        val newStatus = if (request.resultCode == 0 && amountMatches) {
            PaymentVerificationStatus.VERIFIED
        } else {
            PaymentVerificationStatus.FAILED
        }
        val effectiveDesc = if (request.resultCode == 0 && !amountMatches) {
            "Callback amount ${request.amountCents} does not match expected ${existing.amountCents}"
        } else {
            request.resultDesc
        }

        val normalizedRef = MoneyAndQuantity.normalizeMpesaReference(request.mpesaReceiptNumber)
        val now = Instant.now(clock).toString()
        db.upsertMpesaTransaction(
            existing.copy(
                mpesaReference = normalizedRef ?: existing.mpesaReference,
                phoneNumber = request.phoneNumber ?: existing.phoneNumber,
                verificationStatus = newStatus,
                resultDesc = effectiveDesc,
                updatedAt = now,
            ),
        )

        return MpesaCallbackResponse(
            accepted = true,
            checkoutRequestId = request.checkoutRequestId,
            verificationStatus = newStatus,
        )
    }

    suspend fun reconcile(request: MpesaReconcileRequest): MpesaReconcileResponse {
        val now = Instant.now(clock).toString()
        val results = request.items.map { item ->
            val normalizedRef = MoneyAndQuantity.normalizeMpesaReference(item.mpesaReference)

            val anyByPaymentId = db.findMpesaByPaymentIdAny(item.paymentId)
            if (anyByPaymentId != null && anyByPaymentId.merchantId != request.merchantId) {
                return@map MpesaReconcileResultDto(
                    paymentId = item.paymentId,
                    verificationStatus = PaymentVerificationStatus.FAILED,
                    mpesaReference = normalizedRef,
                    message = "Payment ${item.paymentId} belongs to a different merchant",
                )
            }

            val anyByCheckout = item.checkoutRequestId?.let { db.findMpesaByCheckoutRequestId(it) }
            if (anyByCheckout != null &&
                (anyByCheckout.merchantId != request.merchantId || anyByCheckout.paymentId != item.paymentId)
            ) {
                return@map MpesaReconcileResultDto(
                    paymentId = item.paymentId,
                    verificationStatus = PaymentVerificationStatus.FAILED,
                    mpesaReference = normalizedRef,
                    message = "checkoutRequestId does not match merchant or paymentId",
                )
            }

            val anyByRef = normalizedRef?.let { db.findMpesaByReferenceAny(it) }
            if (anyByRef != null &&
                (anyByRef.merchantId != request.merchantId || anyByRef.paymentId != item.paymentId)
            ) {
                return@map MpesaReconcileResultDto(
                    paymentId = item.paymentId,
                    verificationStatus = PaymentVerificationStatus.FAILED,
                    mpesaReference = normalizedRef,
                    message = "M-Pesa receipt $normalizedRef is already bound to another payment or merchant",
                )
            }

            val existing = db.findMpesaByPaymentId(request.merchantId, item.paymentId)
                ?: anyByCheckout
                ?: normalizedRef?.let { db.findMpesaByReference(request.merchantId, it) }

            if (existing != null) {
                if (existing.merchantId != request.merchantId ||
                    existing.paymentId != item.paymentId ||
                    existing.amountCents != item.amountCents
                ) {
                    return@map MpesaReconcileResultDto(
                        paymentId = item.paymentId,
                        verificationStatus = PaymentVerificationStatus.FAILED,
                        mpesaReference = normalizedRef ?: existing.mpesaReference,
                        message = "M-Pesa transaction mismatch (expected amount=${existing.amountCents}, got=${item.amountCents})",
                    )
                }

                if (existing.verificationStatus == PaymentVerificationStatus.VERIFIED ||
                    existing.verificationStatus == PaymentVerificationStatus.FAILED
                ) {
                    return@map MpesaReconcileResultDto(
                        paymentId = item.paymentId,
                        verificationStatus = existing.verificationStatus,
                        mpesaReference = existing.mpesaReference ?: normalizedRef,
                        message = existing.resultDesc,
                    )
                }
            }

            val query = darajaClient.queryTransactionStatus(
                checkoutRequestId = item.checkoutRequestId ?: existing?.checkoutRequestId,
                mpesaReference = normalizedRef ?: existing?.mpesaReference,
                amountCents = item.amountCents,
            )

            db.upsertMpesaTransaction(
                BackendMpesaTxRow(
                    paymentId = item.paymentId,
                    merchantId = request.merchantId,
                    branchId = request.branchId,
                    deviceId = request.deviceId,
                    saleId = item.saleId,
                    checkoutRequestId = item.checkoutRequestId ?: existing?.checkoutRequestId,
                    merchantRequestId = existing?.merchantRequestId,
                    mpesaReference = query.mpesaReference ?: normalizedRef,
                    phoneNumber = existing?.phoneNumber,
                    amountCents = item.amountCents,
                    verificationStatus = query.status,
                    resultDesc = query.message,
                    createdAt = existing?.createdAt ?: now,
                    updatedAt = now,
                ),
            )

            MpesaReconcileResultDto(
                paymentId = item.paymentId,
                verificationStatus = query.status,
                mpesaReference = query.mpesaReference ?: normalizedRef,
                message = query.message,
            )
        }

        return MpesaReconcileResponse(
            serverUtc = Instant.now(clock).toString(),
            results = results,
        )
    }

    private fun constantTimeEquals(a: String?, b: String): Boolean {
        if (a == null) return false
        return MessageDigest.isEqual(a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8))
    }
}
