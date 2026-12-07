package com.kipos.app.printing

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.UUID

data class BluetoothPrinterInfo(
    val name: String,
    val address: String,
)

sealed interface PrinterDiscoveryResult {
    data class Success(val printers: List<BluetoothPrinterInfo>) : PrinterDiscoveryResult
    data class MissingPermissions(val permissions: List<String>) : PrinterDiscoveryResult
    data object BluetoothDisabled : PrinterDiscoveryResult
    data object BluetoothUnsupported : PrinterDiscoveryResult
}

sealed interface PrinterPrintResult {
    data object Success : PrinterPrintResult
    data class MissingPermissions(val permissions: List<String>) : PrinterPrintResult
    data object BluetoothDisabled : PrinterPrintResult
    data object BluetoothUnsupported : PrinterPrintResult
    data object DeviceNotFound : PrinterPrintResult
    data class Failure(val reason: String) : PrinterPrintResult
}

/**
 * Manages Bluetooth RFCOMM (SPP `00001101-0000-1000-8000-00805F9B34FB`) printer discovery and
 * ESC/POS byte transmission across Android 12+ (`BLUETOOTH_CONNECT`/`BLUETOOTH_SCAN`) and legacy
 * (`BLUETOOTH`/`BLUETOOTH_ADMIN`) permission models.
 */
class BluetoothPrinterManager(
    private val sdkInt: Int = Build.VERSION.SDK_INT,
) {
    fun requiredConnectPermissions(): List<String> =
        if (sdkInt >= Build.VERSION_CODES.S) {
            listOf(Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            listOf(Manifest.permission.BLUETOOTH)
        }

    fun requiredScanPermissions(): List<String> =
        if (sdkInt >= Build.VERSION_CODES.S) {
            listOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            listOf(Manifest.permission.BLUETOOTH, Manifest.permission.BLUETOOTH_ADMIN)
        }

    fun missingConnectPermissions(context: Context): List<String> =
        requiredConnectPermissions().filter { perm ->
            ContextCompat.checkSelfPermission(context, perm) != PackageManager.PERMISSION_GRANTED
        }

    fun missingScanPermissions(context: Context): List<String> =
        requiredScanPermissions().filter { perm ->
            ContextCompat.checkSelfPermission(context, perm) != PackageManager.PERMISSION_GRANTED
        }

    @SuppressLint("MissingPermission")
    fun listPairedPrinters(context: Context): PrinterDiscoveryResult {
        val missing = missingConnectPermissions(context)
        if (missing.isNotEmpty()) {
            return PrinterDiscoveryResult.MissingPermissions(missing)
        }

        val adapter = resolveAdapter(context) ?: return PrinterDiscoveryResult.BluetoothUnsupported
        if (!adapter.isEnabled) {
            return PrinterDiscoveryResult.BluetoothDisabled
        }

        return try {
            val bonded: Set<BluetoothDevice> = adapter.bondedDevices.orEmpty()
            val printers = bonded.map { device ->
                BluetoothPrinterInfo(
                    name = device.name?.takeIf { it.isNotBlank() } ?: "BT Printer",
                    address = device.address,
                )
            }.sortedBy { it.name.lowercase() }
            PrinterDiscoveryResult.Success(printers)
        } catch (_: SecurityException) {
            PrinterDiscoveryResult.MissingPermissions(requiredConnectPermissions())
        }
    }

    @SuppressLint("MissingPermission")
    suspend fun printBytes(
        context: Context,
        printerAddress: String,
        escPosBytes: ByteArray,
    ): PrinterPrintResult = withContext(Dispatchers.IO) {
        val missing = missingConnectPermissions(context)
        if (missing.isNotEmpty()) {
            return@withContext PrinterPrintResult.MissingPermissions(missing)
        }

        val adapter = resolveAdapter(context)
            ?: return@withContext PrinterPrintResult.BluetoothUnsupported
        if (!adapter.isEnabled) {
            return@withContext PrinterPrintResult.BluetoothDisabled
        }

        val device = try {
            adapter.bondedDevices?.firstOrNull {
                it.address.equals(printerAddress.trim(), ignoreCase = true)
            } ?: runCatching { adapter.getRemoteDevice(printerAddress.trim()) }.getOrNull()
        } catch (_: SecurityException) {
            return@withContext PrinterPrintResult.MissingPermissions(requiredConnectPermissions())
        } ?: return@withContext PrinterPrintResult.DeviceNotFound

        val socket = try {
            device.createRfcommSocketToServiceRecord(SPP_UUID)
        } catch (se: SecurityException) {
            return@withContext PrinterPrintResult.MissingPermissions(requiredConnectPermissions())
        } catch (e: IOException) {
            return@withContext PrinterPrintResult.Failure(e.message ?: "Failed to create RFCOMM socket")
        }

        try {
            if (missingScanPermissions(context).isEmpty()) {
                runCatching { adapter.cancelDiscovery() }
            }
            socket.connect()
            val outputStream = socket.outputStream
            var offset = 0
            while (offset < escPosBytes.size) {
                val len = minOf(WRITE_CHUNK_BYTES, escPosBytes.size - offset)
                outputStream.write(escPosBytes, offset, len)
                offset += len
            }
            outputStream.flush()
            PrinterPrintResult.Success
        } catch (se: SecurityException) {
            PrinterPrintResult.MissingPermissions(requiredConnectPermissions())
        } catch (e: IOException) {
            PrinterPrintResult.Failure(e.message ?: "Bluetooth print failed")
        } finally {
            runCatching { socket.close() }
        }
    }

    private fun resolveAdapter(context: Context): BluetoothAdapter? {
        val manager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        return manager?.adapter
    }

    companion object {
        val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
        private const val WRITE_CHUNK_BYTES = 512
    }
}
