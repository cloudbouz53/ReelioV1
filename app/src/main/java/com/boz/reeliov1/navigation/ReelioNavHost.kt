package com.boz.reeliov1.navigation

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavHostController
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.navArgument
import com.boz.reeliov1.data.management.DataManagementViewModel
import com.boz.reeliov1.ui.screens.DataManagementRoute
import com.boz.reeliov1.data.ReelioNotificationQueue
import com.boz.reeliov1.data.SettingsUiState
import com.boz.reeliov1.data.SettingsViewModel
import com.boz.reeliov1.data.home.HomeProcessingStage
import com.boz.reeliov1.data.home.HomeViewModel
import com.boz.reeliov1.data.library.LibraryViewModel
import com.boz.reeliov1.data.sync.RecoveryProvider
import com.boz.reeliov1.data.sync.RecoveryViewModel
import com.boz.reeliov1.ui.components.LibraryToastHost
import com.boz.reeliov1.ui.screens.AboutReelioScreen
import com.boz.reeliov1.ui.screens.AccountScreen
import com.boz.reeliov1.ui.screens.AppLanguageScreen
import com.boz.reeliov1.ui.screens.CategoryDetailsScreen
import com.boz.reeliov1.ui.screens.CredentialsSecurityScreen
import com.boz.reeliov1.ui.screens.HelpSupportScreen
import com.boz.reeliov1.ui.screens.HomeScreen
import com.boz.reeliov1.ui.screens.LibraryScreen
import com.boz.reeliov1.ui.screens.PrivacyPolicyScreen
import com.boz.reeliov1.ui.screens.RecoveryScreen
import com.boz.reeliov1.ui.screens.SettingsScreen
import com.boz.reeliov1.ui.screens.ThemeScreen
import com.boz.reeliov1.ui.screens.VideoDetailsScreen
import com.boz.reeliov1.ui.screens.home.ChooseCategoryScreen
import com.boz.reeliov1.ui.screens.home.DuplicateReelScreen
import com.boz.reeliov1.ui.screens.home.ProcessingFailureScreen
import com.boz.reeliov1.ui.screens.home.ProcessingScreen

@Composable
fun ReelioNavHost(
    navController: NavHostController,
    viewModel: SettingsViewModel,
    state: SettingsUiState,
    modifier: Modifier = Modifier,
    startDestination: String = ReelioDestinations.HOME,
    homeViewModel: HomeViewModel = viewModel(),
    library: LibraryViewModel = viewModel(factory = LibraryViewModel.Factory),
    dataManagementViewModel: DataManagementViewModel? = null
) {
    val notifications = remember { ReelioNotificationQueue() }
    LaunchedEffect(library) { library.notificationEvents.collect(notifications::enqueue) }
    val openReel: (String) -> Unit = { id ->
        navController.currentBackStackEntry?.savedStateHandle?.set("reelId", id)
        library.requestReelDetails(id)
        navController.navigate(ReelioDestinations.videoDetailsRoute(id)) {
            launchSingleTop = true
        }
    }

    Box(Modifier.fillMaxSize()) {
        NavHost(
            navController = navController,
            startDestination = startDestination,
            modifier = modifier
        ) {
            composable(ReelioDestinations.HOME) {
                val homeState by homeViewModel.uiState.collectAsState()
                LaunchedEffect(homeState.stage, homeState.isCancelling) {
                    // FAILED too: a submit can fail before any suspension (e.g. a missing provider key), so the busy
                    // state is never observed. Leaving the failure screen always resets Home, so this cannot loop.
                    val submitted = homeState.stage.isBusy() || homeState.stage == HomeProcessingStage.FAILED
                    if (submitted && !homeState.isCancelling) {
                        navController.navigate(ReelioDestinations.PROCESSING) {
                            popUpTo(ReelioDestinations.HOME) { inclusive = false }
                            launchSingleTop = true
                        }
                    }
                }

                HomeScreen(
                    viewModel = homeViewModel,
                    appLanguage = state.appLanguage,
                    onReelCompleted = {
                        library.reload()
                    },
                    onViewInLibrary = {
                        library.reload()
                        navController.navigate(ReelioDestinations.LIBRARY) {
                            popUpTo(ReelioDestinations.HOME) {
                                inclusive = false
                                saveState = true
                            }
                            launchSingleTop = true
                            restoreState = true
                        }
                    },
                    onOpenExistingReel = openReel
                )
            }

            composable(ReelioDestinations.DUPLICATE_REEL) {
                DuplicateReelScreen(
                    viewModel = homeViewModel,
                    appLanguage = state.appLanguage,
                    onBackClick = { navController.popBackStack() },
                    onOpenSavedReel = openReel,
                    onPasteDifferentLink = {
                        homeViewModel.clearUrl()
                        navController.popBackStack(ReelioDestinations.HOME, false)
                    }
                )
            }

            composable(ReelioDestinations.PROCESSING) {
                ProcessingScreen(
                    viewModel = homeViewModel,
                    appLanguage = state.appLanguage,
                    onCancel = {
                        navController.popBackStack(ReelioDestinations.HOME, false)
                    },
                    onProcessingFinished = {
                        navController.navigate(ReelioDestinations.CHOOSE_CATEGORY) {
                            popUpTo(ReelioDestinations.HOME) { inclusive = false }
                        }
                    },
                    onProcessingFailed = {
                        navController.navigate(ReelioDestinations.PROCESSING_FAILURE) {
                            popUpTo(ReelioDestinations.HOME) { inclusive = false }
                        }
                    }
                )
            }

            composable(ReelioDestinations.CHOOSE_CATEGORY) {
                val openProcessedReel: () -> Unit = {
                    homeViewModel.uiState.value.completedReel?.id?.let { reelId ->
                        library.reload()
                        library.requestReelDetails(reelId)
                        homeViewModel.resetHome()
                        navController.navigate(ReelioDestinations.videoDetailsRoute(reelId)) {
                            popUpTo(ReelioDestinations.HOME) { inclusive = false }
                        }
                    }
                }
                ChooseCategoryScreen(
                    viewModel = homeViewModel,
                    appLanguage = state.appLanguage,
                    onBackClick = { navController.popBackStack() },
                    onCategorySaved = openProcessedReel,
                    onSkip = openProcessedReel
                )
            }

            composable(ReelioDestinations.PROCESSING_FAILURE) {
                ProcessingFailureScreen(
                    viewModel = homeViewModel,
                    appLanguage = state.appLanguage,
                    onBackToHome = {
                        homeViewModel.resetHome()
                        navController.popBackStack(ReelioDestinations.HOME, false)
                    },
                    onRetry = {
                        navController.navigate(ReelioDestinations.PROCESSING) {
                            popUpTo(ReelioDestinations.PROCESSING_FAILURE) { inclusive = true }
                        }
                    }
                )
            }

            composable(
                ReelioDestinations.VIDEO_DETAILS,
                arguments = listOf(navArgument("reelId") { type = NavType.StringType })
            ) { entry ->
                val reelId = entry.arguments?.getString("reelId").orEmpty()
                VideoDetailsScreen(
                    reelId = reelId,
                    viewModel = library,
                    appLanguage = state.appLanguage,
                    onBackClick = { navController.popBackStack() }
                )
            }

            composable(ReelioDestinations.LIBRARY) {
                LibraryScreen(
                    viewModel = library,
                    onNavigateToCategory = { navController.navigate(ReelioDestinations.categoryRoute(it)) },
                    onNavigateToVideo = openReel
                )
            }

            composable(
                ReelioDestinations.CATEGORY_DETAILS,
                arguments = listOf(navArgument("categoryId") { type = NavType.StringType })
            ) { entry ->
                CategoryDetailsScreen(
                    categoryId = entry.arguments!!.getString("categoryId")!!,
                    viewModel = library,
                    onBackClick = { navController.popBackStack() },
                    onCategoryRenamed = { id ->
                        navController.navigate(ReelioDestinations.categoryRoute(id)) {
                            popUpTo(ReelioDestinations.CATEGORY_DETAILS) { inclusive = true }
                        }
                    },
                    onNavigateToVideo = openReel
                )
            }

            composable(ReelioDestinations.SETTINGS) {
                // T12: the entry count comes from the same capability the screen uses. A release
                // build reports unavailable and the row is not offered.
                val capability = remember { RecoveryProvider.capability() }
                var recoveryCount by remember { mutableStateOf(0) }
                LaunchedEffect(capability) {
                    recoveryCount = runCatching {
                        if (capability.available) capability.issueCount() else 0
                    }.getOrDefault(0)
                }
                SettingsScreen(
                    state = state,
                    onNavigate = { destination -> navController.navigate(destination) },
                    recoveryAvailable = capability.available,
                    recoveryCount = recoveryCount
                )
            }
            composable(ReelioDestinations.RECOVERY) {
                val recoveryViewModel: RecoveryViewModel = viewModel()
                val recoveryState by recoveryViewModel.state.collectAsState()
                RecoveryScreen(
                    state = recoveryState,
                    onBackClick = { navController.popBackStack() },
                    onRefresh = recoveryViewModel::refresh,
                    onOpen = recoveryViewModel::open,
                    onSaveAsNew = recoveryViewModel::saveAsNew,
                    onSeparateCopy = recoveryViewModel::useSeparateCopyPolicy,
                    onDismissReview = recoveryViewModel::clearSelection
                )
            }

            composable(ReelioDestinations.DATA_MANAGEMENT) {
                val management: DataManagementViewModel = dataManagementViewModel
                    ?: viewModel(factory = DataManagementViewModel.Factory)
                DataManagementRoute(management, onBack = { navController.popBackStack() },
                    onDataChanged = { cleared -> library.dataChanged(clearLocal = cleared) })
            }

            composable(ReelioDestinations.THEME) {
                ThemeScreen(
                    state = state,
                    onThemeSelected = { mode -> viewModel.setThemeMode(mode) },
                    onBackClick = { navController.popBackStack() }
                )
            }

            composable(ReelioDestinations.APP_LANGUAGE) {
                AppLanguageScreen(
                    state = state,
                    onLanguageSelected = { lang -> viewModel.setAppLanguage(lang) },
                    onBackClick = { navController.popBackStack() }
                )
            }

            composable(ReelioDestinations.ACCOUNT) {
                AccountScreen(onBackClick = { navController.popBackStack() })
            }

            composable(ReelioDestinations.CREDENTIALS_SECURITY) {
                CredentialsSecurityScreen(
                    state = state,
                    onToggleVisibility = { viewModel.toggleOpenRouterKeyVisibility() },
                    onSaveKey = { key -> viewModel.saveOpenRouterKey(key) },
                    onClearKey = viewModel::clearOpenRouterKey,
                    onBackClick = { navController.popBackStack() }
                )
            }

            composable(ReelioDestinations.PRIVACY_POLICY) {
                PrivacyPolicyScreen(
                    onBackClick = { navController.popBackStack() }
                )
            }

            composable(ReelioDestinations.HELP_SUPPORT) {
                HelpSupportScreen(
                    state = state,
                    onSearchQueryChange = { query -> viewModel.setHelpSearchQuery(query) },
                    onToggleFaq = { index -> viewModel.toggleFaqExpanded(index) },
                    onBackClick = { navController.popBackStack() }
                )
            }

            composable(ReelioDestinations.ABOUT_REELIO) {
                AboutReelioScreen(
                    onNavigateToPrivacy = { navController.navigate(ReelioDestinations.PRIVACY_POLICY) },
                    onBackClick = { navController.popBackStack() }
                )
            }
        }

        LibraryToastHost(notifications.current, notifications::dismiss, notifications::performAction)
    }
}
