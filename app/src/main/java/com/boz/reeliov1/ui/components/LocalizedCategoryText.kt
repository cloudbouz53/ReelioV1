package com.boz.reeliov1.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import com.boz.reeliov1.R
import com.boz.reeliov1.data.library.UNFILED

@Composable
fun localizedSystemCategoryName(id: String, fallback: String): String =
    if (id == UNFILED) stringResource(R.string.library_unfiled) else fallback

@Composable
fun localizedSystemCategoryDescription(id: String, fallback: String): String =
    if (id == UNFILED) stringResource(R.string.library_unfiled_description) else fallback
