package com.kipos.app

import android.Manifest
import android.annotation.SuppressLint
import android.os.Bundle
import android.view.KeyEvent
import android.widget.EditText
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.CompositionLocalProvider
import com.kipos.app.scanner.HardwareScannerHandler
import com.kipos.app.ui.components.LocalManualInputFocusRegistry
import com.kipos.app.ui.components.ManualInputFocusRegistry
import com.kipos.app.ui.navigation.KiposAppRoot
import com.kipos.app.ui.theme.KiposTheme
import kotlinx.coroutines.flow.MutableSharedFlow

class MainActivity : ComponentActivity() {

    private val manualInputFocusRegistry = ManualInputFocusRegistry()
    private val hidBarcodeFlow = MutableSharedFlow<String>(extraBufferCapacity = 16)

    private val hardwareScannerHandler = HardwareScannerHandler(
        onBarcodeScanned = { normalized ->
            hidBarcodeFlow.tryEmit(normalized.canonicalValue)
        },
    )

    private var pendingPermissionGrantedCallback: (() -> Unit)? = null

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { results ->
        val allGranted = results.values.isNotEmpty() && results.values.all { it }
        val callback = pendingPermissionGrantedCallback
        pendingPermissionGrantedCallback = null
        if (allGranted) {
            callback?.invoke()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val appContainer = (application as KiposApplication).appContainer

        setContent {
            KiposTheme {
                CompositionLocalProvider(
                    LocalManualInputFocusRegistry provides manualInputFocusRegistry,
                ) {
                    KiposAppRoot(
                        container = appContainer,
                        hidBarcodeFlow = hidBarcodeFlow,
                        onRequestCameraPermission = { onGranted ->
                            requestRuntimePermissions(listOf(Manifest.permission.CAMERA), onGranted)
                        },
                        onRequestBluetoothPermissions = { permissions, onGranted ->
                            requestRuntimePermissions(permissions, onGranted)
                        },
                    )
                }
            }
        }
    }

    @SuppressLint("RestrictedApi")
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val manualFocused = manualInputFocusRegistry.isManualTextInputFocused ||
            (currentFocus is EditText)
        if (hardwareScannerHandler.onKeyEvent(event, manualTextInputFocused = manualFocused)) {
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    private fun requestRuntimePermissions(
        permissions: List<String>,
        onGranted: () -> Unit,
    ) {
        if (permissions.isEmpty()) {
            onGranted()
            return
        }
        pendingPermissionGrantedCallback = onGranted
        permissionLauncher.launch(permissions.toTypedArray())
    }
}
