package com.boz.reeliov1.navigation

object ReelioDestinations {
    // Top-level destinations (bottom navigation visible)
    const val HOME = "home"
    const val LIBRARY = "library"
    const val SETTINGS = "settings"

    // Home Subflow destinations (bottom navigation hidden)
    const val DUPLICATE_REEL = "duplicateReel"
    const val PROCESSING = "processing"
    const val CHOOSE_CATEGORY = "chooseCategory"
    const val PROCESSING_FAILURE = "processingFailure"

    // Details destination (accessible from Duplicate, Choose Category, and Library cards)
    const val VIDEO_DETAILS = "videoDetails/{reelId}"
    fun videoDetailsRoute(reelId: String) = "videoDetails/$reelId"

    // Category details destination
    const val CATEGORY_DETAILS = "library/category/{categoryId}"
    fun categoryRoute(id: String) = "library/category/$id"

    // Settings sub-destinations
    const val ACCOUNT = "account"
    const val DATA_MANAGEMENT = "data_management"
    const val RECOVERY = "recovery"
    const val THEME = "theme"
    const val APP_LANGUAGE = "app_language"
    const val CREDENTIALS_SECURITY = "credentials_security"
    const val PRIVACY_POLICY = "privacy_policy"
    const val HELP_SUPPORT = "help_support"
    const val ABOUT_REELIO = "about_reelio"
}
