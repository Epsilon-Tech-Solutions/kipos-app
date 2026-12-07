package com.kipos.shared.tax

import com.kipos.shared.model.TaxRoundingMode
import com.kipos.shared.model.TaxType
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class TaxCalculatorTest {

    @Test
    fun `tax-inclusive 16 percent VAT computes HALF_UP cents accurately`() {
        // 1 unit at KES 180.00 (18000 cents), 16% VAT inclusive
        // tax = 18000 * 1600 / 11600 = 2482.7586... -> 2483 cents
        val line = TaxCalculator.calculateSingleLine(
            TaxLineInput(
                lineNumber = 1,
                itemId = "item-sugar",
                unitPriceCents = 18_000L,
                quantityMilli = 1_000L,
                taxType = TaxType.B_VAT_16,
                taxRateBps = 1600,
                taxInclusive = true,
            ),
        )
        assertEquals(18_000L, line.grossAmountCents)
        assertEquals(2_483L, line.taxAmountCents)
        assertEquals(15_517L, line.netAmountCents)
    }

    @Test
    fun `tax-exclusive fractional milli-unit quantity computes HALF_UP cents`() {
        // 1.500 kg at KES 123.33 (12333 cents) ex-VAT 16%
        // base net = 12333 * 1500 / 1000 = 18499.5 -> 18500 cents
        // tax = 18500 * 1600 / 10000 = 2960 cents
        val line = TaxCalculator.calculateSingleLine(
            TaxLineInput(
                lineNumber = 1,
                itemId = "item-maize",
                unitPriceCents = 12_333L,
                quantityMilli = 1_500L,
                taxType = TaxType.B_VAT_16,
                taxRateBps = 1600,
                taxInclusive = false,
            ),
        )
        assertEquals(18_500L, line.netAmountCents)
        assertEquals(2_960L, line.taxAmountCents)
        assertEquals(21_460L, line.grossAmountCents)
    }

    @Test
    fun `exempt zero-rated non-VAT and 8 percent VAT calculate correctly`() {
        val summary = TaxCalculator.calculateInvoice(
            inputs = listOf(
                TaxLineInput(1, "i-exempt", 10_000L, 1_000L, TaxType.A_EXEMPT, 0, true),
                TaxLineInput(2, "i-zero", 10_000L, 1_000L, TaxType.C_ZERO_RATED, 0, true),
                TaxLineInput(3, "i-nonvat", 10_000L, 1_000L, TaxType.D_NON_VAT, 0, false),
                TaxLineInput(4, "i-vat8", 10_800L, 1_000L, TaxType.E_VAT_8, 800, true),
            ),
            roundingMode = TaxRoundingMode.PER_LINE_HALF_UP,
        )
        assertEquals(0L, summary.lines[0].taxAmountCents)
        assertEquals(0L, summary.lines[1].taxAmountCents)
        assertEquals(0L, summary.lines[2].taxAmountCents)
        assertEquals(800L, summary.lines[3].taxAmountCents)
        assertEquals(10_000L, summary.lines[3].netAmountCents)
        assertEquals(800L, summary.totalTaxCents)
        assertEquals(40_800L, summary.totalGrossCents)
    }

    @Test
    fun `per-line vs per-invoice rounding mismatch allocates largest remainder deterministically`() {
        // 3 lines each net = 10 cents at 16% VAT exclusive:
        // Exact tax per line = 10 * 1600 / 10000 = 1.6 cents.
        // PER_LINE_HALF_UP: each rounds 1.6 -> 2 cents => total tax = 6 cents.
        // PER_INVOICE_HALF_UP: invoice exact tax = 30 * 1600 / 10000 = 4.8 -> 5 cents!
        // Largest-remainder allocates floor=1 to each (sum 3), plus +1 to lines 1 and 2 (tie-break lineNumber ASC):
        // lineTaxes = [2, 2, 1], sum = 5 == totalTaxCents.
        val inputs = listOf(
            TaxLineInput(1, "i1", 10L, 1_000L, TaxType.B_VAT_16, 1600, false),
            TaxLineInput(2, "i2", 10L, 1_000L, TaxType.B_VAT_16, 1600, false),
            TaxLineInput(3, "i3", 10L, 1_000L, TaxType.B_VAT_16, 1600, false),
        )

        val perLine = TaxCalculator.calculateInvoice(inputs, TaxRoundingMode.PER_LINE_HALF_UP)
        assertEquals(6L, perLine.totalTaxCents)
        assertEquals(listOf(2L, 2L, 2L), perLine.lines.map { it.taxAmountCents })

        val perInvoice = TaxCalculator.calculateInvoice(inputs, TaxRoundingMode.PER_INVOICE_HALF_UP)
        assertEquals(5L, perInvoice.totalTaxCents)
        assertEquals(listOf(2L, 2L, 1L), perInvoice.lines.map { it.taxAmountCents })
        assertEquals(30L, perInvoice.subtotalNetCents)
        assertEquals(35L, perInvoice.totalGrossCents)
        assertTrue(perInvoice.lines.all { it.netAmountCents + it.taxAmountCents == it.grossAmountCents })
    }

    @Test
    fun `per-invoice inclusive largest-remainder preserves shelf gross and matches total tax`() {
        // 4 tax-inclusive 16% lines with different remainders:
        // 100 cents -> 13.793... (floor 13, rem .793)
        // 200 cents -> 27.586... (floor 27, rem .586)
        // 300 cents -> 41.379... (floor 41, rem .379)
        // 400 cents -> 55.172... (floor 55, rem .172)
        // Total gross = 1000 cents -> invoice exact tax = 1000 * 1600 / 11600 = 137.931... -> 138 cents.
        // Sum of floors = 13 + 27 + 41 + 55 = 136 -> delta = 2 cents.
        // Top 2 remainders are line 1 (.793) and line 2 (.586) -> [14, 28, 41, 55] -> sum = 138!
        val inputs = listOf(
            TaxLineInput(4, "i4", 400L, 1_000L, TaxType.B_VAT_16, 1600, true),
            TaxLineInput(2, "i2", 200L, 1_000L, TaxType.B_VAT_16, 1600, true),
            TaxLineInput(3, "i3", 300L, 1_000L, TaxType.B_VAT_16, 1600, true),
            TaxLineInput(1, "i1", 100L, 1_000L, TaxType.B_VAT_16, 1600, true),
        )
        val result = TaxCalculator.calculateInvoice(inputs, TaxRoundingMode.PER_INVOICE_HALF_UP)

        assertEquals(138L, result.totalTaxCents)
        assertEquals(1000L, result.totalGrossCents)
        assertEquals(862L, result.subtotalNetCents)
        assertEquals(listOf(14L, 28L, 41L, 55L), result.lines.map { it.taxAmountCents })
        assertEquals(listOf(100L, 200L, 300L, 400L), result.lines.map { it.grossAmountCents })
    }
}
