package com.kipos.app.printing

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import androidx.core.content.FileProvider
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import java.io.File
import java.io.FileOutputStream
import java.net.URLEncoder

/**
 * Formats SMS / WhatsApp digital receipts (preserving all provisional/copy/training/proforma banners
 * and omitting fake eTIMS QR URLs when unfiscalized) and builds share Intents + FileProvider QR URIs.
 */
class DigitalReceiptSharer(
    private val receiptBuilder: EscPosReceiptBuilder = EscPosReceiptBuilder(PrinterPaperWidth.MM_58),
) {
    fun formatShareText(input: ReceiptPrintInput): String =
        receiptBuilder.build(input).plainText

    fun generateQrBitmap(content: String, sizePx: Int = DEFAULT_QR_SIZE_PX): Bitmap {
        require(content.isNotBlank()) { "QR content must not be blank" }
        require(sizePx > 0) { "sizePx must be > 0" }
        val matrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, sizePx, sizePx)
        val bitmap = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
        for (x in 0 until sizePx) {
            for (y in 0 until sizePx) {
                bitmap.setPixel(x, y, if (matrix.get(x, y)) Color.BLACK else Color.WHITE)
            }
        }
        return bitmap
    }

    fun createQrImageUri(
        context: Context,
        qrContent: String,
        fileNamePrefix: String = "etims_qr",
        sizePx: Int = DEFAULT_QR_SIZE_PX,
    ): Uri {
        val bitmap = generateQrBitmap(qrContent, sizePx)
        val dir = File(context.cacheDir, RECEIPTS_CACHE_DIR).apply { mkdirs() }
        val safePrefix = fileNamePrefix.replace(Regex("[^A-Za-z0-9_-]"), "_")
        val file = File(dir, "${safePrefix}_${System.currentTimeMillis()}.png")
        FileOutputStream(file).use { stream ->
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream)
        }
        val authority = "${context.packageName}.fileprovider"
        return FileProvider.getUriForFile(context, authority, file)
    }

    fun buildGenericShareIntent(
        text: String,
        qrImageUri: Uri? = null,
        subject: String = "Kipos POS Receipt",
    ): Intent {
        val intent = Intent(Intent.ACTION_SEND).apply {
            putExtra(Intent.EXTRA_SUBJECT, subject)
            putExtra(Intent.EXTRA_TEXT, text)
            if (qrImageUri != null) {
                type = "image/png"
                putExtra(Intent.EXTRA_STREAM, qrImageUri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } else {
                type = "text/plain"
            }
        }
        return Intent.createChooser(intent, "Share Receipt")
    }

    fun buildWhatsAppShareIntent(
        context: Context,
        text: String,
        qrImageUri: Uri? = null,
    ): Intent {
        val whatsappPackage = findInstalledWhatsAppPackage(context.packageManager)
        if (whatsappPackage != null) {
            return Intent(Intent.ACTION_SEND).apply {
                setPackage(whatsappPackage)
                putExtra(Intent.EXTRA_TEXT, text)
                if (qrImageUri != null) {
                    type = "image/png"
                    putExtra(Intent.EXTRA_STREAM, qrImageUri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                } else {
                    type = "text/plain"
                }
            }
        }

        val encodedText = URLEncoder.encode(text, Charsets.UTF_8.name())
        return Intent(Intent.ACTION_VIEW, Uri.parse("https://wa.me/?text=$encodedText"))
    }

    fun buildSmsShareIntent(
        text: String,
        phoneNumber: String? = null,
    ): Intent {
        val target = phoneNumber?.trim()?.takeIf { it.isNotEmpty() }.orEmpty()
        return Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:$target")).apply {
            putExtra("sms_body", text)
        }
    }

    @Suppress("DEPRECATION")
    private fun findInstalledWhatsAppPackage(packageManager: PackageManager): String? {
        for (pkg in WHATSAPP_PACKAGES) {
            val installed = runCatching {
                packageManager.getPackageInfo(pkg, 0)
                true
            }.getOrDefault(false)
            if (installed) return pkg
        }
        return null
    }

    companion object {
        const val DEFAULT_QR_SIZE_PX = 512
        const val RECEIPTS_CACHE_DIR = "receipts"
        private val WHATSAPP_PACKAGES = listOf("com.whatsapp", "com.whatsapp.w4b")
    }
}
