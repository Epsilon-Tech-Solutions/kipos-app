package com.kipos.shared.tax

import com.kipos.shared.model.TaxRoundingMode
import com.kipos.shared.model.TaxType
import java.math.BigInteger

data class TaxLineInput(
    val lineNumber: Int,
    val itemId: String,
    val unitPriceCents: Long,
    val quantityMilli: Long,
    val taxType: TaxType,
    val taxRateBps: Int,
    val taxInclusive: Boolean,
) {
    init {
        require(lineNumber > 0) { "lineNumber must be > 0" }
        require(unitPriceCents >= 0L) { "unitPriceCents must be >= 0" }
        require(quantityMilli > 0L) { "quantityMilli must be > 0" }
        require(taxRateBps >= 0) { "taxRateBps must be >= 0" }
    }
}

data class CalculatedTaxLine(
    val lineNumber: Int,
    val itemId: String,
    val taxType: TaxType,
    val taxRateBps: Int,
    val taxInclusive: Boolean,
    val netAmountCents: Long,
    val taxAmountCents: Long,
    val grossAmountCents: Long,
) {
    init {
        require(netAmountCents + taxAmountCents == grossAmountCents) {
            "Line $lineNumber invariant violated: $netAmountCents + $taxAmountCents != $grossAmountCents"
        }
    }
}

data class InvoiceTaxSummary(
    val roundingMode: TaxRoundingMode,
    val lines: List<CalculatedTaxLine>,
    val subtotalNetCents: Long,
    val totalTaxCents: Long,
    val totalGrossCents: Long,
) {
    init {
        require(totalTaxCents == lines.sumOf { it.taxAmountCents }) {
            "totalTaxCents must equal SUM(line.taxAmountCents)"
        }
        require(subtotalNetCents + totalTaxCents == totalGrossCents) {
            "subtotalNetCents + totalTaxCents must equal totalGrossCents"
        }
    }
}

/**
 * Pure integer-cent KRA eTIMS tax calculator supporting:
 * - [TaxRoundingMode.PER_LINE_HALF_UP]: Each line rounds tax independently using HALF_UP.
 * - [TaxRoundingMode.PER_INVOICE_HALF_UP]: Computes invoice-level tax per tax-type bucket
 *   using HALF_UP and allocates cents deterministically via largest-remainder (tie-broken by
 *   `lineNumber ASC`) so `totalTaxCents == SUM(line.taxAmountCents)` always holds.
 */
object TaxCalculator {
    private const val BPS_DENOMINATOR = 10_000L
    private const val MILLI_DENOMINATOR = 1_000L

    fun calculateInvoice(
        inputs: List<TaxLineInput>,
        roundingMode: TaxRoundingMode = TaxRoundingMode.PER_LINE_HALF_UP,
    ): InvoiceTaxSummary {
        require(inputs.isNotEmpty()) { "Cannot calculate tax for empty line list" }
        require(inputs.map { it.lineNumber }.distinct().size == inputs.size) {
            "Duplicate lineNumber in TaxLineInput list"
        }

        val sortedInputs = inputs.sortedBy { it.lineNumber }
        val intermediates = sortedInputs.map { computeLineIntermediate(it) }

        val calculatedLines = when (roundingMode) {
            TaxRoundingMode.PER_LINE_HALF_UP -> intermediates.map { it.toPerLineResult() }
            TaxRoundingMode.PER_INVOICE_HALF_UP -> allocatePerInvoice(intermediates)
        }

        val subtotalNet = calculatedLines.sumOf { it.netAmountCents }
        val totalTax = calculatedLines.sumOf { it.taxAmountCents }
        val totalGross = calculatedLines.sumOf { it.grossAmountCents }

        return InvoiceTaxSummary(
            roundingMode = roundingMode,
            lines = calculatedLines,
            subtotalNetCents = subtotalNet,
            totalTaxCents = totalTax,
            totalGrossCents = totalGross,
        )
    }

    fun calculateSingleLine(input: TaxLineInput): CalculatedTaxLine =
        computeLineIntermediate(input).toPerLineResult()

    internal fun roundHalfUp(numerator: BigInteger, denominator: BigInteger): Long {
        require(denominator > BigInteger.ZERO) { "denominator must be > 0" }
        require(numerator >= BigInteger.ZERO) { "numerator must be >= 0" }
        val (quotient, remainder) = numerator.divideAndRemainder(denominator)
        val rounded = if (remainder.shiftLeft(1) >= denominator) {
            quotient.add(BigInteger.ONE)
        } else {
            quotient
        }
        return rounded.longValueExact()
    }

    private data class LineIntermediate(
        val input: TaxLineInput,
        val baseAmountCents: Long,
        val taxNumerator: BigInteger,
        val taxDenominator: BigInteger,
    ) {
        fun toPerLineResult(): CalculatedTaxLine {
            val taxCents = if (input.taxRateBps == 0) {
                0L
            } else {
                roundHalfUp(taxNumerator, taxDenominator)
            }
            return buildResult(taxCents)
        }

        fun floorTaxCents(): Long =
            if (input.taxRateBps == 0) 0L else taxNumerator.divide(taxDenominator).longValueExact()

        fun remainderNumerator(): BigInteger =
            if (input.taxRateBps == 0) BigInteger.ZERO else taxNumerator.remainder(taxDenominator)

        fun buildResult(taxCents: Long): CalculatedTaxLine {
            val (net, gross) = if (input.taxInclusive) {
                (baseAmountCents - taxCents) to baseAmountCents
            } else {
                baseAmountCents to (baseAmountCents + taxCents)
            }
            return CalculatedTaxLine(
                lineNumber = input.lineNumber,
                itemId = input.itemId,
                taxType = input.taxType,
                taxRateBps = input.taxRateBps,
                taxInclusive = input.taxInclusive,
                netAmountCents = net,
                taxAmountCents = taxCents,
                grossAmountCents = gross,
            )
        }
    }

    private fun computeLineIntermediate(input: TaxLineInput): LineIntermediate {
        val rawLine = BigInteger.valueOf(input.unitPriceCents)
            .multiply(BigInteger.valueOf(input.quantityMilli))
        val baseAmountCents = roundHalfUp(rawLine, BigInteger.valueOf(MILLI_DENOMINATOR))

        val rate = BigInteger.valueOf(input.taxRateBps.toLong())
        val baseBig = BigInteger.valueOf(baseAmountCents)
        val (taxNum, taxDen) = if (input.taxInclusive) {
            baseBig.multiply(rate) to BigInteger.valueOf(BPS_DENOMINATOR + input.taxRateBps.toLong())
        } else {
            baseBig.multiply(rate) to BigInteger.valueOf(BPS_DENOMINATOR)
        }
        return LineIntermediate(
            input = input,
            baseAmountCents = baseAmountCents,
            taxNumerator = taxNum,
            taxDenominator = taxDen,
        )
    }

    private fun allocatePerInvoice(intermediates: List<LineIntermediate>): List<CalculatedTaxLine> {
        val resultsByLine = mutableMapOf<Int, CalculatedTaxLine>()

        val groupedByTaxBucket = intermediates.groupBy { it.input.taxType to it.input.taxRateBps }
        for ((bucketKey, bucketLines) in groupedByTaxBucket) {
            val rateBps = bucketKey.second
            if (rateBps == 0) {
                for (line in bucketLines) {
                    resultsByLine[line.input.lineNumber] = line.buildResult(0L)
                }
                continue
            }

            // Sum exact rational taxes: sum(num_i / den_i) using exact common denominator
            var totalNum = BigInteger.ZERO
            var commonDen = BigInteger.ONE
            for (line in bucketLines) {
                val den = line.taxDenominator
                if (commonDen == den) {
                    totalNum = totalNum.add(line.taxNumerator)
                } else {
                    totalNum = totalNum.multiply(den).add(line.taxNumerator.multiply(commonDen))
                    commonDen = commonDen.multiply(den)
                }
            }

            val targetBucketTaxCents = roundHalfUp(totalNum, commonDen)
            val floorTaxes = bucketLines.associate { it.input.lineNumber to it.floorTaxCents() }
            val floorSum = floorTaxes.values.sum()
            val extraCentsNeeded = (targetBucketTaxCents - floorSum).toInt()
            require(extraCentsNeeded >= 0 && extraCentsNeeded <= bucketLines.size) {
                "Unexpected largest-remainder delta=$extraCentsNeeded for ${bucketLines.size} lines"
            }

            // Sort by exact fractional remainder descending (rem_a / den_a > rem_b / den_b <=> rem_a * den_b > rem_b * den_a),
            // tie-broken by lineNumber ASC.
            val rankedLines = bucketLines.sortedWith { a, b ->
                val left = a.remainderNumerator().multiply(b.taxDenominator)
                val right = b.remainderNumerator().multiply(a.taxDenominator)
                val cmp = right.compareTo(left) // descending remainder
                if (cmp != 0) cmp else a.input.lineNumber.compareTo(b.input.lineNumber)
            }

            val bonusLines = rankedLines.take(extraCentsNeeded).map { it.input.lineNumber }.toSet()
            for (line in bucketLines) {
                val baseFloor = floorTaxes.getValue(line.input.lineNumber)
                val finalTax = baseFloor + if (line.input.lineNumber in bonusLines) 1L else 0L
                resultsByLine[line.input.lineNumber] = line.buildResult(finalTax)
            }
        }

        return intermediates.map { resultsByLine.getValue(it.input.lineNumber) }
    }
}
