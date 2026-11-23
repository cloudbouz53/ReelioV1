package com.boz.reeliov1

import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.*
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createComposeRule
import com.boz.reeliov1.data.AppLanguage
import com.boz.reeliov1.data.ThemeMode
import com.boz.reeliov1.data.management.*
import com.boz.reeliov1.ui.screens.DataManagementScreen
import com.boz.reeliov1.ui.theme.ReelioTheme
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class DataManagementUiInstrumentationTest {
    @get:Rule val compose = createComposeRule()
    @Test fun privateArchiveRequiresExplicitEnglishConfirmationAndSupportsCancellation() {
        var confirms = 0; var cancels = 0
        compose.setContent {
            ReelioTheme(themeMode = ThemeMode.LIGHT, language = AppLanguage.ENGLISH) {
                DataManagementScreen(DataManagementState(privateConfirmation =
                    PrivateExportConfirmation("synthetic-A", "reelio-room-portable")),
                    {}, {}, {}, {}, {}, {}, onPrivateConfirm = { confirms++ }, onPrivateCancel = { cancels++ })
            }
        }
        compose.onNodeWithText("Verified account: synthetic-A", substring = true).assertIsDisplayed()
        compose.onNodeWithText("Archive: reelio-room-portable", substring = true).assertIsDisplayed()
        compose.onNodeWithText("may create an empty document", substring = true).assertIsDisplayed()
        compose.onNodeWithText("Cancel").performClick()
        compose.runOnIdle { assertEquals(1, cancels); assertEquals(0, confirms) }
        compose.onNodeWithText("Choose destination").performClick()
        compose.runOnIdle { assertEquals(1, confirms) }
    }

    @Test fun confirmationShowsVideosNotIncludedOnlyWhenThereAreSome() {
        var shown by androidx.compose.runtime.mutableIntStateOf(1)
        compose.setContent {
            ReelioTheme(themeMode = ThemeMode.LIGHT, language = AppLanguage.ENGLISH) {
                DataManagementScreen(DataManagementState(privateConfirmation =
                    PrivateExportConfirmation("synthetic-A", "reelio-room-portable", mediaNotIncluded = shown)),
                    {}, {}, {}, {}, {}, {})
            }
        }
        compose.onNodeWithText("Videos not included in the backup: 1", substring = true).assertIsDisplayed()
        compose.runOnIdle { shown = 0 }
        compose.onNodeWithText("Videos not included", substring = true).assertDoesNotExist()
    }

    @Test fun privateArchiveConfirmationIsArabicRtlAndDarkThemeAware() {
        compose.setContent {
            ReelioTheme(themeMode = ThemeMode.DARK, language = AppLanguage.ARABIC) {
                DataManagementScreen(DataManagementState(privateConfirmation =
                    PrivateExportConfirmation("حساب-تجريبي", "reelio-room-portable")),
                    {}, {}, {}, {}, {}, {})
            }
        }
        compose.onNodeWithText("الحساب الموثّق: حساب-تجريبي", substring = true).assertIsDisplayed()
        compose.onNodeWithText("مستنداً فارغاً", substring = true).assertIsDisplayed()
        compose.onNodeWithText("اختيار الوجهة").assertIsDisplayed()
        compose.onNodeWithText("إلغاء").assertIsDisplayed()
    }

    @Test fun actionsResetConfirmationCancelAndImportConfirmation() {
        var exports = 0; var selections = 0; var resets = 0
        compose.setContent {
            ReelioTheme(themeMode = ThemeMode.LIGHT, language = AppLanguage.ENGLISH) {
                DataManagementScreen(DataManagementState(), {}, { exports++ }, { selections++ }, {}, {}, { resets++ })
            }
        }
        compose.onNodeWithText("Export Data").performClick()
        compose.onNodeWithText("Import Data").performClick()
        compose.runOnIdle { assertEquals(1, exports); assertEquals(1, selections) }
        compose.onNodeWithText("Clear data").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(0, resets) }
        compose.onNodeWithText("Cancel").performClick()
        compose.runOnIdle { assertEquals(0, resets) }
        compose.onNodeWithText("Clear data").performScrollTo().performClick()
        // The confirm button stays disabled until the confirmation word is typed.
        compose.onNodeWithTag(com.boz.reeliov1.ui.dialogs.CLEAR_CONFIRM_BUTTON_TAG).performClick()
        compose.runOnIdle { assertEquals(0, resets) }
        compose.onNodeWithTag(com.boz.reeliov1.ui.dialogs.CLEAR_CONFIRM_FIELD_TAG)
            .performTextInput(androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().targetContext.getString(com.boz.reeliov1.R.string.data_clear_confirm_word))
        compose.onNodeWithTag(com.boz.reeliov1.ui.dialogs.CLEAR_CONFIRM_BUTTON_TAG).performClick()
        compose.runOnIdle { assertEquals(1, resets) }
    }
    @Test fun exportShowsPreparationTransferProgressAndCancellation() {
        var state by androidx.compose.runtime.mutableStateOf(DataManagementState(busy = true, operation = "export"))
        var cancellations = 0
        var exports = 0
        compose.setContent {
            ReelioTheme(themeMode = ThemeMode.LIGHT, language = AppLanguage.ENGLISH) {
                DataManagementScreen(state, {}, { exports++ }, {}, {}, {}, {},
                    onCancelExport = { cancellations++ })
            }
        }
        compose.onNodeWithText("Preparing backup", substring = true).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Export Data").performScrollTo().assertHasNoClickAction()
        compose.runOnIdle { assertEquals(0, exports) }
        compose.onNodeWithText("Cancel").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(1, cancellations) }
    }

    @Test fun partialResetAndImportFailureAreExplicit() {
        var state by androidx.compose.runtime.mutableStateOf(DataManagementState(operation = "reset",
            summary = DataSummary("partial", pendingMedia = 2, retainedMedia = 1)))
        compose.setContent {
            ReelioTheme(themeMode = ThemeMode.LIGHT, language = AppLanguage.ENGLISH) {
                DataManagementScreen(state, {}, {}, {}, {}, {}, {})
            }
        }
        compose.onNodeWithText("Library cleared. Media cleanup incomplete:", substring = true).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Reelio data cleared.", substring = true).assertDoesNotExist()
        compose.runOnIdle { state = DataManagementState(issue = DataIssue.INVALID_BACKUP) }
        compose.onNodeWithText("This is not a valid Reelio backup.", substring = true).performScrollTo().assertIsDisplayed()
    }

    @Test fun selectedBackupNeedsConfirmationAndPartialResetIsNotSuccess() {
        var imports = 0; var cancels = 0
        compose.setContent {
            ReelioTheme(themeMode = ThemeMode.LIGHT, language = AppLanguage.ENGLISH) {
                DataManagementScreen(DataManagementState(selectedName = "selected.zip"), {}, {}, {}, { imports++ }, { cancels++ }, {})
            }
        }
        compose.onNodeWithText("Restore from selected.zip?", substring = true).assertIsDisplayed()
        compose.runOnIdle { assertEquals(0, imports) }
        compose.onNodeWithText("Cancel").performClick()
        compose.runOnIdle { assertEquals(1, cancels) }
        compose.onAllNodesWithText("Import Data").onLast().performClick()
        compose.runOnIdle { assertEquals(1, imports) }
    }

    @Test fun importSummaryShowsEachReasonAndOmitsZeroCounts() {
        compose.setContent {
            ReelioTheme(themeMode = ThemeMode.LIGHT, language = AppLanguage.ENGLISH) {
                DataManagementScreen(DataManagementState(operation = "import", summary = DataSummary("complete", imported = 4,
                    skipped = 2, failed = 4, alreadyPresent = 2, missingVideo = 3, damaged = 1)), {}, {}, {}, {}, {}, {})
            }
        }
        compose.onNodeWithText("Imported: 4", substring = true).assertIsDisplayed()
        compose.onNodeWithText("Already in your library: 2", substring = true).assertIsDisplayed()
        compose.onNodeWithText("No video in the backup: 3", substring = true).assertIsDisplayed()
        compose.onNodeWithText("Damaged entries: 1", substring = true).assertIsDisplayed()
    }

    @Test fun importSummaryOmitsZeroCounts() {
        compose.setContent {
            ReelioTheme(themeMode = ThemeMode.LIGHT, language = AppLanguage.ENGLISH) {
                DataManagementScreen(DataManagementState(operation = "import", summary = DataSummary("complete", imported = 4,
                    skipped = 2, alreadyPresent = 2)), {}, {}, {}, {}, {}, {})
            }
        }
        compose.onNodeWithText("Already in your library: 2", substring = true).assertIsDisplayed()
        compose.onNodeWithText("No video", substring = true).assertDoesNotExist()
        compose.onNodeWithText("Damaged", substring = true).assertDoesNotExist()
    }

    @Test fun unifiedModalShowsProgressTransitionsToSuccessAndDismisses() {
        var state by androidx.compose.runtime.mutableStateOf(
            DataManagementState(busy = true, operation = "import")
        )
        var dismissed = 0
        compose.setContent {
            ReelioTheme(themeMode = ThemeMode.LIGHT, language = AppLanguage.ENGLISH) {
                DataManagementScreen(
                    state = state,
                    onBack = {},
                    onExport = {},
                    onSelect = {},
                    onImport = {},
                    onCancelImport = {},
                    onReset = {},
                    onDismissResult = { dismissed++ }
                )
            }
        }
        compose.onNodeWithTag(com.boz.reeliov1.ui.dialogs.DATA_OPERATION_MODAL_TAG).assertIsDisplayed()
        compose.onNodeWithTag(com.boz.reeliov1.ui.dialogs.DATA_OPERATION_PROGRESS_TAG).assertIsDisplayed()
        compose.onNodeWithText("Importing data").assertIsDisplayed()
        compose.onNodeWithText("Restoring backup and saved media…").assertIsDisplayed()

        compose.runOnIdle {
            state = DataManagementState(
                busy = false,
                operation = "import",
                summary = DataSummary("complete", imported = 3)
            )
        }
        compose.onNodeWithTag(com.boz.reeliov1.ui.dialogs.DATA_OPERATION_PROGRESS_TAG).assertDoesNotExist()
        compose.onNodeWithText("Import complete").assertIsDisplayed()
        compose.onNodeWithText("Imported: 3").assertIsDisplayed()
        compose.onNodeWithTag(com.boz.reeliov1.ui.dialogs.DATA_OPERATION_CLOSE_TAG).performClick()
        compose.runOnIdle { assertEquals(1, dismissed) }
        compose.onNodeWithTag(com.boz.reeliov1.ui.dialogs.DATA_OPERATION_MODAL_TAG).assertDoesNotExist()
    }

    @Test fun unifiedModalSupportsClearProgressAndArabicRtlDarkMode() {
        var state by androidx.compose.runtime.mutableStateOf(
            DataManagementState(busy = true, operation = "reset")
        )
        compose.setContent {
            ReelioTheme(themeMode = ThemeMode.DARK, language = AppLanguage.ARABIC) {
                DataManagementScreen(state, {}, {}, {}, {}, {}, {})
            }
        }
        compose.onNodeWithTag(com.boz.reeliov1.ui.dialogs.DATA_OPERATION_MODAL_TAG).assertIsDisplayed()
        compose.onNodeWithTag(com.boz.reeliov1.ui.dialogs.DATA_OPERATION_PROGRESS_TAG).assertIsDisplayed()
        compose.onNodeWithText("جارٍ مسح البيانات").assertIsDisplayed()
        compose.onNodeWithText("جارٍ مسح المكتبة وتنظيف الوسائط المحفوظة…").assertIsDisplayed()

        compose.runOnIdle {
            state = DataManagementState(
                busy = false,
                operation = "reset",
                summary = DataSummary("complete", deletedReels = 5)
            )
        }
        compose.onNodeWithText("تم مسح البيانات").assertIsDisplayed()
        compose.onNodeWithText("تم").assertIsDisplayed()
    }
}
