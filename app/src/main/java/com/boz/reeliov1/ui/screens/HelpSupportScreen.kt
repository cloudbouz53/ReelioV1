package com.boz.reeliov1.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.boz.reeliov1.R
import com.boz.reeliov1.data.SettingsUiState
import com.boz.reeliov1.ui.components.ReelioFaqItem
import com.boz.reeliov1.ui.components.ReelioSectionLabel
import com.boz.reeliov1.ui.components.ReelioSettingsScaffold
import com.boz.reeliov1.ui.components.ReelioTextField
import com.boz.reeliov1.ui.icons.ReelioIcons
import com.boz.reeliov1.ui.theme.ReelioTheme

@Composable
fun HelpSupportScreen(
    state: SettingsUiState,
    onSearchQueryChange: (String) -> Unit,
    onToggleFaq: (Int) -> Unit,
    onBackClick: () -> Unit
) {
    val faqList = listOf(
        Pair(stringResource(R.string.faq_q1), stringResource(R.string.faq_a1)),
        Pair(stringResource(R.string.faq_q2), stringResource(R.string.faq_a2)),
        Pair(stringResource(R.string.faq_q3), stringResource(R.string.faq_a3)),
        Pair(stringResource(R.string.faq_q4), stringResource(R.string.faq_a4))
    )

    val filteredFaqList = if (state.helpSearchQuery.isBlank()) {
        faqList.mapIndexed { index, pair -> Triple(index, pair.first, pair.second) }
    } else {
        val query = state.helpSearchQuery.trim().lowercase()
        faqList.mapIndexedNotNull { index, pair ->
            if (pair.first.lowercase().contains(query) || pair.second.lowercase().contains(query)) {
                Triple(index, pair.first, pair.second)
            } else null
        }
    }

    ReelioSettingsScaffold(
        title = stringResource(R.string.screen_help_title),
        onBackClick = onBackClick
    ) {
        // Page Heading and Description
        Column(modifier = Modifier.padding(top = 8.dp)) {
            Text(
                text = stringResource(R.string.help_heading),
                style = ReelioTheme.typography.standardPageHeading,
                color = ReelioTheme.colors.foreground
            )
            Text(
                text = stringResource(R.string.help_description),
                style = ReelioTheme.typography.supportingText,
                color = ReelioTheme.colors.mutedForeground,
                modifier = Modifier.padding(top = 4.dp)
            )
        }

        // Help Search Field
        ReelioTextField(
            value = state.helpSearchQuery,
            onValueChange = onSearchQueryChange,
            placeholder = stringResource(R.string.search_help_placeholder),
            leadingIcon = ReelioIcons.Search,
            height = 52.dp
        )

        // FAQ Section
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            ReelioSectionLabel(text = stringResource(R.string.section_faq))

            filteredFaqList.forEach { (originalIndex, question, answer) ->
                ReelioFaqItem(
                    question = question,
                    answer = answer,
                    isExpanded = state.expandedFaqIndices.contains(originalIndex),
                    onToggle = { onToggleFaq(originalIndex) }
                )
            }
        }
    }
}
