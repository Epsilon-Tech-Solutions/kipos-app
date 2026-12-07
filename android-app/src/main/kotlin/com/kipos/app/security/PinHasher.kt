package com.kipos.app.security

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import kotlin.math.min

data class PinHashResult(
    val hashBase64: String,
    val saltBase64: String,
)

/**
 * PBKDF2-HMAC-SHA256 PIN hasher (120,000 iterations, 16-byte random salt, constant-time compare).
 */
object PinHasher {
    const val ALGORITHM = "PBKDF2WithHmacSHA256"
    const val ITERATIONS = 120_000
    const val SALT_BYTES = 16
    const val KEY_LENGTH_BITS = 256

    private val base64Encoder = Base64.getEncoder()
    private val base64Decoder = Base64.getDecoder()

    fun generateSalt(random: SecureRandom = SecureRandom()): ByteArray {
        val salt = ByteArray(SALT_BYTES)
        random.nextBytes(salt)
        return salt
    }

    fun hashPin(pin: String, salt: ByteArray = generateSalt()): PinHashResult {
        require(pin.isNotBlank()) { "PIN must not be blank" }
        require(salt.size == SALT_BYTES) { "Salt must be $SALT_BYTES bytes, got ${salt.size}" }

        val derived = deriveKey(pin.toCharArray(), salt)
        return PinHashResult(
            hashBase64 = base64Encoder.encodeToString(derived),
            saltBase64 = base64Encoder.encodeToString(salt),
        )
    }

    fun verifyPin(pin: String, expectedHashBase64: String, saltBase64: String): Boolean {
        if (pin.isBlank() || expectedHashBase64.isBlank() || saltBase64.isBlank()) {
            return false
        }
        return try {
            val salt = base64Decoder.decode(saltBase64)
            val expectedHash = base64Decoder.decode(expectedHashBase64)
            if (salt.size != SALT_BYTES || expectedHash.isEmpty()) {
                return false
            }
            val actualHash = deriveKey(pin.toCharArray(), salt)
            MessageDigest.isEqual(actualHash, expectedHash)
        } catch (_: IllegalArgumentException) {
            false
        }
    }

    private fun deriveKey(pinChars: CharArray, salt: ByteArray): ByteArray {
        val spec = PBEKeySpec(pinChars, salt, ITERATIONS, KEY_LENGTH_BITS)
        return try {
            val factory = SecretKeyFactory.getInstance(ALGORITHM)
            factory.generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
            pinChars.fill('\u0000')
        }
    }
}

data class PinLockoutState(
    val subjectId: String,
    val failedAttempts: Int,
    val lockedUntilMs: Long?,
    val isLockedOut: Boolean,
    val remainingLockoutMs: Long,
)

/**
 * Progressive PIN lockout tracker enforcing temporary cooldowns after [maxAttemptsBeforeLockout]
 * consecutive failed login attempts (default 5 attempts -> 30s, doubling per subsequent failure
 * up to [maxLockoutMs]).
 */
class PinLockoutTracker(
    val maxAttemptsBeforeLockout: Int = DEFAULT_MAX_ATTEMPTS,
    val baseLockoutMs: Long = DEFAULT_BASE_LOCKOUT_MS,
    val maxLockoutMs: Long = DEFAULT_MAX_LOCKOUT_MS,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    init {
        require(maxAttemptsBeforeLockout > 0) { "maxAttemptsBeforeLockout must be > 0" }
        require(baseLockoutMs > 0L) { "baseLockoutMs must be > 0" }
        require(maxLockoutMs >= baseLockoutMs) { "maxLockoutMs must be >= baseLockoutMs" }
    }

    private data class Entry(
        val failedAttempts: Int = 0,
        val lockedUntilMs: Long? = null,
    )

    private val entries = ConcurrentHashMap<String, Entry>()

    fun recordFailure(subjectId: String, nowMs: Long = clockMs()): PinLockoutState {
        val updated = entries.compute(subjectId) { _, prev ->
            val nextAttempts = (prev?.failedAttempts ?: 0) + 1
            if (nextAttempts >= maxAttemptsBeforeLockout) {
                val exponent = min(nextAttempts - maxAttemptsBeforeLockout, 10)
                val multiplier = 1L shl exponent
                val duration = min(baseLockoutMs * multiplier, maxLockoutMs)
                Entry(failedAttempts = nextAttempts, lockedUntilMs = nowMs + duration)
            } else {
                Entry(failedAttempts = nextAttempts, lockedUntilMs = null)
            }
        }!!
        return toState(subjectId, updated, nowMs)
    }

    fun recordSuccess(subjectId: String) {
        entries.remove(subjectId)
    }

    fun getState(subjectId: String, nowMs: Long = clockMs()): PinLockoutState {
        val entry = entries[subjectId] ?: return PinLockoutState(
            subjectId = subjectId,
            failedAttempts = 0,
            lockedUntilMs = null,
            isLockedOut = false,
            remainingLockoutMs = 0L,
        )
        return toState(subjectId, entry, nowMs)
    }

    fun isLockedOut(subjectId: String, nowMs: Long = clockMs()): Boolean =
        getState(subjectId, nowMs).isLockedOut

    fun remainingLockoutMs(subjectId: String, nowMs: Long = clockMs()): Long =
        getState(subjectId, nowMs).remainingLockoutMs

    private fun toState(subjectId: String, entry: Entry, nowMs: Long): PinLockoutState {
        val lockedUntil = entry.lockedUntilMs
        val remaining = if (lockedUntil != null && lockedUntil > nowMs) {
            lockedUntil - nowMs
        } else {
            0L
        }
        return PinLockoutState(
            subjectId = subjectId,
            failedAttempts = entry.failedAttempts,
            lockedUntilMs = lockedUntil,
            isLockedOut = remaining > 0L,
            remainingLockoutMs = remaining,
        )
    }

    companion object {
        const val DEFAULT_MAX_ATTEMPTS = 5
        const val DEFAULT_BASE_LOCKOUT_MS = 30_000L
        const val DEFAULT_MAX_LOCKOUT_MS = 15 * 60_000L
    }
}
