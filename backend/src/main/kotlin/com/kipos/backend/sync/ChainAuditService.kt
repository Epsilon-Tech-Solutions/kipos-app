package com.kipos.backend.sync

import com.kipos.backend.db.BackendDatabase
import com.kipos.backend.db.DeviceChainLogRow
import com.kipos.shared.hash.CanonicalSaleSerializer
import com.kipos.shared.hash.HmacChainVerifier
import com.kipos.shared.hash.JvmHmacSigner
import com.kipos.shared.model.ChainAuditStatus
import com.kipos.shared.model.PaymentRecord
import com.kipos.shared.model.SaleAggregate
import com.kipos.shared.model.SaleItemRecord
import com.kipos.shared.model.SaleRecord
import com.kipos.shared.protocol.SyncSaleDto
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap

data class ChainAuditOutcome(
    val status: ChainAuditStatus,
    val message: String?,
    val verifiedHeadSequence: Long,
    val verifiedHeadHash: String,
) {
    val isAcceptable: Boolean
        get() = status == ChainAuditStatus.VERIFIED ||
            status == ChainAuditStatus.GENESIS_ESTABLISHED ||
            status == ChainAuditStatus.REPLAY_IDEMPOTENT
}

/**
 * Verifies device receipt sequence continuity, hash-chain links (`prev_hash -> entry_hash`),
 * optional HMAC signature (when device HMAC secret is registered), and idempotent replays.
 *
 * Uses a per-device coroutine [Mutex] plus a single atomic `BEGIN IMMEDIATE` database transaction
 * to eliminate TOCTOU races between concurrent sync requests from the same device, and advances
 * `device_chain_heads` independently of KRA fiscal acceptance so a `REJECTED_DEAD_LETTER` sale
 * never blocks subsequent valid sales (`seq + 1`).
 */
class ChainAuditService(
    private val db: BackendDatabase,
) {
    private val deviceMutexes = ConcurrentHashMap<String, Mutex>()

    suspend fun auditAndAdvanceChain(
        deviceId: String,
        claimedChainHeadHash: String,
        sales: List<SyncSaleDto>,
    ): ChainAuditOutcome {
        val mutex = deviceMutexes.computeIfAbsent(deviceId) { Mutex() }
        return mutex.withLock {
            // Fast structural pre-validation before acquiring SQLite write lock
            val foreignSale = sales.firstOrNull { it.deviceId != deviceId }
            val sorted = sales.sortedBy { it.receiptSequence }
            val groupedBySeq = sorted.groupBy { it.receiptSequence }
            var conflictingSeq: Long? = null
            for ((seq, group) in groupedBySeq) {
                if (group.size > 1) {
                    val distinctFingerprints = group
                        .map { "${it.saleId}|${it.prevHash.lowercase()}|${it.entryHash.lowercase()}" }
                        .distinct()
                    if (distinctFingerprints.size > 1) {
                        conflictingSeq = seq
                        break
                    }
                }
            }
            val deduplicated = groupedBySeq.keys.sorted().map { groupedBySeq.getValue(it).first() }

            db.withDeviceChainAuditTransaction(deviceId) { currentHead, hmacSecret, loadLogEntries, commitEntries ->
                val lastVerifiedSeq = currentHead?.lastVerifiedSequence ?: 0L
                val lastVerifiedHash = currentHead?.lastVerifiedHeadHash ?: HmacChainVerifier.GENESIS_HASH

                if (sales.isEmpty()) {
                    return@withDeviceChainAuditTransaction if (!claimedChainHeadHash.equals(lastVerifiedHash, ignoreCase = true)) {
                        ChainAuditOutcome(
                            status = ChainAuditStatus.CHAIN_TAMPER_DETECTED,
                            message = "Claimed chainHeadHash does not match server head at sequence $lastVerifiedSeq",
                            verifiedHeadSequence = lastVerifiedSeq,
                            verifiedHeadHash = lastVerifiedHash,
                        )
                    } else {
                        ChainAuditOutcome(
                            status = ChainAuditStatus.VERIFIED,
                            message = "Empty batch; chain head verified at sequence $lastVerifiedSeq",
                            verifiedHeadSequence = lastVerifiedSeq,
                            verifiedHeadHash = lastVerifiedHash,
                        )
                    }
                }

                if (foreignSale != null) {
                    return@withDeviceChainAuditTransaction ChainAuditOutcome(
                        status = ChainAuditStatus.CHAIN_TAMPER_DETECTED,
                        message = "Sale ${foreignSale.saleId} deviceId=${foreignSale.deviceId} mismatches $deviceId",
                        verifiedHeadSequence = lastVerifiedSeq,
                        verifiedHeadHash = lastVerifiedHash,
                    )
                }

                if (conflictingSeq != null) {
                    return@withDeviceChainAuditTransaction ChainAuditOutcome(
                        status = ChainAuditStatus.CHAIN_TAMPER_DETECTED,
                        message = "Conflicting duplicate receiptSequence $conflictingSeq in batch",
                        verifiedHeadSequence = lastVerifiedSeq,
                        verifiedHeadHash = lastVerifiedHash,
                    )
                }

                val signer = hmacSecret?.takeIf { it.isNotEmpty() }?.let {
                    JvmHmacSigner.fromUtf8Secret(it)
                }

                val replays = deduplicated.filter { it.receiptSequence <= lastVerifiedSeq }
                val unseen = deduplicated.filter { it.receiptSequence > lastVerifiedSeq }

                if (replays.isNotEmpty()) {
                    val existingLogs = loadLogEntries(replays.map { it.receiptSequence })
                    for (sale in replays) {
                        val logged = existingLogs[sale.receiptSequence]
                            ?: return@withDeviceChainAuditTransaction ChainAuditOutcome(
                                status = ChainAuditStatus.CHAIN_TAMPER_DETECTED,
                                message = "Missing server chain log for replayed sequence ${sale.receiptSequence}",
                                verifiedHeadSequence = lastVerifiedSeq,
                                verifiedHeadHash = lastVerifiedHash,
                            )
                        if (logged.saleId != sale.saleId ||
                            !logged.prevHash.equals(sale.prevHash, ignoreCase = true) ||
                            !logged.entryHash.equals(sale.entryHash, ignoreCase = true)
                        ) {
                            return@withDeviceChainAuditTransaction ChainAuditOutcome(
                                status = ChainAuditStatus.CHAIN_TAMPER_DETECTED,
                                message = "Replay mismatch at sequence ${sale.receiptSequence} for sale ${sale.saleId}",
                                verifiedHeadSequence = lastVerifiedSeq,
                                verifiedHeadHash = lastVerifiedHash,
                            )
                        }
                    }
                }

                if (unseen.isEmpty()) {
                    if (!claimedChainHeadHash.equals(lastVerifiedHash, ignoreCase = true)) {
                        return@withDeviceChainAuditTransaction ChainAuditOutcome(
                            status = ChainAuditStatus.CHAIN_TAMPER_DETECTED,
                            message = "Pure replay claimed chainHeadHash does not match server head at sequence $lastVerifiedSeq",
                            verifiedHeadSequence = lastVerifiedSeq,
                            verifiedHeadHash = lastVerifiedHash,
                        )
                    }
                    return@withDeviceChainAuditTransaction ChainAuditOutcome(
                        status = ChainAuditStatus.REPLAY_IDEMPOTENT,
                        message = "All ${replays.size} sale(s) already verified in device chain",
                        verifiedHeadSequence = lastVerifiedSeq,
                        verifiedHeadHash = lastVerifiedHash,
                    )
                }

                val expectedStartSeq = lastVerifiedSeq + 1L
                if (unseen.first().receiptSequence > expectedStartSeq) {
                    return@withDeviceChainAuditTransaction ChainAuditOutcome(
                        status = ChainAuditStatus.SEQUENCE_GAP_DETECTED,
                        message = "Expected receiptSequence $expectedStartSeq but received ${unseen.first().receiptSequence}",
                        verifiedHeadSequence = lastVerifiedSeq,
                        verifiedHeadHash = lastVerifiedHash,
                    )
                }

                val aggregates = try {
                    unseen.map { it.toSaleAggregate() }
                } catch (e: IllegalArgumentException) {
                    return@withDeviceChainAuditTransaction ChainAuditOutcome(
                        status = ChainAuditStatus.CHAIN_TAMPER_DETECTED,
                        message = "Invalid sale aggregate invariant: ${e.message}",
                        verifiedHeadSequence = lastVerifiedSeq,
                        verifiedHeadHash = lastVerifiedHash,
                    )
                }

                val verification = HmacChainVerifier.verifyChain(
                    salesInOrder = aggregates,
                    expectedPrevHash = lastVerifiedHash,
                    expectedStartingSequence = expectedStartSeq,
                    signer = signer,
                )

                if (!verification.valid) {
                    val isGap = verification.failureReason?.startsWith("Expected receiptSequence") == true
                    return@withDeviceChainAuditTransaction ChainAuditOutcome(
                        status = if (isGap) ChainAuditStatus.SEQUENCE_GAP_DETECTED else ChainAuditStatus.CHAIN_TAMPER_DETECTED,
                        message = verification.failureReason,
                        verifiedHeadSequence = lastVerifiedSeq,
                        verifiedHeadHash = lastVerifiedHash,
                    )
                }

                for (agg in aggregates) {
                    CanonicalSaleSerializer.serialize(agg)
                }

                val logRows = unseen.map { sale ->
                    DeviceChainLogRow(
                        deviceId = deviceId,
                        receiptSequence = sale.receiptSequence,
                        saleId = sale.saleId,
                        prevHash = sale.prevHash,
                        entryHash = sale.entryHash,
                        recordedAt = sale.deviceTimestamp,
                    )
                }
                commitEntries(logRows, verification.finalSequence, verification.finalHeadHash)

                val status = if (lastVerifiedSeq == 0L) {
                    ChainAuditStatus.GENESIS_ESTABLISHED
                } else {
                    ChainAuditStatus.VERIFIED
                }
                ChainAuditOutcome(
                    status = status,
                    message = "Verified ${unseen.size} unseen sale(s); head at seq ${verification.finalSequence}",
                    verifiedHeadSequence = verification.finalSequence,
                    verifiedHeadHash = verification.finalHeadHash,
                )
            }
        }
    }

    private fun SyncSaleDto.toSaleAggregate(): SaleAggregate {
        val sale = SaleRecord(
            saleId = saleId,
            deviceId = deviceId,
            cashierId = cashierId,
            receiptSequence = receiptSequence,
            saleTypeCode = saleTypeCode,
            receiptTypeCode = receiptTypeCode,
            originalSaleId = originalSaleId,
            customerPin = customerPin,
            customerName = customerName,
            subtotalNetCents = subtotalNetCents,
            totalTaxCents = totalTaxCents,
            totalGrossCents = totalGrossCents,
            cashTenderedCents = cashTenderedCents,
            changeCents = changeCents,
            deviceTimestamp = deviceTimestamp,
            createdAt = deviceTimestamp,
            prevHash = prevHash,
            entryHash = entryHash,
        )
        val itemRecords = items.map { item ->
            SaleItemRecord(
                saleItemId = item.saleItemId,
                saleId = saleId,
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
        }
        val paymentRecords = payments.map { p ->
            PaymentRecord(
                paymentId = p.paymentId,
                saleId = saleId,
                method = p.method,
                amountCents = p.amountCents,
                mpesaReference = p.mpesaReference,
                mpesaPhone = p.mpesaPhone,
                verificationStatus = p.verificationStatus,
                checkoutRequestId = p.checkoutRequestId,
                createdAt = deviceTimestamp,
            )
        }
        return SaleAggregate(sale = sale, items = itemRecords, payments = paymentRecords)
    }
}
