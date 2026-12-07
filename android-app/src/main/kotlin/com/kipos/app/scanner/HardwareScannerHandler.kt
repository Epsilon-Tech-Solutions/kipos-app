package com.kipos.app.scanner

import android.view.KeyEvent
import com.kipos.shared.barcode.BarcodeNormalizer
import com.kipos.shared.barcode.NormalizedBarcode

/**
 * Intercepts Bluetooth / USB HID keyboard-wedge barcode scanner bursts while leaving
 * manual soft-keyboard / [TextField] typing untouched.
 *
 * Detection rules:
 * - If [manualTextInputFocused] is true (a text field owns focus for manual input),
 *   all key events pass through untouched (`false`) and any partial buffer is cleared.
 * - Printable characters arriving with an inter-key interval `<= maxInterKeyIntervalMs` (default 50ms)
 *   are buffered until `KEYCODE_ENTER` / `KEYCODE_NUMPAD_ENTER`.
 * - If the interval between characters exceeds `maxInterKeyIntervalMs`, the stale buffer resets
 *   and slow manual keystrokes are not treated as an HID barcode scan.
 */
class HardwareScannerHandler(
    private val maxInterKeyIntervalMs: Long = DEFAULT_MAX_INTER_KEY_INTERVAL_MS,
    private val minBarcodeLength: Int = DEFAULT_MIN_BARCODE_LENGTH,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val onBarcodeScanned: (NormalizedBarcode) -> Unit,
) {
    init {
        require(maxInterKeyIntervalMs > 0L) { "maxInterKeyIntervalMs must be > 0" }
        require(minBarcodeLength >= 1) { "minBarcodeLength must be >= 1" }
    }

    private val buffer = StringBuilder()
    private var lastKeyTimestampMs: Long? = null
    private var burstHasRapidFollowUp: Boolean = false
    private val consumedKeyDownCodes = mutableSetOf<Int>()

    /**
     * Processes an Android [KeyEvent]. Returns `true` if consumed by the HID scanner pipeline,
     * or `false` if it should propagate normally to Compose/Views.
     */
    fun onKeyEvent(
        event: KeyEvent,
        manualTextInputFocused: Boolean = false,
    ): Boolean {
        if (event.repeatCount > 0) return false
        val timestamp = if (event.eventTime > 0L) event.eventTime else clockMs()
        return onKeyStroke(
            keyCode = event.keyCode,
            unicodeChar = event.unicodeChar,
            action = event.action,
            eventTimeMs = timestamp,
            isModifierOnly = KeyEvent.isModifierKey(event.keyCode),
            manualTextInputFocused = manualTextInputFocused,
        )
    }

    internal fun onKeyStroke(
        keyCode: Int,
        unicodeChar: Int,
        action: Int,
        eventTimeMs: Long,
        isModifierOnly: Boolean = false,
        manualTextInputFocused: Boolean = false,
    ): Boolean {
        if (manualTextInputFocused) {
            reset()
            return false
        }

        if (isModifierOnly) {
            return false
        }

        if (action == KeyEvent.ACTION_UP) {
            return consumedKeyDownCodes.remove(keyCode)
        }

        if (action != KeyEvent.ACTION_DOWN) {
            return false
        }

        val previousTime = lastKeyTimestampMs
        val deltaMs = if (previousTime != null) eventTimeMs - previousTime else null

        if (keyCode == KeyEvent.KEYCODE_ENTER || keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER) {
            val isRapidBurst = buffer.length >= minBarcodeLength &&
                burstHasRapidFollowUp &&
                deltaMs != null &&
                deltaMs <= maxInterKeyIntervalMs

            val candidate = buffer.toString()
            resetBufferOnly()

            if (isRapidBurst) {
                val normalized = BarcodeNormalizer.normalize(candidate)
                if (normalized != null) {
                    consumedKeyDownCodes.add(keyCode)
                    onBarcodeScanned(normalized)
                    return true
                }
            }
            return false
        }

        if (unicodeChar <= 0) {
            return false
        }

        val ch = unicodeChar.toChar()
        if (ch.isISOControl()) {
            return false
        }

        if (deltaMs != null && deltaMs > maxInterKeyIntervalMs) {
            // Prior keystroke was too old -> start a fresh candidate from this character,
            // do not consume it as an established HID burst yet.
            resetBufferOnly()
            buffer.append(ch)
            lastKeyTimestampMs = eventTimeMs
            burstHasRapidFollowUp = false
            return false
        }

        if (buffer.isEmpty()) {
            buffer.append(ch)
            lastKeyTimestampMs = eventTimeMs
            burstHasRapidFollowUp = false
            // Do not swallow the very first character before confirming rapid follow-up
            return false
        }

        // Rapid follow-up within maxInterKeyIntervalMs
        buffer.append(ch)
        lastKeyTimestampMs = eventTimeMs
        burstHasRapidFollowUp = true
        consumedKeyDownCodes.add(keyCode)
        return true
    }

    fun reset() {
        resetBufferOnly()
        consumedKeyDownCodes.clear()
    }

    private fun resetBufferOnly() {
        buffer.setLength(0)
        lastKeyTimestampMs = null
        burstHasRapidFollowUp = false
    }

    companion object {
        const val DEFAULT_MAX_INTER_KEY_INTERVAL_MS: Long = 50L
        const val DEFAULT_MIN_BARCODE_LENGTH: Int = 3
    }
}
