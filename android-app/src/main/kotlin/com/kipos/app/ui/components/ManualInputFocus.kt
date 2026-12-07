package com.kipos.app.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.focus.onFocusChanged
import java.util.Collections
import java.util.UUID

/**
 * Tracks whether any Compose text input currently holds focus so [com.kipos.app.MainActivity]
 * passes `manualTextInputFocused = true` into [com.kipos.app.scanner.HardwareScannerHandler]
 * and never swallows normal soft/manual typing inside text fields.
 */
@Stable
class ManualInputFocusRegistry {
    private val activeKeys = Collections.synchronizedSet(mutableSetOf<String>())

    val isManualTextInputFocused: Boolean
        get() = activeKeys.isNotEmpty()

    fun setFocused(key: String, focused: Boolean) {
        if (focused) {
            activeKeys.add(key)
        } else {
            activeKeys.remove(key)
        }
    }

    fun clearAll() {
        activeKeys.clear()
    }
}

val LocalManualInputFocusRegistry = staticCompositionLocalOf { ManualInputFocusRegistry() }

fun Modifier.trackManualInputFocus(): Modifier = composed {
    val registry = LocalManualInputFocusRegistry.current
    val token = remember { UUID.randomUUID().toString() }

    DisposableEffect(registry, token) {
        onDispose {
            registry.setFocused(token, false)
        }
    }

    onFocusChanged { state ->
        registry.setFocused(token, state.isFocused)
    }
}
