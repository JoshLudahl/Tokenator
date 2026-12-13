package com.token.tokenator.utilities

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.annotation.VisibleForTesting
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Alias of the original, non-authentication-bound key. It is never deleted so that every vault
 * entry written before biometric unlock existed stays readable.
 */
private const val LEGACY_ALIAS = "tokenator_key"

/**
 * Alias of the authentication-bound key that protects the vault while biometric unlock is enabled.
 */
private const val BIOMETRIC_ALIAS = "tokenator_key_biometric"

private const val ANDROID_KEYSTORE = "AndroidKeyStore"
private const val AES_MODE = "AES/GCM/NoPadding"
private const val KEY_SIZE = 256

/** Marks values encrypted with [LEGACY_ALIAS]. */
private const val V2_PREFIX = "v2:"

/** Marks values encrypted with [BIOMETRIC_ALIAS]. */
private const val V3_PREFIX = "v3:"

/**
 * How long the authentication-bound key remains usable after a successful biometric / device
 * credential authentication. The key is unusable once this window expires and the user has to
 * authenticate again (see [Encryption.isBiometricKeyUnlocked]).
 */
const val BIOMETRIC_AUTH_VALIDITY_SECONDS = 10 * 60

object Encryption {
    @VisibleForTesting
    internal var legacyKeyProvider: () -> SecretKey = { getOrCreateLegacyKey() }

    /** Used for encryption, where creating the key on first use is expected. */
    @VisibleForTesting
    internal var biometricKeyProvider: () -> SecretKey = { getOrCreateBiometricKey() }

    /**
     * Used for decryption. Never creates a key: a missing key must surface as a failed decrypt, not
     * silently generate a fresh key that cannot read the existing vault.
     */
    @VisibleForTesting
    internal var biometricDecryptKeyProvider: () -> SecretKey? = { getExistingSecretKey(BIOMETRIC_ALIAS) }

    private fun keyStore(): KeyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }

    private fun getExistingSecretKey(alias: String): SecretKey? = (keyStore().getEntry(alias, null) as? KeyStore.SecretKeyEntry)?.secretKey

    /**
     * The original vault key. Existing installs already have this key (or created it on first use),
     * so it must be kept around as the read path for all v2 vault entries.
     */
    private fun getOrCreateLegacyKey(): SecretKey {
        getExistingSecretKey(LEGACY_ALIAS)?.let { return it }

        val spec =
            KeyGenParameterSpec
                .Builder(
                    LEGACY_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                ).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(KEY_SIZE)
                .build()

        return KeyGenerator
            .getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
            .apply { init(spec) }
            .generateKey()
    }

    /**
     * The authentication-bound key. It can only be used after a successful biometric or device
     * credential authentication, so the setting in the app really protects the key material.
     */
    private fun getOrCreateBiometricKey(): SecretKey {
        getExistingSecretKey(BIOMETRIC_ALIAS)?.let { return it }

        val spec =
            KeyGenParameterSpec
                .Builder(
                    BIOMETRIC_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                ).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(KEY_SIZE)
                .setUserAuthenticationRequired(true)
                .setUserAuthenticationParameters(
                    BIOMETRIC_AUTH_VALIDITY_SECONDS,
                    KeyProperties.AUTH_BIOMETRIC_STRONG or KeyProperties.AUTH_DEVICE_CREDENTIAL,
                )
                // Never invalidate on new biometric enrollment: this vault has no escrow, so losing
                // the key would mean losing every saved password. The key can also be unlocked with
                // the device credential, which makes enrollment invalidation pointless anyway.
                .setInvalidatedByBiometricEnrollment(false)
                .build()

        return KeyGenerator
            .getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
            .apply { init(spec) }
            .generateKey()
    }

    fun ensureBiometricKey(): SecretKey = getOrCreateBiometricKey()

    fun hasBiometricKey(): Boolean = runCatching { getExistingSecretKey(BIOMETRIC_ALIAS) != null }.getOrDefault(false)

    fun deleteBiometricKey() {
        try {
            keyStore().deleteEntry(BIOMETRIC_ALIAS)
        } catch (e: Exception) {
            // Deleting a key that is already gone is a no-op; never block the mode switch on it.
        }
    }

    /**
     * True when the authentication-bound key exists and can be used right now, i.e. the user has
     * authenticated within [BIOMETRIC_AUTH_VALIDITY_SECONDS]. Returns false when the key is
     * missing or the authentication window has expired.
     */
    fun isBiometricKeyUnlocked(): Boolean =
        runCatching {
            val key = getExistingSecretKey(BIOMETRIC_ALIAS) ?: return@runCatching false
            val cipher = Cipher.getInstance(AES_MODE)
            cipher.init(Cipher.ENCRYPT_MODE, key)
            cipher.doFinal(byteArrayOf(0))
            true
        }.getOrDefault(false)

    /**
     * Encrypts [strToEncrypt] with the authentication-bound key when [useBiometricKey] is true and
     * with the legacy key otherwise. The prefix records which key was used so [decrypt] can route
     * existing vault entries without a database-wide flag.
     *
     * Returns null for empty input or any Keystore failure so callers never store an empty or
     * partially written secret.
     */
    fun encrypt(
        strToEncrypt: String,
        useBiometricKey: Boolean = false,
    ): String? {
        if (strToEncrypt.isEmpty()) return null
        return try {
            val key = if (useBiometricKey) biometricKeyProvider() else legacyKeyProvider()
            val prefix = if (useBiometricKey) V3_PREFIX else V2_PREFIX
            encryptWithKey(strToEncrypt, key, prefix)
        } catch (e: Exception) {
            null
        }
    }

    private fun encryptWithKey(
        strToEncrypt: String,
        secretKey: SecretKey,
        prefix: String,
    ): String? =
        try {
            val cipher = Cipher.getInstance(AES_MODE)
            cipher.init(Cipher.ENCRYPT_MODE, secretKey)

            val iv = cipher.iv
            val encryptedBytes = cipher.doFinal(strToEncrypt.toByteArray(Charsets.UTF_8))

            // Combine IV and Ciphertext: [IV_length (1 byte)][IV bytes][Ciphertext bytes]
            val combined = ByteArray(1 + iv.size + encryptedBytes.size)
            combined[0] = iv.size.toByte()
            System.arraycopy(iv, 0, combined, 1, iv.size)
            System.arraycopy(encryptedBytes, 0, combined, 1 + iv.size, encryptedBytes.size)

            prefix + Base64.encodeToString(combined, Base64.NO_WRAP)
        } catch (e: Exception) {
            null
        }

    /**
     * Decrypts a vault value. The prefix decides which key is used, so values written by older
     * versions (v2) keep working after biometric unlock has been enabled (v3) and vice versa.
     * Returns null when the value cannot be decrypted with the expected key; a v3 value whose
     * auth-bound key is locked or missing fails closed instead of generating a replacement key.
     */
    fun decrypt(strToDecrypt: String): String? {
        if (strToDecrypt.isEmpty()) return ""
        return try {
            if (strToDecrypt.startsWith(V3_PREFIX)) {
                val key = biometricDecryptKeyProvider() ?: return null
                decryptWithKey(strToDecrypt.removePrefix(V3_PREFIX), key)
            } else {
                decryptWithKey(strToDecrypt.removePrefix(V2_PREFIX), legacyKeyProvider())
            }
        } catch (e: Exception) {
            null
        }
    }

    private fun decryptWithKey(
        encryptedBase64: String,
        secretKey: SecretKey,
    ): String? =
        try {
            val combined = Base64.decode(encryptedBase64, Base64.DEFAULT)
            val ivLength = combined[0].toInt()
            if (ivLength <= 0 || ivLength > combined.size - 1) return null
            val iv = ByteArray(ivLength)
            val encryptedBytes = ByteArray(combined.size - 1 - ivLength)

            System.arraycopy(combined, 1, iv, 0, ivLength)
            System.arraycopy(combined, 1 + ivLength, encryptedBytes, 0, encryptedBytes.size)

            val cipher = Cipher.getInstance(AES_MODE)
            val spec = GCMParameterSpec(128, iv)
            cipher.init(Cipher.DECRYPT_MODE, secretKey, spec)

            String(cipher.doFinal(encryptedBytes), Charsets.UTF_8)
        } catch (e: Exception) {
            null
        }

    /**
     * Decrypts [strToEncrypt] with whichever key it was written with and rewrites it for
     * [useBiometricKey]. Used by the one-time vault migration when biometric unlock is toggled.
     * Returns null when the value cannot be read, so callers can abort instead of dropping data.
     */
    fun reEncrypt(
        strToEncrypt: String,
        useBiometricKey: Boolean,
    ): String? {
        if (strToEncrypt.isEmpty()) return ""
        val plainText = decrypt(strToEncrypt) ?: return null
        return encrypt(plainText, useBiometricKey)
    }
}
