package com.kipos.shared.hash

import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

interface HmacSigner {
    fun signHex(payload: ByteArray): String

    fun verifyHex(payload: ByteArray, expectedHex: String): Boolean {
        val computed = signHex(payload).lowercase().toByteArray(Charsets.US_ASCII)
        val expected = expectedHex.lowercase().toByteArray(Charsets.US_ASCII)
        return MessageDigest.isEqual(computed, expected)
    }
}

/**
 * Pure JVM HMAC-SHA256 signer (used by backend and unit tests).
 * Android production uses KeystoreKeyManager implementing [HmacSigner] without exporting the key.
 */
class JvmHmacSigner(secretKeyBytes: ByteArray) : HmacSigner {
    init {
        require(secretKeyBytes.isNotEmpty()) { "HMAC secret key must not be empty" }
    }

    private val keySpec = SecretKeySpec(secretKeyBytes.copyOf(), ALGORITHM)

    override fun signHex(payload: ByteArray): String {
        val mac = Mac.getInstance(ALGORITHM)
        mac.init(keySpec)
        val digest = mac.doFinal(payload)
        return digest.joinToString(separator = "") { byte ->
            ((byte.toInt() and 0xFF) + 0x100).toString(16).substring(1)
        }
    }

    companion object {
        const val ALGORITHM = "HmacSHA256"

        fun fromUtf8Secret(secret: String): JvmHmacSigner =
            JvmHmacSigner(secret.toByteArray(Charsets.UTF_8))
    }
}
