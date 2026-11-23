package com.boz.reeliov1.ui.components

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.boz.reeliov1.R
import com.boz.reeliov1.data.library.DataFailure
import com.boz.reeliov1.data.library.libraryFailureMessage
import com.boz.reeliov1.ui.theme.ReelioTheme

/** Zero-height overlay at the top edge of its slot: never shifts surrounding layout. */
@Composable
fun LibraryOperationProgress(visible: Boolean) {
    if (visible) {
        val label = stringResource(R.string.library_loading)
        Box(Modifier.fillMaxWidth().height(0.dp)) {
            LinearProgressIndicator(
                Modifier.fillMaxWidth().wrapContentHeight(Alignment.Top, unbounded = true)
                    .semantics { contentDescription = label },
                color = ReelioTheme.colors.primary, trackColor = ReelioTheme.colors.secondary)
        }
    }
}

@Composable
private fun LibraryInlineProgress() {
    val label = stringResource(R.string.library_loading)
    LinearProgressIndicator(Modifier.fillMaxWidth().padding(vertical = 4.dp).semantics { contentDescription = label },
        color = ReelioTheme.colors.primary, trackColor = ReelioTheme.colors.secondary)
}

@Composable
fun LibraryError(reason: DataFailure?, retry: () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(vertical = 16.dp)) {
        Text(stringResource(if (reason in listOf(null, DataFailure.BACKEND_UNAVAILABLE, DataFailure.REDIS_UNAVAILABLE,
            DataFailure.CONFIGURATION, DataFailure.PERSISTENCE, DataFailure.UNAUTHORIZED)) R.string.library_error_load else libraryFailureMessage(reason)), color = ReelioTheme.colors.foreground,
            style = ReelioTheme.typography.body)
        TextButton(onClick = retry) { Text(stringResource(R.string.library_load_retry)) }
    }
}

@Composable
fun LibraryPagingFooter(
    cursor: String?,
    loading: Boolean,
    failed: Boolean,
    more: () -> Unit,
    retry: () -> Unit,
    loadingContent: @Composable () -> Unit = { LibraryInlineProgress() }
) {
    if (failed) LibraryError(null, retry)
    else if (loading) loadingContent()
    else if (cursor != null) {
        // This item is composed only when it enters the lazy list viewport.
        LaunchedEffect(cursor) { more() }
    }
}
