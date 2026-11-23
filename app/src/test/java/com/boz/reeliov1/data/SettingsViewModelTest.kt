package com.boz.reeliov1.data

import android.app.Application
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SettingsViewModelTest {

    private val testDispatcher: TestDispatcher = StandardTestDispatcher()
    private lateinit var preferences: FakeSettingsPreferences
    private val owner = FakeCredentialOwner("A")
    private lateinit var credentialStore: InMemoryCredentialStore
    private lateinit var viewModel: SettingsViewModel

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        preferences = FakeSettingsPreferences()
        credentialStore = InMemoryCredentialStore(owner)

        val mockApp = object : Application() {}
        viewModel = SettingsViewModel(mockApp, preferences, credentialStore, testDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun initialStateLoadsPreferences() = runTest {
        advanceUntilIdle()
        val state = viewModel.uiState.value
        assertEquals(ThemeMode.SYSTEM, state.themeMode)
        assertEquals(AppLanguage.ENGLISH, state.appLanguage)
        assertFalse(state.isOpenRouterConfigured)
        assertFalse(state.isOpenRouterVisible)
        assertEquals("", state.openRouterKey)
        assertTrue(state.isLoaded)
    }

    @Test
    fun onlyTheOpenRouterCredentialExists() {
        val fields = SettingsUiState::class.java.declaredFields.map { it.name.lowercase() }
        assertTrue(fields.none { "groq" in it || "eleven" in it || "provider" in it })
        assertTrue(fields.any { it == "openrouterkey" })
        val storeMethods = CredentialStore::class.java.methods.map { it.name.lowercase() }
        assertTrue(storeMethods.none { "groq" in it || "eleven" in it })
        val vmMethods = SettingsViewModel::class.java.methods.map { it.name.lowercase() }
        assertTrue("no Check/Test action for any credential", vmMethods.none { "check" in it })
    }

    @Test
    fun themeSelectionUpdatesStateAndPersists() = runTest {
        advanceUntilIdle()

        viewModel.setThemeMode(ThemeMode.DARK)
        advanceUntilIdle()

        assertEquals(ThemeMode.DARK, viewModel.uiState.value.themeMode)
        assertNotNull(viewModel.uiState.value.toastMessage)
    }

    @Test
    fun languageSelectionUpdatesStateAndPersists() = runTest {
        advanceUntilIdle()

        viewModel.setAppLanguage(AppLanguage.ARABIC)
        advanceUntilIdle()

        assertEquals(AppLanguage.ARABIC, viewModel.uiState.value.appLanguage)
        assertNotNull(viewModel.uiState.value.toastMessage)
    }

    @Test
    fun visibilityToggleKeepsKeyMaskedByDefault() = runTest {
        advanceUntilIdle()

        assertFalse(viewModel.uiState.value.isOpenRouterVisible)
        viewModel.toggleOpenRouterKeyVisibility()
        assertTrue(viewModel.uiState.value.isOpenRouterVisible)
        viewModel.toggleOpenRouterKeyVisibility()
        assertFalse(viewModel.uiState.value.isOpenRouterVisible)
    }

    @Test
    fun saveKeyUpdatesSecureStoreAndUiState() = runTest {
        advanceUntilIdle()

        viewModel.saveOpenRouterKey("  sk-or-v1-mock_secret_12345  ")
        advanceUntilIdle()

        val state = viewModel.uiState.value
        assertEquals("", state.openRouterKey)
        assertTrue(state.isOpenRouterConfigured)
        assertEquals("sk-or-v1-mock_secret_12345", credentialStore.current()?.key)
        assertNotNull(state.toastMessage)
    }

    @Test
    fun blankSavePreservesKeyAndExplicitRemoveClearsIt() = runTest {
        viewModel.saveOpenRouterKey("synthetic-first")
        assertTrue(viewModel.uiState.value.isSavingCredential)
        assertFalse(viewModel.uiState.value.isOpenRouterConfigured)
        advanceUntilIdle()
        viewModel.saveOpenRouterKey("   ")
        advanceUntilIdle()
        assertTrue(credentialStore.current()?.key == "synthetic-first")
        viewModel.clearOpenRouterKey()
        advanceUntilIdle()
        assertFalse(credentialStore.isOpenRouterConfigured())
        assertFalse(viewModel.uiState.value.isOpenRouterConfigured)
    }

    @Test
    fun failedWriteOrVerificationNeverReportsConfigured() = runTest {
        for (failWrite in listOf(true, false)) {
            var saved = false
            val failed = object : CredentialStore {
                override val owner: CredentialOwner = FakeCredentialOwner("A")
                override fun current(): OwnedCredential? {
                    if (saved) throw CredentialStorageException()
                    return OwnedCredential("A", "")
                }
                override fun setOpenRouterApiKey(key: String, expectedUid: String) {
                    if (failWrite) throw CredentialStorageException()
                    saved = true
                }
                override fun clearOpenRouterApiKey(expectedUid: String) = Unit
            }
            val vm = SettingsViewModel(object : Application() {}, preferences, failed, testDispatcher)
            vm.saveOpenRouterKey("synthetic-write-failure")
            assertTrue(vm.uiState.value.isSavingCredential)
            advanceUntilIdle()
            assertFalse(vm.uiState.value.isSavingCredential)
            assertFalse(vm.uiState.value.isOpenRouterConfigured)
            assertTrue(vm.uiState.value.credentialStorageError)
            assertTrue(vm.uiState.value.openRouterKey.isEmpty())
            assertTrue(vm.uiState.value.toastMessage != "Credentials saved securely")
        }
    }

    @Test
    fun reinitializedSettingsReportsConfiguredWithoutRenderingSecret() = runTest {
        credentialStore.setOpenRouterApiKey("synthetic-hidden-key", "A")
        val vm = SettingsViewModel(object : Application() {}, preferences, credentialStore, testDispatcher)
        advanceUntilIdle()
        assertTrue(vm.uiState.value.isOpenRouterConfigured)
        assertTrue(vm.uiState.value.openRouterKey.isEmpty())
    }

    @Test
    fun statusFollowsTheAuthenticatedAccount() = runTest {
        credentialStore.setOpenRouterApiKey("KA", "A")
        val vm = SettingsViewModel(object : Application() {}, preferences, credentialStore, testDispatcher)
        advanceUntilIdle()
        assertTrue(vm.uiState.value.isOpenRouterConfigured)
        owner.uid = "B"
        advanceUntilIdle()
        assertFalse("B has no key", vm.uiState.value.isOpenRouterConfigured)
        assertEquals("B", vm.uiState.value.ownerUid)
        owner.uid = "A"
        advanceUntilIdle()
        assertTrue("A's key is restored", vm.uiState.value.isOpenRouterConfigured)
        owner.uid = null
        advanceUntilIdle()
        assertFalse(vm.uiState.value.isOpenRouterConfigured)
        assertNull(vm.uiState.value.ownerUid)
    }

    @Test
    fun saveSubmittedForAAfterSwitchToBIsRejectedAndChangesNothing() = runTest {
        advanceUntilIdle()
        owner.uid = "B" // the flow has not been delivered yet: the screen still believes A
        viewModel.saveOpenRouterKey("synthetic-for-a")
        advanceUntilIdle()
        assertFalse(viewModel.uiState.value.isOpenRouterConfigured)
        assertTrue(viewModel.uiState.value.credentialStorageError)
        assertEquals("Secure credential storage is unavailable. Your changes were not saved.", viewModel.uiState.value.toastMessage)
        assertEquals("", credentialStore.current()?.key)
        owner.uid = "A"
        assertEquals("", credentialStore.current()?.key)
    }

    @Test
    fun signedOutSaveIsRejected() = runTest {
        owner.uid = null
        advanceUntilIdle()
        viewModel.saveOpenRouterKey("synthetic-signed-out")
        advanceUntilIdle()
        assertFalse(viewModel.uiState.value.isOpenRouterConfigured)
        owner.uid = "A"
        assertEquals("", credentialStore.current()?.key)
    }

    @Test
    fun dismissToastClearsMessage() = runTest {
        advanceUntilIdle()
        viewModel.setThemeMode(ThemeMode.LIGHT)
        advanceUntilIdle()
        assertNotNull(viewModel.uiState.value.toastMessage)

        viewModel.dismissToast()
        assertNull(viewModel.uiState.value.toastMessage)
    }

    @Test
    fun helpFaqSearchAndExpand() = runTest {
        advanceUntilIdle()

        viewModel.setHelpSearchQuery("arabic")
        assertEquals("arabic", viewModel.uiState.value.helpSearchQuery)

        viewModel.toggleFaqExpanded(0)
        assertTrue(viewModel.uiState.value.expandedFaqIndices.contains(0))

        viewModel.toggleFaqExpanded(0)
        assertFalse(viewModel.uiState.value.expandedFaqIndices.contains(0))
    }
}
