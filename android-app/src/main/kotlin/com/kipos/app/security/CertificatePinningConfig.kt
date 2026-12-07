package com.kipos.app.security

import okhttp3.CertificatePinner
import java.net.URI

/**
 * Configures TLS certificate pinning exclusively for the Kipos backend host.
 *
 * Security policy (README §5 & SPEC §1):
 * - Pin ONLY Kipos backend TLS certificates with at least a primary + backup pin.
 * - NEVER pin KRA endpoints (`*.kra.go.ke`, `kra.go.ke`), because KRA rotates certificates
 *   independently and pinning KRA would brick fiscal sync across devices.
 */
object CertificatePinningConfig {

    private val SHA256_PIN_REGEX = Regex("^sha256/[A-Za-z0-9+/=]{43,44}$")

    fun isKraHost(hostOrUrl: String): Boolean {
        val host = extractHost(hostOrUrl) ?: return false
        return host == "kra.go.ke" || host.endsWith(".kra.go.ke")
    }

    fun extractHost(hostOrUrl: String): String? {
        val trimmed = hostOrUrl.trim()
        if (trimmed.isEmpty()) return null

        val candidate = if (trimmed.contains("://")) {
            try {
                URI(trimmed).host
            } catch (_: Exception) {
                null
            }
        } else {
            trimmed.substringBefore('/').substringBefore(':')
        }

        return candidate
            ?.trim()
            ?.trimEnd('.')
            ?.lowercase()
            ?.ifEmpty { null }
    }

    fun validateHostForPinning(backendHostOrUrl: String): String {
        val host = extractHost(backendHostOrUrl)
            ?: throw IllegalArgumentException("Invalid backend host or URL: '$backendHostOrUrl'")
        require(!isKraHost(host)) {
            "Refusing to pin KRA endpoint '$host': KRA certificates must never be pinned"
        }
        return host
    }

    fun buildCertificatePinner(
        backendHostOrUrl: String,
        pins: List<String>,
        requireBackupPin: Boolean = true,
    ): CertificatePinner {
        val host = validateHostForPinning(backendHostOrUrl)
        val distinctPins = pins.map { it.trim() }.filter { it.isNotEmpty() }.distinct()

        require(distinctPins.isNotEmpty()) {
            "At least one TLS certificate pin is required for backend host '$host'"
        }
        if (requireBackupPin) {
            require(distinctPins.size >= 2) {
                "At least two distinct certificate pins (primary + backup) are required for '$host'"
            }
        }
        for (pin in distinctPins) {
            require(SHA256_PIN_REGEX.matches(pin)) {
                "Invalid sha256 certificate pin format: '$pin'"
            }
        }

        return CertificatePinner.Builder()
            .add(host, *distinctPins.toTypedArray())
            .build()
    }

    fun assertPinnerExcludesKraHosts(pinner: CertificatePinner) {
        for (pin in pinner.pins) {
            val pattern = pin.pattern.removePrefix("*.")
            require(!isKraHost(pattern)) {
                "CertificatePinner contains forbidden KRA host pattern: '${pin.pattern}'"
            }
        }
    }
}
