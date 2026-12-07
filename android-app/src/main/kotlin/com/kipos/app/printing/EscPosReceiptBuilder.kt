package com.kipos.app.printing

import com.kipos.shared.model.FiscalResultRecord
import com.kipos.shared.model.MoneyAndQuantity
import com.kipos.shared.model.PaymentMethod
import com.kipos.shared.model.PaymentVerificationStatus
import com.kipos.shared.model.ReceiptType
import com.kipos.shared.model.SaleAggregate
import com.kipos.shared.model.SaleType
import com.kipos.shared.time.KraDateFormatter
import java.io.ByteArrayOutputStream
import java.time.format.DateTimeFormatter

enum class PrinterPaperWidth(val columns: Int) {
    MM_58(32),
    MM_80(48),
}

data class ReceiptPrintInput(
    val businessName: String,
    val branchName: String,
    val kraPin: String,
    val cashierName: String,
    val deviceSerial: String,
    val saleAggregate: SaleAggregate,
    val fiscalResult: FiscalResultRecord? = null,
    val isReprint: Boolean = false,
)

data class ReceiptOutput(
    val escPosBytes: ByteArray,
    val plainText: String,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ReceiptOutput) return false
        return escPosBytes.contentEquals(other.escPosBytes) && plainText == other.plainText
    }

    override fun hashCode(): Int = 31 * escPosBytes.contentHashCode() + plainText.hashCode()
}

/**
 * Builds ESC/POS byte commands and plain-text preview for 58mm/80mm thermal printers.
 *
 * Fiscal & copy compliance rules:
 * - If `fiscalResult == null` (or non-fiscal Training/Proforma), prints
 *   `"PROVISIONAL RECEIPT — PENDING KRA eTIMS SYNC"` (for N/C sales) and NEVER emits a fake
 *   QR code, CU serial, internal data, or fiscal signature.
 * - If `isReprint == true` OR `saleTypeCode == SaleType.COPY`, prints `"*** COPY RECEIPT ***"`
 *   at BOTH top and bottom.
 * - `SaleType.TRAINING` prints `"TRAINING RECEIPT"` banner; `SaleType.PROFORMA` prints
 *   `"PROFORMA INVOICE"` banner.
 */
class EscPosReceiptBuilder(
    private val paperWidth: PrinterPaperWidth = PrinterPaperWidth.MM_58,
) {
    private val cols = paperWidth.columns
    private val divider = "-".repeat(cols)
    private val doubleDivider = "=".repeat(cols)

    fun build(input: ReceiptPrintInput): ReceiptOutput {
        val out = ByteArrayOutputStream()
        val text = StringBuilder()

        val sale = input.saleAggregate.sale
        val isCopy = input.isReprint || sale.saleTypeCode == SaleType.COPY
        val isTraining = sale.saleTypeCode == SaleType.TRAINING
        val isProforma = sale.saleTypeCode == SaleType.PROFORMA
        val fiscal = if (!isTraining && !isProforma) input.fiscalResult else null

        fun appendLine(line: String, align: Align = Align.LEFT, bold: Boolean = false) {
            out.write(align.cmd)
            out.write(if (bold) BOLD_ON else BOLD_OFF)
            val truncated = if (line.length > cols && align == Align.CENTER) line.take(cols) else line
            out.write(truncated.toByteArray(Charsets.UTF_8))
            out.write(LF)
            out.write(BOLD_OFF)
            out.write(Align.LEFT.cmd)

            val plainLine = when (align) {
                Align.CENTER -> centerText(line, cols)
                Align.RIGHT -> line.padStart(cols)
                Align.LEFT -> line
            }
            text.append(plainLine).append('\n')
        }

        // Initialize printer
        out.write(INIT_PRINTER)

        // Top Copy Banner
        if (isCopy) {
            appendLine(COPY_BANNER, Align.CENTER, bold = true)
        }

        // Training / Proforma / Provisional Banner
        if (isTraining) {
            appendLine(TRAINING_BANNER, Align.CENTER, bold = true)
            appendLine("NOT A FISCAL TAX INVOICE", Align.CENTER, bold = false)
        } else if (isProforma) {
            appendLine(PROFORMA_BANNER, Align.CENTER, bold = true)
            appendLine("NOT A FISCAL TAX INVOICE", Align.CENTER, bold = false)
        } else if (fiscal == null) {
            appendLine(PROVISIONAL_BANNER, Align.CENTER, bold = true)
        }

        // Merchant Header
        appendLine(input.businessName.uppercase(), Align.CENTER, bold = true)
        appendLine(input.branchName, Align.CENTER)
        appendLine("PIN: ${input.kraPin}", Align.CENTER)
        appendLine(divider)

        // Receipt metadata
        val docTitle = when (sale.receiptTypeCode) {
            ReceiptType.SALE -> "TAX INVOICE / RECEIPT"
            ReceiptType.REFUND -> "CREDIT NOTE / REFUND"
        }
        appendLine(docTitle, Align.CENTER, bold = true)
        appendLine(formatKeyValue("Seq:", "#${sale.receiptSequence} (${sale.kraCombinedReceiptCode()})"))

        val eatTimestamp = runCatching {
            KraDateFormatter.parseUtcIso(sale.deviceTimestamp)
                .atZone(KraDateFormatter.NAIROBI_ZONE)
                .format(EAT_DISPLAY_FORMAT)
        }.getOrElse { sale.deviceTimestamp }
        appendLine(formatKeyValue("Date (EAT):", eatTimestamp))
        appendLine(formatKeyValue("Cashier:", input.cashierName))
        appendLine(formatKeyValue("Device:", input.deviceSerial))

        val origSaleId = sale.originalSaleId
        if (sale.receiptTypeCode == ReceiptType.REFUND && !origSaleId.isNullOrBlank()) {
            appendLine(formatKeyValue("Orig Sale:", origSaleId.take(16)))
        }
        sale.customerName?.takeIf { it.isNotBlank() }?.let { custName ->
            appendLine(formatKeyValue("Customer:", custName))
        }
        sale.customerPin?.takeIf { it.isNotBlank() }?.let { custPin ->
            appendLine(formatKeyValue("Cust PIN:", custPin))
        }
        appendLine(divider)

        // Items
        appendLine("ITEM                QTY    TOTAL", bold = true)
        for (item in input.saleAggregate.items.sortedBy { it.lineNumber }) {
            appendLine(item.itemNameSnapshot)
            val qtyStr = "${MoneyAndQuantity.formatMilliUnits(item.quantityMilli)}${item.quantityUnitCodeSnapshot}"
            val priceStr = "@${MoneyAndQuantity.formatKes(item.unitPriceCents)}"
            val grossStr = "${MoneyAndQuantity.formatKes(item.grossAmountCents)} ${item.taxTypeCode.code}"
            appendLine(formatKeyValue("  $qtyStr $priceStr", grossStr))
        }
        appendLine(divider)

        // Tax breakdown
        val taxByType = input.saleAggregate.items.groupBy { it.taxTypeCode }
        for ((taxType, lines) in taxByType.entries.sortedBy { it.key.code }) {
            val netSum = lines.sumOf { it.netAmountCents }
            val taxSum = lines.sumOf { it.taxAmountCents }
            appendLine(
                formatKeyValue(
                    "Tax ${taxType.code} (${taxType.defaultRateBps / 100}%):",
                    "Net ${MoneyAndQuantity.formatKes(netSum)} Tax ${MoneyAndQuantity.formatKes(taxSum)}",
                ),
            )
        }
        appendLine(divider)

        // Totals
        appendLine(formatKeyValue("SUBTOTAL NET:", "KES ${MoneyAndQuantity.formatKes(sale.subtotalNetCents)}"))
        appendLine(formatKeyValue("TOTAL TAX:", "KES ${MoneyAndQuantity.formatKes(sale.totalTaxCents)}"))
        appendLine(
            formatKeyValue("TOTAL:", "KES ${MoneyAndQuantity.formatKes(sale.totalGrossCents)}"),
            bold = true,
        )
        appendLine(doubleDivider)

        // Payments
        appendLine("PAYMENTS", bold = true)
        for (payment in input.saleAggregate.payments) {
            val label = when (payment.method) {
                PaymentMethod.CASH -> "CASH"
                PaymentMethod.CREDIT -> "CREDIT"
                PaymentMethod.MPESA -> {
                    val ref = payment.mpesaReference?.let { " ($it)" } ?: ""
                    val pendingTag = if (payment.verificationStatus == PaymentVerificationStatus.PENDING_STK ||
                        payment.verificationStatus == PaymentVerificationStatus.UNVERIFIED_OFFLINE
                    ) {
                        " [UNVERIFIED]"
                    } else {
                        ""
                    }
                    "MPESA$ref$pendingTag"
                }
            }
            appendLine(formatKeyValue(label, "KES ${MoneyAndQuantity.formatKes(payment.amountCents)}"))
        }
        sale.cashTenderedCents?.let { tendered ->
            appendLine(formatKeyValue("TENDERED:", "KES ${MoneyAndQuantity.formatKes(tendered)}"))
        }
        sale.changeCents?.let { change ->
            appendLine(formatKeyValue("CHANGE:", "KES ${MoneyAndQuantity.formatKes(change)}"))
        }
        appendLine(divider)

        // Fiscal eTIMS Block (ONLY when fiscalResult != null for N/C sales)
        if (fiscal != null) {
            appendLine("KRA eTIMS FISCAL DETAILS", Align.CENTER, bold = true)
            fiscal.etimsCuSerial?.let { appendLine(formatKeyValue("CU Serial:", it)) }
            fiscal.etimsRcptNo?.let { appendLine(formatKeyValue("eTIMS Rcpt No:", it.toString())) }
            fiscal.etimsInvcNo?.let { appendLine(formatKeyValue("eTIMS Invc No:", it.toString())) }
            fiscal.etimsIntrlData?.let { appendLine("Internal Data: $it") }
            fiscal.etimsReceiptSign?.let { appendLine("Signature: $it") }
            fiscal.etimsQrCodeUrl?.takeIf { it.isNotBlank() }?.let { qrUrl ->
                appendLine("QR: $qrUrl")
                out.write(Align.CENTER.cmd)
                out.write(buildEscPosQrCommands(qrUrl))
                out.write(LF)
                out.write(Align.LEFT.cmd)
            }
            appendLine(divider)
        } else if (!isTraining && !isProforma) {
            appendLine(PROVISIONAL_BANNER, Align.CENTER, bold = true)
            appendLine("Fiscal receipt & QR issued after sync.", Align.CENTER)
            appendLine(divider)
        }

        appendLine("Thank you for shopping with us!", Align.CENTER)

        // Bottom Copy Banner
        if (isCopy) {
            appendLine(COPY_BANNER, Align.CENTER, bold = true)
        }

        // Feed & Cut
        out.write(FEED_AND_CUT)

        return ReceiptOutput(
            escPosBytes = out.toByteArray(),
            plainText = text.toString().trimEnd(),
        )
    }

    private fun formatKeyValue(left: String, right: String): String {
        val totalLen = left.length + right.length
        return if (totalLen + 1 <= cols) {
            left + " ".repeat(cols - totalLen) + right
        } else {
            "$left $right"
        }
    }

    private fun centerText(text: String, width: Int): String {
        if (text.length >= width) return text
        val leftPad = (width - text.length) / 2
        return " ".repeat(leftPad) + text
    }

    private enum class Align(val cmd: ByteArray) {
        LEFT(byteArrayOf(0x1B, 0x61, 0x00)),
        CENTER(byteArrayOf(0x1B, 0x61, 0x01)),
        RIGHT(byteArrayOf(0x1B, 0x61, 0x02)),
    }

    companion object {
        const val PROVISIONAL_BANNER = "PROVISIONAL RECEIPT — PENDING KRA eTIMS SYNC"
        const val COPY_BANNER = "*** COPY RECEIPT ***"
        const val TRAINING_BANNER = "TRAINING RECEIPT"
        const val PROFORMA_BANNER = "PROFORMA INVOICE"

        private val EAT_DISPLAY_FORMAT: DateTimeFormatter =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")

        private val INIT_PRINTER = byteArrayOf(0x1B, 0x40) // ESC @
        private val BOLD_ON = byteArrayOf(0x1B, 0x45, 0x01) // ESC E 1
        private val BOLD_OFF = byteArrayOf(0x1B, 0x45, 0x00) // ESC E 0
        private val LF = byteArrayOf(0x0A)
        private val FEED_AND_CUT = byteArrayOf(0x1B, 0x64, 0x03, 0x1D, 0x56, 0x42, 0x00)

        /**
         * Generates standard ESC/POS `GS ( k` QR Code commands (Model 2, size 6, EC level M).
         */
        fun buildEscPosQrCommands(payload: String): ByteArray {
            val data = payload.toByteArray(Charsets.UTF_8)
            val storeLen = data.size + 3
            val pL = (storeLen and 0xFF).toByte()
            val pH = ((storeLen shr 8) and 0xFF).toByte()

            val out = ByteArrayOutputStream()
            // 1. Select QR model 2
            out.write(byteArrayOf(0x1D, 0x28, 0x6B, 0x04, 0x00, 0x31, 0x41, 0x32, 0x00))
            // 2. Module size = 6
            out.write(byteArrayOf(0x1D, 0x28, 0x6B, 0x03, 0x00, 0x31, 0x43, 0x06))
            // 3. Error correction level M (49)
            out.write(byteArrayOf(0x1D, 0x28, 0x6B, 0x03, 0x00, 0x31, 0x45, 0x31))
            // 4. Store QR data
            out.write(byteArrayOf(0x1D, 0x28, 0x6B, pL, pH, 0x31, 0x50, 0x30))
            out.write(data)
            // 5. Print QR symbol
            out.write(byteArrayOf(0x1D, 0x28, 0x6B, 0x03, 0x00, 0x31, 0x51, 0x30))
            return out.toByteArray()
        }
    }
}
