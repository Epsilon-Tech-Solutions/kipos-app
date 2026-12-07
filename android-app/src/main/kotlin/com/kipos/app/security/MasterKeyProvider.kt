package com.kipos.app.security

import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.security.keystore.StrongBoxUnavailableException
import android.util.Base64
import com.kipos.shared.hash.HmacSigner
import com.kipos.shared.hash.JvmHmacSigner
import java.security.KeyStore
import java.security.ProviderException
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.Mac
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Provides the 32-byte AES-256 database passphrase used to open SQLCipher.
 * Production uses [KeystoreKeyManager]; JVM unit tests use [InMemoryMasterKeyProvider].
 */
interface MasterKeyProvider {
    fun getOrCreateDatabasePassphrase(): ByteArray
}

/**
 * Android Keystore manager providing:
 * 1. [MasterKeyProvider]: wraps/unwraps a random 32-byte SQLCipher passphrase using an
 *    AES-256-GCM Android Keystore key (StrongBox on API 28+ when available, automatic TEE fallback).
 * 2. [HmacSigner]: signs canonical sale payloads using a non-exportable Android Keystore
 *    `HmacSHA256` key (`KeyProperties.PURPOSE_SIGN`).
 */
class KeystoreKeyManager(
    context: Context,
    prefsName: String = DEFAULT_PREFS_NAME,
    private val dbKeyAlias: String = DEFAULT_DB_KEY_ALIAS,
    private val hmacKeyAlias: String = DEFAULT_HMAC_KEY_ALIAS,
) : MasterKeyProvider, HmacSigner {

    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
    private val lock = Any()
    private val secureRandom = SecureRandom()

    @Volatile
    var usedStrongBoxForDbKey: Boolean = false
        private set

    @Volatile
    var usedStrongBoxForHmacKey: Boolean = false
        private set

    override fun getOrCreateDatabasePassphrase(): ByteArray = synchronized(lock) {
        val wrappingKey = getOrCreateAesWrappingKey()
        val encodedCiphertext = prefs.getString(PREF_ENCRYPTED_PASSPHRASE, null)
        val encodedIv = prefs.getString(PREF_PASSPHRASE_IV, null)

        if (encodedCiphertext != null && encodedIv != null) {
            val ciphertext = Base64.decode(encodedCiphertext, Base64.NO_WRAP)
            val iv = Base64.decode(encodedIv, Base64.NO_WRAP)
            val cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, wrappingKey, GCMParameterSpec(GCM_TAG_LENGTH_BITS, iv))
            return@synchronized cipher.doFinal(ciphertext)
        }

        val passphrase = ByteArray(DB_PASSPHRASE_BYTES)
        secureRandom.nextBytes(passphrase)

        val cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, wrappingKey)
        val ciphertext = cipher.doFinal(passphrase)
        val iv = cipher.iv

        val saved = prefs.edit()
            .putString(PREF_ENCRYPTED_PASSPHRASE, Base64.encodeToString(ciphertext, Base64.NO_WRAP))
            .putString(PREF_PASSPHRASE_IV, Base64.encodeToString(iv, Base64.NO_WRAP))
            .commit()
        check(saved) { "Failed to persist wrapped database passphrase to SharedPreferences" }

        return@synchronized passphrase
    }

    override fun signHex(payload: ByteArray): String = synchronized(lock) {
        val hmacKey = getOrCreateHmacKey()
        val mac = Mac.getInstance(KeyProperties.KEY_ALGORITHM_HMAC_SHA256)
        mac.init(hmacKey)
        val digest = mac.doFinal(payload)
        return@synchronized digest.joinToString(separator = "") { byte ->
            ((byte.toInt() and 0xFF) + 0x100).toString(16).substring(1)
        }
    }

    private fun getOrCreateAesWrappingKey(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (keyStore.getKey(dbKeyAlias, null) as? SecretKey)?.let { return it }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            try {
                val strongBoxKey = generateAesKey(useStrongBox = true)
                usedStrongBoxForDbKey = true
                return strongBoxKey
            } catch (e: Throwable) {
                if (!isStrongBoxFallbackError(e)) throw e
            }
        }

        usedStrongBoxForDbKey = false
        return generateAesKey(useStrongBox = false)
    }

    private fun generateAesKey(useStrongBox: Boolean): SecretKey {
        val keyGenerator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        val builder = KeyGenParameterSpec.Builder(
            dbKeyAlias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setRandomizedEncryptionRequired(true)

        if (useStrongBox && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            builder.setIsStrongBoxBacked(true)
        }

        keyGenerator.init(builder.build())
        return keyGenerator.generateKey()
    }

    private fun getOrCreateHmacKey(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (keyStore.getKey(hmacKeyAlias, null) as? SecretKey)?.let { return it }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            try {
                val strongBoxKey = generateHmacKey(useStrongBox = true)
                usedStrongBoxForHmacKey = true
                return strongBoxKey
            } catch (e: Throwable) {
                if (!isStrongBoxFallbackError(e)) throw e
            }
        }

        usedStrongBoxForHmacKey = false
        return generateHmacKey(useStrongBox = false)
    }

    private fun generateHmacKey(useStrongBox: Boolean): SecretKey {
        val keyGenerator = KeyGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_HMAC_SHA256,
            ANDROID_KEYSTORE,
        )
        val builder = KeyGenParameterSpec.Builder(
            hmacKeyAlias,
            KeyProperties.PURPOSE_SIGN,
        )
            .setDigests(KeyProperties.DIGEST_SHA256)

        if (useStrongBox && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            builder.setIsStrongBoxBacked(true)
        }

        keyGenerator.init(builder.build())
        return keyGenerator.generateKey()
    }

    private fun isStrongBoxFallbackError(t: Throwable): Boolean {
        var current: Throwable? = t
        while (current != null) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && current is StrongBoxUnavailableException) {
                return true
            }
            if (current is ProviderException) {
                return true
            }
            current = current.cause
        }
        return false
    }

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val AES_GCM_TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_TAG_LENGTH_BITS = 128
        private const val DB_PASSPHRASE_BYTES = 32

        const val DEFAULT_PREFS_NAME = "kipos_keystore_wrapped_secrets"
        const val DEFAULT_DB_KEY_ALIAS = "kipos_db_wrapping_key_v1"
        const val DEFAULT_HMAC_KEY_ALIAS = "kipos_chain_hmac_key_v1"

        private const val PREF_ENCRYPTED_PASSPHRASE = "encrypted_db_passphrase"
        private const val PREF_PASSPHRASE_IV = "encrypted_db_passphrase_iv"
    }
}

/**
 * JVM/unit-test seam for [MasterKeyProvider].
 */
class InMemoryMasterKeyProvider(
    passphrase: ByteArray = DEFAULT_TEST_PASSPHRASE,
) : MasterKeyProvider {
    private val passphraseCopy = passphrase.copyOf()

    override fun getOrCreateDatabasePassphrase(): ByteArray = passphraseCopy.copyOf()

    companion object {
        val DEFAULT_TEST_PASSPHRASE: ByteArray =
            "kipos-test-db-passphrase-32bytes".toByteArray(Charsets.UTF_8)
    }
}

/**
 * JVM/unit-test seam for [HmacSigner], delegating to [JvmHmacSigner].
 */
class InMemoryHmacSigner(
    secretKeyBytes: ByteArray = DEFAULT_TEST_KEY,
) : HmacSigner {
    private val delegate = JvmHmacSigner(secretKeyBytes)

    override fun signHex(payload: ByteArray): String = delegate.signHex(payload)

    companion object {
        val DEFAULT_TEST_KEY: ByteArray =
            "kipos-test-hmac-secret-key-256bit".toByteArray(Charsets.UTF_8)
    }
}
