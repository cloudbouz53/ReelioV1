package com.boz.reeliov1

import android.content.res.Configuration
import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.width
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.espresso.Espresso
import androidx.test.platform.app.InstrumentationRegistry
import com.boz.reeliov1.data.*
import com.boz.reeliov1.data.library.*
import com.boz.reeliov1.ui.components.*
import com.boz.reeliov1.ui.screens.*
import com.boz.reeliov1.ui.theme.ReelioTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.util.Locale

private const val STAMP = "2026-10-25T12:00:00Z"
private const val A = "00000000-0000-4000-8000-000000000001"
private const val B = "00000000-0000-4000-8000-000000000002"
private const val R1 = "00000000-0000-4000-8000-000000000003"
private const val R2 = "00000000-0000-4000-8000-000000000004"
private const val R3 = "00000000-0000-4000-8000-000000000005"

private class UiLibraryRepository : LibraryRepository {
    var categories = listOf(LibraryCategory(A,"Ideas",2,STAMP,STAMP,1792929600000),LibraryCategory(B,"Learning",0,STAMP,STAMP))
    var reels = listOf(ReelItem(R1,"First Reel","Creator","YouTube",12000,STAMP,A),ReelItem(R2,"Second Reel","Creator","Instagram",24000,STAMP,A))
    var failure: DataFailure? = null
    var partial = false
    val committedChanges = kotlinx.coroutines.flow.MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    override val changes: kotlinx.coroutines.flow.Flow<Unit> get() = committedChanges
    val session = kotlinx.coroutines.flow.MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    override val sessionChanges: kotlinx.coroutines.flow.Flow<Unit> get() = session
    @Volatile var gate: CompletableDeferred<Unit>? = null
    @Volatile var nonCancellableGate: CompletableDeferred<Unit>? = null
    override suspend fun libraryCategories(query:String,recent:Boolean,cursor:String?):DataResult<CategoryPage> {
        delay(150)
        val unfiled = reels.count { it.categoryId == null }
        return failure?.let { DataResult.Failure(it) } ?: DataResult.Success(CategoryPage(categories.filter { it.name.contains(query,true) },null,categories.size,reels.size,unfiled,null))
    }
    override suspend fun libraryReels(categoryId:String,query:String,newest:Boolean,cursor:String?):DataResult<LibraryPage<ReelItem>> {
        if (categoryId != UNFILED && categories.none { it.id == categoryId }) return DataResult.Failure(DataFailure.NOT_FOUND)
        return failure?.let { DataResult.Failure(it) } ?: DataResult.Success(LibraryPage(reels.filter {
            (if(categoryId==UNFILED) it.categoryId==null else it.categoryId==categoryId) && it.title.contains(query,true)
        }.let { if(newest) it.sortedByDescending { r -> r.id } else it.sortedBy { r -> r.id } },null))
    }
    override suspend fun searchLibrary(query:String):DataResult<List<ReelItem>> = DataResult.Success(reels.filter { it.title.contains(query,true) })
    override suspend fun loadCategory(id:String):DataResult<Category> = failure?.let { DataResult.Failure(it) } ?: categories.find { it.id==id }?.let { DataResult.Success(Category(it.id,it.name,STAMP,STAMP)) } ?: DataResult.Failure(DataFailure.NOT_FOUND)
    override suspend fun createCategory(id:String,name:String):DataResult<Category> {
        gate?.await(); failure?.let { return DataResult.Failure(it) }; categories += LibraryCategory(id,name,0,STAMP,STAMP)
        return DataResult.Success(Category(id,name,STAMP,STAMP))
    }
    override suspend fun renameCategory(id:String,name:String):DataResult<Category> {
        gate?.await(); failure?.let { return DataResult.Failure(it) }; categories=categories.map { if(it.id==id) it.copy(name=name) else it }
        return DataResult.Success(Category(id,name,STAMP,STAMP))
    }
    override suspend fun setCategory(reelId:String,categoryId:String?):DataResult<String?> = DataResult.Failure(DataFailure.NOT_FOUND)
    override suspend fun loadMembership(reelId:String):DataResult<String?> = reels.find { it.id==reelId }?.let { DataResult.Success(it.categoryId) } ?: DataResult.Failure(DataFailure.NOT_FOUND)
    override suspend fun libraryBatch(operation:String,ids:Set<String>,sourceId:String?,destinationId:String?):DataResult<BatchResult> {
        nonCancellableGate?.let { withContext(NonCancellable) { it.await() } }
        gate?.await(); failure?.let { return DataResult.Failure(it) }
        val succeeded = if(partial) ids-setOf(R2) else ids
        when(operation) {
            "delete_categories" -> {
                categories=categories.filterNot { it.id in succeeded }
                reels=reels.map { if(it.categoryId in succeeded) it.copy(categoryId=null) else it }
            }
            "delete_reels" -> reels=reels.filterNot { it.id in succeeded }
            "move_reels" -> reels=reels.map { if(it.id in succeeded) it.copy(categoryId=destinationId) else it }
        }
        return DataResult.Success(BatchResult(succeeded,(ids-succeeded).associateWith { DataFailure.CONFLICT }))
    }
    override suspend fun resolveMedia(reelId:String,kind:MediaKind):DataResult<ResolvedMedia> = DataResult.Failure(DataFailure.MEDIA_UNAVAILABLE)
}

class LibraryUiInstrumentationTest {
    @get:Rule val compose = createComposeRule()
    private val repo = UiLibraryRepository()
    private lateinit var vm: LibraryViewModel
    private var category by mutableStateOf<String?>(null)
    private var openedReel: String? = null
    private var direction: LayoutDirection? = null
    private var backClicks = 0

    private fun show(language: AppLanguage = AppLanguage.ENGLISH, theme: ThemeMode = ThemeMode.LIGHT) {
        backClicks = 0
        compose.runOnUiThread { vm = LibraryViewModel(repo) }
        compose.setContent {
            val config = Configuration(LocalConfiguration.current).apply { setLocale(Locale.forLanguageTag(if(language==AppLanguage.ARABIC) "ar" else "en")) }
            val context = LocalContext.current.createConfigurationContext(config)
            CompositionLocalProvider(LocalConfiguration provides config, LocalContext provides context) {
                ReelioTheme(themeMode=theme,language=language) {
                    val currentDirection = LocalLayoutDirection.current
                    SideEffect { direction = currentDirection }
                    val notifications=remember { ReelioNotificationQueue() }
                    LaunchedEffect(Unit) { vm.notificationEvents.collect(notifications::enqueue) }
                    BackHandler(category!=null) { category=null }
                    Box(Modifier.fillMaxSize()) {
                        if(category==null) LibraryScreen(vm,{category=it},{openedReel=it})
                        else CategoryDetailsScreen(category!!,vm,{backClicks++;category=null},{openedReel=it}, onCategoryRenamed={category=it})
                        LibraryToastHost(notifications.current,notifications::dismiss,notifications::performAction)
                    }
                }
            }
        }
    }
    private fun waitText(text:String) { compose.waitUntil(10_000) { compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() } }
    private fun screenshot(name:String) {
        compose.waitForIdle()
        // Let compose animations (dialog enter, menu, toasts) run to completion on the test clock, then
        // give the window system real time to finish its own transitions before capturing.
        compose.mainClock.autoAdvance=false
        try { compose.mainClock.advanceTimeBy(1_500) } finally { compose.mainClock.autoAdvance=true }
        compose.waitForIdle()
        android.os.SystemClock.sleep(1_200)
        compose.waitForIdle()
        if (InstrumentationRegistry.getArguments().getString("captureScreenshots") != "true") return
        val instrumentation=InstrumentationRegistry.getInstrumentation()
        android.os.ParcelFileDescriptor.AutoCloseInputStream(
            instrumentation.uiAutomation.executeShellCommand("screencap -p /sdcard/Download/reelio-library-$name.png")
        ).use { it.readBytes() }
    }
    private fun inDialog(text:String) = hasText(text) and hasAnyAncestor(isDialog())
    private fun dialogNode(text:String) = compose.onNode(inDialog(text))
    private fun SemanticsNodeInteraction.bounds() = getUnclippedBoundsInRoot()
    private fun openMoveDialog(actions:String="Category actions",move:String="Move Reels") {
        compose.onNodeWithContentDescription(actions).performClick();compose.onNodeWithText(move).performClick()
        compose.waitUntil(10_000) { !vm.uiState.value.destinationsLoading && !vm.uiState.value.moveLoading && vm.uiState.value.moveReelsTarget!=null }
        compose.waitForIdle()
    }
    private fun openCategory(name:String="Ideas",first:String="First Reel") { waitText(name);compose.onNodeWithText(name).performClick();waitText(first) }
    private fun assertDp(expected:Int,actual:Dp,what:String) = assertEquals("$what: expected ${expected}dp, measured ${actual.value}dp",expected.toFloat(),actual.value,1f)

    @Test fun uncategorizedMenuRenameCreatesCategoryAndKeepsReels() {
        repo.reels = repo.reels.map { it.copy(categoryId = null) }
        show(); openCategory("Uncategorized")
        compose.onNodeWithContentDescription("Category actions").performClick()
        compose.onNodeWithText("Rename category").assertIsDisplayed()
        compose.onNodeWithText("Move Reels").assertIsDisplayed()
        compose.onNodeWithText("Delete category").assertIsDisplayed()
        screenshot("uncategorized-actions")
        compose.onNodeWithText("Rename category").performClick()
        compose.onNode(hasSetTextAction() and hasAnyAncestor(isDialog())).assertTextEquals("Uncategorized")
        compose.onNode(hasSetTextAction() and hasAnyAncestor(isDialog())).performTextReplacement("Favorites")
        compose.onNodeWithText("Save changes").performClick()
        compose.waitUntil(10_000) { category != null && category != UNFILED && vm.uiState.value.activeCategoryId == category }
        waitText("First Reel")
        compose.runOnIdle {
            assertEquals("Favorites", vm.uiState.value.activeCategory?.name)
            assertEquals(2, repo.reels.size)
            assertTrue(repo.reels.all { it.categoryId == category })
        }
        screenshot("uncategorized-renamed")
    }

    @Test fun uncategorizedMoveKeepsUnselectedReelsAndUsesChosenDestination() {
        repo.reels = repo.reels.map { it.copy(categoryId = null) }
        show(); openCategory("Uncategorized"); openMoveDialog()
        dialogNode("First Reel").performClick()
        dialogNode("Learning").performClick()
        dialogNode("Move 1 Reels").performClick()
        compose.waitUntil(10_000) { !vm.uiState.value.mutating && repo.reels.first { it.id == R1 }.categoryId == B }
        compose.runOnIdle {
            assertNull(repo.reels.first { it.id == R2 }.categoryId)
            assertEquals(UNFILED, category)
            assertEquals(2, repo.reels.size)
        }
        compose.onNodeWithText("Second Reel").assertIsDisplayed()
    }

    @Test fun uncategorizedDeleteExplainsReelRemovalAndReturnsToLibrary() {
        repo.reels = repo.reels.map { it.copy(categoryId = null) }
        show(); openCategory("Uncategorized")
        compose.onNodeWithContentDescription("Category actions").performClick()
        compose.onNodeWithText("Delete category").performClick()
        dialogNode("Reels currently in Uncategorized will be permanently removed from your Library.").assertIsDisplayed()
        screenshot("uncategorized-delete")
        dialogNode("Delete category").performClick()
        compose.waitUntil(10_000) { category == null }
        waitText("Ideas")
        compose.runOnIdle {
            assertTrue(repo.reels.isEmpty())
            assertEquals(setOf(A, B), repo.categories.map { it.id }.toSet())
        }
    }

    @Test fun loadingResolvesToCategoriesAndOpeningCategoryShowsCardsAndIdNavigation() {
        show(); waitText("Ideas"); screenshot("root-en-light")
        compose.onNodeWithText("Ideas").performClick(); waitText("First Reel")
        screenshot("category-en-light")
        compose.onNodeWithText("First Reel").performClick(); compose.runOnIdle { assertEquals(R1,openedReel) }
        compose.onNodeWithText("Second Reel").assertIsDisplayed()
    }
    @Test fun emptyLibraryAndEmptyCategoryUseReferenceStates() {
        repo.categories=emptyList();repo.reels=emptyList();show()
        waitText("Your Library is empty");screenshot("empty-en-light")
        compose.onNodeWithText("Create first category").assertIsDisplayed()
    }
    @Test fun createRenameAndCategoryDeleteConfirmationPreserveReels() {
        show();waitText("Ideas")
        compose.onNodeWithTag("library-new").performClick()
        compose.onAllNodesWithText("Create category").fetchSemanticsNodes().let { assertTrue(it.isNotEmpty()) }
        screenshot("create-en-light")
        compose.onNode(hasSetTextAction() and hasAnyAncestor(isDialog())).performTextInput("Custom")
        compose.onAllNodesWithText("Create category").onLast().performClick()
        // The input also contains "Custom" while the mutation/closing dialog is still active.
        // Wait for the committed card, not that transient text field, before trying to open it.
        compose.waitUntil(10_000) { !vm.uiState.value.isCreateCategoryDialogOpen && !vm.uiState.value.mutating &&
            vm.uiState.value.categories.any { it.name == "Custom" } }
        waitText("Custom");compose.onNodeWithText("Custom").performClick()
        waitText("No Reels in this category yet")
        compose.onNodeWithContentDescription("Category actions").performClick()
        compose.onNodeWithText("Rename category").performClick()
        screenshot("rename-en-light")
        compose.onNode(hasSetTextAction() and hasAnyAncestor(isDialog())).performTextReplacement("Renamed")
        compose.onNodeWithText("Save changes").performClick();waitText("Renamed")
        compose.onNodeWithContentDescription("Category actions").performClick()
        compose.onNodeWithText("Delete category").performClick()
        screenshot("delete-category-en-light")
        compose.onNodeWithText("Keep category").performClick()
        compose.onNodeWithContentDescription("Category actions").performClick()
        compose.onNodeWithText("Delete category").performClick()
        compose.onNodeWithText("Delete category",substring=false).performClick()
        waitText("Ideas");compose.runOnIdle { assertFalse(repo.categories.any { it.name=="Renamed" });assertEquals(2,repo.reels.size) }
    }
    @Test fun longPressMultiSelectBackThenMoveAndDelete() {
        show();waitText("Ideas");compose.onNodeWithText("Ideas").performClick();waitText("First Reel")
        compose.onNodeWithText("First Reel").performTouchInput { longClick() }
        compose.onNodeWithText("Second Reel").performClick()
        screenshot("selection-en-light")
        compose.runOnIdle { assertEquals(setOf(R1,R2),vm.uiState.value.selectedReelIds) }
        Espresso.pressBack();compose.runOnIdle { assertTrue(vm.uiState.value.selectedReelIds.isEmpty());assertEquals(A,category) }
        compose.onNodeWithText("First Reel").assertIsDisplayed();compose.onNodeWithContentDescription("Category actions").assertIsDisplayed()
        compose.onNodeWithContentDescription("Category actions").performClick();compose.onNodeWithText("Move Reels").performClick()
        screenshot("move-en-light")
        compose.onNode(hasText("First Reel") and hasAnyAncestor(isDialog())).performClick();compose.onNode(hasText("Learning") and hasAnyAncestor(isDialog())).performClick()
        compose.onNodeWithText("Move 1 Reels").performClick()
        compose.waitUntil(10_000) { repo.reels.find { it.id==R1 }?.categoryId==B && !vm.uiState.value.mutating }
        compose.onNodeWithText("Second Reel").performTouchInput { longClick() }
        compose.onNodeWithContentDescription("Delete").performClick();screenshot("delete-reels-en-light")
        compose.onNodeWithText("Delete",substring=false).performClick()
        compose.waitUntil(10_000) { repo.reels.none { it.id==R2 } }
        compose.runOnIdle { assertTrue(vm.uiState.value.selectedReelIds.isEmpty()) }
    }
    @Test fun failedDeleteKeepsSelectionAndPartialDeleteKeepsFailedReel() {
        show();waitText("Ideas");compose.onNodeWithText("Ideas").performClick();waitText("First Reel")
        compose.onNodeWithText("First Reel").performTouchInput { longClick() };compose.onNodeWithText("Second Reel").performClick()
        compose.runOnIdle { repo.failure=DataFailure.REDIS_UNAVAILABLE }
        compose.onNodeWithContentDescription("Delete").performClick();compose.onNodeWithText("Delete",substring=false).performClick()
        compose.waitUntil(10_000) { vm.uiState.value.operationFailure!=null }
        compose.runOnIdle { assertEquals(2,repo.reels.size);assertEquals(2,vm.uiState.value.selectedReelIds.size);repo.failure=null;repo.partial=true }
        compose.onNodeWithContentDescription("Delete").performClick();compose.onNodeWithText("Delete",substring=false).performClick()
        compose.waitUntil(10_000) { repo.reels.size==1 }
        compose.runOnIdle { assertEquals(R2,repo.reels.single().id);assertEquals(setOf(R2),vm.uiState.value.selectedReelIds) }
        screenshot("partial-failure-en-light")
    }
    @Test fun rootCategoryLongPressMultiSelectionBackAndDelete() {
        show();waitText("Ideas")
        compose.onNodeWithText("Ideas").performTouchInput { longClick() };compose.onNodeWithText("Learning").performClick()
        compose.runOnIdle { assertEquals(setOf(A,B),vm.uiState.value.selectedCategoryIds) }
        Espresso.pressBack();compose.runOnIdle { assertTrue(vm.uiState.value.selectedCategoryIds.isEmpty()) }
        compose.onNodeWithText("Ideas").performTouchInput { longClick() };compose.onNodeWithContentDescription("Delete").performClick()
        compose.onNodeWithText("Cancel").performClick();compose.runOnIdle { assertEquals(2,repo.categories.size) }
    }

    @Test fun rootUncategorizedUsesCategorySelectionAndMixedDeleteRemovesSelectedContents() {
        repo.reels += ReelItem(R3,"Loose Reel","Creator","YouTube",12000,STAMP,null)
        show();waitText("Uncategorized")
        compose.onNodeWithTag("category-$UNFILED").performTouchInput { longClick() }
        compose.onNodeWithTag("category-$UNFILED").assertIsSelected()
        compose.onNodeWithText("1 selected").assertIsDisplayed()
        compose.runOnIdle { assertEquals(setOf(UNFILED),vm.uiState.value.selectedCategoryIds) }
        compose.onNodeWithTag("category-$UNFILED").performClick()
        compose.runOnIdle { assertTrue(vm.uiState.value.selectedCategoryIds.isEmpty()) }

        compose.onNodeWithTag("category-$UNFILED").performTouchInput { longClick() }
        compose.onNodeWithText("Ideas").performClick()
        compose.onNodeWithText("2 selected").assertIsDisplayed()
        compose.runOnIdle { assertEquals(setOf(UNFILED,A),vm.uiState.value.selectedCategoryIds) }
        compose.onNodeWithContentDescription("Delete").performClick()
        compose.onNodeWithText("Delete selected items?").assertIsDisplayed()
        compose.onNode(hasText("Delete") and hasClickAction() and hasAnyAncestor(isDialog())).performClick()
        compose.waitUntil(10_000) { !vm.uiState.value.mutating && repo.categories.none { it.id==A } && repo.reels.none { it.id==R3 } }
        compose.runOnIdle {
            assertTrue(vm.uiState.value.selectedCategoryIds.isEmpty())
            assertTrue(repo.reels.none { it.id==R1 || it.id==R2 })
        }
        compose.onNodeWithText("Uncategorized").assertDoesNotExist()
    }
    // ---- C08 / C15 (U tier): failed multi-category contents delete never reports success ----
    @Test fun multiCategoryContentsDeleteFailureKeepsCategoriesAndNeverReportsSuccess() {
        repo.reels += ReelItem(R3,"Loose Reel","Creator","YouTube",12000,STAMP,B)
        show();waitText("Ideas")
        compose.onNodeWithText("Ideas").performTouchInput { longClick() }
        compose.onNodeWithText("Learning").performClick()
        compose.runOnIdle { assertEquals(setOf(A,B),vm.uiState.value.selectedCategoryIds) }
        compose.onNodeWithContentDescription("Delete").performClick()
        compose.onNodeWithText("Delete selected categories?").assertIsDisplayed()
        compose.runOnIdle { repo.failure=DataFailure.CONFLICT }
        compose.onNode(hasText("Delete") and hasClickAction() and hasAnyAncestor(isDialog())).performClick()
        compose.waitUntil(10_000) { vm.uiState.value.operationFailure!=null && !vm.uiState.value.mutating }
        compose.waitForIdle()
        // The busy state clears, both categories and every Reel survive, and no success is shown.
        compose.onNodeWithText("Ideas").assertIsDisplayed()
        compose.onNodeWithText("Learning").assertIsDisplayed()
        compose.onAllNodes(hasText("deleted",substring=true,ignoreCase=true)).assertCountEquals(0)
        compose.runOnIdle {
            assertEquals(setOf(A,B),repo.categories.map { it.id }.toSet())
            assertEquals(setOf(R1,R2,R3),repo.reels.map { it.id }.toSet())
            assertEquals(setOf(A,B),vm.uiState.value.selectedCategoryIds)
            repo.failure=null
        }
    }

    @Test fun lateStageContentsDeleteFailureRollsBackUiWithoutPartialSuccess() {
        repo.reels += ReelItem(R3,"Loose Reel","Creator","YouTube",12000,STAMP,B)
        show();waitText("Ideas")
        compose.onNodeWithText("Ideas").performTouchInput { longClick() }
        compose.onNodeWithText("Learning").performClick()
        compose.onNodeWithContentDescription("Delete").performClick()
        compose.onNodeWithText("Delete selected categories?").assertIsDisplayed()
        // Hold the content batch in flight, then fail it: the fake applies no mutation on a Failure,
        // so this is the latest point the UI can observe without a state-mutating fake. The router's
        // identity-stage atomicity is proven at R/F tier, not here.
        val gate=CompletableDeferred<Unit>()
        compose.runOnIdle { repo.gate=gate }
        compose.onNode(hasText("Delete") and hasClickAction() and hasAnyAncestor(isDialog())).performClick()
        compose.waitUntil(10_000) { vm.uiState.value.mutating }
        compose.runOnIdle { repo.failure=DataFailure.CONFLICT;gate.complete(Unit) }
        compose.waitUntil(10_000) { vm.uiState.value.operationFailure!=null && !vm.uiState.value.mutating }
        compose.waitForIdle()
        compose.onAllNodes(hasText("deleted",substring=true,ignoreCase=true)).assertCountEquals(0)
        compose.onNodeWithText("Ideas").assertIsDisplayed()
        compose.onNodeWithText("Learning").assertIsDisplayed()
        compose.runOnIdle {
            assertEquals("no category may be removed by a failed batch",setOf(A,B),repo.categories.map { it.id }.toSet())
            assertEquals("no Reel may disappear from a failed batch",setOf(R1,R2,R3),repo.reels.map { it.id }.toSet())
            assertTrue(vm.uiState.value.selectedCategoryIds.isNotEmpty())
            repo.gate=null;repo.failure=null
        }
    }

    @Test fun arabicRtlDarkDialogsAndMenusUseArabicResources() {
        show(AppLanguage.ARABIC,ThemeMode.DARK);waitText("Ideas");screenshot("root-ar-dark")
        compose.onNodeWithTag("library-new").performClick();screenshot("create-ar-dark")
        compose.onNodeWithText("إلغاء").performClick();compose.onNodeWithText("Ideas").performClick();waitText("First Reel")
        screenshot("category-ar-dark")
        compose.onNodeWithContentDescription("إجراءات الفئة").performClick();screenshot("menu-ar-dark")
        compose.onNodeWithText("إعادة تسمية الفئة").performClick();screenshot("rename-ar-dark")
        compose.onNodeWithText("إلغاء").performClick()
    }
    @Test fun englishDarkAndSystemThemeKeepContentUsable() {
        show(AppLanguage.ENGLISH,ThemeMode.DARK);waitText("Ideas");screenshot("root-en-dark")
        compose.onNodeWithText("Ideas").performClick();waitText("First Reel");screenshot("category-en-dark")
    }
    @Test fun backendFailureAndRecoveryShowRetryAndNoFakeCategories() {
        repo.failure=DataFailure.REDIS_UNAVAILABLE;show();waitText("Retry")
        screenshot("unavailable-en-light")
        compose.runOnIdle { assertTrue(vm.uiState.value.categories.isEmpty());repo.failure=null }
        compose.onNodeWithText("Retry").performClick();waitText("Ideas")
    }
    @Test fun parityCaptureEnglishLight() = captureParity(AppLanguage.ENGLISH,ThemeMode.LIGHT,"en-light")
    @Test fun parityCaptureEnglishDark() = captureParity(AppLanguage.ENGLISH,ThemeMode.DARK,"en-dark")
    @Test fun parityCaptureArabicLight() = captureParity(AppLanguage.ARABIC,ThemeMode.LIGHT,"ar-light")
    @Test fun parityCaptureArabicDark() = captureParity(AppLanguage.ARABIC,ThemeMode.DARK,"ar-dark")
    private fun captureParity(language:AppLanguage,theme:ThemeMode,suffix:String) {
        show(language,theme);waitText("Ideas")
        compose.runOnIdle { assertEquals(if(language==AppLanguage.ARABIC) LayoutDirection.Rtl else LayoutDirection.Ltr,direction) }
        screenshot("parity-root-$suffix")
        compose.runOnIdle { vm.openCreateCategoryDialog() };screenshot("parity-create-$suffix")
        compose.runOnIdle { vm.closeCreateCategoryDialog() };compose.onNodeWithText("Ideas").performClick();waitText("First Reel")
        screenshot("parity-category-$suffix")
        compose.onNodeWithTag("reel-$R1").performTouchInput { longClick() };compose.onNodeWithTag("reel-$R2").performClick();screenshot("parity-selection-$suffix")
        compose.onNodeWithContentDescription(if(language==AppLanguage.ARABIC) "إنهاء التحديد" else "Exit selection").performClick()
        val actions=if(language==AppLanguage.ARABIC) "إجراءات الفئة" else "Category actions"
        compose.onNodeWithContentDescription(actions).performClick();screenshot("parity-menu-$suffix")
        compose.onNodeWithText(if(language==AppLanguage.ARABIC) "إعادة تسمية الفئة" else "Rename category").performClick();screenshot("parity-rename-$suffix")
        compose.runOnIdle { vm.closeRenameCategoryDialog();vm.openDeleteCategoryDialog(repo.categories[0]) };screenshot("parity-delete-category-$suffix")
        compose.runOnIdle { vm.closeDeleteCategoryDialog();vm.openMoveReelsDialog(repo.categories[0]) }
        compose.waitUntil(10000) { !vm.uiState.value.destinationsLoading && !vm.uiState.value.moveLoading };screenshot("parity-move-$suffix")
    }

    // ---- W6 additions ----
    private fun reelIndex(vararg order:String) = order.map { dialogNode(it).bounds().top.value }
    @Test fun moveDialogListsFirstReelAboveSecondReelRegardlessOfPageSort() {
        show();openCategory()
        openMoveDialog()
        var (first,second)=reelIndex("First Reel","Second Reel")
        assertTrue("dialog: First Reel ($first) must be above Second Reel ($second)",first<second)
        compose.onNodeWithText("Cancel").performClick()
        compose.onNodeWithText("Newest").performClick();waitText("Oldest")
        compose.onNodeWithText("Oldest").performClick();waitText("Newest")
        openMoveDialog()
        reelIndex("First Reel","Second Reel").let { first=it[0];second=it[1] }
        assertTrue("dialog after sort toggle: First Reel ($first) must be above Second Reel ($second)",first<second)
    }
    @Test fun moveDialogVerticalSpacingMatchesReference() {
        show();openCategory();openMoveDialog()
        val r1=dialogNode("First Reel").bounds();val r2=dialogNode("Second Reel").bounds()
        val moveTo=dialogNode("Move to").bounds();val chip=dialogNode("Learning").bounds()
        val button=dialogNode("Move selected Reels").bounds()
        assertDp(8,r2.top-r1.bottom,"row gap")
        assertDp(17,moveTo.top-r2.bottom,"last row bottom -> 'Move to' top")
        assertDp(21,button.top-chip.bottom,"chips bottom -> primary button top")
    }
    @Test fun busyStateDoesNotShiftMoveAndRenameDialogs() {
        show();openCategory();openMoveDialog()
        val titleBefore=compose.onAllNodes(inDialog("Move Reels")).onFirst().bounds()
        val firstBefore=dialogNode("First Reel").bounds()
        dialogNode("First Reel").performClick();dialogNode("Learning").performClick()
        val gate=CompletableDeferred<Unit>();repo.gate=gate
        dialogNode("Move 1 Reels").performClick()
        compose.waitUntil(10_000) { vm.uiState.value.mutating }
        compose.waitForIdle()
        assertEquals(titleBefore,compose.onAllNodes(inDialog("Move Reels")).onFirst().bounds())
        assertEquals(firstBefore,dialogNode("First Reel").bounds())
        gate.complete(Unit);compose.waitUntil(10_000) { !vm.uiState.value.mutating }
        repo.gate=null
        compose.waitUntil(10_000) { compose.onAllNodes(inDialog("Move Reels")).fetchSemanticsNodes().isEmpty() }
        // rename dialog
        compose.onNodeWithContentDescription("Category actions").performClick();compose.onNodeWithText("Rename category").performClick()
        compose.waitForIdle()
        val renameBefore=compose.onAllNodes(inDialog("Rename category")).onFirst().bounds()
        compose.onNode(hasSetTextAction() and hasAnyAncestor(isDialog())).performTextReplacement("Busy")
        val gate2=CompletableDeferred<Unit>();repo.gate=gate2
        compose.onNodeWithText("Save changes").performClick()
        compose.waitUntil(10_000) { vm.uiState.value.mutating };compose.waitForIdle()
        assertEquals(renameBefore,compose.onAllNodes(inDialog("Rename category")).onFirst().bounds())
        gate2.complete(Unit);repo.gate=null
    }
    @Test fun failedCreateKeepsDialogAndNeverReportsSuccess() {
        show();waitText("Ideas")
        compose.onNodeWithTag("library-new").performClick()
        compose.onNode(hasSetTextAction() and hasAnyAncestor(isDialog())).performTextInput("Custom")
        compose.runOnIdle { repo.failure=DataFailure.REDIS_UNAVAILABLE }
        compose.onAllNodesWithText("Create category").onLast().performClick()
        compose.waitUntil(10_000) { vm.uiState.value.operationFailure!=null && !vm.uiState.value.mutating }
        compose.waitForIdle()
        compose.onNode(hasSetTextAction() and hasAnyAncestor(isDialog())).assertIsDisplayed()
        compose.onAllNodesWithText("Category created").assertCountEquals(0)
        compose.runOnIdle { assertTrue(vm.uiState.value.isCreateCategoryDialogOpen);assertTrue(vm.uiState.value.categories.none { it.name=="Custom" }) }
        assertTrue(repo.categories.none { it.name=="Custom" })
    }
    @Test fun failedMoveKeepsSelectionAndNeverReportsSuccess() {
        show();openCategory();openMoveDialog()
        dialogNode("First Reel").performClick();dialogNode("Learning").performClick()
        compose.runOnIdle { repo.failure=DataFailure.REDIS_UNAVAILABLE }
        dialogNode("Move 1 Reels").performClick()
        compose.waitUntil(10_000) { vm.uiState.value.operationFailure!=null && !vm.uiState.value.mutating }
        compose.waitForIdle()
        dialogNode("Move 1 Reels").assertIsDisplayed()
        compose.onAllNodes(hasText("moved to",substring=true,ignoreCase=true)).assertCountEquals(0)
        compose.runOnIdle {
            assertEquals(setOf(R1),vm.uiState.value.moveSelectedIds);assertEquals(B,vm.uiState.value.moveDestinationId)
            assertEquals(A,repo.reels.first { it.id==R1 }.categoryId)
        }
    }
    @Test fun failedRenameKeepsDialogAndNeverReportsSuccess() {
        show();openCategory()
        compose.onNodeWithContentDescription("Category actions").performClick();compose.onNodeWithText("Rename category").performClick()
        compose.onNode(hasSetTextAction() and hasAnyAncestor(isDialog())).performTextReplacement("Renamed")
        compose.runOnIdle { repo.failure=DataFailure.REDIS_UNAVAILABLE }
        compose.onNodeWithText("Save changes").performClick()
        compose.waitUntil(10_000) { vm.uiState.value.operationFailure!=null && !vm.uiState.value.mutating }
        compose.waitForIdle()
        compose.onNode(hasSetTextAction() and hasAnyAncestor(isDialog())).assertIsDisplayed()
        compose.onAllNodesWithText("Category renamed").assertCountEquals(0)
        compose.runOnIdle { assertNotNull(vm.uiState.value.renameCategoryTarget);assertEquals("Ideas",repo.categories.first { it.id==A }.name) }
    }
    @Test fun arabicRtlPutsMoveCheckboxOnRightAndBackArrowOnRight() {
        show(AppLanguage.ARABIC,ThemeMode.LIGHT);openCategory()
        val width=compose.onRoot().getUnclippedBoundsInRoot().width
        val back=compose.onNodeWithContentDescription("العودة إلى المكتبة").bounds()
        assertTrue("back arrow must be in the right half in RTL (left=${back.left}, width=$width)",back.left>width/2)
        openMoveDialog("إجراءات الفئة","نقل المقاطع")
        val row=compose.onNode(hasAnyAncestor(isDialog()) and hasText("First Reel"),useUnmergedTree=false).bounds()
        val title=compose.onNode(hasAnyAncestor(isDialog()) and hasText("First Reel"),useUnmergedTree=true).bounds()
        // checkbox (22dp) + 10dp spacer sit at the row's right (start) edge, so the title must end before them
        assertTrue("RTL: checkbox must be right of title (title.right=${title.right}, row.right=${row.right})",title.right<=row.right-32.dp+1.dp)
    }
    @Test fun backExitsRootSelectionWithoutLeavingLibrary() {
        show();waitText("Ideas")
        compose.onNodeWithText("Ideas").performTouchInput { longClick() }
        compose.runOnIdle { assertEquals(setOf(A),vm.uiState.value.selectedCategoryIds) }
        Espresso.pressBack()
        compose.runOnIdle { assertTrue(vm.uiState.value.selectedCategoryIds.isEmpty());assertNull(category) }
        compose.onNodeWithTag("library-new").assertIsDisplayed();compose.onNodeWithText("Ideas").assertIsDisplayed()
    }

    @Test fun externallyDeletedCategoryNavigatesBackExactlyOnce() {
        show();openCategory()
        compose.runOnIdle {
            // An external deletion reaches the app as a committed repository change, exactly like
            // the local-commit path; the ViewModel then reloads the root and the open category.
            repo.categories = repo.categories.filterNot { it.id == A }
            assertTrue(repo.committedChanges.tryEmit(Unit))
        }
        compose.waitUntil(10_000) { category == null }
        compose.waitUntil(10_000) { vm.uiState.value.categories.none { it.id == A } }
        compose.waitForIdle()
        assertEquals(1,backClicks)
        compose.onNodeWithText("Learning").assertIsDisplayed()
        compose.onNodeWithText("Ideas").assertDoesNotExist()
    }

    @Test fun externallyDeletedMoveCardCannotBeReselectedAndValidSelectionSurvives() {
        show();openCategory();openMoveDialog()
        dialogNode("First Reel").performClick();dialogNode("Second Reel").performClick()
        compose.runOnIdle {
            repo.reels = repo.reels.filterNot { it.id == R1 }
            assertTrue(repo.committedChanges.tryEmit(Unit))
        }
        compose.waitUntil(10_000) {
            vm.uiState.value.moveReels.map { it.id } == listOf(R2) && vm.uiState.value.moveSelectedIds == setOf(R2)
        }
        compose.waitForIdle()
        dialogNode("First Reel").assertDoesNotExist()
        dialogNode("Second Reel").assertIsDisplayed()
        compose.runOnIdle { vm.toggleMoveSelection(R1) }
        assertEquals(setOf(R2),vm.uiState.value.moveSelectedIds)
    }

    @Test fun accountSwitchDuringMoveValidationDiscardsStaleOutcomeAndSelection() {
        show();openCategory();openMoveDialog()
        dialogNode("First Reel").performClick()
        dialogNode("Learning").performClick()
        val release=CompletableDeferred<Unit>()
        compose.runOnIdle { repo.nonCancellableGate=release }
        dialogNode("Move 1 Reels").performClick()
        compose.waitUntil(10_000) { vm.uiState.value.mutating }

        // The owner boundary arrives while the old mutation is still suspended in the transport.
        compose.runOnIdle {
            repo.categories=listOf(LibraryCategory(A,"New Owner",1,STAMP,STAMP))
            repo.reels=listOf(ReelItem(R1,"New Owner Reel","Creator","YouTube",12000,STAMP,A))
            assertTrue(repo.session.tryEmit(Unit))
        }
        compose.waitUntil(10_000) { vm.uiState.value.categories.any { it.name=="New Owner" } }
        compose.runOnIdle {
            assertTrue("an account switch must clear the old selection",vm.uiState.value.moveSelectedIds.isEmpty())
            assertNull(vm.uiState.value.moveReelsTarget)
            assertNull(vm.uiState.value.operationFailure)
            assertNull(vm.uiState.value.activeCategoryId)
        }

        // Releasing the old owner's result must not surface an outcome or restore the selection.
        compose.runOnIdle { repo.nonCancellableGate=null; release.complete(Unit) }
        compose.waitUntil(10_000) { !vm.uiState.value.mutating }
        compose.waitForIdle()
        compose.runOnIdle {
            assertNull("a stale result must not report failure for the new owner",vm.uiState.value.operationFailure)
            assertTrue(vm.uiState.value.moveSelectedIds.isEmpty())
            assertEquals("New Owner",vm.uiState.value.categories.first().name)
        }
    }

    @Test fun systemThemeRendersLibraryAndCategory() {
        show(AppLanguage.ENGLISH,ThemeMode.SYSTEM);waitText("Ideas")
        compose.onNodeWithText("Ideas").performClick();waitText("First Reel")
        compose.onNodeWithContentDescription("Category actions").assertIsDisplayed()
    }

}
