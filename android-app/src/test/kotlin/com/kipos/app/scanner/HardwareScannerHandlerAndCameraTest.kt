package com.kipos.app.scanner

import android.view.KeyEvent
import com.google.mlkit.vision.barcode.common.Barcode
import com.kipos.shared.barcode.BarcodeFormat
import com.kipos.shared.barcode.NormalizedBarcode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class HardwareScannerHandlerAndCameraTest {

    @Test
    fun `rapid HID burst within 50ms ending in ENTER emits normalized UPC-A to EAN-13 barcode`() {
        val scanned = mutableListOf<NormalizedBarcode>()
        val handler = HardwareScannerHandler(
            maxInterKeyIntervalMs = 50L,
            onBarcodeScanned = { scanned += it },
        )

        val code = "036000291452" // Valid 12-digit UPC-A
        var t = 1000L
        val consumedResults = mutableListOf<Boolean>()

        for (ch in code) {
            consumedResults += handler.onKeyStroke(
                keyCode = KeyEvent.KEYCODE_0 + (ch - '0'),
                unicodeChar = ch.code,
                action = KeyEvent.ACTION_DOWN,
                eventTimeMs = t,
                manualTextInputFocused = false,
            )
            t += 12L // 12ms HID wedge burst
        }
        val enterConsumed = handler.onKeyStroke(
            keyCode = KeyEvent.KEYCODE_ENTER,
            unicodeChar = 0,
            action = KeyEvent.ACTION_DOWN,
            eventTimeMs = t,
            manualTextInputFocused = false,
        )

        assertTrue(enterConsumed)
        // First char is not swallowed before burst detection; all subsequent chars are consumed
        assertFalse(consumedResults.first())
        assertTrue(consumedResults.drop(1).all { it })
        assertEquals(1, scanned.size)
        assertEquals("0036000291452", scanned.single().canonicalValue)
        assertEquals(BarcodeFormat.UPC_A, scanned.single().format)
        assertEquals(listOf("0036000291452", "036000291452"), scanned.single().lookupCandidates)
    }

    @Test
    fun `slow manual typing over 50ms interval does not emit barcode and passes keys through`() {
        val scanned = mutableListOf<NormalizedBarcode>()
        val handler = HardwareScannerHandler(
            maxInterKeyIntervalMs = 50L,
            onBarcodeScanned = { scanned += it },
        )

        val code = "6161100010018"
        var t = 1000L
        for (ch in code) {
            val consumed = handler.onKeyStroke(
                keyCode = KeyEvent.KEYCODE_0 + (ch - '0'),
                unicodeChar = ch.code,
                action = KeyEvent.ACTION_DOWN,
                eventTimeMs = t,
                manualTextInputFocused = false,
            )
            assertFalse("Slow manual keystroke should not be consumed", consumed)
            t += 120L // human typing speed
        }
        val enterConsumed = handler.onKeyStroke(
            keyCode = KeyEvent.KEYCODE_ENTER,
            unicodeChar = 0,
            action = KeyEvent.ACTION_DOWN,
            eventTimeMs = t,
            manualTextInputFocused = false,
        )

        assertFalse(enterConsumed)
        assertTrue(scanned.isEmpty())
    }

    @Test
    fun `focused manual TextField leaves even rapid HID bursts untouched`() {
        val scanned = mutableListOf<NormalizedBarcode>()
        val handler = HardwareScannerHandler(
            maxInterKeyIntervalMs = 50L,
            onBarcodeScanned = { scanned += it },
        )

        var t = 5000L
        for (ch in "12345678") {
            val consumed = handler.onKeyStroke(
                keyCode = KeyEvent.KEYCODE_0 + (ch - '0'),
                unicodeChar = ch.code,
                action = KeyEvent.ACTION_DOWN,
                eventTimeMs = t,
                manualTextInputFocused = true,
            )
            assertFalse(consumed)
            t += 5L
        }
        val enterConsumed = handler.onKeyStroke(
            keyCode = KeyEvent.KEYCODE_ENTER,
            unicodeChar = 0,
            action = KeyEvent.ACTION_DOWN,
            eventTimeMs = t,
            manualTextInputFocused = true,
        )
        assertFalse(enterConsumed)
        assertTrue(scanned.isEmpty())
    }

    @Test
    fun `CameraBarcodeAnalyzer restricts formats and requires consecutive stabilized frames`() {
        val confirmed = mutableListOf<NormalizedBarcode>()
        val analyzer = CameraBarcodeAnalyzer(
            allowedFormats = setOf(CameraScanFormat.EAN_13, CameraScanFormat.UPC_A, CameraScanFormat.QR_CODE),
            requiredConsecutiveFrames = 2,
            cooldownMs = 1_500L,
            onBarcodeConfirmed = { confirmed += it },
        )

        // Disallowed format (CODE_128 not in allowedFormats) is ignored
        val ignored = analyzer.processDetectedBarcodes(
            detections = listOf(DetectedCameraBarcode("ITEM-128", Barcode.FORMAT_CODE_128)),
            timestampMs = 100L,
        )
        assertNull(ignored)
        assertTrue(confirmed.isEmpty())

        // Frame 1 of UPC-A: not yet confirmed
        assertNull(
            analyzer.processDetectedBarcodes(
                detections = listOf(DetectedCameraBarcode("036000291452", Barcode.FORMAT_UPC_A)),
                timestampMs = 200L,
            ),
        )
        // Frame 2 of same UPC-A: confirmed!
        val stabilized = analyzer.processDetectedBarcodes(
            detections = listOf(DetectedCameraBarcode("036000291452", Barcode.FORMAT_UPC_A)),
            timestampMs = 250L,
        )
        assertNotNull(stabilized)
        assertEquals("0036000291452", stabilized!!.canonicalValue)
        assertEquals(1, confirmed.size)

        // Cooldown suppresses immediate duplicate frames
        analyzer.processDetectedBarcodes(
            detections = listOf(DetectedCameraBarcode("036000291452", Barcode.FORMAT_UPC_A)),
            timestampMs = 500L,
        )
        analyzer.processDetectedBarcodes(
            detections = listOf(DetectedCameraBarcode("036000291452", Barcode.FORMAT_UPC_A)),
            timestampMs = 600L,
        )
        assertEquals(1, confirmed.size)
        analyzer.close()
    }
}
