package com.kipos.shared.tax

import com.kipos.shared.model.TaxRoundingMode
import com.kipos.shared.model.TaxType
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.math.BigInteger
import kotlin.random.Random

class TaxCalculatorDifferentialStressTest {

    private data class OracleTaxResult(
        val totalNetCents: Long,
        val totalTaxCents: Long,
        val totalGrossCents: Long,
        val lineTaxes: List<Long>,
        val lineNets: List<Long>,
        val lineGrosses: List<Long>,
    )

    /**
     * Independent BigInteger rational arithmetic oracle for both PER_LINE_HALF_UP and PER_INVOICE_HALF_UP.
     */
    private fun oracleCalculate(
        inputs: List<TaxLineInput>,
        mode: TaxRoundingMode,
    ): OracleTaxResult {
        val sorted = inputs.sortedBy { it.lineNumber }
        val lineBases = sorted.map { line ->
            val raw = BigInteger.valueOf(line.unitPriceCents).multiply(BigInteger.valueOf(line.quantityMilli))
            halfUp(raw, BigInteger.valueOf(1_000L))
        }
        val lineNums = sorted.mapIndexed { idx, line ->
            BigInteger.valueOf(lineBases[idx]).multiply(BigInteger.valueOf(line.taxRateBps.toLong()))
        }
        val lineDens = sorted.map { line ->
            if (line.taxInclusive) {
                BigInteger.valueOf(10_000L + line.taxRateBps.toLong())
            } else {
                BigInteger.valueOf(10_000L)
            }
        }

        val finalTaxes = MutableList(sorted.size) { 0L }
        when (mode) {
            TaxRoundingMode.PER_LINE_HALF_UP -> {
                for (i in sorted.indices) {
                    finalTaxes[i] = if (sorted[i].taxRateBps == 0) 0L else halfUp(lineNums[i], lineDens[i])
                }
            }

            TaxRoundingMode.PER_INVOICE_HALF_UP -> {
                val indicesByBucket = sorted.indices.groupBy { sorted[it].taxType to sorted[it].taxRateBps }
                for ((bucketKey, idxs) in indicesByBucket) {
                    if (bucketKey.second == 0) continue

                    // Common denominator via LCM across bucket lines
                    var lcm = BigInteger.ONE
                    for (i in idxs) {
                        val d = lineDens[i]
                        lcm = lcm.multiply(d).divide(lcm.gcd(d))
                    }
                    var totalNum = BigInteger.ZERO
                    for (i in idxs) {
                        val factor = lcm.divide(lineDens[i])
                        totalNum = totalNum.add(lineNums[i].multiply(factor))
                    }
                    val targetBucketTax = halfUp(totalNum, lcm)

                    val floors = idxs.associateWith { i -> lineNums[i].divide(lineDens[i]).longValueExact() }
                    val extra = (targetBucketTax - floors.values.sum()).toInt()

                    val ranked = idxs.sortedWith { a, b ->
                        val remA = lineNums[a].remainder(lineDens[a]).multiply(lineDens[b])
                        val remB = lineNums[b].remainder(lineDens[b]).multiply(lineDens[a])
                        val cmp = remB.compareTo(remA)
                        if (cmp != 0) cmp else sorted[a].lineNumber.compareTo(sorted[b].lineNumber)
                    }
                    val bonus = ranked.take(extra).toSet()
                    for (i in idxs) {
                        finalTaxes[i] = floors.getValue(i) + if (i in bonus) 1L else 0L
                    }
                }
            }
        }

        val finalNets = LongArray(sorted.size)
        val finalGrosses = LongArray(sorted.size)
        for (i in sorted.indices) {
            if (sorted[i].taxInclusive) {
                finalGrosses[i] = lineBases[i]
                finalNets[i] = lineBases[i] - finalTaxes[i]
            } else {
                finalNets[i] = lineBases[i]
                finalGrosses[i] = lineBases[i] + finalTaxes[i]
            }
        }

        return OracleTaxResult(
            totalNetCents = finalNets.sum(),
            totalTaxCents = finalTaxes.sum(),
            totalGrossCents = finalGrosses.sum(),
            lineTaxes = finalTaxes,
            lineNets = finalNets.toList(),
            lineGrosses = finalGrosses.toList(),
        )
    }

    private fun halfUp(num: BigInteger, den: BigInteger): Long {
        val (q, r) = num.divideAndRemainder(den)
        return if (r.shiftLeft(1) >= den) q.add(BigInteger.ONE).longValueExact() else q.longValueExact()
    }

    @Test
    fun `150 randomized and boundary multi-line invoices match rational oracle with zero 1-cent drift`() {
        val rng = Random(20261204L)
        val fractionalMilliWeights = longArrayOf(
            1L,       // 0.001 kg
            125L,     // 0.125 kg
            333L,     // 0.333 kg
            500L,     // 0.500 kg
            999L,     // 0.999 kg
            1_000L,   // 1.000 kg
            1_333L,   // 1.333 kg
            2_667L,   // 2.667 kg
            12_500L,  // 12.500 kg
        )
        val taxOptions = listOf(
            TaxType.A_EXEMPT to 0,
            TaxType.C_ZERO_RATED to 0,
            TaxType.D_NON_VAT to 0,
            TaxType.E_VAT_8 to 800,
            TaxType.B_VAT_16 to 1600,
        )
        val edgePrices = longArrayOf(0L, 1L, 7L, 10L, 33L, 99L, 100L, 155L, 999L, 12_333L, 18_500L, 250_007L)

        // 150 invoices of 10..60 lines each
        repeat(150) { caseIdx ->
            val lineCount = 10 + (caseIdx % 51)
            val lineNumbers = (1..lineCount).shuffled(rng)
            val inputs = lineNumbers.mapIndexed { idx, lineNo ->
                val (taxType, rateBps) = taxOptions[rng.nextInt(taxOptions.size)]
                val price = if (idx % 4 == 0) {
                    edgePrices[rng.nextInt(edgePrices.size)]
                } else {
                    rng.nextLong(1L, 500_000L)
                }
                val qtyMilli = if (idx % 3 == 0) {
                    fractionalMilliWeights[rng.nextInt(fractionalMilliWeights.size)]
                } else {
                    rng.nextLong(1L, 50_000L)
                }
                TaxLineInput(
                    lineNumber = lineNo,
                    itemId = "item-$idx",
                    unitPriceCents = price,
                    quantityMilli = qtyMilli,
                    taxType = taxType,
                    taxRateBps = rateBps,
                    taxInclusive = rng.nextBoolean(),
                )
            }

            for (mode in TaxRoundingMode.entries) {
                val actual = TaxCalculator.calculateInvoice(inputs, mode)
                val expected = oracleCalculate(inputs, mode)

                assertEquals(
                    expected.totalNetCents,
                    actual.subtotalNetCents,
                    "Case $caseIdx ($mode) subtotalNetCents mismatch",
                )
                assertEquals(
                    expected.totalTaxCents,
                    actual.totalTaxCents,
                    "Case $caseIdx ($mode) totalTaxCents mismatch",
                )
                assertEquals(
                    expected.totalGrossCents,
                    actual.totalGrossCents,
                    "Case $caseIdx ($mode) totalGrossCents mismatch",
                )
                assertEquals(
                    actual.totalGrossCents,
                    actual.subtotalNetCents + actual.totalTaxCents,
                    "Case $caseIdx ($mode) net + tax != gross",
                )
                assertEquals(
                    actual.totalTaxCents,
                    actual.lines.sumOf { it.taxAmountCents },
                    "Case $caseIdx ($mode) SUM(line.tax) != totalTax",
                )
                assertEquals(expected.lineTaxes, actual.lines.map { it.taxAmountCents }, "Case $caseIdx ($mode) line taxes")
                assertEquals(expected.lineNets, actual.lines.map { it.netAmountCents }, "Case $caseIdx ($mode) line nets")
                assertEquals(expected.lineGrosses, actual.lines.map { it.grossAmountCents }, "Case $caseIdx ($mode) line grosses")
                assertTrue(actual.lines.all { it.netAmountCents >= 0L && it.taxAmountCents >= 0L && it.grossAmountCents >= 0L })
            }
        }
    }

    @Test
    fun `deterministic large 100-line mixed-inclusive fractional weight invoice allocates zero-drift largest remainder`() {
        val inputs = (1..100).map { idx ->
            val taxType = when (idx % 5) {
                0 -> TaxType.A_EXEMPT
                1 -> TaxType.B_VAT_16
                2 -> TaxType.E_VAT_8
                3 -> TaxType.C_ZERO_RATED
                else -> TaxType.B_VAT_16
            }
            val qtyMilli = when (idx % 4) {
                0 -> 1_333L
                1 -> 125L
                2 -> 1L
                else -> 750L
            }
            TaxLineInput(
                lineNumber = 101 - idx, // intentionally reversed input order
                itemId = "bulk-$idx",
                unitPriceCents = 137L * idx + 19L,
                quantityMilli = qtyMilli,
                taxType = taxType,
                taxRateBps = taxType.defaultRateBps,
                taxInclusive = (idx % 2 == 0),
            )
        }

        val actual = TaxCalculator.calculateInvoice(inputs, TaxRoundingMode.PER_INVOICE_HALF_UP)
        val oracle = oracleCalculate(inputs, TaxRoundingMode.PER_INVOICE_HALF_UP)

        assertEquals((1..100).toList(), actual.lines.map { it.lineNumber })
        assertEquals(oracle.totalNetCents, actual.subtotalNetCents)
        assertEquals(oracle.totalTaxCents, actual.totalTaxCents)
        assertEquals(oracle.totalGrossCents, actual.totalGrossCents)
        assertEquals(actual.subtotalNetCents + actual.totalTaxCents, actual.totalGrossCents)
        assertEquals(actual.totalTaxCents, actual.lines.sumOf { it.taxAmountCents })
        assertEquals(oracle.lineTaxes, actual.lines.map { it.taxAmountCents })
    }
}
