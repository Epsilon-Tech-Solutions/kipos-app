package com.kipos.app.data

import android.database.sqlite.SQLiteException
import androidx.test.core.app.ApplicationProvider
import com.kipos.app.data.repository.BootstrapParams
import com.kipos.app.data.repository.BootstrapRepository
import com.kipos.app.data.repository.CatalogRepository
import com.kipos.app.data.repository.CheckoutLineRequest
import com.kipos.app.data.repository.CheckoutPaymentRequest
import com.kipos.app.data.repository.CheckoutRequest
import com.kipos.app.data.repository.CreateItemParams
import com.kipos.app.data.repository.InventoryRepository
import com.kipos.app.data.repository.RefundLineRequest
import com.kipos.app.data.repository.RefundRequest
import com.kipos.app.data.repository.SaleRepository
import com.kipos.app.security.InMemoryHmacSigner
import com.kipos.shared.barcode.BarcodeFormat
import com.kipos.shared.hash.HmacChainVerifier
import com.kipos.shared.model.ItemType
import com.kipos.shared.model.MovementType
import com.kipos.shared.model.PaymentMethod
import com.kipos.shared.model.PaymentVerificationStatus
import com.kipos.shared.model.QueueStatus
import com.kipos.shared.model.ReceiptType
import com.kipos.shared.model.SaleType
import com.kipos.shared.model.TaxType
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SaleAndRefundRepositoryTest {

    private lateinit var db: KiposDatabase
    private lateinit var hmacSigner: InMemoryHmacSigner
    private lateinit var bootstrapRepo: BootstrapRepository
    private lateinit var catalogRepo: CatalogRepository
    private lateinit var inventoryRepo: InventoryRepository
    private lateinit var saleRepo: SaleRepository
    private lateinit var deviceId: String
    private lateinit var cashierId: String
    private lateinit var sugarItemId: String
    private lateinit var milkItemId: String
    private var currentInstant = Instant.parse("2026-05-10T10:00:00Z")

    @Before
    fun setUp() = runTest {
        db = KiposDatabaseFactory.createInMemoryTestDatabase(
            context = ApplicationProvider.getApplicationContext(),
            allowMainThreadQueries = true,
        )
        hmacSigner = InMemoryHmacSigner()
        val clock = { currentInstant }
        bootstrapRepo = BootstrapRepository(db, clock)
        catalogRepo = CatalogRepository(db, clock)
        inventoryRepo = InventoryRepository(db.stockMovementDao(), db.itemDao(), clock)
        saleRepo = SaleRepository(db, hmacSigner, clockIntegrityGuard = null, utcClock = clock)

        val boot = bootstrapRepo.bootstrap(
            BootstrapParams(
                merchantId = "m-1",
                branchId = "b-00",
                kraPin = "P051234567A",
                businessName = "Mama Mboga Kiosk",
                branchName = "Main Branch",
                deviceSerial = "POS-001",
                ownerFullName = "Amina Wanjiku",
                ownerPin = "1234",
            ),
        )
        deviceId = boot.device.deviceId
        cashierId = boot.ownerUser.userId

        val sugar = catalogRepo.createItem(
            CreateItemParams(
                sku = "SUG-1KG",
                name = "Sugar Loose 1kg",
                itemClassCode = "50161509",
                quantityUnitCode = "KG",
                taxType = TaxType.B_VAT_16,
                unitPriceCents = 16000L, // KES 160.00/kg
                taxInclusive = true,
                isQuickAdd = true,
                primaryBarcode = "036000291452", // UPC-A 12 digits -> canonical 0036000291452
                primaryBarcodeFormat = BarcodeFormat.UPC_A,
            ),
        )
        sugarItemId = sugar.itemId

        val milk = catalogRepo.createItem(
            CreateItemParams(
                sku = "MLK-500",
                name = "Fresh Milk 500ml",
                itemClassCode = "50131700",
                quantityUnitCode = "U",
                taxType = TaxType.A_EXEMPT,
                unitPriceCents = 6500L, // KES 65.00
                taxInclusive = true,
                primaryBarcode = "6161100010018",
            ),
        )
        milkItemId = milk.itemId

        // Seed opening stock: 10.000 kg sugar, 20 units milk
        inventoryRepo.recordMovement(sugarItemId, MovementType.OPENING, 10_000L, cashierId, "Opening")
        inventoryRepo.recordMovement(milkItemId, MovementType.OPENING, 20_000L, cashierId, "Opening")
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun `checkout precomputes valid HMAC chain and reconciles M-Pesa without invalidating entry_hash`() = runTest {
        val sale1 = saleRepo.createSale(
            CheckoutRequest(
                deviceId = deviceId,
                cashierId = cashierId,
                lines = listOf(
                    CheckoutLineRequest(sugarItemId, 1500L), // 1.500 kg @ 160 = 240.00 KES (24000 cents)
                    CheckoutLineRequest(milkItemId, 2000L),  // 2.000 units @ 65 = 130.00 KES (13000 cents)
                ),
                payments = listOf(
                    CheckoutPaymentRequest(PaymentMethod.CASH, 17000L, mpesaReference = "   "),
                    CheckoutPaymentRequest(
                        method = PaymentMethod.MPESA,
                        amountCents = 20000L,
                        mpesaReference = "qab123xyz9",
                        mpesaPhone = "254712345678",
                        verificationStatus = PaymentVerificationStatus.UNVERIFIED_OFFLINE,
                    ),
                ),
                cashTenderedCents = 20000L,
            ),
        )

        assertEquals(1L, sale1.sale.receiptSequence)
        assertEquals(HmacChainVerifier.GENESIS_HASH, sale1.sale.prevHash)
        assertEquals(37000L, sale1.sale.totalGrossCents)
        assertEquals(3000L, sale1.sale.changeCents)
        assertNull(sale1.payments.first { it.method == PaymentMethod.CASH }.mpesaReference) // blank normalized to NULL
        assertEquals("QAB123XYZ9", sale1.payments.first { it.method == PaymentMethod.MPESA }.mpesaReference)

        assertTrue(HmacChainVerifier.verifyEntry(sale1, hmacSigner))

        // Verify milli-unit stock deduction
        assertEquals(8_500L, inventoryRepo.getStockBalanceMilli(sugarItemId))
        assertEquals(18_000L, inventoryRepo.getStockBalanceMilli(milkItemId))

        // Reconcile M-Pesa payment (mutates verification_status -> VERIFIED)
        val mpesaPaymentId = sale1.payments.first { it.method == PaymentMethod.MPESA }.paymentId
        saleRepo.reconcileMpesaPayment(
            paymentId = mpesaPaymentId,
            verificationStatus = PaymentVerificationStatus.VERIFIED,
            mpesaReference = "QAB123XYZ9",
        )

        val reloaded = saleRepo.getSaleAggregate(sale1.sale.saleId)!!
        assertEquals(
            PaymentVerificationStatus.NOT_APPLICABLE,
            reloaded.payments.first { it.method == PaymentMethod.CASH }.verificationStatus,
        )
        assertEquals(
            PaymentVerificationStatus.VERIFIED,
            reloaded.payments.first { it.method == PaymentMethod.MPESA }.verificationStatus,
        )
        // entry_hash remains valid because M-Pesa reconciliation fields are excluded from CanonicalSaleSerializer
        assertTrue(HmacChainVerifier.verifyEntry(reloaded, hmacSigner))

        // Further mutation after VERIFIED must abort via trigger
        try {
            saleRepo.reconcileMpesaPayment(mpesaPaymentId, PaymentVerificationStatus.FAILED, "QAB123XYZ9")
            fail("Expected trigger abort after payment reached VERIFIED")
        } catch (_: SQLiteException) {
            // Expected
        }
    }

    @Test
    fun `training proforma and copy sales do not insert stock movements`() = runTest {
        val beforeSugar = inventoryRepo.getStockBalanceMilli(sugarItemId)

        for (type in listOf(SaleType.TRAINING, SaleType.PROFORMA, SaleType.COPY)) {
            currentInstant = currentInstant.plusSeconds(5)
            saleRepo.createSale(
                CheckoutRequest(
                    deviceId = deviceId,
                    cashierId = cashierId,
                    saleType = type,
                    lines = listOf(CheckoutLineRequest(sugarItemId, 2000L)),
                    payments = listOf(CheckoutPaymentRequest(PaymentMethod.CASH, 32000L)),
                ),
            )
        }

        assertEquals(beforeSugar, inventoryRepo.getStockBalanceMilli(sugarItemId))
    }

    @Test
    fun `refund validates cumulative bounds and restores RETURN_IN stock`() = runTest {
        val orig = saleRepo.createSale(
            CheckoutRequest(
                deviceId = deviceId,
                cashierId = cashierId,
                lines = listOf(CheckoutLineRequest(milkItemId, 3000L)), // 3 units = 19500 cents
                payments = listOf(CheckoutPaymentRequest(PaymentMethod.CASH, 19500L)),
            ),
        )
        assertEquals(17_000L, inventoryRepo.getStockBalanceMilli(milkItemId))

        // Partial refund 1: 2 units (13000 cents)
        currentInstant = currentInstant.plusSeconds(10)
        val refund1 = saleRepo.createRefund(
            RefundRequest(
                deviceId = deviceId,
                cashierId = cashierId,
                originalSaleId = orig.sale.saleId,
                lines = listOf(RefundLineRequest(milkItemId, 2000L)),
                payments = listOf(CheckoutPaymentRequest(PaymentMethod.CASH, 13000L)),
            ),
        )
        assertEquals(ReceiptType.REFUND, refund1.sale.receiptTypeCode)
        assertEquals(orig.sale.saleId, refund1.sale.originalSaleId)
        assertEquals(13000L, refund1.sale.totalGrossCents)
        assertEquals(19_000L, inventoryRepo.getStockBalanceMilli(milkItemId))

        // Partial refund 2 exceeding original quantity (2 more units when only 1 remains) must fail
        try {
            saleRepo.createRefund(
                RefundRequest(
                    deviceId = deviceId,
                    cashierId = cashierId,
                    originalSaleId = orig.sale.saleId,
                    lines = listOf(RefundLineRequest(milkItemId, 2000L)),
                    payments = listOf(CheckoutPaymentRequest(PaymentMethod.CASH, 13000L)),
                ),
            )
            fail("Expected cumulative refund quantity check to reject over-refund")
        } catch (_: IllegalArgumentException) {
            // Expected
        }

        // Verify entire sequence chain integrity across sale + refund
        val chain = listOf(orig, refund1)
        val chainResult = HmacChainVerifier.verifyChain(chain, signer = hmacSigner)
        assertTrue(chainResult.valid)
        assertEquals(2L, chainResult.finalSequence)
    }

    @Test
    fun `barcode lookup matches both UPC-A 12-digit and EAN-13 0-prefixed codes`() = runTest {
        val byUpcA = catalogRepo.findItemByBarcode("036000291452")
        val byEan13 = catalogRepo.findItemByBarcode("0036000291452")
        assertNotNull(byUpcA)
        assertNotNull(byEan13)
        assertEquals(sugarItemId, byUpcA!!.itemId)
        assertEquals(sugarItemId, byEan13!!.itemId)
    }

    @Test
    fun `service item sale skips stock movement even for Normal sale`() = runTest {
        val airtime = catalogRepo.createItem(
            CreateItemParams(
                sku = "SRV-AIR",
                name = "Airtime Topup",
                itemType = ItemType.SERVICE,
                itemClassCode = "81111800",
                taxType = TaxType.A_EXEMPT,
                unitPriceCents = 10000L,
            ),
        )
        saleRepo.createSale(
            CheckoutRequest(
                deviceId = deviceId,
                cashierId = cashierId,
                lines = listOf(CheckoutLineRequest(airtime.itemId, 1000L)),
                payments = listOf(CheckoutPaymentRequest(PaymentMethod.CASH, 10000L)),
            ),
        )
        assertTrue(inventoryRepo.getMovementsForItem(airtime.itemId).isEmpty())
    }

    @Test
    fun `head-of-line queue ordering includes retryable items with future next_retry_at and sales paging works`() = runTest {
        val s1 = saleRepo.createSale(
            CheckoutRequest(
                deviceId = deviceId,
                cashierId = cashierId,
                lines = listOf(CheckoutLineRequest(milkItemId, 1000L)),
                payments = listOf(CheckoutPaymentRequest(PaymentMethod.CASH, 6500L)),
            ),
        )
        currentInstant = currentInstant.plusSeconds(5)
        val s2 = saleRepo.createSale(
            CheckoutRequest(
                deviceId = deviceId,
                cashierId = cashierId,
                lines = listOf(CheckoutLineRequest(milkItemId, 1000L)),
                payments = listOf(CheckoutPaymentRequest(PaymentMethod.CASH, 6500L)),
            ),
        )
        currentInstant = currentInstant.plusSeconds(5)
        val s3 = saleRepo.createSale(
            CheckoutRequest(
                deviceId = deviceId,
                cashierId = cashierId,
                lines = listOf(CheckoutLineRequest(milkItemId, 1000L)),
                payments = listOf(CheckoutPaymentRequest(PaymentMethod.CASH, 6500L)),
            ),
        )

        val saleDao = db.saleDao()
        val paymentDao = db.paymentDao()

        // Mark s1 FAILED_RETRYABLE with future next_retry_at and s3 DEAD_LETTER
        saleDao.updateSyncQueueStatus(
            saleId = s1.sale.saleId,
            status = QueueStatus.FAILED_RETRYABLE.name,
            attemptCount = 1,
            nextRetryAt = "2099-01-01T00:00:00Z",
            syncedAt = null,
            errorCode = "TIMEOUT",
            errorMessage = "retry later",
            updatedAt = "2026-05-10T10:01:00Z",
        )
        saleDao.updateSyncQueueStatus(
            saleId = s3.sale.saleId,
            status = QueueStatus.DEAD_LETTER.name,
            attemptCount = 1,
            nextRetryAt = null,
            syncedAt = null,
            errorCode = "REJECTED",
            errorMessage = "bad",
            updatedAt = "2026-05-10T10:01:00Z",
        )

        // Head-of-line query MUST return [s1, s2] in sequence order and exclude DEAD_LETTER s3
        val ordered = saleDao.getPendingAndRetryableQueueItemsOrdered(deviceId)
        assertEquals(listOf(s1.sale.saleId, s2.sale.saleId), ordered.map { it.saleId })

        // Paged sales and batch items/payments queries
        val page1 = saleDao.getSalesPage(deviceId, fromSequenceInclusive = 1L, limit = 2)
        assertEquals(listOf(1L, 2L), page1.map { it.receiptSequence })
        val page2 = saleDao.getSalesPage(deviceId, fromSequenceInclusive = 3L, limit = 2)
        assertEquals(listOf(3L), page2.map { it.receiptSequence })

        val saleIds = page1.map { it.saleId }
        assertEquals(2, saleDao.getSaleItemsForSales(saleIds).size)
        assertEquals(2, paymentDao.getPaymentsForSales(saleIds).size)
        assertNull(saleDao.getMaxSyncedReceiptSequence(deviceId))
    }
}
