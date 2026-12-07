package com.kipos.shared.barcode

/**
 * Requires [requiredConsecutiveFrames] (2 or 3) consecutive identical normalized camera
 * frames before emitting a confirmed scan, preventing misreads on low-cost kiosk cameras.
 */
class BarcodeFrameStabilizer(
    private val requiredConsecutiveFrames: Int = 2,
    private val cooldownMs: Long = 1_500L,
) {
    init {
        require(requiredConsecutiveFrames in 2..3) {
            "requiredConsecutiveFrames must be 2 or 3, got $requiredConsecutiveFrames"
        }
        require(cooldownMs >= 0L) { "cooldownMs must be >= 0" }
    }

    private var lastCandidate: String? = null
    private var consecutiveCount: Int = 0
    private var lastEmittedValue: String? = null
    private var lastEmittedAtMs: Long = 0L

    fun onFrame(
        rawBarcode: String,
        hintedFormat: BarcodeFormat? = null,
        timestampMs: Long = System.currentTimeMillis(),
    ): NormalizedBarcode? {
        val normalized = BarcodeNormalizer.normalize(rawBarcode, hintedFormat) ?: run {
            resetCandidate()
            return null
        }

        if (normalized.canonicalValue == lastCandidate) {
            consecutiveCount += 1
        } else {
            lastCandidate = normalized.canonicalValue
            consecutiveCount = 1
        }

        if (consecutiveCount < requiredConsecutiveFrames) {
            return null
        }

        val isDuplicateWithinCooldown =
            normalized.canonicalValue == lastEmittedValue &&
                (timestampMs - lastEmittedAtMs) < cooldownMs

        if (isDuplicateWithinCooldown) {
            resetCandidate()
            return null
        }

        lastEmittedValue = normalized.canonicalValue
        lastEmittedAtMs = timestampMs
        resetCandidate()
        return normalized
    }

    fun reset() {
        resetCandidate()
        lastEmittedValue = null
        lastEmittedAtMs = 0L
    }

    private fun resetCandidate() {
        lastCandidate = null
        consecutiveCount = 0
    }
}
