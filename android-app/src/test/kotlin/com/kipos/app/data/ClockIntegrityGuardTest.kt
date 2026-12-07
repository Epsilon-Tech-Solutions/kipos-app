package com.kipos.app.data

import androidx.test.core.app.ApplicationProvider
import com.kipos.app.data.repository.BootstrapParams
import com.kipos.app.data.repository.BootstrapRepository
import com.kipos.app.data.repository.CatalogRepository
import com.kipos.app.data.repository.CheckoutLineRequest
import com.kipos.app.data.repository.CheckoutPaymentRequest
import com.kipos.app.data.repository.CheckoutRequest
import com.kipos.app.data.repository.ClockIntegrityBlockedException
import com.kipos.app.data.repository.CreateItemParams
import com.kipos.app.data.repository.OfflineNotAllowedInPatternBException
import com.kipos.app.data.repository.SaleRepository
import com.kipos.app.security.InMemoryHmacSigner
import com.kipos.shared.model.FiscalPattern
import com.kipos.shared.model.PaymentMethod
import com.kipos.shared.model.TaxRoundingMode
import com.kipos.shared.model.TaxType
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant
import java.time.temporal.ChronoUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ClockIntegrityGuardTest {

    private lateinit var db: KiposDatabase
    private lateinit var guard: ClockIntegrityGuard
    private lateinit var saleRepo: SaleRepository
    private lateinit var bootstrapRepo: BootstrapRepository
    private lateinit var deviceId: String
    private lateinit var cashierId: String
    private lateinit var itemId: String

    private var nowUtc: Instant = Instant.parse("2026-05-10T10:00:00Z")
    private var monotonicMs: Long = 100_000L

    @Before
    fun setUp() = runTest {
        db = KiposDatabaseFactory.createInMemoryTestDatabase(
            context = ApplicationProvider.getApplicationContext(),
            allowMainThreadQueries = true,
        )
        val utcClock = { nowUtc }
        guard = ClockIntegrityGuard(
            deviceDao = db.deviceDao(),
            merchantConfigDao = db.merchantConfigDao(),
            telemetryDao = db.telemetryDao(),
            utcClock = utcClock,
            monotonicClockMs = { monotonicMs },
        )
        bootstrapRepo = BootstrapRepository(db, utcClock)
        val catalogRepo = CatalogRepository(db, utcClock)
        saleRepo = SaleRepository(db, InMemoryHmacSigner(), guard, utcClock)

        val boot = bootstrapRepo.bootstrap(
            BootstrapParams(
                merchantId = "m1",
                branchId = "b1",
                kraPin = "P051234567A",
                businessName = "Kiosk",
                branchName = "Branch 1",
                deviceSerial = "DEV-1",
                ownerFullName = "Owner",
                ownerPin = "1234",
            ),
        )
        deviceId = boot.device.deviceId
        cashierId = boot.ownerUser.userId
        guard.recordServerTimeAnchor(deviceId, nowUtc)

        val item = catalogRepo.createItem(
            CreateItemParams(
                sku = "ITEM-1",
                name = "Bread",
                itemClassCode = "50181900",
                taxType = TaxType.A_EXEMPT,
                unitPriceCents = 6500L,
            ),
        )
        itemId = item.itemId
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun `backward clock jump greater than 60s flags tamper and blocks sales`() = runTest {
        // Jump backward by 120 seconds
        nowUtc = nowUtc.minusSeconds(120)
        val eval = guard.evaluateForSale(deviceId)
        assertTrue(eval.backwardJumpDetected)
        assertTrue(eval.clockTamperFlagged)
        assertFalse(eval.isSaleAllowed)

        try {
            saleRepo.createSale(
                CheckoutRequest(
                    deviceId = deviceId,
                    cashierId = cashierId,
                    lines = listOf(CheckoutLineRequest(itemId, 1000L)),
                    payments = listOf(CheckoutPaymentRequest(PaymentMethod.CASH, 6500L)),
                ),
            )
            fail("Expected ClockIntegrityBlockedException")
        } catch (_: ClockIntegrityBlockedException) {
            // Expected
        }

        // Telemetry recorded
        assertTrue(db.telemetryDao().countPendingUpload() >= 1)
    }

    @Test
    fun `pattern A 24h offline window blocks sales after 24h and unblocks after server time anchor`() = runTest {
        // Advance 23h 59m (both wall clock and monotonic clock move cleanly together)
        val step1Ms = 23L * 3_600_000L + 59L * 60_000L
        nowUtc = nowUtc.plusMillis(step1Ms)
        monotonicMs += step1Ms

        val okEval = guard.evaluateForSale(deviceId)
        assertTrue(okEval.isSaleAllowed)
        assertFalse(okEval.offlineWindowExceeded)

        // Advance past 24h (24h + 2m)
        val step2Ms = 3L * 60_000L
        nowUtc = nowUtc.plusMillis(step2Ms)
        monotonicMs += step2Ms

        val blockedEval = guard.evaluateForSale(deviceId)
        assertFalse(blockedEval.isSaleAllowed)
        assertTrue(blockedEval.offlineWindowExceeded)

        try {
            saleRepo.createSale(
                CheckoutRequest(
                    deviceId = deviceId,
                    cashierId = cashierId,
                    lines = listOf(CheckoutLineRequest(itemId, 1000L)),
                    payments = listOf(CheckoutPaymentRequest(PaymentMethod.CASH, 6500L)),
                ),
            )
            fail("Expected ClockIntegrityBlockedException after 24h offline window")
        } catch (_: ClockIntegrityBlockedException) {
            // Expected
        }

        // Server time sync resets offline window
        guard.recordServerTimeAnchor(deviceId, nowUtc)
        val recovered = guard.evaluateForSale(deviceId)
        assertTrue(recovered.isSaleAllowed)
    }

    @Test
    fun `monotonic clock drift greater than 5 minutes flags tamper`() = runTest {
        // Wall clock jumps +10 minutes while monotonic elapsed is only 10 seconds
        nowUtc = nowUtc.plus(10, ChronoUnit.MINUTES)
        monotonicMs += 10_000L

        val eval = guard.evaluateForSale(deviceId)
        assertTrue(eval.driftExceeded)
        assertTrue(eval.clockTamperFlagged)
        assertFalse(eval.isSaleAllowed)
    }

    @Test
    fun `pattern B blocks offline sales when disconnected`() = runTest {
        bootstrapRepo.updateFiscalSettings(
            fiscalPattern = FiscalPattern.PATTERN_B_OSCU,
            maxOfflineWindowHours = 24,
            taxRoundingMode = TaxRoundingMode.PER_LINE_HALF_UP,
        )

        try {
            saleRepo.createSale(
                CheckoutRequest(
                    deviceId = deviceId,
                    cashierId = cashierId,
                    lines = listOf(CheckoutLineRequest(itemId, 1000L)),
                    payments = listOf(CheckoutPaymentRequest(PaymentMethod.CASH, 6500L)),
                    isOnlineConnected = false,
                ),
            )
            fail("Expected OfflineNotAllowedInPatternBException")
        } catch (_: OfflineNotAllowedInPatternBException) {
            // Expected
        }
    }
}
