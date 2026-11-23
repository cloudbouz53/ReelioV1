package com.boz.reeliov1.data

data class SettingsUiState(
    val themeMode: ThemeMode = ThemeMode.LIGHT,
    val appLanguage: AppLanguage = AppLanguage.ENGLISH,
    val openRouterKey: String = "",
    val isOpenRouterConfigured: Boolean = false,
    val isSavingCredential: Boolean = false,
    val credentialStorageError: Boolean = false,
    val isOpenRouterVisible: Boolean = false,
    val toastMessage: String? = null,
    val helpSearchQuery: String = "",
    val expandedFaqIndices: Set<Int> = emptySet(),
    val isLoaded: Boolean = false,
    /** The account the credential status belongs to. Never rendered; the screen resets typed input when it changes. */
    val ownerUid: String? = null
)
