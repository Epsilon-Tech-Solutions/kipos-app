package com.kipos.app.scanner

import androidx.annotation.OptIn
import androidx.camera.core.ExperimentalGetImage
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import com.google.mlkit.vision.barcode.BarcodeScanner
import com.google.mlkit.vision.barcode.BarcodeScannerOptions
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.common.InputImage
import com.kipos.shared.barcode.BarcodeFormat
import com.kipos.shared.barcode.BarcodeFrameStabilizer
import com.kipos.shared.barcode.NormalizedBarcode

enum class CameraScanFormat(
    val mlKitFormat: Int,
    val sharedFormat: BarcodeFormat,
) {
    EAN_13(Barcode.FORMAT_EAN_13, BarcodeFormat.EAN_13),
    EAN_8(Barcode.FORMAT_EAN_8, BarcodeFormat.EAN_8),
    UPC_A(Barcode.FORMAT_UPC_A, BarcodeFormat.UPC_A),
    UPC_E(Barcode.FORMAT_UPC_E, BarcodeFormat.OTHER),
    CODE_128(Barcode.FORMAT_CODE_128, BarcodeFormat.CODE_128),
    QR_CODE(Barcode.FORMAT_QR_CODE, BarcodeFormat.QR_CODE),
    ;

    companion object {
        val DEFAULT_RETAIL_FORMATS: Set<CameraScanFormat> = setOf(
            EAN_13,
            EAN_8,
            UPC_A,
            UPC_E,
            CODE_128,
            QR_CODE,
        )

        fun fromMlKitFormat(mlKitFormat: Int): CameraScanFormat? =
            entries.firstOrNull { it.mlKitFormat == mlKitFormat }
    }
}

data class DetectedCameraBarcode(
    val rawValue: String,
    val mlKitFormat: Int,
)

/**
 * CameraX [ImageAnalysis.Analyzer] backed by ML Kit [BarcodeScanning] restricted to
 * merchant-configured retail formats, feeding [BarcodeFrameStabilizer] (2–3 consecutive
 * identical frames) and [com.kipos.shared.barcode.BarcodeNormalizer].
 */
class CameraBarcodeAnalyzer(
    allowedFormats: Set<CameraScanFormat> = CameraScanFormat.DEFAULT_RETAIL_FORMATS,
    requiredConsecutiveFrames: Int = 2,
    cooldownMs: Long = 1_500L,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    scannerFactory: ((BarcodeScannerOptions) -> BarcodeScanner)? = null,
    private val onBarcodeConfirmed: (NormalizedBarcode) -> Unit,
) : ImageAnalysis.Analyzer {

    val configuredFormats: Set<CameraScanFormat> = allowedFormats.ifEmpty {
        CameraScanFormat.DEFAULT_RETAIL_FORMATS
    }

    private val stabilizer = BarcodeFrameStabilizer(
        requiredConsecutiveFrames = requiredConsecutiveFrames,
        cooldownMs = cooldownMs,
    )

    private val scannerOptions: BarcodeScannerOptions = buildScannerOptions(configuredFormats)

    private val scanner: BarcodeScanner by lazy {
        scannerFactory?.invoke(scannerOptions) ?: BarcodeScanning.getClient(scannerOptions)
    }

    @Volatile
    private var closed: Boolean = false

    @OptIn(ExperimentalGetImage::class)
    override fun analyze(imageProxy: ImageProxy) {
        if (closed) {
            imageProxy.close()
            return
        }
        val mediaImage = imageProxy.image
        if (mediaImage == null) {
            imageProxy.close()
            return
        }

        val inputImage = InputImage.fromMediaImage(mediaImage, imageProxy.imageInfo.rotationDegrees)
        scanner.process(inputImage)
            .addOnSuccessListener { barcodes ->
                if (!closed && barcodes.isNotEmpty()) {
                    val detections = barcodes.mapNotNull { barcode ->
                        val raw = barcode.rawValue ?: return@mapNotNull null
                        DetectedCameraBarcode(rawValue = raw, mlKitFormat = barcode.format)
                    }
                    processDetectedBarcodes(detections, clockMs())
                }
            }
            .addOnCompleteListener {
                imageProxy.close()
            }
    }

    /**
     * Evaluates ML Kit barcode detections against [configuredFormats] and [BarcodeFrameStabilizer].
     * Returns the confirmed [NormalizedBarcode] if stabilized, or null if more frames are needed.
     */
    fun processDetectedBarcodes(
        detections: List<DetectedCameraBarcode>,
        timestampMs: Long = clockMs(),
    ): NormalizedBarcode? {
        val matching = detections.firstOrNull { detection ->
            val mapped = CameraScanFormat.fromMlKitFormat(detection.mlKitFormat)
            mapped != null && mapped in configuredFormats && detection.rawValue.isNotBlank()
        } ?: return null

        val mappedFormat = CameraScanFormat.fromMlKitFormat(matching.mlKitFormat)!!.sharedFormat
        val confirmed = stabilizer.onFrame(
            rawBarcode = matching.rawValue,
            hintedFormat = mappedFormat,
            timestampMs = timestampMs,
        )
        if (confirmed != null) {
            onBarcodeConfirmed(confirmed)
        }
        return confirmed
    }

    fun resetStabilizer() {
        stabilizer.reset()
    }

    fun close() {
        closed = true
        runCatching { scanner.close() }
    }

    companion object {
        fun buildScannerOptions(formats: Set<CameraScanFormat>): BarcodeScannerOptions {
            val effective = formats.ifEmpty { CameraScanFormat.DEFAULT_RETAIL_FORMATS }.toList()
            val first = effective.first().mlKitFormat
            val rest = effective.drop(1).map { it.mlKitFormat }.toIntArray()
            return BarcodeScannerOptions.Builder()
                .setBarcodeFormats(first, *rest)
                .build()
        }
    }
}
