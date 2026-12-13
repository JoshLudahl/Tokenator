package com.token.tokenator.database.token

import androidx.lifecycle.LiveData
import androidx.room.withTransaction
import com.token.tokenator.model.Passphrase
import com.token.tokenator.model.Token
import com.token.tokenator.utilities.Encryption
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

class TokenRepository(
    private val database: TokenDatabase,
) {
    private val tokenDao = database.tokenDao()

    /**
     * Serializes writes with the one-time key migration so that a save can never interleave with
     * a mode switch and leave an entry encrypted under the key that is being removed.
     */
    private val vaultLock = Mutex()

    val allTokens: LiveData<List<Token>> = tokenDao.getAllTokens()
    val allTokensFlow: Flow<List<Token>> = tokenDao.getAllTokensFlow()
    val allTokensByName: LiveData<List<Token>> = tokenDao.getAllTokensByName()
    val allTokensByDate: LiveData<List<Token>> = tokenDao.getAllTokensByDate()
    val passphrase: LiveData<Passphrase>? = tokenDao.getPassphrase()
    val passphraseflow: Flow<Passphrase?> = tokenDao.getPassphraseFlow()

    /**
     * Runs [block] while holding the vault write lock. Callers that resolve the active encryption
     * mode (the biometric preference) and then write must use this so the decision stays consistent
     * with a concurrent migration.
     */
    suspend fun <T> withVaultLock(block: suspend () -> T): T = vaultLock.withLock { block() }

    suspend fun insert(token: Token) = withVaultLock { insertLocked(token) }

    internal suspend fun insertLocked(token: Token) = tokenDao.insert(token)

    suspend fun insertPassphrase(passphrase: Passphrase) = tokenDao.insertPhrase(passphrase)

    suspend fun delete(token: Token) = withVaultLock { tokenDao.delete(token) }

    suspend fun updateToken(token: Token) = withVaultLock { updateTokenLocked(token) }

    internal suspend fun updateTokenLocked(token: Token) = tokenDao.updateToken(token)

    suspend fun getOneTokenById(id: Int): Token? = tokenDao.getTokenById(id)

    fun getOneTokenByName(name: String): Token? = tokenDao.getTokenByName(name)

    internal suspend fun countLegacyEncryptedLocked(): Int = tokenDao.countLegacyEncrypted()

    /**
     * Rewrites every saved password and login for the key selected by [useBiometricKey].
     *
     * This is the migration that runs when biometric unlock is enabled (legacy key to
     * authentication-bound key) or disabled (authentication-bound key back to the legacy key).
     * Existing values are decrypted with whichever key their prefix says they were written with,
     * then re-encrypted, so no saved password is dropped. The read and the write happen in one Room
     * transaction: if anything cannot be decrypted, nothing is written and false is returned.
     */
    suspend fun reEncryptAll(useBiometricKey: Boolean): Boolean = withVaultLock { reEncryptAllLocked(useBiometricKey) }

    internal suspend fun reEncryptAllLocked(useBiometricKey: Boolean): Boolean =
        withContext(Dispatchers.IO) {
            database.withTransaction {
                val tokens = tokenDao.getAllTokensOnce()
                val migrated = ArrayList<Token>(tokens.size)
                var success = true

                for (token in tokens) {
                    val reEncryptedToken = Encryption.reEncrypt(token.token, useBiometricKey)
                    if (reEncryptedToken == null) {
                        success = false
                        break
                    }
                    val reEncryptedLogin =
                        token.login?.let { login ->
                            if (login.isEmpty()) login else Encryption.reEncrypt(login, useBiometricKey)
                        }
                    if (token.login != null && reEncryptedLogin == null) {
                        success = false
                        break
                    }
                    migrated.add(token.copy(token = reEncryptedToken, login = reEncryptedLogin))
                }

                if (success) tokenDao.updateTokens(migrated)
                success
            }
        }
}
