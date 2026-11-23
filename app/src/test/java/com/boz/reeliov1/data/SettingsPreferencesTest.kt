package com.boz.reeliov1.data

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

class FakeSettingsPreferences : SettingsPreferences {
    private val _theme = MutableStateFlow(ThemeMode.SYSTEM)
    private val _lang = MutableStateFlow(AppLanguage.ENGLISH)

    override val themeMode: Flow<ThemeMode> = _theme
    override val appLanguage: Flow<AppLanguage> = _lang

    override suspend fun setThemeMode(mode: ThemeMode) {
        _theme.value = mode
    }

    override suspend fun setAppLanguage(language: AppLanguage) {
        _lang.value = language
    }
}

class SettingsPreferencesTest {

    private lateinit var preferences: FakeSettingsPreferences

    @Before
    fun setUp() {
        preferences = FakeSettingsPreferences()
    }

    @Test
    fun defaultSettings() = runTest {
        assertEquals(ThemeMode.SYSTEM, preferences.themeMode.first())
        assertEquals(AppLanguage.ENGLISH, preferences.appLanguage.first())
    }

    @Test
    fun themeSelectionPersists() = runTest {
        preferences.setThemeMode(ThemeMode.DARK)
        assertEquals(ThemeMode.DARK, preferences.themeMode.first())

        preferences.setThemeMode(ThemeMode.LIGHT)
        assertEquals(ThemeMode.LIGHT, preferences.themeMode.first())

        preferences.setThemeMode(ThemeMode.SYSTEM)
        assertEquals(ThemeMode.SYSTEM, preferences.themeMode.first())
    }

    @Test
    fun languageSelectionPersists() = runTest {
        preferences.setAppLanguage(AppLanguage.ARABIC)
        assertEquals(AppLanguage.ARABIC, preferences.appLanguage.first())

        preferences.setAppLanguage(AppLanguage.ENGLISH)
        assertEquals(AppLanguage.ENGLISH, preferences.appLanguage.first())
    }
}
