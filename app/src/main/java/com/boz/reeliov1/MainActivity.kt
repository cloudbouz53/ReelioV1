package com.boz.reeliov1

import android.content.res.Configuration
import android.content.Intent
import android.os.Bundle
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.boz.reeliov1.data.home.HomeViewModel
import com.boz.reeliov1.data.home.SharedUrlExtractor
import android.view.View
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.boz.reeliov1.data.AppLanguage
import com.boz.reeliov1.data.SettingsViewModel
import com.boz.reeliov1.navigation.ReelioDestinations
import com.boz.reeliov1.navigation.ReelioNavHost
import com.boz.reeliov1.ui.components.ReelioBottomNavDestination
import com.boz.reeliov1.ui.components.ReelioBottomNavigation
import com.boz.reeliov1.ui.components.ReelioToastHost
import com.boz.reeliov1.ui.theme.ReelioTheme
import java.util.Locale
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import com.boz.reeliov1.data.local.LibraryRepositoryProvider
import com.boz.reeliov1.ui.startup.CloudEntryGate

class MainActivity : ComponentActivity() {

    private val viewModel: SettingsViewModel by viewModels()

    /** Pending shared URL; lives in the activity so it survives splash/retry until Home consumes it. */
    private var pendingSharedUrl by mutableStateOf<String?>(null)

    private fun captureShare(intent: Intent?) {
        if (intent?.action != Intent.ACTION_SEND || intent.type != "text/plain") return
        SharedUrlExtractor.extract(intent.getStringExtra(Intent.EXTRA_TEXT))?.let { pendingSharedUrl = it }
        // Mark consumed so a later recreation/re-delivery does not reprocess it.
        intent.action = Intent.ACTION_MAIN
        intent.removeExtra(Intent.EXTRA_TEXT)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        captureShare(intent)
    }

    override fun onStart() {
        super.onStart()
        lifecycleScope.launch { LibraryRepositoryProvider.foreground(true) }
    }

    override fun onStop() {
        lifecycleScope.launch { LibraryRepositoryProvider.foreground(false) }
        super.onStop()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) captureShare(intent)
        enableEdgeToEdge()

        setContent {
            val settingsState by viewModel.uiState.collectAsState()
            val session = remember { com.boz.reeliov1.data.BackendSessionOwner(this@MainActivity) }
            DisposableEffect(session) { onDispose { session.close() } }

            // Dynamic Locale Context for English / Arabic resources
            val locale = if (settingsState.appLanguage == AppLanguage.ARABIC) {
                Locale.forLanguageTag("ar")
            } else {
                Locale.forLanguageTag("en")
            }
            Locale.setDefault(locale)

            val currentConfig = LocalConfiguration.current
            val newConfig = Configuration(currentConfig).apply {
                setLocale(locale)
                setLayoutDirection(locale)
            }

            @Suppress("DEPRECATION")
            resources.updateConfiguration(newConfig, resources.displayMetrics)
            window.decorView.layoutDirection = if (settingsState.appLanguage == AppLanguage.ARABIC) {
                View.LAYOUT_DIRECTION_RTL
            } else {
                View.LAYOUT_DIRECTION_LTR
            }

            val localizedContext = LocalContext.current.createConfigurationContext(newConfig)
            val deviceDensity = LocalDensity.current

            CompositionLocalProvider(
                LocalActivityResultRegistryOwner provides this@MainActivity,
                LocalViewModelStoreOwner provides session,
                androidx.savedstate.compose.LocalSavedStateRegistryOwner provides session,
                LocalConfiguration provides newConfig,
                androidx.compose.ui.platform.LocalLayoutDirection provides
                    if (settingsState.appLanguage == AppLanguage.ARABIC) androidx.compose.ui.unit.LayoutDirection.Rtl
                    else androidx.compose.ui.unit.LayoutDirection.Ltr,
                LocalContext provides localizedContext,
                LocalDensity provides Density(deviceDensity.density, fontScale = 1f)
            ) {
                ReelioTheme(
                    themeMode = settingsState.themeMode,
                    language = settingsState.appLanguage
                ) {
                    val mainApp: @Composable () -> Unit = {
                        val navController = rememberNavController()
                        val currentBackStackEntry by navController.currentBackStackEntryAsState()
                        val currentRoute = currentBackStackEntry?.destination?.route

                        val selectedDestination = when (currentRoute) {
                            ReelioDestinations.HOME -> ReelioBottomNavDestination.HOME
                            ReelioDestinations.LIBRARY -> ReelioBottomNavDestination.LIBRARY
                            ReelioDestinations.SETTINGS -> ReelioBottomNavDestination.SETTINGS
                            else -> null
                        }

                        val homeViewModel: HomeViewModel = viewModel()
                        val shared = pendingSharedUrl
                        LaunchedEffect(shared) {
                            if (shared != null) {
                                navController.navigate(ReelioDestinations.HOME) {
                                    popUpTo(ReelioDestinations.HOME) { inclusive = false }
                                    launchSingleTop = true
                                }
                                homeViewModel.setUrl(shared)
                                pendingSharedUrl = null
                            }
                        }

                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .background(ReelioTheme.colors.background)
                        ) {
                            ReelioNavHost(
                                navController = navController,
                                viewModel = viewModel,
                                homeViewModel = homeViewModel,
                                state = settingsState
                            )

                            // Bottom Navigation only on top-level tabs
                            if (selectedDestination != null) {
                                Box(
                                    modifier = Modifier.fillMaxSize(),
                                    contentAlignment = Alignment.BottomCenter
                                ) {
                                    ReelioBottomNavigation(
                                        selectedDestination = selectedDestination,
                                        onDestinationSelected = { destination ->
                                            val route = destination.route
                                            if (route != currentRoute) {
                                                navController.navigate(route) {
                                                    popUpTo(ReelioDestinations.HOME) {
                                                        saveState = destination != ReelioBottomNavDestination.HOME
                                                        inclusive = false
                                                    }
                                                    launchSingleTop = true
                                                    restoreState = destination != ReelioBottomNavDestination.HOME
                                                }
                                            }
                                        }
                                    )
                                }
                            }

                            // Transient Toasts
                            ReelioToastHost(
                                message = settingsState.toastMessage,
                                onDismiss = viewModel::dismissToast
                            )
                        }
                    }

                    CloudEntryGate(content = mainApp)
                }
            }
        }
    }
}
