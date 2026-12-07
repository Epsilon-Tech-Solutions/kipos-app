package com.kipos.shared.hash

import com.kipos.shared.model.SaleAggregate

data class ChainVerificationResult(
    val valid: Boolean,
    val verifiedCount: Int,
    val finalHeadHash: String,
    val finalSequence: Long,
    val failureReason: String? = null,
    val failedSaleId: String? = null,
)

object HmacChainVerifier {
    const val GENESIS_HASH: String = "0000000000000000000000000000000000000000000000000000000000000000"

    fun computeEntryHash(input: CanonicalSaleInput, signer: HmacSigner): String {
        val payload = CanonicalSaleSerializer.serialize(input)
        return signer.signHex(payload)
    }

    fun computeEntryHash(aggregate: SaleAggregate, signer: HmacSigner): String {
        val payload = CanonicalSaleSerializer.serialize(aggregate)
        return signer.signHex(payload)
    }

    fun verifyEntry(aggregate: SaleAggregate, signer: HmacSigner): Boolean {
        val payload = CanonicalSaleSerializer.serialize(aggregate)
        return signer.verifyHex(payload, aggregate.sale.entryHash)
    }

    /**
     * Verifies a sequence-ordered chain of [SaleAggregate]s starting from [expectedPrevHash]
     * and [expectedStartingSequence].
     *
     * If [signer] is provided, each row's HMAC `entryHash` is also cryptographically verified.
     * When [signer] is null (e.g. structural chain-link audit when the hardware Keystore key
     * stays on the device), continuity of `prevHash -> entryHash` and `receiptSequence` is verified.
     */
    fun verifyChain(
        salesInOrder: List<SaleAggregate>,
        expectedPrevHash: String = GENESIS_HASH,
        expectedStartingSequence: Long = 1L,
        signer: HmacSigner? = null,
    ): ChainVerificationResult {
        var currentPrevHash = expectedPrevHash
        var expectedSeq = expectedStartingSequence
        var verified = 0

        for (aggregate in salesInOrder) {
            val sale = aggregate.sale
            if (sale.receiptSequence != expectedSeq) {
                return ChainVerificationResult(
                    valid = false,
                    verifiedCount = verified,
                    finalHeadHash = currentPrevHash,
                    finalSequence = expectedSeq - 1L,
                    failureReason = "Expected receiptSequence $expectedSeq but got ${sale.receiptSequence}",
                    failedSaleId = sale.saleId,
                )
            }
            if (!sale.prevHash.equals(currentPrevHash, ignoreCase = true)) {
                return ChainVerificationResult(
                    valid = false,
                    verifiedCount = verified,
                    finalHeadHash = currentPrevHash,
                    finalSequence = expectedSeq - 1L,
                    failureReason = "Chain break at seq ${sale.receiptSequence}: prevHash mismatch",
                    failedSaleId = sale.saleId,
                )
            }
            if (signer != null && !verifyEntry(aggregate, signer)) {
                return ChainVerificationResult(
                    valid = false,
                    verifiedCount = verified,
                    finalHeadHash = currentPrevHash,
                    finalSequence = expectedSeq - 1L,
                    failureReason = "HMAC signature verification failed for sale ${sale.saleId}",
                    failedSaleId = sale.saleId,
                )
            }
            currentPrevHash = sale.entryHash
            expectedSeq += 1L
            verified += 1
        }

        return ChainVerificationResult(
            valid = true,
            verifiedCount = verified,
            finalHeadHash = currentPrevHash,
            finalSequence = expectedSeq - 1L,
        )
    }
}
