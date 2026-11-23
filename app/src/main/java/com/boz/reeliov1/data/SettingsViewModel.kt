package com.boz.reeliov1.data

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.boz.reeliov1.R
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

class SettingsViewModel @JvmOverloads constructor(
    application: Application,
    private val preferences: SettingsPreferences = DataStoreSettingsPreferences(application.settingsDataStore),
    private val credentialStore: CredentialStore = EncryptedCredentialStore(application),
    private val credentialDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : AndroidViewModel(application) {

    private val initialCredentialStatus = runCatching { credentialStore.isOpenRouterConfigured() }

    private val _uiState = MutableStateFlow(
        SettingsUiState(
            isOpenRouterConfigured = initialCredentialStatus.getOrDefault(false),
            credentialStorageError = initialCredentialStatus.isFailure,
            isLoaded = false,
            ownerUid = runCatching { credentialStore.owner.currentUid() }.getOrNull(),
        )
    )
    val uiState: StateFlow<SettingsUiState> = _uiState.asStateFlow()

    init {
        // The screen outlives account switches, so its status is re-evaluated whenever the uid changes.
        viewModelScope.launch {
            credentialStore.owner.uidChanges.collect { uid ->
                val status = withContext(credentialDispatcher) { runCatching { credentialStore.isOpenRouterConfigured() } }
                _uiState.update {
                    it.copy(
                        ownerUid = uid,
                        openRouterKey = "",
                        isOpenRouterVisible = false,
                        isOpenRouterConfigured = status.getOrDefault(false),
                        credentialStorageError = status.isFailure,
                    )
                }
            }
        }
        viewModelScope.launch {
            combine(preferences.themeMode, preferences.appLanguage) { theme, lang ->
                Pair(theme, lang)
            }.collect { (theme, lang) ->
                _uiState.update { current ->
                    current.copy(
                        themeMode = theme,
                        appLanguage = lang,
                        isLoaded = true
                    )
                }
            }
        }
    }

    fun setThemeMode(mode: ThemeMode) {
        viewModelScope.launch {
            preferences.setThemeMode(mode)
            val toast = try {
                getApplication<Application>()?.getString(R.string.toast_theme_updated)
            } catch (_: Exception) {
                null
            } ?: "Theme updated"
            _uiState.update { it.copy(toastMessage = toast) }
        }
    }

    fun setAppLanguage(language: AppLanguage) {
        viewModelScope.launch {
            preferences.setAppLanguage(language)
            val toast = try {
                getApplication<Application>()?.getString(R.string.toast_language_updated)
            } catch (_: Exception) {
                null
            } ?: "App language updated"
            _uiState.update { it.copy(toastMessage = toast) }
        }
    }

    fun toggleOpenRouterKeyVisibility() {
        _uiState.update { it.copy(isOpenRouterVisible = !it.isOpenRouterVisible) }
    }

    fun saveOpenRouterKey(key: String) {
        if (key.isBlank() || _uiState.value.isSavingCredential) return
        val uid = _uiState.value.ownerUid
        persistCredential { credentialStore.setOpenRouterApiKey(key, uid ?: throw CredentialOwnerChangedException()) }
    }

    fun clearOpenRouterKey() {
        if (_uiState.value.isSavingCredential) return
        val uid = _uiState.value.ownerUid
        persistCredential { credentialStore.clearOpenRouterApiKey(uid ?: throw CredentialOwnerChangedException()) }
    }

    private fun persistCredential(write: () -> Unit) {
        _uiState.update { it.copy(isSavingCredential = true, toastMessage = null) }
        viewModelScope.launch {
            val result = withContext(credentialDispatcher + NonCancellable) {
                runCatching {
                    write()
                    credentialStore.isOpenRouterConfigured()
                }
            }
            _uiState.update {
                it.copy(
                    openRouterKey = "",
                    isOpenRouterVisible = false,
                    isSavingCredential = false,
                    isOpenRouterConfigured = result.getOrDefault(false),
                    credentialStorageError = result.isFailure,
                    toastMessage = credentialMessage(if (result.isSuccess) R.string.toast_credentials_saved
                        else R.string.error_credential_storage),
                )
            }
        }
    }

    private fun credentialMessage(resource: Int): String = try {
        getApplication<Application>().getString(resource)
    } catch (_: Exception) {
        if (resource == R.string.toast_credentials_saved) "Credentials saved securely"
        else "Secure credential storage is unavailable. Your changes were not saved."
    }

    fun dismissToast() {
        _uiState.update { it.copy(toastMessage = null) }
    }

    fun setHelpSearchQuery(query: String) {
        _uiState.update { it.copy(helpSearchQuery = query) }
    }

    fun toggleFaqExpanded(index: Int) {
        _uiState.update { current ->
            val updated = if (current.expandedFaqIndices.contains(index)) {
                current.expandedFaqIndices - index
            } else {
                current.expandedFaqIndices + index
            }
            current.copy(expandedFaqIndices = updated)
        }
    }
}
