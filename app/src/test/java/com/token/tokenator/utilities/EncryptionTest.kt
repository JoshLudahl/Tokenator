package com.token.tokenator.utilities

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import javax.crypto.KeyGenerator

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class EncryptionTest {
    @Before
    fun setup() {
        val legacyKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val biometricKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        Encryption.legacyKeyProvider = { legacyKey }
        Encryption.biometricKeyProvider = { biometricKey }
        Encryption.biometricDecryptKeyProvider = { biometricKey }
    }

    @Test
    fun testEncryptionDecryptionV2() {
        val originalText = "SensitivePassword123"
        val encryptedText = Encryption.encrypt(originalText)
        assertNotNull("Encryption failed", encryptedText)
        assertTrue("Encrypted text should start with v2:", encryptedText!!.startsWith("v2:"))

        val decryptedText = Encryption.decrypt(encryptedText)
        assertEquals("Decryption result does not match original", originalText, decryptedText)
    }

    @Test
    fun testEncryptionDecryptionV3() {
        val originalText = "SensitivePassword123"
        val encryptedText = Encryption.encrypt(originalText, useBiometricKey = true)
        assertNotNull("Encryption failed", encryptedText)
        assertTrue("Encrypted text should start with v3:", encryptedText!!.startsWith("v3:"))

        assertEquals(originalText, Encryption.decrypt(encryptedText))
    }

    @Test
    fun testExistingV2EntriesStayReadableAfterBiometricModeIsEnabled() {
        val existingV2 = Encryption.encrypt("ExistingPassword123")!!
        val newV3 = Encryption.encrypt("NewPassword456", useBiometricKey = true)!!

        assertEquals("ExistingPassword123", Encryption.decrypt(existingV2))
        assertEquals("NewPassword456", Encryption.decrypt(newV3))
    }

    @Test
    fun testReEncryptMovesValuesBetweenKeys() {
        val v2 = Encryption.encrypt("SensitivePassword123")!!

        val v3 = Encryption.reEncrypt(v2, useBiometricKey = true)!!
        assertTrue(v3.startsWith("v3:"))
        assertEquals("SensitivePassword123", Encryption.decrypt(v3))

        val backToV2 = Encryption.reEncrypt(v3, useBiometricKey = false)!!
        assertTrue(backToV2.startsWith("v2:"))
        assertEquals("SensitivePassword123", Encryption.decrypt(backToV2))
    }

    @Test
    fun testV3CannotBeReadWithAnotherBiometricKey() {
        val encrypted = Encryption.encrypt("SensitivePassword123", useBiometricKey = true)!!
        val replacementKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        Encryption.biometricDecryptKeyProvider = { replacementKey }

        assertNull(Encryption.decrypt(encrypted))
    }

    @Test
    fun testV3FailsClosedWhenTheAuthBoundKeyIsMissing() {
        val encrypted = Encryption.encrypt("SensitivePassword123", useBiometricKey = true)!!
        Encryption.biometricDecryptKeyProvider = { null }

        assertNull(Encryption.decrypt(encrypted))
    }

    @Test
    fun testV2NeverUsesTheBiometricKey() {
        val encrypted = Encryption.encrypt("SensitivePassword123")!!
        Encryption.biometricDecryptKeyProvider = { error("biometric key must not be used for v2 entries") }

        assertEquals("SensitivePassword123", Encryption.decrypt(encrypted))
    }

    @Test
    fun testEmptyStringIsNotEncrypted() {
        assertNull(Encryption.encrypt(""))
        assertEquals("", Encryption.decrypt(""))
    }

    @Test
    fun testUnknownLegacyValueDoesNotCrash() {
        assertNull(Encryption.decrypt("SomeLegacyEncryptedStringThatWillFailButShouldNotCrash"))
    }

    @Test
    fun testTamperedV2ValueFailsClosed() {
        val encrypted = Encryption.encrypt("SensitivePassword123")!!
        val body = encrypted.removePrefix("v2:")
        val index = body.length / 2
        val replacement = if (body[index] == 'A') "B" else "A"
        val tampered = "v2:" + body.replaceRange(index, index + 1, replacement)

        assertNull(Encryption.decrypt(tampered))
    }
}
