package com.token.tokenator

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.token.tokenator.database.token.TokenRepository
import com.token.tokenator.di.DataStoreBiometric
import com.token.tokenator.di.DataStoreDynamicColor
import com.token.tokenator.di.DataStoreThemeMode
import com.token.tokenator.model.ThemeMode
import com.token.tokenator.utilities.DataPref
import com.token.tokenator.utilities.Encryption
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import javax.inject.Inject

@HiltViewModel
class MainViewModel
    @Inject
    constructor(
        private val dataStore: DataStore<Preferences>,
        private val tokenRepository: TokenRepository,
        @DataStoreBiometric private val biometricKey: String,
        @DataStoreThemeMode private val themeModeKey: String,
        @DataStoreDynamicColor private val dynamicColorKey: String,
    ) : ViewModel() {
        val isBiometricEnabled: StateFlow<Boolean?> =
            dataStore.data
                .map { preferences ->
                    preferences[stringPreferencesKey(biometricKey)]?.toBoolean() ?: false
                }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

        val themeMode: StateFlow<ThemeMode> =
            dataStore.data
                .map { preferences ->
                    preferences[stringPreferencesKey(themeModeKey)]?.let {
                        runCatching { ThemeMode.valueOf(it) }.getOrDefault(ThemeMode.SYSTEM)
                    } ?: ThemeMode.SYSTEM
                }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), ThemeMode.SYSTEM)

        val dynamicColor: StateFlow<Boolean> =
            dataStore.data
                .map { preferences ->
                    preferences[stringPreferencesKey(dynamicColorKey)]?.toBoolean() ?: true
                }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), true)

        /**
         * Repairs a vault mode switch that was interrupted by process death. Runs after the vault
         * has been unlocked, under the same lock as regular writes:
         *
         * - biometric enabled but rows still legacy (crashed while enabling): finish migrating.
         * - biometric enabled but the auth-bound key was already deleted (crashed while disabling
         *   after the key removal): every row is legacy again, so clear the stale preference.
         */
        suspend fun reconcileVaultMode() {
            try {
                tokenRepository.withVaultLock {
                    val enabled = DataPref.readDataStore(biometricKey, dataStore)?.toBoolean() ?: false
                    if (!enabled) return@withVaultLock

                    if (!Encryption.hasBiometricKey()) {
                        DataPref.saveDataStore(biometricKey, false, dataStore)
                        return@withVaultLock
                    }

                    if (tokenRepository.countLegacyEncryptedLocked() > 0) {
                        tokenRepository.reEncryptAllLocked(useBiometricKey = true)
                    }
                }
            } catch (e: Exception) {
                // Leave the vault untouched: every row is still readable with its own key, and
                // reconciliation runs again after the next unlock.
            }
        }
    }
