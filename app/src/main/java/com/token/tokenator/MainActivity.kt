package com.token.tokenator

import android.os.Build
import android.os.Bundle
import android.util.Log
import android.widget.Toast
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.navigation3.runtime.NavKey
import androidx.navigation3.runtime.entryProvider
import androidx.navigation3.ui.NavDisplay
import com.google.android.gms.tasks.Task
import com.google.android.play.core.appupdate.AppUpdateInfo
import com.google.android.play.core.appupdate.AppUpdateManager
import com.google.android.play.core.appupdate.AppUpdateManagerFactory
import com.google.android.play.core.appupdate.AppUpdateOptions
import com.google.android.play.core.install.InstallStateUpdatedListener
import com.google.android.play.core.install.model.AppUpdateType
import com.google.android.play.core.install.model.InstallStatus
import com.google.android.play.core.install.model.UpdateAvailability
import com.token.tokenator.navigation.Navigator
import com.token.tokenator.navigation.Route
import com.token.tokenator.navigation.rememberNavigationState
import com.token.tokenator.navigation.toEntries
import com.token.tokenator.ui.generate.AddPasswordScreen
import com.token.tokenator.ui.main.MainScreen
import com.token.tokenator.ui.onboarding.OnboardingScreen
import com.token.tokenator.ui.onboarding.OnboardingViewModel
import com.token.tokenator.ui.passworddetail.TokenDetailScreen
import com.token.tokenator.ui.settings.AppearanceScreen
import com.token.tokenator.ui.settings.SettingsScreen
import com.token.tokenator.ui.settings.TokenSettingsScreen
import com.token.tokenator.ui.theme.AppTheme
import com.token.tokenator.utilities.BiometricAuth
import com.token.tokenator.utilities.Encryption
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** How often the foreground UI verifies that the auth-bound key has not expired. */
private const val BIOMETRIC_RECHECK_MILLIS = 10_000L

@AndroidEntryPoint
class MainActivity : FragmentActivity() {
    private val onboardingViewModel: OnboardingViewModel by viewModels()
    private val mainViewModel: MainViewModel by viewModels()

    private var isAuthenticated by mutableStateOf(false)

    private lateinit var appUpdateManager: AppUpdateManager
    private lateinit var aut: Task<AppUpdateInfo>
    private val updateType = AppUpdateType.FLEXIBLE

    private val listener =
        InstallStateUpdatedListener { state ->
            if (state.installStatus() == InstallStatus.DOWNLOADED) {
                Log.i("MainActivity", "Update has been downloaded.")
                Toast.makeText(this, R.string.update_completed_restart, Toast.LENGTH_SHORT).show()
                lifecycleScope.launch {
                    appUpdateManager.completeUpdate()
                }
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        installSplashScreen().setKeepOnScreenCondition {
            onboardingViewModel.isOnboardingCompleted.value == null ||
                mainViewModel.isBiometricEnabled.value == null
        }
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.isNavigationBarContrastEnforced = false
        }
        appUpdateManager = AppUpdateManagerFactory.create(applicationContext)
        aut = appUpdateManager.appUpdateInfo
        checkIsUpdateAvailable()

        setContent {
            val themeMode by mainViewModel.themeMode.collectAsState()
            val dynamicColor by mainViewModel.dynamicColor.collectAsState()

            AppTheme(
                themeMode = themeMode,
                dynamicColor = dynamicColor,
            ) {
                TokenatorApp()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // If the vault key's authentication window expired while the app was in the background,
        // hide the vault again; the normal lock screen then asks for authentication once more.
        lifecycleScope.launch {
            val unlocked = withContext(Dispatchers.IO) { Encryption.isBiometricKeyUnlocked() }
            if (!unlocked && isAuthenticated && mainViewModel.isBiometricEnabled.value == true) {
                isAuthenticated = false
            }
        }
    }

    @Composable
    fun TokenatorApp() {
        val isOnboardingCompleted by onboardingViewModel.isOnboardingCompleted.collectAsState()
        val isBiometricEnabled by mainViewModel.isBiometricEnabled.collectAsState()

        val canAuthenticate = remember { BiometricAuth.canAuthenticate(this) }

        if (isOnboardingCompleted == null || isBiometricEnabled == null) {
            Surface(
                modifier = Modifier.fillMaxSize(),
                color = MaterialTheme.colorScheme.background,
            ) {}
            return
        }

        // Navigation state stays composed while the vault is locked so that toggling biometric
        // unlock cannot reset the back stack or cancel the migration running in the settings screen.
        val startRoute = if (isOnboardingCompleted == true) Route.Main else Route.Onboarding
        val topLevelRoutes =
            remember(isOnboardingCompleted) {
                if (isOnboardingCompleted == true) {
                    setOf(Route.Main, Route.Settings)
                } else {
                    setOf(Route.Onboarding)
                }
            }

        val navigationState =
            rememberNavigationState(
                startRoute = startRoute,
                topLevelRoutes = topLevelRoutes,
            )

        val navigator = remember { Navigator(navigationState) }

        val entryProvider =
            entryProvider<NavKey> {
                entry<Route.Main> { MainScreen(navigator) }
                entry<Route.AddPassword> { AddPasswordScreen(navigator) }
                entry<Route.PasswordDetail> { key -> TokenDetailScreen(key.id, navigator) }
                entry<Route.TokenSettings> { TokenSettingsScreen(navigator) }
                entry<Route.Appearance> { AppearanceScreen(navigator) }
                entry<Route.Settings> { SettingsScreen(navigator) }
                entry<Route.Onboarding> { OnboardingScreen(navigator) }
            }

        val isLocked = isBiometricEnabled == true && !isAuthenticated && canAuthenticate

        // Re-lock as soon as the key's authentication window expires, otherwise foreground reads
        // would silently fail. onResume handles expiry while the app is in the background.
        val lifecycleOwner = LocalLifecycleOwner.current
        LaunchedEffect(isBiometricEnabled, isAuthenticated, lifecycleOwner) {
            if (isBiometricEnabled == true && isAuthenticated) {
                lifecycleOwner.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                    while (true) {
                        delay(BIOMETRIC_RECHECK_MILLIS)
                        val unlocked =
                            withContext(Dispatchers.IO) { Encryption.isBiometricKeyUnlocked() }
                        if (!unlocked) {
                            isAuthenticated = false
                            break
                        }
                    }
                }
            }
        }

        if (isLocked) {
            // The authentication-bound key is only usable inside its authentication window, so an
            // expired window means the user has to authenticate again before any password is shown.
            LaunchedEffect(Unit) {
                if (BiometricAuth.wasRecentlyAuthenticated()) {
                    // The settings screen just prompted to enable biometric unlock; don't ask again.
                    isAuthenticated = true
                } else {
                    val authenticated =
                        BiometricAuth.promptForVaultKey(
                            activity = this@MainActivity,
                            title = getString(R.string.tokenator),
                            subtitle = getString(R.string.authenticate_title),
                        )
                    if (authenticated) {
                        isAuthenticated = true
                    } else {
                        finish()
                    }
                }
            }
        }

        // Repair an interrupted enable/disable. The pre-auth pass can clear a stale preference when
        // the auth-bound key is gone; the post-unlock pass can finish a partial re-encryption.
        LaunchedEffect(isBiometricEnabled) {
            if (isBiometricEnabled == true) {
                mainViewModel.reconcileVaultMode()
            }
        }

        LaunchedEffect(isAuthenticated) {
            if (isAuthenticated && isBiometricEnabled == true) {
                mainViewModel.reconcileVaultMode()
            }
        }

        Box(modifier = Modifier.fillMaxSize()) {
            Box(
                // Hide the vault from accessibility services while the lock screen is up.
                modifier = if (isLocked) Modifier.clearAndSetSemantics {} else Modifier,
            ) {
                NavDisplay(
                    entries = navigationState.toEntries(entryProvider),
                    onBack = { if (!isLocked) navigator.goBack() },
                )
            }

            if (isLocked) {
                Surface(
                    modifier =
                        Modifier
                            .fillMaxSize()
                            .pointerInput(Unit) {
                                // Swallow input so the vault behind the lock screen stays inert.
                                awaitPointerEventScope {
                                    while (true) {
                                        awaitPointerEvent(PointerEventPass.Initial)
                                            .changes
                                            .forEach { it.consume() }
                                    }
                                }
                            },
                    color = MaterialTheme.colorScheme.background,
                ) {}
            }
        }
    }

    private fun checkIsUpdateAvailable() {
        val activityResultLauncher =
            registerForActivityResult(
                ActivityResultContracts.StartIntentSenderForResult(),
            ) { result ->
                if (result.resultCode != RESULT_OK) {
                    Log.i("MainActivity", "The Update has failed.")
                }
            }

        aut.addOnSuccessListener { appUpdateInfo ->
            if (appUpdateInfo.updateAvailability() == UpdateAvailability.UPDATE_AVAILABLE &&
                appUpdateInfo.isUpdateTypeAllowed(updateType)
            ) {
                Log.i("MainActivity", "Update is available.")
                appUpdateManager.registerListener(listener)
                appUpdateManager.startUpdateFlowForResult(
                    appUpdateInfo,
                    activityResultLauncher,
                    AppUpdateOptions.newBuilder(updateType).build(),
                )
            } else {
                Log.i("MainActivity", "No Update Available.")
            }
        }
    }
}
