package com.boz.reeliov1

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.boz.reeliov1.data.library.BatchResult
import com.boz.reeliov1.data.library.Category
import com.boz.reeliov1.data.library.CategoryPage
import com.boz.reeliov1.data.library.DataFailure
import com.boz.reeliov1.data.library.DataResult
import com.boz.reeliov1.data.library.LibraryDetailsRepository
import com.boz.reeliov1.data.library.LibraryPage
import com.boz.reeliov1.data.library.LocalLibrarySnapshot
import com.boz.reeliov1.data.library.MediaKind
import com.boz.reeliov1.data.library.Reel
import com.boz.reeliov1.data.library.ReelItem
import com.boz.reeliov1.data.library.ReelNote
import com.boz.reeliov1.data.library.ResolvedMedia
import androidx.navigation.NavHostController
import androidx.navigation.compose.rememberNavController
import com.boz.reeliov1.data.AppLanguage
import com.boz.reeliov1.data.SettingsUiState
import com.boz.reeliov1.data.SettingsViewModel
import com.boz.reeliov1.data.ThemeMode
import com.boz.reeliov1.data.management.DataManagementViewModel
import com.boz.reeliov1.data.home.HomeViewModel
import com.boz.reeliov1.data.library.LibraryViewModel
import com.boz.reeliov1.navigation.ReelioDestinations
import com.boz.reeliov1.navigation.ReelioNavHost
import com.boz.reeliov1.ui.theme.ReelioTheme

/**
 * Scoped androidTest activity hosting the real production ReelioNavHost.
 * Provides configurable dependency injection seams for ViewModels and offline fixtures,
 * enabling real ActivityScenario.recreate testing without modifying production manifests.
 */
class TestReelioActivity : ComponentActivity() {

    var navController: NavHostController? = null

    companion object {
        @Volatile
        var homeViewModelProvider: (() -> HomeViewModel)? = null

        @Volatile
        var libraryViewModelProvider: (() -> LibraryViewModel)? = null

        @Volatile
        var settingsViewModelProvider: (() -> SettingsViewModel)? = null

        @Volatile
        var startDestination: String = ReelioDestinations.HOME

        @Volatile
        var activeNavController: NavHostController? = null

        @Volatile
        var currentLanguage: AppLanguage = AppLanguage.ENGLISH
        @Volatile var currentTheme: ThemeMode = ThemeMode.LIGHT
        @Volatile var dataManagementViewModelProvider: (() -> DataManagementViewModel)? = null

        /** Library data for navigation fixtures. Uninjected, every library call fails: nothing real is ever reachable. */
        @Volatile var libraryRepository: LibraryDetailsRepository = UnavailableLibraryRepository
        private val offlineLibraryFactory = viewModelFactory {
            initializer { LibraryViewModel(libraryRepository) }
        }

        fun reset() {
            homeViewModelProvider = null
            libraryViewModelProvider = null
            settingsViewModelProvider = null
            startDestination = ReelioDestinations.HOME
            activeNavController = null
            currentLanguage = AppLanguage.ENGLISH
            currentTheme = ThemeMode.LIGHT
            dataManagementViewModelProvider = null
        }

        /** Restores the failing default library; kept apart from [reset] because tests inject before calling it. */
        fun resetLibraryRepository() { libraryRepository = UnavailableLibraryRepository }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        // Let setContent/the test rule own the window recomposer and frame clock, as MainActivity does.
        // A manually installed real-time recomposer bypasses Compose test idling during processing.
        setContent {
            val settingsVm = settingsViewModelProvider?.invoke()
                ?: viewModel()
            val homeVm = homeViewModelProvider?.invoke()
                ?: viewModel()
            val libVm = libraryViewModelProvider?.invoke()
                ?: viewModel(factory = offlineLibraryFactory)

            val state = SettingsUiState(
                appLanguage = currentLanguage,
                themeMode = currentTheme
            )

            androidx.compose.runtime.CompositionLocalProvider(
                LocalActivityResultRegistryOwner provides this@TestReelioActivity
            ) {
            ReelioTheme(
                themeMode = state.themeMode,
                language = state.appLanguage
            ) {
                val nc = rememberNavController()
                navController = nc
                activeNavController = nc

                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(ReelioTheme.colors.background)
                ) {
                    ReelioNavHost(
                        navController = nc,
                        viewModel = settingsVm,
                        state = state,
                        startDestination = startDestination,
                        homeViewModel = homeVm,
                        library = libVm,
                        dataManagementViewModel = dataManagementViewModelProvider?.invoke()
                    )
                }
            }
            }
        }
    }

    override fun onDestroy() {
        if (activeNavController === navController) {
            activeNavController = null
        }
        navController = null
        super.onDestroy()
    }
}

/** Answers every call with a failure; the default library of [TestReelioActivity]. */
private object UnavailableLibraryRepository : LibraryDetailsRepository {
    private fun <T> unavailable(): DataResult<T> = DataResult.Failure(DataFailure.CONFIGURATION)
    override val mirrorsRemote: Boolean get() = false
    override suspend fun localSnapshot(): LocalLibrarySnapshot? = null
    override suspend fun clearLocal() {}
    override suspend fun synchronizeLocal(): DataResult<LocalLibrarySnapshot> = unavailable()
    override suspend fun libraryCategories(query: String, recent: Boolean, cursor: String?): DataResult<CategoryPage> = unavailable()
    override suspend fun libraryReels(categoryId: String, query: String, newest: Boolean, cursor: String?): DataResult<LibraryPage<ReelItem>> = unavailable()
    override suspend fun searchLibrary(query: String): DataResult<List<ReelItem>> = unavailable()
    override suspend fun createCategory(id: String, name: String): DataResult<Category> = unavailable()
    override suspend fun renameCategory(id: String, name: String): DataResult<Category> = unavailable()
    override suspend fun loadCategory(id: String): DataResult<Category> = unavailable()
    override suspend fun setCategory(reelId: String, categoryId: String?): DataResult<String?> = unavailable()
    override suspend fun loadMembership(reelId: String): DataResult<String?> = unavailable()
    override suspend fun libraryBatch(operation: String, ids: Set<String>, sourceId: String?, destinationId: String?): DataResult<BatchResult> = unavailable()
    override suspend fun resolveMedia(reelId: String, kind: MediaKind): DataResult<ResolvedMedia> = unavailable()
    override suspend fun loadReel(id: String): DataResult<Reel> = unavailable()
    override suspend fun lookupAliases(aliases: List<String>): DataResult<List<String>> = unavailable()
    override suspend fun saveNote(reelId: String, noteId: String, text: String): DataResult<List<ReelNote>> = unavailable()
    override suspend fun deleteNote(reelId: String, noteId: String): DataResult<List<ReelNote>> = unavailable()
}
