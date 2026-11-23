package com.boz.reeliov1.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalConfiguration
import com.boz.reeliov1.data.AppLanguage
import com.boz.reeliov1.data.library.Reel
import com.boz.reeliov1.data.library.ReelItem
import com.boz.reeliov1.data.library.displayTitle

@Composable
private fun contentLanguage() = if (LocalConfiguration.current.locales[0].language == "ar")
    AppLanguage.ARABIC else AppLanguage.ENGLISH

@Composable
fun localizedReelTitle(reel: Reel): String = reel.displayTitle(contentLanguage())

@Composable
fun localizedReelTitle(reel: ReelItem): String = reel.displayTitle(contentLanguage())
