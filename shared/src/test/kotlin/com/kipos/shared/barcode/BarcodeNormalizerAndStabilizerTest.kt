package com.kipos.shared.barcode

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class BarcodeNormalizerAndStabilizerTest {

    @Test
    fun `normalizes 12-digit UPC-A and 0-prefixed 13-digit EAN-13 identically`() {
        // Valid UPC-A: 036000291452 -> EAN-13: 0036000291452
        val upcA = BarcodeNormalizer.normalize("036000291452")!!
        val ean13 = BarcodeNormalizer.normalize("0036000291452")!!

        assertEquals("0036000291452", upcA.canonicalValue)
        assertEquals("0036000291452", ean13.canonicalValue)
        assertEquals(listOf("0036000291452", "036000291452"), upcA.lookupCandidates)
        assertEquals(listOf("0036000291452", "036000291452"), ean13.lookupCandidates)
    }

    @Test
    fun `validates Kenya GS1 EAN-13 and EAN-8 check digits`() {
        // 616110001001 -> check digit: compute for 616110001001
        // Digits from right (12): 1*3 + 0*1 + 0*3 + 1*1 + 0*3 + 0*1 + 0*3 + 1*1 + 1*3 + 6*1 + 1*3 + 6*1
        // = 3 + 0 + 0 + 1 + 0 + 0 + 0 + 1 + 3 + 6 + 3 + 6 = 23 -> check digit = 7
        val kenyaEan13 = BarcodeNormalizer.normalize("6161100010017")!!
        assertEquals(BarcodeFormat.EAN_13, kenyaEan13.format)
        assertEquals(listOf("6161100010017"), kenyaEan13.lookupCandidates)

        // Valid EAN-8: 96385074
        val ean8 = BarcodeNormalizer.normalize("96385074")!!
        assertEquals(BarcodeFormat.EAN_8, ean8.format)
        assertTrue(BarcodeNormalizer.isValidGtinCheckDigit("96385074"))
    }

    @Test
    fun `frame stabilizer requires 2 or 3 consecutive identical frames and applies cooldown`() {
        val stabilizer2 = BarcodeFrameStabilizer(requiredConsecutiveFrames = 2, cooldownMs = 1_000L)

        // Frame 1 -> not emitted yet
        assertNull(stabilizer2.onFrame("036000291452", timestampMs = 100L))
        // Intervening mismatch resets count
        assertNull(stabilizer2.onFrame("96385074", timestampMs = 150L))
        assertNull(stabilizer2.onFrame("036000291452", timestampMs = 200L))
        // Frame 2 matching (even in EAN-13 0-prefixed form) -> emits!
        val emitted = stabilizer2.onFrame("0036000291452", timestampMs = 250L)
        assertEquals("0036000291452", emitted?.canonicalValue)

        // Within cooldown (250 + 500 < 1250) -> suppressed even on consecutive matches
        assertNull(stabilizer2.onFrame("036000291452", timestampMs = 700L))
        assertNull(stabilizer2.onFrame("036000291452", timestampMs = 750L))

        // After cooldown (>= 1250) -> emits again on 2 consecutive frames
        assertNull(stabilizer2.onFrame("036000291452", timestampMs = 1_300L))
        assertEquals("0036000291452", stabilizer2.onFrame("036000291452", timestampMs = 1_350L)?.canonicalValue)

        // 3-frame stabilizer check
        val stabilizer3 = BarcodeFrameStabilizer(requiredConsecutiveFrames = 3, cooldownMs = 500L)
        assertNull(stabilizer3.onFrame("96385074", timestampMs = 10L))
        assertNull(stabilizer3.onFrame("96385074", timestampMs = 20L))
        assertEquals("96385074", stabilizer3.onFrame("96385074", timestampMs = 30L)?.canonicalValue)
    }

    @Test
    fun `invalid GTIN check digits never return EAN_13 UPC_A or EAN_8`() {
        // Explicit GTIN-hinted scans with bad check digits are rejected (null)
        assertNull(BarcodeNormalizer.normalize("6161100010018", BarcodeFormat.EAN_13))
        assertNull(BarcodeNormalizer.normalize("036000291459", BarcodeFormat.UPC_A))
        assertNull(BarcodeNormalizer.normalize("96385070", BarcodeFormat.EAN_8))
        assertNull(BarcodeNormalizer.normalize("NOT-A-GTIN", BarcodeFormat.EAN_13))

        // Unhinted numeric 8/12/13-digit codes with bad check digits are downgraded to OTHER and flagged
        val badEan13 = BarcodeNormalizer.normalize("6161100010018")
        assertNotNull(badEan13)
        assertEquals(BarcodeFormat.OTHER, badEan13!!.format)
        assertEquals(false, badEan13.gtinCheckDigitValid)
        assertEquals(listOf("6161100010018"), badEan13.lookupCandidates)

        val badUpcA = BarcodeNormalizer.normalize("036000291459")
        assertNotNull(badUpcA)
        assertEquals(BarcodeFormat.OTHER, badUpcA!!.format)
        assertEquals(false, badUpcA.gtinCheckDigitValid)

        val badEan8 = BarcodeNormalizer.normalize("96385070")
        assertNotNull(badEan8)
        assertEquals(BarcodeFormat.OTHER, badEan8!!.format)
        assertEquals(false, badEan8.gtinCheckDigitValid)

        assertFalse(BarcodeNormalizer.isValidGtinCheckDigit("6161100010018"))
    }
}
