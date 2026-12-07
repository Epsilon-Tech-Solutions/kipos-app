package com.kipos.shared.barcode

enum class BarcodeFormat {
    EAN_13,
    UPC_A,
    EAN_8,
    CODE_128,
    QR_CODE,
    OTHER,
}

data class NormalizedBarcode(
    val canonicalValue: String,
    val format: BarcodeFormat,
    val lookupCandidates: List<String>,
    val gtinCheckDigitValid: Boolean? = null,
)

/**
 * Normalizes scanned barcodes across hardware HID scanners and CameraX/ML Kit.
 *
 * Key behavior:
 * - UPC-A (12 digits) is equivalent to EAN-13 prefixed with `'0'`.
 *   Canonical storage normalizes valid 12-digit UPC-A to 13-digit `'0' + upcA`,
 *   while [lookupCandidates] emits both forms so DB lookups hit regardless of
 *   whether an item was cataloged with 12-digit UPC-A or 13-digit EAN-13.
 * - EAN-8 (8 digits) validates check digit when strictly numeric 8-digit.
 * - Invalid GTIN check digits never return [BarcodeFormat.EAN_13], [BarcodeFormat.UPC_A],
 *   or [BarcodeFormat.EAN_8]: explicit GTIN-hinted scans are rejected (`null`), while
 *   unhinted numeric 8/12/13-digit inputs are downgraded to [BarcodeFormat.OTHER] with
 *   [NormalizedBarcode.gtinCheckDigitValid] = `false`.
 */
object BarcodeNormalizer {
    private val DIGITS_ONLY = Regex("^[0-9]+$")
    private val GTIN_FORMATS = setOf(BarcodeFormat.EAN_13, BarcodeFormat.UPC_A, BarcodeFormat.EAN_8)
    private val GTIN_LENGTHS = setOf(8, 12, 13)

    fun normalize(raw: String, hintedFormat: BarcodeFormat? = null): NormalizedBarcode? {
        val cleaned = raw.trim().replace("\r", "").replace("\n", "")
        if (cleaned.isEmpty()) return null

        if (hintedFormat == BarcodeFormat.QR_CODE) {
            return NormalizedBarcode(
                canonicalValue = cleaned,
                format = BarcodeFormat.QR_CODE,
                lookupCandidates = listOf(cleaned),
            )
        }

        if (hintedFormat == BarcodeFormat.CODE_128) {
            return NormalizedBarcode(
                canonicalValue = cleaned,
                format = BarcodeFormat.CODE_128,
                lookupCandidates = listOf(cleaned),
            )
        }

        if (DIGITS_ONLY.matches(cleaned)) {
            when (cleaned.length) {
                12 -> {
                    val ean13Form = "0$cleaned"
                    if (isValidGtinCheckDigit(ean13Form)) {
                        return NormalizedBarcode(
                            canonicalValue = ean13Form,
                            format = BarcodeFormat.UPC_A,
                            lookupCandidates = listOf(ean13Form, cleaned),
                            gtinCheckDigitValid = true,
                        )
                    }
                }
                13 -> {
                    if (isValidGtinCheckDigit(cleaned)) {
                        val candidates = if (cleaned.startsWith("0")) {
                            listOf(cleaned, cleaned.substring(1))
                        } else {
                            listOf(cleaned)
                        }
                        return NormalizedBarcode(
                            canonicalValue = cleaned,
                            format = BarcodeFormat.EAN_13,
                            lookupCandidates = candidates,
                            gtinCheckDigitValid = true,
                        )
                    }
                }
                8 -> {
                    if (isValidGtinCheckDigit(cleaned)) {
                        return NormalizedBarcode(
                            canonicalValue = cleaned,
                            format = BarcodeFormat.EAN_8,
                            lookupCandidates = listOf(cleaned),
                            gtinCheckDigitValid = true,
                        )
                    }
                }
            }
        }

        // Explicit GTIN-hinted inputs that failed GTIN length/check-digit validation are rejected.
        if (hintedFormat in GTIN_FORMATS) {
            return null
        }

        val isInvalidNumericGtin = DIGITS_ONLY.matches(cleaned) && cleaned.length in GTIN_LENGTHS
        if (isInvalidNumericGtin) {
            return NormalizedBarcode(
                canonicalValue = cleaned,
                format = BarcodeFormat.OTHER,
                lookupCandidates = listOf(cleaned),
                gtinCheckDigitValid = false,
            )
        }

        val resolvedFormat = hintedFormat ?: BarcodeFormat.CODE_128
        return NormalizedBarcode(
            canonicalValue = cleaned,
            format = resolvedFormat,
            lookupCandidates = listOf(cleaned),
        )
    }

    fun isValidGtinCheckDigit(digits: String): Boolean {
        if (!DIGITS_ONLY.matches(digits) || digits.length !in setOf(8, 12, 13, 14)) {
            return false
        }
        val payload = digits.dropLast(1)
        val expectedCheck = digits.last().digitToInt()
        var sum = 0
        // Weight 3, 1, 3, 1 from right to left on payload
        for (i in payload.indices) {
            val digit = payload[payload.length - 1 - i].digitToInt()
            val weight = if (i % 2 == 0) 3 else 1
            sum += digit * weight
        }
        val computedCheck = (10 - (sum % 10)) % 10
        return computedCheck == expectedCheck
    }
}
