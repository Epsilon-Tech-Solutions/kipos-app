package com.kipos.app.sync

import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import com.kipos.app.data.KiposDatabase
import com.kipos.app.data.KiposDatabaseFactory
import com.kipos.app.telemetry.TelemetryReporter
import com.kipos.shared.model.TelemetrySeverity
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BatteryOptimizationHelperAndTelemetryTest {

    private lateinit var db: KiposDatabase

    @Before
    fun setUp() {
        db = KiposDatabaseFactory.createInMemoryTestDatabase(
            context = ApplicationProvider.getApplicationContext(),
            allowMainThreadQueries = true,
        )
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun `BatteryOptimizationHelper detects Transsion OEMs and builds safe guidance`() {
        assertEquals(OemBatteryFamily.TRANSSION, BatteryOptimizationHelper.classifyOem("TECNO", "TECNO"))
        assertEquals(OemBatteryFamily.TRANSSION, BatteryOptimizationHelper.classifyOem("Infinix", "INFINIX"))
        assertEquals(OemBatteryFamily.TRANSSION, BatteryOptimizationHelper.classifyOem("itel", "itel"))
        assertTrue(BatteryOptimizationHelper.isTranssionDevice("TECNO MOBILE LIMITED", "TECNO"))
        assertEquals(OemBatteryFamily.XIAOMI, BatteryOptimizationHelper.classifyOem("Xiaomi", "Redmi"))
        assertEquals(OemBatteryFamily.OPPO_REALME, BatteryOptimizationHelper.classifyOem("OPPO", "realme"))
        assertEquals(OemBatteryFamily.HUAWEI_HONOR, BatteryOptimizationHelper.classifyOem("HUAWEI", "HONOR"))
        assertEquals(OemBatteryFamily.GENERIC, BatteryOptimizationHelper.classifyOem("Google", "Pixel"))

        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val guidance = BatteryOptimizationHelper.getGuidance(context, manufacturer = "TECNO", brand = "TECNO")
        assertEquals(OemBatteryFamily.TRANSSION, guidance.oemFamily)
        assertTrue(guidance.requiresOemAutoStartGuidance)
        assertTrue(guidance.steps.any { it.contains("Phone Master", ignoreCase = true) })
        assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, guidance.appSettingsIntent.action)
        assertNotNull(guidance.appSettingsIntent.data)
    }

    @Test
    fun `TelemetryReporter strips PII keys, KRA PINs, and Kenyan phone numbers`() = runTest {
        val reporter = TelemetryReporter(
            telemetryDao = db.telemetryDao(),
            utcClock = { Instant.parse("2026-05-10T10:00:00Z") },
        )

        val event = reporter.recordEvent(
            eventType = "SYNC_FAILURE",
            severity = TelemetrySeverity.ERROR,
            attributes = mapOf(
                "customerName" to "Jane Wambui",
                "customerPin" to "A001234567B",
                "mpesaPhone" to "254712345678",
                "ownerPin" to "1234",
                "errorMessage" to "Failed for PIN P051234567A phone 0712345678 Bearer secretToken123",
                "stage" to "sync_sales",
            ),
        )

        val json = event.payloadJson
        assertFalse(json.contains("Jane Wambui"))
        assertFalse(json.contains("A001234567B"))
        assertFalse(json.contains("254712345678"))
        assertFalse(json.contains("1234"))
        assertFalse(json.contains("P051234567A"))
        assertFalse(json.contains("0712345678"))
        assertFalse(json.contains("secretToken123"))
        assertTrue(json.contains("sync_sales"))
        assertTrue(json.contains(TelemetryReporter.REDACTED_MARKER))
    }
}
