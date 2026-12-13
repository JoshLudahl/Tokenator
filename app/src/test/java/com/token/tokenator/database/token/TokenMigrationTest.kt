package com.token.tokenator.database.token

import androidx.room.Room
import com.token.tokenator.model.Token
import com.token.tokenator.utilities.Encryption
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import javax.crypto.KeyGenerator

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TokenMigrationTest {
    private lateinit var database: TokenDatabase
    private lateinit var repository: TokenRepository

    @Before
    fun setup() {
        val legacyKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val biometricKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        Encryption.legacyKeyProvider = { legacyKey }
        Encryption.biometricKeyProvider = { biometricKey }
        Encryption.biometricDecryptKeyProvider = { biometricKey }

        database =
            Room
                .inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), TokenDatabase::class.java)
                .allowMainThreadQueries()
                .build()
        repository = TokenRepository(database)
    }

    @After
    fun tearDown() = database.close()

    @Test
    fun migrationPreservesEverySavedPasswordInBothDirections() =
        runBlocking {
            repository.insert(
                Token(
                    title = "mail",
                    token = Encryption.encrypt("FirstPassword123")!!,
                    login = Encryption.encrypt("me@example.com"),
                ),
            )
            repository.insert(
                Token(
                    title = "bank",
                    token = Encryption.encrypt("SecondPassword456")!!,
                ),
            )

            assertTrue(repository.reEncryptAll(useBiometricKey = true))

            val migrated = database.tokenDao().getAllTokensOnce()
            assertTrue(migrated.all { it.token.startsWith("v3:") })
            assertEquals("FirstPassword123", migrated.first { it.title == "mail" }.let { Encryption.decrypt(it.token) })
            assertEquals("me@example.com", migrated.first { it.title == "mail" }.login?.let { Encryption.decrypt(it) })
            assertEquals("SecondPassword456", migrated.first { it.title == "bank" }.let { Encryption.decrypt(it.token) })

            assertTrue(repository.reEncryptAll(useBiometricKey = false))

            val restored = database.tokenDao().getAllTokensOnce()
            assertTrue(restored.all { it.token.startsWith("v2:") })
            assertEquals("FirstPassword123", restored.first { it.title == "mail" }.let { Encryption.decrypt(it.token) })
            assertEquals("me@example.com", restored.first { it.title == "mail" }.login?.let { Encryption.decrypt(it) })
            assertEquals("SecondPassword456", restored.first { it.title == "bank" }.let { Encryption.decrypt(it.token) })
        }

    @Test
    fun migrationAbortsWithoutWritingWhenAnEntryCannotBeDecrypted() =
        runBlocking {
            val unreadableValue = "v2:bm90LXJlYWxseS1lbmNyeXB0ZWQ="
            repository.insert(
                Token(
                    title = "good",
                    token = Encryption.encrypt("ReadablePassword123")!!,
                ),
            )
            repository.insert(
                Token(
                    title = "bad",
                    token = unreadableValue,
                ),
            )

            assertFalse(repository.reEncryptAll(useBiometricKey = true))

            val rows = database.tokenDao().getAllTokensOnce()
            assertEquals("ReadablePassword123", rows.first { it.title == "good" }.let { Encryption.decrypt(it.token) })
            assertEquals(unreadableValue, rows.first { it.title == "bad" }.token)
            assertTrue(rows.all { !it.token.startsWith("v3:") })
        }
}
