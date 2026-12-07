package com.kipos.backend

import com.kipos.backend.config.BootstrapMerchantDeviceConfig
import com.kipos.backend.db.BackendDatabase
import com.kipos.backend.fiscal.KraSandboxSimulator
import com.kipos.backend.sync.BranchInvoiceSerializer
import com.kipos.backend.sync.ChainAuditService
import com.kipos.backend.sync.IdempotentSyncService
import com.kipos.shared.hash.HmacChainVerifier
import com.kipos.shared.model.ChainAuditStatus
import com.kipos.shared.model.ReceiptType
import com.kipos.shared.model.SaleType
import com.kipos.shared.protocol.SaleSyncDisposition
import com.kipos.shared.protocol.SyncSalesBatchRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

class ChainAuditAndSyncTest {

    @TempDir
    lateinit var tempDir: Path

    private fun createSyncHarness(): Triple<BackendDatabase, KraSandboxSimulator, IdempotentSyncService> {
        val db = BackendDatabase(":memory:")
        val bootstrap = BootstrapMerchantDeviceConfig(hmacSecret = TestFixtures.TEST_HMAC_SECRET)
        runBlocking { db.bootstrapDefaults(bootstrap, "Kipos") }
        val sim = KraSandboxSimulator()
        val serializer = BranchInvoiceSerializer(db, sim)
        val chainAudit = ChainAuditService(db)
        val syncService = IdempotentSyncService(db, chainAudit, serializer)
        return Triple(db, sim, syncService)
    }

    @Test
    fun `hash chain continuity, idempotent replay, tamper detection, and dead-letter non-blocking`() = runBlocking {
        val (db, _, syncService) = createSyncHarness()
        db.use {
            // Sale 1 (valid)
            val sale1 = TestFixtures.buildSignedSale(saleId = "s-1", receiptSequence = 1L)
            // Sale 2 (rounding mismatch -> KRA REJECTED_DEAD_LETTER, but valid chain link!)
            val sale2 = TestFixtures.buildSignedSale(
                saleId = "s-2-bad-tax",
                receiptSequence = 2L,
                prevHash = sale1.entryHash,
                overrideTaxCents = 9_999L,
            )
            // Sale 3 (valid, chained after dead-letter Sale 2)
            val sale3 = TestFixtures.buildSignedSale(
                saleId = "s-3",
                receiptSequence = 3L,
                prevHash = sale2.entryHash,
            )

            val resp1 = syncService.syncSalesBatch(
                SyncSalesBatchRequest(
                    merchantId = "merchant-demo-001",
                    branchId = "00",
                    deviceId = "device-demo-001",
                    chainHeadHash = sale3.entryHash,
                    sales = listOf(sale1, sale2, sale3),
                ),
            )

            assertEquals(ChainAuditStatus.GENESIS_ESTABLISHED, resp1.chainAuditStatus)
            assertEquals(3L, resp1.verifiedHeadSequence)
            assertEquals(sale3.entryHash, resp1.verifiedHeadHash)
            assertEquals(3, resp1.results.size)
            assertEquals(SaleSyncDisposition.SYNCED, resp1.results[0].disposition)
            assertEquals(SaleSyncDisposition.REJECTED_DEAD_LETTER, resp1.results[1].disposition)
            assertEquals("ERR_TAX_ROUNDING", resp1.results[1].errorCode)
            // Sale 3 still synced despite Sale 2 dead-letter, and gets sequential invcNo = 3 (or 2? Wait: Sale 2 was bound to invcNo=2 before KRA rejection, Sale 3 gets invcNo=3!)
            assertEquals(SaleSyncDisposition.SYNCED, resp1.results[2].disposition)

            // Idempotent replay of seq 1..3
            val replay = syncService.syncSalesBatch(
                SyncSalesBatchRequest(
                    merchantId = "merchant-demo-001",
                    branchId = "00",
                    deviceId = "device-demo-001",
                    chainHeadHash = sale3.entryHash,
                    sales = listOf(sale1, sale2, sale3),
                ),
            )
            assertEquals(ChainAuditStatus.REPLAY_IDEMPOTENT, replay.chainAuditStatus)
            assertTrue(replay.results.all { it.idempotentReplay })

            // Tampered replay of seq 1
            val tamperedReplay = syncService.syncSalesBatch(
                SyncSalesBatchRequest(
                    merchantId = "merchant-demo-001",
                    branchId = "00",
                    deviceId = "device-demo-001",
                    chainHeadHash = sale3.entryHash,
                    sales = listOf(sale1.copy(entryHash = "f".repeat(64))),
                ),
            )
            assertEquals(ChainAuditStatus.CHAIN_TAMPER_DETECTED, tamperedReplay.chainAuditStatus)
            assertTrue(tamperedReplay.results.isEmpty())

            // Sequence gap (seq 5 when head is 3)
            val gapSale = TestFixtures.buildSignedSale(
                saleId = "s-5",
                receiptSequence = 5L,
                prevHash = sale3.entryHash,
            )
            val gapResp = syncService.syncSalesBatch(
                SyncSalesBatchRequest(
                    merchantId = "merchant-demo-001",
                    branchId = "00",
                    deviceId = "device-demo-001",
                    chainHeadHash = gapSale.entryHash,
                    sales = listOf(gapSale),
                ),
            )
            assertEquals(ChainAuditStatus.SEQUENCE_GAP_DETECTED, gapResp.chainAuditStatus)

            // Broken prevHash at seq 4
            val brokenSale4 = TestFixtures.buildSignedSale(
                saleId = "s-4-broken",
                receiptSequence = 4L,
                prevHash = HmacChainVerifier.GENESIS_HASH,
            )
            val brokenResp = syncService.syncSalesBatch(
                SyncSalesBatchRequest(
                    merchantId = "merchant-demo-001",
                    branchId = "00",
                    deviceId = "device-demo-001",
                    chainHeadHash = brokenSale4.entryHash,
                    sales = listOf(brokenSale4),
                ),
            )
            assertEquals(ChainAuditStatus.CHAIN_TAMPER_DETECTED, brokenResp.chainAuditStatus)
        }
    }

    @Test
    fun `offline S and R batch resolves orgInvcNo and enforces cumulative refund limits`() = runBlocking {
        val (db, _, syncService) = createSyncHarness()
        db.use {
            // Original Sale S of qty=2 (2000 milli)
            val origSale = TestFixtures.buildSignedSale(
                saleId = "sale-orig",
                receiptSequence = 1L,
                quantityMilli = 2_000L,
                unitPriceCents = 10_000L,
            )
            // Partial Refund R1 of qty=1 (1000 milli) created offline right after S
            val refund1 = TestFixtures.buildSignedSale(
                saleId = "refund-1",
                receiptSequence = 2L,
                prevHash = origSale.entryHash,
                receiptTypeCode = ReceiptType.REFUND,
                originalSaleId = "sale-orig",
                quantityMilli = 1_000L,
                unitPriceCents = 10_000L,
            )

            // Submit in reverse list order to prove topological ordering processes S before R
            val batchResp = syncService.syncSalesBatch(
                SyncSalesBatchRequest(
                    merchantId = "merchant-demo-001",
                    branchId = "00",
                    deviceId = "device-demo-001",
                    chainHeadHash = refund1.entryHash,
                    sales = listOf(refund1, origSale),
                ),
            )
            assertEquals(ChainAuditStatus.GENESIS_ESTABLISHED, batchResp.chainAuditStatus)
            val resBySaleId = batchResp.results.associateBy { it.saleId }
            assertEquals(SaleSyncDisposition.SYNCED, resBySaleId.getValue("sale-orig").disposition)
            assertEquals(SaleSyncDisposition.SYNCED, resBySaleId.getValue("refund-1").disposition)
            assertEquals(1L, resBySaleId.getValue("sale-orig").fiscalResult?.etimsInvcNo)
            assertEquals(2L, resBySaleId.getValue("refund-1").fiscalResult?.etimsInvcNo)

            // Refund R2 attempting qty=2 (2000 milli) -> cumulative 3000 > 2000 original -> REJECTED_DEAD_LETTER!
            val excessiveRefund = TestFixtures.buildSignedSale(
                saleId = "refund-2-excess",
                receiptSequence = 3L,
                prevHash = refund1.entryHash,
                receiptTypeCode = ReceiptType.REFUND,
                originalSaleId = "sale-orig",
                quantityMilli = 2_000L,
                unitPriceCents = 10_000L,
            )
            val excessResp = syncService.syncSalesBatch(
                SyncSalesBatchRequest(
                    merchantId = "merchant-demo-001",
                    branchId = "00",
                    deviceId = "device-demo-001",
                    chainHeadHash = excessiveRefund.entryHash,
                    sales = listOf(excessiveRefund),
                ),
            )
            assertEquals(ChainAuditStatus.VERIFIED, excessResp.chainAuditStatus)
            assertEquals(SaleSyncDisposition.REJECTED_DEAD_LETTER, excessResp.results.single().disposition)
            assertEquals("ERR_REFUND_EXCEEDS_ORIGINAL", excessResp.results.single().errorCode)
        }
    }

    @Test
    fun `refund referencing transient failed parent returns FAILED_RETRYABLE then succeeds when parent recovers`() = runBlocking {
        val (db, sim, syncService) = createSyncHarness()
        db.use {
            val origSale = TestFixtures.buildSignedSale(saleId = "sale-parent", receiptSequence = 1L)
            val refund = TestFixtures.buildSignedSale(
                saleId = "sale-child-refund",
                receiptSequence = 2L,
                prevHash = origSale.entryHash,
                receiptTypeCode = ReceiptType.REFUND,
                originalSaleId = "sale-parent",
            )

            sim.enqueueTransientFailure("KRA_503", "Temporary outage")
            val firstResp = syncService.syncSalesBatch(
                SyncSalesBatchRequest(
                    merchantId = "merchant-demo-001",
                    branchId = "00",
                    deviceId = "device-demo-001",
                    chainHeadHash = refund.entryHash,
                    sales = listOf(origSale, refund),
                ),
            )
            assertEquals(SaleSyncDisposition.FAILED_RETRYABLE, firstResp.results[0].disposition)
            assertEquals(SaleSyncDisposition.FAILED_RETRYABLE, firstResp.results[1].disposition)
            assertEquals("ERR_ORIGINAL_SALE_NOT_SYNCED", firstResp.results[1].errorCode)

            // Retry -> parent reuses invcNo=1 and succeeds, child gets orgInvcNo=1 and invcNo=2
            val retryResp = syncService.syncSalesBatch(
                SyncSalesBatchRequest(
                    merchantId = "merchant-demo-001",
                    branchId = "00",
                    deviceId = "device-demo-001",
                    chainHeadHash = refund.entryHash,
                    sales = listOf(origSale, refund),
                ),
            )
            assertEquals(ChainAuditStatus.REPLAY_IDEMPOTENT, retryResp.chainAuditStatus)
            assertEquals(SaleSyncDisposition.SYNCED, retryResp.results[0].disposition)
            assertEquals(SaleSyncDisposition.SYNCED, retryResp.results[1].disposition)
            assertEquals(1L, retryResp.results[0].fiscalResult?.etimsInvcNo)
            assertEquals(2L, retryResp.results[1].fiscalResult?.etimsInvcNo)
        }
    }

    @Test
    fun `concurrent same-device sync requests serialize cleanly without PK constraint failures`() = runBlocking {
        val dbPath = tempDir.resolve("same-device-race.db").toString()
        BackendDatabase(dbPath).use { db ->
            db.bootstrapDefaults(BootstrapMerchantDeviceConfig(hmacSecret = TestFixtures.TEST_HMAC_SECRET), "Kipos")
            val sim = KraSandboxSimulator()
            val serializer = BranchInvoiceSerializer(db, sim)
            val chainAudit = ChainAuditService(db)
            val syncService = IdempotentSyncService(db, chainAudit, serializer)

            val sale1 = TestFixtures.buildSignedSale(saleId = "race-s1", receiptSequence = 1L)
            val sale2 = TestFixtures.buildSignedSale(saleId = "race-s2", receiptSequence = 2L, prevHash = sale1.entryHash)
            val batch = SyncSalesBatchRequest(
                merchantId = "merchant-demo-001",
                branchId = "00",
                deviceId = "device-demo-001",
                chainHeadHash = sale2.entryHash,
                sales = listOf(sale1, sale2),
            )

            val responses = (1..8).map {
                async(Dispatchers.Default) {
                    syncService.syncSalesBatch(batch)
                }
            }.awaitAll()

            assertEquals(1, responses.count { it.chainAuditStatus == ChainAuditStatus.GENESIS_ESTABLISHED })
            assertEquals(7, responses.count { it.chainAuditStatus == ChainAuditStatus.REPLAY_IDEMPOTENT })
            assertTrue(responses.all { resp -> resp.results.size == 2 && resp.results.all { it.disposition == SaleSyncDisposition.SYNCED } })
            assertEquals(2L, db.getDeviceChainHead("device-demo-001")?.lastVerifiedSequence)
            serializer.close()
        }
    }

    @Test
    fun `pure replay with older historical chainHeadHash from local rollback is flagged CHAIN_TAMPER_DETECTED`() = runBlocking {
        val (db, _, syncService) = createSyncHarness()
        db.use {
            val s1 = TestFixtures.buildSignedSale(saleId = "rb-1", receiptSequence = 1L)
            val s2 = TestFixtures.buildSignedSale(saleId = "rb-2", receiptSequence = 2L, prevHash = s1.entryHash)
            val s3 = TestFixtures.buildSignedSale(saleId = "rb-3", receiptSequence = 3L, prevHash = s2.entryHash)

            val initial = syncService.syncSalesBatch(
                SyncSalesBatchRequest(
                    merchantId = "merchant-demo-001",
                    branchId = "00",
                    deviceId = "device-demo-001",
                    chainHeadHash = s3.entryHash,
                    sales = listOf(s1, s2, s3),
                ),
            )
            assertEquals(ChainAuditStatus.GENESIS_ESTABLISHED, initial.chainAuditStatus)

            // Device local DB rolled back to seq=1 and replays only s1 with claimed head s1.entryHash
            val rollbackReplay = syncService.syncSalesBatch(
                SyncSalesBatchRequest(
                    merchantId = "merchant-demo-001",
                    branchId = "00",
                    deviceId = "device-demo-001",
                    chainHeadHash = s1.entryHash,
                    sales = listOf(s1),
                ),
            )
            assertEquals(ChainAuditStatus.CHAIN_TAMPER_DETECTED, rollbackReplay.chainAuditStatus)
            assertTrue(rollbackReplay.results.isEmpty())
        }
    }

    @Test
    fun `refund referencing non-normal or non-sale invoice is rejected dead letter`() = runBlocking {
        val (db, _, syncService) = createSyncHarness()
        db.use {
            val trainingSale = TestFixtures.buildSignedSale(
                saleId = "train-s1",
                receiptSequence = 1L,
                saleTypeCode = SaleType.TRAINING,
            )
            val refundOfTraining = TestFixtures.buildSignedSale(
                saleId = "refund-of-train",
                receiptSequence = 2L,
                prevHash = trainingSale.entryHash,
                receiptTypeCode = ReceiptType.REFUND,
                originalSaleId = trainingSale.saleId,
            )

            val resp = syncService.syncSalesBatch(
                SyncSalesBatchRequest(
                    merchantId = "merchant-demo-001",
                    branchId = "00",
                    deviceId = "device-demo-001",
                    chainHeadHash = refundOfTraining.entryHash,
                    sales = listOf(trainingSale, refundOfTraining),
                ),
            )
            assertEquals(SaleSyncDisposition.SYNCED, resp.results[0].disposition)
            assertEquals(SaleSyncDisposition.REJECTED_DEAD_LETTER, resp.results[1].disposition)
            assertEquals("ERR_INVALID_ORIGINAL_SALE_TYPE", resp.results[1].errorCode)
        }
    }
}
