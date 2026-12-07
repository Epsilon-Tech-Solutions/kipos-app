package com.kipos.app.security

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import com.google.android.play.core.integrity.IntegrityManagerFactory
import com.google.android.play.core.integrity.IntegrityTokenRequest
import com.kipos.shared.model.DeviceIntegrityStatus
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.File
import kotlin.coroutines.resume

data class DeviceIntegrityResult(
    val status: DeviceIntegrityStatus,
    val isPlayIntegrityAvailable: Boolean,
    val localTamperSignals: List<String>,
    val integrityToken: String? = null,
    val detail: String? = null,
)

/**
 * Device integrity abstraction combining local root/tamper heuristics with Google Play Integrity API.
 */
interface DeviceIntegrityChecker {
    suspend fun checkIntegrity(nonce: String? = null): DeviceIntegrityResult
}

/**
 * Local heuristic checks for rooted or tampered Android environments.
 */
class LocalTamperDetector(
    private val context: Context? = null,
    private val fileExists: (String) -> Boolean = { path -> File(path).exists() },
    private val buildTagsProvider: () -> String? = { Build.TAGS },
) {
    fun detectSignals(): List<String> {
        val signals = mutableListOf<String>()

        val tags = buildTagsProvider()
        if (tags != null && tags.contains("test-keys", ignoreCase = true)) {
            signals += "BUILD_TEST_KEYS"
        }

        for (path in ROOT_BINARY_PATHS) {
            if (fileExists(path)) {
                signals += "ROOT_BINARY:$path"
            }
        }

        context?.packageManager?.let { pm ->
            for (pkg in ROOT_PACKAGES) {
                if (isPackageInstalled(pm, pkg)) {
                    signals += "ROOT_PACKAGE:$pkg"
                }
            }
        }

        return signals
    }

    @Suppress("DEPRECATION")
    private fun isPackageInstalled(pm: PackageManager, packageName: String): Boolean =
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(0))
            } else {
                pm.getPackageInfo(packageName, 0)
            }
            true
        } catch (_: PackageManager.NameNotFoundException) {
            false
        } catch (_: Throwable) {
            false
        }

    companion object {
        val ROOT_BINARY_PATHS = listOf(
            "/system/bin/su",
            "/system/xbin/su",
            "/sbin/su",
            "/system/sd/xbin/su",
            "/system/bin/failsafe/su",
            "/data/local/xbin/su",
            "/data/local/bin/su",
            "/data/local/su",
            "/su/bin/su",
            "/system/app/Superuser.apk",
        )

        val ROOT_PACKAGES = listOf(
            "com.topjohnwu.magisk",
            "eu.chainfire.supersu",
            "com.noshufou.android.su",
            "com.koushikdutta.superuser",
            "com.thirdparty.superuser",
        )
    }
}

/**
 * Production [DeviceIntegrityChecker] running local tamper heuristics first, then requesting
 * a Play Integrity token when [cloudProjectNumber] is configured and Play Services is present.
 * Degrades cleanly to [DeviceIntegrityStatus.UNAVAILABLE] when Play Services is absent.
 */
class PlayIntegrityDeviceIntegrityChecker(
    context: Context,
    private val cloudProjectNumber: Long? = null,
    private val tamperDetector: LocalTamperDetector = LocalTamperDetector(context.applicationContext),
) : DeviceIntegrityChecker {

    private val appContext = context.applicationContext

    override suspend fun checkIntegrity(nonce: String?): DeviceIntegrityResult {
        val localSignals = tamperDetector.detectSignals()
        if (localSignals.isNotEmpty()) {
            return DeviceIntegrityResult(
                status = DeviceIntegrityStatus.FAILED_OR_ROOTED,
                isPlayIntegrityAvailable = false,
                localTamperSignals = localSignals,
                detail = "Local tamper signals detected: ${localSignals.joinToString()}",
            )
        }

        if (cloudProjectNumber == null || nonce.isNullOrBlank()) {
            return DeviceIntegrityResult(
                status = DeviceIntegrityStatus.UNKNOWN,
                isPlayIntegrityAvailable = false,
                localTamperSignals = emptyList(),
                detail = "Play Integrity token skipped (cloudProjectNumber or nonce missing)",
            )
        }

        return try {
            val integrityManager = IntegrityManagerFactory.create(appContext)
            val request = IntegrityTokenRequest.builder()
                .setCloudProjectNumber(cloudProjectNumber)
                .setNonce(nonce)
                .build()

            val token = suspendCancellableCoroutine<String> { cont ->
                integrityManager.requestIntegrityToken(request)
                    .addOnSuccessListener { response ->
                        if (cont.isActive) {
                            cont.resume(response.token())
                        }
                    }
                    .addOnFailureListener { error ->
                        if (cont.isActive) {
                            cont.resume("")
                        }
                    }
            }

            if (token.isNotBlank()) {
                DeviceIntegrityResult(
                    status = DeviceIntegrityStatus.MEETS_BASIC_INTEGRITY,
                    isPlayIntegrityAvailable = true,
                    localTamperSignals = emptyList(),
                    integrityToken = token,
                    detail = "Play Integrity token acquired for backend attestation",
                )
            } else {
                DeviceIntegrityResult(
                    status = DeviceIntegrityStatus.UNAVAILABLE,
                    isPlayIntegrityAvailable = false,
                    localTamperSignals = emptyList(),
                    detail = "Play Integrity token request returned empty or failed",
                )
            }
        } catch (t: Throwable) {
            DeviceIntegrityResult(
                status = DeviceIntegrityStatus.UNAVAILABLE,
                isPlayIntegrityAvailable = false,
                localTamperSignals = emptyList(),
                detail = "Play Integrity unavailable: ${t.message}",
            )
        }
    }
}

/**
 * Deterministic test double for [DeviceIntegrityChecker].
 */
class FakeDeviceIntegrityChecker(
    var fixedResult: DeviceIntegrityResult = DeviceIntegrityResult(
        status = DeviceIntegrityStatus.MEETS_DEVICE_INTEGRITY,
        isPlayIntegrityAvailable = true,
        localTamperSignals = emptyList(),
    ),
) : DeviceIntegrityChecker {
    override suspend fun checkIntegrity(nonce: String?): DeviceIntegrityResult = fixedResult
}
