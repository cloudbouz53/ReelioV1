package com.boz.reeliov1

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import com.boz.reeliov1.data.library.*
import com.boz.reeliov1.ui.components.LibraryThumbnail
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class ThumbnailPlaceholderInstrumentationTest {
    @get:Rule val compose = createComposeRule()

    @Test fun missingThumbnailKeepsPlaceholderWithoutResolvingALocalPath() {
        var resolved = false
        compose.setContent {
            Box(Modifier.size(112.dp, 84.dp).testTag("placeholder")) {
                LibraryThumbnail(ReelItem("restored-id", "Restored", "", "YouTube", null, "", null)) {
                    resolved = true
                    DataResult.Failure(DataFailure.MEDIA_UNAVAILABLE)
                }
            }
        }
        compose.onNodeWithTag("placeholder").assertExists()
        compose.onNodeWithContentDescription("Video thumbnail").assertDoesNotExist()
        compose.runOnIdle { assertFalse(resolved) }
    }
}
