package com.kipos.app.printing

import android.content.Intent
import android.os.Build
import androidx.test.core.app.ApplicationProvider
import com.kipos.shared.hash.HmacChainVerifier
import com.kipos.shared.model.FiscalMode
import com.kipos.shared.model.FiscalResultRecord
import com.kipos.shared.model.PaymentMethod
import com.kipos.shared.model.PaymentRecord
import com.kipos.shared.model.PaymentVerificationStatus
import com.kipos.shared.model.ReceiptType
import com.kipos.shared.model.SaleAggregate
import com.kipos.shared.model.SaleItemRecord
import com.kipos.shared.model.SaleRecord
import com.kipos.shared.model.SaleType
import com.kipos.shared.model.TaxType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class EscPosReceiptBuilderAndSharerTest {

    private fun sampleAggregate(
        saleType: SaleType = SaleType.NORMAL,
        receiptType: ReceiptType = ReceiptType.SALE,
        originalSaleId: String? = null,
    ): SaleAggregate {
        val saleId = "sale-001"
        val sale = SaleRecord(
            saleId = saleId,
            deviceId = "dev-001",
            cashierId = "user-001",
            receiptSequence = 42L,
            saleTypeCode = saleType,
            receiptTypeCode = receiptType,
            originalSaleId = originalSaleId,
            customerPin = "A001234567B",
            customerName = "Wanjiku Traders",
            subtotalNetCents = 27190L,
            totalTaxCents = 3310L,
            totalGrossCents = 30500L,
            cashTenderedCents = 15000L,
            changeCents = 4500L,
            deviceTimestamp = "2026-05-10T10:15:30Z",
            createdAt = "2026-05-10T10:15:30Z",
            prevHash = HmacChainVerifier.GENESIS_HASH,
            entryHash = "a".repeat(64),
        )
        val items = listOf(
            SaleItemRecord(
                saleItemId = "si-1",
                saleId = saleId,
                lineNumber = 1,
                itemId = "item-1",
                itemNameSnapshot = "Sugar Loose",
                kraItemCodeSnapshot = "KE1NTXU0001",
                quantityUnitCodeSnapshot = "KG",
                quantityMilli = 1500L, // 1.5 kg
                unitPriceCents = 16000L,
                taxTypeCode = TaxType.B_VAT_16,
                taxRateBps = 1600,
                netAmountCents = 20690L,
                taxAmountCents = 3310L,
                grossAmountCents = 24000L,
            ),
            SaleItemRecord(
                saleItemId = "si-2",
                saleId = saleId,
                lineNumber = 2,
                itemId = "item-2",
                itemNameSnapshot = "Fresh Milk 500ml",
                kraItemCodeSnapshot = "KE1NTXU0002",
                quantityUnitCodeSnapshot = "U",
                quantityMilli = 1000L,
                unitPriceCents = 6500L,
                taxTypeCode = TaxType.A_EXEMPT,
                taxRateBps = 0,
                netAmountCents = 6500L,
                taxAmountCents = 0L,
                grossAmountCents = 6500L,
            ),
        )
        val payments = listOf(
            PaymentRecord(
                paymentId = "pay-1",
                saleId = saleId,
                method = PaymentMethod.CASH,
                amountCents = 10500L,
                verificationStatus = PaymentVerificationStatus.NOT_APPLICABLE,
                createdAt = "2026-05-10T10:15:30Z",
            ),
            PaymentRecord(
                paymentId = "pay-2",
                saleId = saleId,
                method = PaymentMethod.MPESA,
                amountCents = 20000L,
                mpesaReference = "QAB123XYZ9",
                verificationStatus = PaymentVerificationStatus.UNVERIFIED_OFFLINE,
                createdAt = "2026-05-10T10:15:30Z",
            ),
        )
        return SaleAggregate(sale, items, payments)
    }

    @Test
    fun `provisional receipt shows pending sync banner and omits fake QR or CU serial`() {
        val builder = EscPosReceiptBuilder(PrinterPaperWidth.MM_58)
        val output = builder.build(
            ReceiptPrintInput(
                businessName = "Mama Mboga Kiosk",
                branchName = "Gikomba Branch",
                kraPin = "P051234567A",
                cashierName = "Amina",
                deviceSerial = "POS-001",
                saleAggregate = sampleAggregate(),
                fiscalResult = null,
                isReprint = false,
            ),
        )

        assertTrue(output.plainText.contains(EscPosReceiptBuilder.PROVISIONAL_BANNER))
        assertFalse(output.plainText.contains("CU Serial:"))
        assertFalse(output.plainText.contains("eTIMS Rcpt No:"))
        assertFalse(output.plainText.contains("QR:"))
        // ESC/POS QR command prefix GS ( k (0x1D 0x28 0x6B) must be absent
        assertFalse(containsSequence(output.escPosBytes, byteArrayOf(0x1D, 0x28, 0x6B)))

        // Milli-unit quantity & split payments formatted
        assertTrue(output.plainText.contains("1.5KG"))
        assertTrue(output.plainText.contains("CASH"))
        assertTrue(output.plainText.contains("MPESA (QAB123XYZ9) [UNVERIFIED]"))
        assertTrue(output.plainText.contains("45.00")) // change
    }

    @Test
    fun `copy receipt and reprint place COPY RECEIPT banner at top and bottom`() {
        val builder = EscPosReceiptBuilder(PrinterPaperWidth.MM_80)
        val reprintOutput = builder.build(
            ReceiptPrintInput(
                businessName = "Mama Mboga Kiosk",
                branchName = "Main",
                kraPin = "P051234567A",
                cashierName = "Amina",
                deviceSerial = "POS-001",
                saleAggregate = sampleAggregate(SaleType.NORMAL),
                fiscalResult = null,
                isReprint = true,
            ),
        )

        val lines = reprintOutput.plainText.lines()
        assertTrue(lines.first().contains(EscPosReceiptBuilder.COPY_BANNER))
        assertTrue(lines.last().contains(EscPosReceiptBuilder.COPY_BANNER))

        val copySaleOutput = builder.build(
            ReceiptPrintInput(
                businessName = "Mama Mboga Kiosk",
                branchName = "Main",
                kraPin = "P051234567A",
                cashierName = "Amina",
                deviceSerial = "POS-001",
                saleAggregate = sampleAggregate(SaleType.COPY),
                fiscalResult = null,
                isReprint = false,
            ),
        )
        val copyLines = copySaleOutput.plainText.lines()
        assertTrue(copyLines.first().contains(EscPosReceiptBuilder.COPY_BANNER))
        assertTrue(copyLines.last().contains(EscPosReceiptBuilder.COPY_BANNER))
    }

    @Test
    fun `fiscalized receipt outputs eTIMS CU serial, receipt no, signature, and ESC POS QR bytes`() {
        val builder = EscPosReceiptBuilder(PrinterPaperWidth.MM_58)
        val fiscal = FiscalResultRecord(
            saleId = "sale-001",
            etimsRcptNo = 5001L,
            etimsInvcNo = 99L,
            etimsCuSerial = "KRA-CU-9901",
            etimsIntrlData = "INTRL-DATA-XYZ",
            etimsReceiptSign = "SIGN-ABCD-1234",
            etimsQrCodeUrl = "https://etims.kra.go.ke/common/link/etims/receipt/verify?id=99",
            fiscalMode = FiscalMode.VSCU,
            receivedAt = "2026-05-10T10:16:00Z",
        )
        val output = builder.build(
            ReceiptPrintInput(
                businessName = "Mama Mboga Kiosk",
                branchName = "Main",
                kraPin = "P051234567A",
                cashierName = "Amina",
                deviceSerial = "POS-001",
                saleAggregate = sampleAggregate(),
                fiscalResult = fiscal,
            ),
        )

        assertFalse(output.plainText.contains(EscPosReceiptBuilder.PROVISIONAL_BANNER))
        assertTrue(output.plainText.contains("KRA-CU-9901"))
        assertTrue(output.plainText.contains("5001"))
        assertTrue(output.plainText.contains("INTRL-DATA-XYZ"))
        assertTrue(output.plainText.contains("SIGN-ABCD-1234"))
        val expectedQrUrl = requireNotNull(fiscal.etimsQrCodeUrl)
        assertTrue(output.plainText.contains(expectedQrUrl))
        assertTrue(containsSequence(output.escPosBytes, byteArrayOf(0x1D, 0x28, 0x6B)))
    }

    @Test
    fun `training and proforma receipts enforce banners and never emit fiscal QR`() {
        val builder = EscPosReceiptBuilder(PrinterPaperWidth.MM_58)
        val fiscal = FiscalResultRecord(
            saleId = "sale-001",
            etimsRcptNo = 1L,
            etimsInvcNo = 1L,
            etimsCuSerial = "SHOULD-NOT-PRINT",
            etimsQrCodeUrl = "https://should-not-print",
            fiscalMode = FiscalMode.SIMULATOR,
            receivedAt = "2026-05-10T10:16:00Z",
        )

        val training = builder.build(
            ReceiptPrintInput("Shop", "Main", "P051234567A", "Amina", "POS-1", sampleAggregate(SaleType.TRAINING), fiscal),
        )
        assertTrue(training.plainText.contains(EscPosReceiptBuilder.TRAINING_BANNER))
        assertFalse(training.plainText.contains("SHOULD-NOT-PRINT"))
        assertFalse(containsSequence(training.escPosBytes, byteArrayOf(0x1D, 0x28, 0x6B)))

        val proforma = builder.build(
            ReceiptPrintInput("Shop", "Main", "P051234567A", "Amina", "POS-1", sampleAggregate(SaleType.PROFORMA), fiscal),
        )
        assertTrue(proforma.plainText.contains(EscPosReceiptBuilder.PROFORMA_BANNER))
        assertFalse(proforma.plainText.contains("SHOULD-NOT-PRINT"))
        assertFalse(containsSequence(proforma.escPosBytes, byteArrayOf(0x1D, 0x28, 0x6B)))
    }

    @Test
    fun `DigitalReceiptSharer formats text, generates QR bitmap, and builds intents`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val sharer = DigitalReceiptSharer()

        val text = sharer.formatShareText(
            ReceiptPrintInput(
                businessName = "Kipos Demo",
                branchName = "Main",
                kraPin = "P051234567A",
                cashierName = "Amina",
                deviceSerial = "POS-1",
                saleAggregate = sampleAggregate(),
                fiscalResult = null,
                isReprint = true,
            ),
        )
        assertTrue(text.contains(EscPosReceiptBuilder.COPY_BANNER))
        assertTrue(text.contains(EscPosReceiptBuilder.PROVISIONAL_BANNER))

        val bitmap = sharer.generateQrBitmap("https://etims.kra.go.ke/qr/99", sizePx = 128)
        assertEquals(128, bitmap.width)
        assertEquals(128, bitmap.height)

        val smsIntent = sharer.buildSmsShareIntent(text, "254712345678")
        assertEquals(Intent.ACTION_SENDTO, smsIntent.action)
        assertEquals(text, smsIntent.getStringExtra("sms_body"))

        val shareIntent = sharer.buildGenericShareIntent(text)
        assertEquals(Intent.ACTION_CHOOSER, shareIntent.action)
    }

    @Test
    fun `BluetoothPrinterManager handles missing runtime permissions without crashing`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val api33Manager = BluetoothPrinterManager(sdkInt = Build.VERSION_CODES.TIRAMISU)
        val result = api33Manager.listPairedPrinters(context)
        assertTrue(result is PrinterDiscoveryResult.MissingPermissions)
        val missing = (result as PrinterDiscoveryResult.MissingPermissions).permissions
        assertTrue(missing.contains(android.Manifest.permission.BLUETOOTH_CONNECT))
    }

    private fun containsSequence(haystack: ByteArray, needle: ByteArray): Boolean {
        if (needle.isEmpty() || haystack.size < needle.size) return false
        for (i in 0..(haystack.size - needle.size)) {
            var match = true
            for (j in needle.indices) {
                if (haystack[i + j] != needle[j]) {
                    match = false
                    break
                }
            }
            if (match) return true
        }
        return false
    }
}
