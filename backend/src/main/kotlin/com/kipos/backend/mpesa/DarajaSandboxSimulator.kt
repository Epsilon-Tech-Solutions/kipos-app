package com.kipos.backend.mpesa

import com.kipos.shared.model.MoneyAndQuantity
import com.kipos.shared.model.PaymentVerificationStatus
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Deterministic in-process Safaricom Daraja simulator for offline dev and E2E tests.
 */
class DarajaSandboxSimulator : DarajaClient {
    private val counter = AtomicLong(1000L)
    private val knownVerifiedReceipts = ConcurrentHashMap<String, Long>()
    private val knownFailedReceipts = ConcurrentHashMap.newKeySet<String>()

    init {
        // Default deterministic sandbox receipt codes
        knownVerifiedReceipts["SIM_OK_001"] = 0L // 0L = accept any positive amount
        knownVerifiedReceipts["QAB1234567"] = 0L
        knownFailedReceipts.add("SIM_FAIL_001")
    }

    fun registerVerifiedReceipt(mpesaReference: String, expectedAmountCents: Long = 0L) {
        MoneyAndQuantity.normalizeMpesaReference(mpesaReference)?.let {
            knownVerifiedReceipts[it] = expectedAmountCents
        }
    }

    fun registerFailedReceipt(mpesaReference: String) {
        MoneyAndQuantity.normalizeMpesaReference(mpesaReference)?.let {
            knownFailedReceipts.add(it)
        }
    }

    override suspend fun initiateStkPush(
        phoneNumber: String,
        amountCents: Long,
        accountReference: String,
        callbackUrl: String,
    ): DarajaStkPushResult {
        require(phoneNumber.isNotBlank()) { "phoneNumber is required" }
        require(amountCents > 0L) { "amountCents must be > 0" }
        val seq = counter.incrementAndGet()
        return DarajaStkPushResult(
            accepted = true,
            checkoutRequestId = "ws_CO_SIM_$seq",
            merchantRequestId = "mr_SIM_$seq",
            customerMessage = "Success. Request accepted for processing",
        )
    }

    override suspend fun queryTransactionStatus(
        checkoutRequestId: String?,
        mpesaReference: String?,
        amountCents: Long,
    ): DarajaStatusQueryResult {
        val normalizedRef = MoneyAndQuantity.normalizeMpesaReference(mpesaReference)
        if (normalizedRef != null) {
            if (normalizedRef in knownFailedReceipts || normalizedRef.startsWith("FAIL_") || normalizedRef.startsWith("INVALID_")) {
                return DarajaStatusQueryResult(
                    status = PaymentVerificationStatus.FAILED,
                    mpesaReference = normalizedRef,
                    message = "Daraja sandbox: receipt $normalizedRef not valid or reversed",
                )
            }
            val expectedAmount = knownVerifiedReceipts[normalizedRef]
            if (expectedAmount != null) {
                if (expectedAmount == 0L || expectedAmount == amountCents) {
                    return DarajaStatusQueryResult(
                        status = PaymentVerificationStatus.VERIFIED,
                        mpesaReference = normalizedRef,
                        message = "Daraja sandbox: transaction verified",
                    )
                }
                return DarajaStatusQueryResult(
                    status = PaymentVerificationStatus.FAILED,
                    mpesaReference = normalizedRef,
                    message = "Amount mismatch for $normalizedRef: expected $expectedAmount cents, got $amountCents",
                )
            }
            if (normalizedRef.startsWith("MPESA") || normalizedRef.startsWith("SIM_VALID_") || normalizedRef.matches(Regex("^[A-Z0-9]{10}$"))) {
                return DarajaStatusQueryResult(
                    status = PaymentVerificationStatus.VERIFIED,
                    mpesaReference = normalizedRef,
                    message = "Daraja sandbox: transaction verified",
                )
            }
            return DarajaStatusQueryResult(
                status = PaymentVerificationStatus.FAILED,
                mpesaReference = normalizedRef,
                message = "Daraja sandbox: unrecognized receipt format $normalizedRef",
            )
        }

        if (!checkoutRequestId.isNullOrBlank()) {
            return DarajaStatusQueryResult(
                status = PaymentVerificationStatus.PENDING_STK,
                mpesaReference = null,
                message = "Awaiting Safaricom STK callback",
            )
        }

        return DarajaStatusQueryResult(
            status = PaymentVerificationStatus.FAILED,
            mpesaReference = null,
            message = "Neither mpesaReference nor checkoutRequestId was provided",
        )
    }
}
