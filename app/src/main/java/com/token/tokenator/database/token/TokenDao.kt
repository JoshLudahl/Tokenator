package com.token.tokenator.database.token

import androidx.lifecycle.LiveData
import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Update
import com.token.tokenator.model.Passphrase
import com.token.tokenator.model.Token
import kotlinx.coroutines.flow.Flow

@Dao
interface TokenDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertPhrase(passphrase: Passphrase)

    @Query("SELECT * FROM passphrase WHERE id = 0")
    fun getPassphrase(): LiveData<Passphrase>?

    @Query("SELECT * FROM passphrase WHERE id = 0")
    fun getPassphraseFlow(): Flow<Passphrase?>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun insert(token: Token)

    @Delete
    suspend fun delete(token: Token)

    @Query("SELECT * FROM token_table")
    fun getAllTokens(): LiveData<List<Token>>

    @Query("SELECT * FROM token_table")
    fun getAllTokensFlow(): Flow<List<Token>>

    @Query("SELECT * FROM token_table")
    suspend fun getAllTokensOnce(): List<Token>

    /** Number of entries still encrypted with the legacy key ("v2:"). */
    @Query("SELECT COUNT(*) FROM token_table WHERE token LIKE 'v2:%' OR login LIKE 'v2:%'")
    suspend fun countLegacyEncrypted(): Int

    @Query("SELECT * FROM token_table ORDER BY title ASC")
    fun getAllTokensByName(): LiveData<List<Token>>

    @Query("SELECT * FROM token_table ORDER BY date_saved ASC")
    fun getAllTokensByDate(): LiveData<List<Token>>

    @Query("SELECT * FROM token_table WHERE id = :id")
    suspend fun getTokenById(id: Int): Token?

    @Query("SELECT * FROM token_table WHERE title = :title")
    fun getTokenByName(title: String): Token?

    @Update
    suspend fun updateToken(token: Token)

    /**
     * Replaces every row in one transaction. Used by the vault migration so an interrupted
     * re-encryption can never leave a partially updated database.
     */
    @Transaction
    @Update
    suspend fun updateTokens(tokens: List<Token>)
}
