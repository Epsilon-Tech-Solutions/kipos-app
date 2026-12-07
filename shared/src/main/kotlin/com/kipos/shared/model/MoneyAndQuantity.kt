package com.kipos.shared.model

import kotlin.math.abs

/**
 * Helpers for integer cents (KES * 100) and integer milli-units (1 unit = 1000 milli-units).
 * Never uses floating point in arithmetic or persistence.
 */
object MoneyAndQuantity {
    const val CENTS_PER_UNIT: Long = 100L
    const val MILLI_PER_UNIT: Long = 1000L

    private val ITEM_CLASS_REGEX = Regex("^[0-9]{8,10}$")
    private val KRA_PIN_REGEX = Regex("^[AP][0-9]{9}[A-Z]$")

    fun formatKes(cents: Long): String {
        val sign = if (cents < 0) "-" else ""
        val absCents = abs(cents)
        val whole = absCents / CENTS_PER_UNIT
        val rem = absCents % CENTS_PER_UNIT
        return "$sign$whole.${rem.toString().padStart(2, '0')}"
    }

    fun parseKesToCents(input: String): Long {
        val trimmed = input.trim()
        require(trimmed.isNotEmpty()) { "Amount cannot be blank" }
        val negative = trimmed.startsWith("-")
        val unsigned = if (negative || trimmed.startsWith("+")) trimmed.substring(1) else trimmed
        require(unsigned.matches(Regex("^[0-9]+(\\.[0-9]{1,2})?$"))) {
            "Invalid KES amount: '$input'"
        }
        val parts = unsigned.split('.')
        val whole = parts[0].toLong()
        val frac = if (parts.size == 2) parts[1].padEnd(2, '0').toLong() else 0L
        val result = Math.addExact(Math.multiplyExact(whole, CENTS_PER_UNIT), frac)
        return if (negative) -result else result
    }

    fun formatMilliUnits(milli: Long): String {
        val sign = if (milli < 0) "-" else ""
        val absMilli = abs(milli)
        val whole = absMilli / MILLI_PER_UNIT
        val rem = absMilli % MILLI_PER_UNIT
        return if (rem == 0L) {
            "$sign$whole"
        } else {
            val frac = rem.toString().padStart(3, '0').trimEnd('0')
            "$sign$whole.$frac"
        }
    }

    fun parseQuantityToMilli(input: String): Long {
        val trimmed = input.trim()
        require(trimmed.isNotEmpty()) { "Quantity cannot be blank" }
        require(trimmed.matches(Regex("^[0-9]+(\\.[0-9]{1,3})?$"))) {
            "Invalid quantity (up to 3 decimal places): '$input'"
        }
        val parts = trimmed.split('.')
        val whole = parts[0].toLong()
        val frac = if (parts.size == 2) parts[1].padEnd(3, '0').toLong() else 0L
        return Math.addExact(Math.multiplyExact(whole, MILLI_PER_UNIT), frac)
    }

    fun normalizeMpesaReference(raw: String?): String? =
        raw?.trim()?.uppercase()?.ifEmpty { null }

    fun isValidItemClassCode(code: String): Boolean = ITEM_CLASS_REGEX.matches(code)

    fun isValidKraPin(pin: String): Boolean = KRA_PIN_REGEX.matches(pin.trim().uppercase())
}
