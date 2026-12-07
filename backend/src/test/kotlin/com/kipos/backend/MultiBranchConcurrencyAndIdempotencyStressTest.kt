package com.kipos.backend

import com.kipos.backend.db.BackendDatabase
import com.kipos.backend.db.BackendDeviceRow
import com.kipos.backend.db.BackendMerchantRow
import com.kipos.backend.fiscal.KraSandboxSimulator
import com.kipos.backend.sync.BranchInvoiceSerializer
import com.kipos.backend.sync.ChainAuditService
import com.kipos.backend.sync.IdempotentSyncService
import com.kipos.shared.hash.HmacChainVerifier
import com.kipos.shared.model.ChainAuditStatus
import com.kipos.shared.model.ReceiptType
import com.kipos.shared.protocol.SaleSyncDisposition
import com.kipos.shared.protocol.SyncSaleDto
import com.kipos.shared.protocol.SyncSalesBatchRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

class MultiBranchConcurrencyAndIdempotencyStressTest {

    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `multi-branch and same-device concurrent sync storm with KRA 503s and offline S-to-R batches stays gap-free and idempotent`() = runBlocking {
        val dbPath = tempDir.resolve("multi-branch-storm.db").toString()
        BackendDatabase(dbPath).use { db ->
            val simulator = KraSandboxSimulator()
            val serializer = BranchInvoiceSerializer(db, simulator)
            val chainAudit = ChainAuditService(db)
            val syncService = IdempotentSyncService(db, chainAudit, serializer)

            try {
                val branches = listOf(
                    "m1" to "00",
                    "m1" to "01",
                    "m2" to "00",
                    "m2" to "01",
                )
                val devicesPerBranch = 4

                data class DeviceBatchFixture(
                    val merchantId: String,
                    val branchId: String,
                    val deviceId: String,
                    val sales: List<SyncSaleDto>,
                    val batchRequest: SyncSalesBatchRequest,
                )

                val fixtures = mutableListOf<DeviceBatchFixture>()

                for ((bIdx, branch) in branches.withIndex()) {
                    val (merchantId, branchId) = branch
                    val merchant = BackendMerchantRow(
                        merchantId = merchantId,
                        branchId = branchId,
                        kraPin = "P05123456${bIdx}A",
                        businessName = "Merchant $merchantId",
                        branchName = "Branch $branchId",
                        vscuBaseUrl = null,
                        integratorName = "Kipos",
                    )

                    for (d in 1..devicesPerBranch) {
                        val deviceId = "dev-$merchantId-$branchId-$d"
                        db.registerMerchantAndDevice(
                            merchant = merchant,
                            device = BackendDeviceRow(
                                deviceId = deviceId,
                                merchantId = merchantId,
                                branchId = branchId,
                                deviceToken = "tok-$deviceId",
                                deviceSerial = "SER-$deviceId",
                                hmacSecret = TestFixtures.TEST_HMAC_SECRET,
                                active = true,
                            ),
                        )

                        // Each device builds an offline chain of 4 receipts:
                        // seq 1: S (qty 2.000)
                        // seq 2: R (partial refund qty 1.000 referencing seq 1)
                        // seq 3: S (qty 1.500)
                        // seq 4: S (qty 3.000)
                        val s1 = TestFixtures.buildSignedSale(
                            saleId = "$deviceId-s1",
                            deviceId = deviceId,
                            receiptSequence = 1L,
                            prevHash = HmacChainVerifier.GENESIS_HASH,
                            quantityMilli = 2_000L,
                            unitPriceCents = 10_000L,
                        )
                        val r2 = TestFixtures.buildSignedSale(
                            saleId = "$deviceId-r2",
                            deviceId = deviceId,
                            receiptSequence = 2L,
                            prevHash = s1.entryHash,
                            receiptTypeCode = ReceiptType.REFUND,
                            originalSaleId = s1.saleId,
                            quantityMilli = 1_000L,
                            unitPriceCents = 10_000L,
                        )
                        val s3 = TestFixtures.buildSignedSale(
                            saleId = "$deviceId-s3",
                            deviceId = deviceId,
                            receiptSequence = 3L,
                            prevHash = r2.entryHash,
                            quantityMilli = 1_500L,
                            unitPriceCents = 12_000L,
                        )
                        val s4 = TestFixtures.buildSignedSale(
                            saleId = "$deviceId-s4",
                            deviceId = deviceId,
                            receiptSequence = 4L,
                            prevHash = s3.entryHash,
                            quantityMilli = 3_000L,
                            unitPriceCents = 5_000L,
                        )

                        // Intentionally submit with refund r2 before s1 to also stress topological ordering under load
                        val batch = SyncSalesBatchRequest(
                            merchantId = merchantId,
                            branchId = branchId,
                            deviceId = deviceId,
                            chainHeadHash = s4.entryHash,
                            sales = listOf(r2, s4, s1, s3),
                        )
                        fixtures += DeviceBatchFixture(
                            merchantId = merchantId,
                            branchId = branchId,
                            deviceId = deviceId,
                            sales = listOf(s1, r2, s3, s4),
                            batchRequest = batch,
                        )
                    }
                }

                // Inject interleaved transient KRA 503 failures during the initial concurrent storm
                repeat(8) { idx ->
                    simulator.enqueueTransientFailure("KRA_503", "Storm transient failure #$idx")
                }

                // Wave 1: Hammer all 16 devices across 4 branches concurrently, with 3 duplicate concurrent requests per device (48 parallel RPCs)
                val wave1Responses = fixtures.flatMap { fixture ->
                    (1..3).map {
                        async(Dispatchers.Default) {
                            syncService.syncSalesBatch(fixture.batchRequest)
                        }
                    }
                }.awaitAll()

                assertEquals(48, wave1Responses.size)
                assertTrue(wave1Responses.all { it.chainAuditStatus.isAcceptable() })

                // Wave 2: Retry every device until all transient KRA 503 failures recover (max 3 sweeps)
                repeat(3) {
                    val retryWave = fixtures.map { fixture ->
                        async(Dispatchers.Default) {
                            syncService.syncSalesBatch(fixture.batchRequest)
                        }
                    }.awaitAll()
                    assertTrue(retryWave.all { it.chainAuditStatus == ChainAuditStatus.REPLAY_IDEMPOTENT })
                }

                // Wave 3: Final concurrent idempotent replay storm (32 concurrent calls)
                val replayStorm = fixtures.flatMap { fixture ->
                    (1..2).map {
                        async(Dispatchers.Default) {
                            syncService.syncSalesBatch(fixture.batchRequest)
                        }
                    }
                }.awaitAll()

                assertEquals(32, replayStorm.size)
                for (resp in replayStorm) {
                    assertEquals(ChainAuditStatus.REPLAY_IDEMPOTENT, resp.chainAuditStatus)
                    assertEquals(4, resp.results.size)
                    assertTrue(resp.results.all { it.disposition == SaleSyncDisposition.SYNCED })
                    assertTrue(resp.results.all { it.idempotentReplay })
                }

                // Verify per-branch sequential gap-free kra_invc_no (1..16 per branch) and S->R invoice linkage
                val expectedInvoicesPerBranch = devicesPerBranch * 4
                for ((merchantId, branchId) in branches) {
                    val rows = db.findFiscalInvoicesForBranch(merchantId, branchId)
                    assertEquals(expectedInvoicesPerBranch, rows.size)
                    val invcNos = rows.mapNotNull { it.kraInvcNo }.sorted()
                    assertEquals(
                        (1L..expectedInvoicesPerBranch.toLong()).toList(),
                        invcNos,
                        "Branch $merchantId/$branchId has gap or duplicate in kra_invc_no",
                    )
                    assertTrue(rows.all { it.etimsInvcNo == it.kraInvcNo })

                    // Every refund R must have been issued after its original S (strictly higher invc_no)
                    val bySaleId = rows.associateBy { it.saleId }
                    for (row in rows.filter { it.receiptTypeCode == ReceiptType.REFUND.code }) {
                        val orig = requireNotNull(bySaleId[row.originalSaleId]) {
                            "Missing original sale ${row.originalSaleId} for refund ${row.saleId}"
                        }
                        assertTrue(
                            row.kraInvcNo!! > orig.kraInvcNo!!,
                            "Refund ${row.saleId} invcNo=${row.kraInvcNo} must exceed original ${orig.saleId} invcNo=${orig.kraInvcNo}",
                        )
                    }
                }

                // Verify all 16 devices have exact chain head at sequence 4
                for (fixture in fixtures) {
                    val head = db.getDeviceChainHead(fixture.deviceId)
                    assertNotNull(head)
                    assertEquals(4L, head!!.lastVerifiedSequence)
                    assertEquals(fixture.sales.last().entryHash, head.lastVerifiedHeadHash)
                }
            } finally {
                serializer.close()
            }
        }
    }

    private fun ChainAuditStatus.isAcceptable(): Boolean =
        this == ChainAuditStatus.GENESIS_ESTABLISHED ||
            this == ChainAuditStatus.VERIFIED ||
            this == ChainAuditStatus.REPLAY_IDEMPOTENT
}
