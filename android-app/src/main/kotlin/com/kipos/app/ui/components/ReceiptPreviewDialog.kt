package com.kipos.app.ui.components

import android.content.Context
import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Print
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Sms
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.kipos.app.BackendSettingsStore
import com.kipos.app.printing.BluetoothPrinterManager
import com.kipos.app.printing.DigitalReceiptSharer
import com.kipos.app.printing.EscPosReceiptBuilder
import com.kipos.app.printing.PrinterPaperWidth
import com.kipos.app.printing.PrinterPrintResult
import com.kipos.app.printing.ReceiptPrintInput
import com.kipos.app.ui.theme.LocalKiposStatusColors
import com.kipos.shared.model.SaleType
import kotlinx.coroutines.launch

@Composable
fun ReceiptPreviewDialog(
    input: ReceiptPrintInput,
    printerManager: BluetoothPrinterManager,
    digitalReceiptSharer: DigitalReceiptSharer,
    settingsStore: BackendSettingsStore,
    onRequestBluetoothPermissions: (List<String>, () -> Unit) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val statusColors = LocalKiposStatusColors.current

    var isReprintFlag by remember(input) { mutableStateOf(input.isReprint) }
    val effectiveInput = remember(input, isReprintFlag) { input.copy(isReprint = isReprintFlag) }

    val paperWidth = settingsStore.current.paperWidth
    val receiptBuilder = remember(paperWidth) { EscPosReceiptBuilder(paperWidth) }
    val receiptOutput = remember(effectiveInput, receiptBuilder) {
        receiptBuilder.build(effectiveInput)
    }

    val qrUrl = remember(effectiveInput) {
        val sale = effectiveInput.saleAggregate.sale
        val isFiscalAllowed = sale.saleTypeCode != com.kipos.shared.model.SaleType.TRAINING &&
            sale.saleTypeCode != com.kipos.shared.model.SaleType.PROFORMA
        if (isFiscalAllowed) effectiveInput.fiscalResult?.etimsQrCodeUrl?.takeIf { it.isNotBlank() } else null
    }

    val qrBitmap: Bitmap? = remember(qrUrl) {
        qrUrl?.let { url ->
            runCatching { digitalReceiptSharer.generateQrBitmap(url, 320) }.getOrNull()
        }
    }

    var statusMessage by remember { mutableStateOf<String?>(null) }
    var isPrinting by remember { mutableStateOf(false) }

    fun executePrint() {
        val address = settingsStore.current.selectedPrinterAddress
        if (address.isNullOrBlank()) {
            statusMessage = "No Bluetooth printer selected. Pair and select a printer in Onboarding & Settings."
            return
        }
        val missing = printerManager.missingConnectPermissions(context)
        if (missing.isNotEmpty()) {
            onRequestBluetoothPermissions(missing) {
                executePrint()
            }
            return
        }
        isPrinting = true
        statusMessage = "Printing to ${settingsStore.current.selectedPrinterName ?: address}..."
        scope.launch {
            val result = printerManager.printBytes(context, address, receiptOutput.escPosBytes)
            isPrinting = false
            statusMessage = when (result) {
                PrinterPrintResult.Success -> "Printed successfully"
                is PrinterPrintResult.MissingPermissions -> "Missing Bluetooth permissions"
                PrinterPrintResult.BluetoothDisabled -> "Bluetooth is turned off"
                PrinterPrintResult.BluetoothUnsupported -> "Bluetooth is unsupported on this device"
                PrinterPrintResult.DeviceNotFound -> "Printer not found ($address)"
                is PrinterPrintResult.Failure -> "Print failed: ${result.reason}"
            }
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Column {
                Text(
                    text = "Receipt #${effectiveInput.saleAggregate.sale.receiptSequence}",
                    style = MaterialTheme.typography.titleMedium,
                )
                val bannerSubtitle = when (effectiveInput.saleAggregate.sale.saleTypeCode) {
                    SaleType.TRAINING -> EscPosReceiptBuilder.TRAINING_BANNER
                    SaleType.PROFORMA -> EscPosReceiptBuilder.PROFORMA_BANNER
                    else -> if (effectiveInput.fiscalResult == null) {
                        EscPosReceiptBuilder.PROVISIONAL_BANNER
                    } else {
                        null
                    }
                }
                bannerSubtitle?.let { subtitle ->
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.labelMedium,
                        color = statusColors.pendingFg,
                    )
                }
            }
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 460.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Checkbox(
                        checked = isReprintFlag,
                        onCheckedChange = { isReprintFlag = it },
                    )
                    Text(
                        text = "Mark as *** COPY RECEIPT *** (Reprint)",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }

                Surface(
                    shape = RoundedCornerShape(8.dp),
                    tonalElevation = 1.dp,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = receiptOutput.plainText,
                        fontFamily = FontFamily.Monospace,
                        fontSize = if (paperWidth == PrinterPaperWidth.MM_80) 10.sp else 11.sp,
                        lineHeight = 14.sp,
                        modifier = Modifier
                            .background(MaterialTheme.colorScheme.surfaceVariant)
                            .padding(10.dp),
                    )
                }

                if (qrBitmap != null) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = "KRA eTIMS Verification QR",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Image(
                            bitmap = qrBitmap.asImageBitmap(),
                            contentDescription = "eTIMS QR Code",
                            modifier = Modifier.size(160.dp),
                        )
                    }
                }

                statusMessage?.let { msg ->
                    Text(
                        text = msg,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            }
        },
        confirmButton = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Button(
                        onClick = { executePrint() },
                        enabled = !isPrinting,
                        modifier = Modifier.weight(1f),
                    ) {
                        Icon(Icons.Default.Print, contentDescription = null, modifier = Modifier.size(18.dp))
                        Text(if (isReprintFlag) " Reprint" else " Print")
                    }
                    OutlinedButton(
                        onClick = {
                            shareGeneric(context, digitalReceiptSharer, effectiveInput, qrUrl)
                        },
                        modifier = Modifier.weight(1f),
                    ) {
                        Icon(Icons.Default.Share, contentDescription = null, modifier = Modifier.size(18.dp))
                        Text(" Share")
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedButton(
                        onClick = {
                            shareWhatsApp(context, digitalReceiptSharer, effectiveInput, qrUrl)
                        },
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("WhatsApp")
                    }
                    OutlinedButton(
                        onClick = {
                            shareSms(context, digitalReceiptSharer, effectiveInput)
                        },
                        modifier = Modifier.weight(1f),
                    ) {
                        Icon(Icons.Default.Sms, contentDescription = null, modifier = Modifier.size(18.dp))
                        Text(" SMS")
                    }
                    TextButton(onClick = onDismiss) {
                        Text("Done")
                    }
                }
            }
        },
    )
}

private fun shareGeneric(
    context: Context,
    sharer: DigitalReceiptSharer,
    input: ReceiptPrintInput,
    qrUrl: String?,
) {
    val text = sharer.formatShareText(input)
    val qrUri = qrUrl?.let {
        runCatching {
            sharer.createQrImageUri(context, it, "etims_${input.saleAggregate.sale.receiptSequence}")
        }.getOrNull()
    }
    val intent = sharer.buildGenericShareIntent(text = text, qrImageUri = qrUri)
    runCatching { context.startActivity(intent) }
}

private fun shareWhatsApp(
    context: Context,
    sharer: DigitalReceiptSharer,
    input: ReceiptPrintInput,
    qrUrl: String?,
) {
    val text = sharer.formatShareText(input)
    val qrUri = qrUrl?.let {
        runCatching {
            sharer.createQrImageUri(context, it, "etims_${input.saleAggregate.sale.receiptSequence}")
        }.getOrNull()
    }
    val intent = sharer.buildWhatsAppShareIntent(context = context, text = text, qrImageUri = qrUri)
    runCatching { context.startActivity(intent) }
}

private fun shareSms(
    context: Context,
    sharer: DigitalReceiptSharer,
    input: ReceiptPrintInput,
) {
    val text = sharer.formatShareText(input)
    val phone = input.saleAggregate.payments.firstOrNull { !it.mpesaPhone.isNullOrBlank() }?.mpesaPhone
    val intent = sharer.buildSmsShareIntent(text = text, phoneNumber = phone)
    runCatching { context.startActivity(intent) }
}
