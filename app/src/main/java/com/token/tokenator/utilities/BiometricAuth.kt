package com.token.tokenator.utilities

import android.os.SystemClock
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/**
 * Thin wrapper around [BiometricPrompt] used to unlock the authentication-bound vault key.
 *
 * The vault key is a time-based, authentication-bound Keystore key (see [Encryption]). Keystore
 * refuses to even initialize a cipher with such a key until the user has authenticated, so the
 * prompt itself (without a CryptoObject) is what authorizes the key. A successful authentication
 * unlocks it for [BIOMETRIC_AUTH_VALIDITY_SECONDS], after which regular encrypt/decrypt calls work.
 * Per-use keys would instead need a [BiometricPrompt.CryptoObject] for every operation.
 */
object BiometricAuth {
    const val ALLOWED_AUTHENTICATORS =
        BiometricManager.Authenticators.BIOMETRIC_STRONG or
            BiometricManager.Authenticators.DEVICE_CREDENTIAL

    private const val RECENT_AUTH_WINDOW_MILLIS = 5_000L

    @Volatile
    private var lastAuthenticationElapsedMillis = 0L

    /**
     * True when this process authenticated a few seconds ago. Used to avoid prompting twice when
     * the settings screen already prompted to enable the setting. A new process never counts as
     * recently authenticated.
     */
    fun wasRecentlyAuthenticated(): Boolean {
        val last = lastAuthenticationElapsedMillis
        return last != 0L && SystemClock.elapsedRealtime() - last <= RECENT_AUTH_WINDOW_MILLIS
    }

    fun canAuthenticate(activity: FragmentActivity): Boolean =
        BiometricManager.from(activity).canAuthenticate(ALLOWED_AUTHENTICATORS) ==
            BiometricManager.BIOMETRIC_SUCCESS

    /**
     * Shows the authentication prompt and suspends until it succeeds, fails, or is cancelled.
     *
     * @return true when the user authenticated and the vault key is unlocked.
     */
    suspend fun promptForVaultKey(
        activity: FragmentActivity,
        title: String,
        subtitle: String,
    ): Boolean =
        suspendCancellableCoroutine { continuation ->
            val executor = ContextCompat.getMainExecutor(activity)
            val prompt =
                BiometricPrompt(
                    activity,
                    executor,
                    object : BiometricPrompt.AuthenticationCallback() {
                        override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                            super.onAuthenticationSucceeded(result)
                            lastAuthenticationElapsedMillis = SystemClock.elapsedRealtime()
                            if (continuation.isActive) continuation.resume(true)
                        }

                        override fun onAuthenticationError(
                            errorCode: Int,
                            errString: CharSequence,
                        ) {
                            super.onAuthenticationError(errorCode, errString)
                            if (continuation.isActive) continuation.resume(false)
                        }
                    },
                )

            continuation.invokeOnCancellation { prompt.cancelAuthentication() }

            val promptInfo =
                BiometricPrompt.PromptInfo
                    .Builder()
                    .setTitle(title)
                    .setSubtitle(subtitle)
                    .setAllowedAuthenticators(ALLOWED_AUTHENTICATORS)
                    .build()

            prompt.authenticate(promptInfo)
        }
}
