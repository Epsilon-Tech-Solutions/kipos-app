package com.kipos.backend

import com.kipos.backend.config.BootstrapMerchantDeviceConfig
import com.kipos.backend.db.BackendDatabase
import com.kipos.backend.db.BackendDeviceRow
import com.kipos.backend.db.BackendInvoiceStatus
import com.kipos.backend.db.BackendMerchantRow
import com.kipos.backend.fiscal.KraSandboxSimulator
import com.kipos.backend.sync.BranchInvoiceSerializer
import com.kipos.shared.protocol.SaleSyncDisposition
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

class BranchInvoiceSerializerAndConcurrencyTest {

    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `concurrent devices sharing a branch receive strictly gap-free sequential kra_invc_no`() = runBlocking {
        val dbPath = tempDir.resolve("concurrent.db").toString()
        BackendDatabase(dbPath).use { db ->
            val merchant = BackendMerchantRow(
                merchantId = "m-1",
                branchId = "00",
                kraPin = "P051234567X",
                businessName = "Kiosk A",
                branchName = "Main",
                vscuBaseUrl = null,
                integratorName = "Kipos",
            )
            val simulator = KraSandboxSimulator()
            BranchInvoiceSerializer(db, simulator).use { serializer ->
                val deviceCount = 10
                val salesPerDevice = 5
                for (d in 1..deviceCount) {
                    db.registerMerchantAndDevice(
                        merchant = merchant,
                        device = BackendDeviceRow(
                            deviceId = "dev-$d",
                            merchantId = "m-1",
                            branchId = "00",
                            deviceToken = "tok-$d",
                            deviceSerial = "SER-$d",
                            hmacSecret = TestFixtures.TEST_HMAC_SECRET,
                            active = true,
                        ),
                    )
                }

                val deferreds = (1..deviceCount).flatMap { d ->
                    (1..salesPerDevice).map { seq ->
                        async(Dispatchers.Default) {
                            val sale = TestFixtures.buildSignedSale(
                                saleId = "sale-d$d-s$seq",
                                deviceId = "dev-$d",
                                receiptSequence = seq.toLong(),
                            )
                            serializer.submitSale(merchant, sale)
                        }
                    }
                }

                val results = deferreds.awaitAll()
                assertEquals(deviceCount * salesPerDevice, results.size)
                assertTrue(results.all { it.disposition == SaleSyncDisposition.SYNCED })

                val invcNos = results.mapNotNull { it.fiscalResult?.etimsInvcNo }.sorted()
                assertEquals((1L..50L).toList(), invcNos)

                val dbRows = db.findFiscalInvoicesForBranch("m-1", "00")
                assertEquals(50, dbRows.size)
                assertEquals((1L..50L).toList(), dbRows.mapNotNull { it.kraInvcNo }.sorted())
            }
        }
    }

    @Test
    fun `transient KRA failure keeps durable PENDING_KRA binding and reuses exact kra_invc_no on retry`() = runBlocking {
        BackendDatabase(":memory:").use { db ->
            db.bootstrapDefaults(BootstrapMerchantDeviceConfig(), "Kipos")
            val merchant = db.findMerchant("merchant-demo-001", "00")!!
            val simulator = KraSandboxSimulator()
            BranchInvoiceSerializer(db, simulator).use { serializer ->
                val sale1 = TestFixtures.buildSignedSale(saleId = "sale-retry-1", receiptSequence = 1L)
                val sale2 = TestFixtures.buildSignedSale(
                    saleId = "sale-retry-2",
                    receiptSequence = 2L,
                    prevHash = sale1.entryHash,
                )

                // Inject transient KRA timeout/503 on first attempt for sale1
                simulator.enqueueTransientFailure("KRA_503", "Simulated timeout")
                val firstAttempt = serializer.submitSale(merchant, sale1)
                assertEquals(SaleSyncDisposition.FAILED_RETRYABLE, firstAttempt.disposition)
                assertEquals("KRA_503", firstAttempt.errorCode)

                val pendingRow = db.findFiscalInvoice("sale-retry-1")!!
                assertEquals(BackendInvoiceStatus.PENDING_KRA, pendingRow.status)
                assertEquals(1L, pendingRow.kraInvcNo)

                // Retry sale1 -> must reuse kra_invc_no = 1 (not allocate 2!)
                val secondAttempt = serializer.submitSale(merchant, sale1)
                assertEquals(SaleSyncDisposition.SYNCED, secondAttempt.disposition)
                assertFalse(secondAttempt.idempotentReplay)
                assertEquals(1L, secondAttempt.fiscalResult?.etimsInvcNo)
                assertNotNull(secondAttempt.fiscalResult?.etimsReceiptSign)

                // Idempotent replay of sale1 -> returns stored fiscal result without consuming counter
                val thirdAttempt = serializer.submitSale(merchant, sale1)
                assertEquals(SaleSyncDisposition.SYNCED, thirdAttempt.disposition)
                assertTrue(thirdAttempt.idempotentReplay)
                assertEquals(1L, thirdAttempt.fiscalResult?.etimsInvcNo)

                // Subsequent sale2 gets kra_invc_no = 2 (zero gap!)
                val sale2Result = serializer.submitSale(merchant, sale2)
                assertEquals(SaleSyncDisposition.SYNCED, sale2Result.disposition)
                assertEquals(2L, sale2Result.fiscalResult?.etimsInvcNo)
            }
        }
    }
}
