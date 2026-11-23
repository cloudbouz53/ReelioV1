package com.boz.reeliov1.ui.icons

import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp

/**
 * Reelio Icon registry delegating to exact Hugeicons Stroke Rounded ImageVectors.
 */
object ReelioIcons {

    // 1. User Circle (hgi-user-circle)
    val UserCircle: ImageVector get() = Hugeicons.UserCircle

    // 2. Arrow Left (hgi-arrow-left-01)
    val ArrowLeft: ImageVector get() = Hugeicons.ArrowLeft01

    // 3. Arrow Right (hgi-arrow-right-01)
    val ArrowRight: ImageVector get() = Hugeicons.ArrowRight01

    // 4. Sun (hgi-sun-03)
    val Sun: ImageVector get() = Hugeicons.Sun03

    // 5. Language Circle (hgi-language-circle)
    val LanguageCircle: ImageVector get() = Hugeicons.LanguageCircle

    // 6. Settings (hgi-settings-02)
    val Settings: ImageVector get() = Hugeicons.Settings02

    // 7. Plug (hgi-plug-01)
    val Plug: ImageVector get() = Hugeicons.Plug01

    // 8. Key (hgi-key-01)
    val Key: ImageVector get() = Hugeicons.Key01

    // 9. Database (hgi-database)
    val Database: ImageVector get() = Hugeicons.Database

    // 10. Help Circle (hgi-help-circle)
    val HelpCircle: ImageVector get() = Hugeicons.HelpCircle

    // 11. Shield (hgi-shield-01)
    val Shield: ImageVector get() = Hugeicons.Shield01

    // Shield 02 (hgi-shield-02)
    val ShieldSecurity: ImageVector get() = Hugeicons.Shield02

    // 12. Information Circle (hgi-information-circle)
    val InformationCircle: ImageVector get() = Hugeicons.InformationCircle

    // 13. Computer Settings (hgi-computer-settings)
    val ComputerSettings: ImageVector get() = Hugeicons.ComputerSettings

    // 14. Moon (hgi-moon-02)
    val Moon: ImageVector get() = Hugeicons.Moon02

    // 15. Arrow Up/Down (hgi-arrow-up-down)
    val ArrowUpDown: ImageVector get() = Hugeicons.ArrowUpDown

    // 16. Sparkles (hgi-sparkles)
    val Sparkles: ImageVector get() = Hugeicons.Sparkles

    // 17. Hard Drive (hgi-hard-drive)
    val HardDrive: ImageVector get() = Hugeicons.HardDrive

    // 18. Download (hgi-download-04)
    val Download: ImageVector get() = Hugeicons.Download04

    // 19. Audio Wave (hgi-audio-wave-01)
    val AudioWave: ImageVector get() = Hugeicons.AudioWave01

    // 20. Lock (hgi-lock-key)
    val Lock: ImageVector get() = Hugeicons.LockKey
    val LockKey: ImageVector get() = Hugeicons.LockKey

    // 21. Folder Time (hgi-folder-time / FolderClock)
    val FolderTime: ImageVector get() = Hugeicons.FolderClock
    val FolderClock: ImageVector get() = Hugeicons.FolderClock

    // 22. Delete (hgi-delete-02)
    val Delete: ImageVector get() = Hugeicons.Delete02

    // 23. Search (hgi-search-01)
    val Search: ImageVector get() = Hugeicons.Search01

    // 24. Arrow Down (hgi-arrow-down-01)
    val ArrowDown: ImageVector get() = Hugeicons.ArrowDown01

    // 25. Stethoscope (hgi-stethoscope)
    val Stethoscope: ImageVector get() = Hugeicons.Stethoscope

    // 26. Bookmark Check (hgi-bookmark-check-01)
    val BookmarkCheck: ImageVector get() = Hugeicons.BookmarkCheck01

    // 27. Eye / View (hgi-eye / hgi-view)
    val Eye: ImageVector get() = Hugeicons.Eye
    val View: ImageVector get() = Hugeicons.View

    // 28. Eye Off / View Off (hgi-eye-off / hgi-view-off)
    val EyeOff: ImageVector get() = Hugeicons.EyeOff
    val ViewOff: ImageVector get() = Hugeicons.ViewOff

    // 29. Check Circle (hgi-checkmark-circle-02)
    val CheckCircle: ImageVector get() = Hugeicons.CheckmarkCircle02
    val CancelCircle: ImageVector get() = Hugeicons.CancelCircle

    // 30. Loading (hgi-loading-03)
    val Loading: ImageVector get() = Hugeicons.Loading03

    // 31. Home (hgi-home-01)
    val Home: ImageVector get() = Hugeicons.Home01

    // 32. Library / All Bookmark (hgi-all-bookmark)
    val Library: ImageVector get() = Hugeicons.AllBookmark

    // 33. Library Flow Icons
    val Add: ImageVector get() = Hugeicons.Add01
    val Cancel: ImageVector get() = Hugeicons.Cancel01
    val Checkmark: ImageVector get() = Hugeicons.Checkmark01
    val MoreVertical: ImageVector get() = Hugeicons.MoreVertical
    val Folder: ImageVector get() = Hugeicons.Folder01
    val FolderAdd: ImageVector get() = Hugeicons.FolderAdd
    val FolderDetails: ImageVector get() = Hugeicons.FolderDetails
    val Edit: ImageVector get() = Hugeicons.Edit02
    val Move: ImageVector get() = Hugeicons.Move01
    val Play: ImageVector get() = Hugeicons.Play
    val Wallet: ImageVector get() = Hugeicons.Wallet01
    val Task: ImageVector get() = Hugeicons.Task01
    val BookOpen: ImageVector get() = Hugeicons.BookOpen01
    val HeartCheck: ImageVector get() = Hugeicons.HeartCheck
    val Bulb: ImageVector get() = Hugeicons.Bulb
    val Youtube: ImageVector get() = Hugeicons.Youtube
    val TextAlignLeft: ImageVector get() = Hugeicons.TextAlignLeft
    val CheckList: ImageVector get() = Hugeicons.CheckList
    val Layers: ImageVector get() = Hugeicons.Layers01
    val Tag: ImageVector get() = Hugeicons.Tag01
    val ChartLineData: ImageVector get() = Hugeicons.ChartLineData01
    val ChartIncrease: ImageVector get() = Hugeicons.ChartIncrease
    val Safe: ImageVector get() = Hugeicons.Safe
    val Clock: ImageVector get() = Hugeicons.Clock04
    val Alert: ImageVector get() = Hugeicons.Alert02
    val Brain: ImageVector get() = Hugeicons.Brain02
    val SearchEmpty: ImageVector get() = Hugeicons.Search02

    // 34. Home Flow Icons
    val Link01: ImageVector get() = Hugeicons.Link01
    val Link02: ImageVector get() = Hugeicons.Link02
    val Clipboard: ImageVector get() = Hugeicons.Clipboard
    val AlertCircle: ImageVector get() = Hugeicons.AlertCircle
    val Share01: ImageVector get() = Hugeicons.Share01
    val AddCircle: ImageVector get() = Hugeicons.AddCircle
    val Copy01: ImageVector get() = Hugeicons.Copy01
    val ArrowUpRight01: ImageVector get() = Hugeicons.ArrowUpRight01
    val Tick02: ImageVector get() = Hugeicons.Tick02

    fun getIconByName(name: String): ImageVector {
        return when (name) {
            "hgi-add-01" -> Hugeicons.Add01
            "hgi-cancel-01" -> Hugeicons.Cancel01
            "hgi-search-01" -> Hugeicons.Search01
            "hgi-search-02" -> Hugeicons.Search02
            "hgi-arrow-up-down" -> Hugeicons.ArrowUpDown
            "hgi-folder-add" -> Hugeicons.FolderAdd
            "hgi-folder-01" -> Hugeicons.Folder01
            "hgi-folder-details" -> Hugeicons.FolderDetails
            "hgi-sparkles" -> Hugeicons.Sparkles
            "hgi-arrow-left-01" -> Hugeicons.ArrowLeft01
            "hgi-arrow-right-01" -> Hugeicons.ArrowRight01
            "hgi-more-vertical" -> Hugeicons.MoreVertical
            "hgi-edit-02" -> Hugeicons.Edit02
            "hgi-move-01" -> Hugeicons.Move01
            "hgi-delete-02" -> Hugeicons.Delete02
            "hgi-wallet-01" -> Hugeicons.Wallet01
            "hgi-task-01" -> Hugeicons.Task01
            "hgi-book-open-01" -> Hugeicons.BookOpen01
            "hgi-heart-check" -> Hugeicons.HeartCheck
            "hgi-bulb" -> Hugeicons.Bulb
            "hgi-youtube" -> Hugeicons.Youtube
            "hgi-play" -> Hugeicons.Play
            "hgi-user-circle" -> Hugeicons.UserCircle
            "hgi-bookmark-check-01" -> Hugeicons.BookmarkCheck01
            "hgi-text-align-left" -> Hugeicons.TextAlignLeft
            "hgi-check-list" -> Hugeicons.CheckList
            "hgi-checkmark-circle-02" -> Hugeicons.CheckmarkCircle02
            "hgi-layers-01" -> Hugeicons.Layers01
            "hgi-tag-01" -> Hugeicons.Tag01
            "hgi-checkmark-01" -> Hugeicons.Checkmark01
            "hgi-chart-line-data-01" -> Hugeicons.ChartLineData01
            "hgi-chart-increase" -> Hugeicons.ChartIncrease
            "hgi-safe" -> Hugeicons.Safe
            "hgi-clock-04" -> Hugeicons.Clock04
            "hgi-alert-02" -> Hugeicons.Alert02
            "hgi-brain-02" -> Hugeicons.Brain02
            "hgi-link-01" -> Hugeicons.Link01
            "hgi-link-02" -> Hugeicons.Link02
            "hgi-clipboard" -> Hugeicons.Clipboard
            "hgi-alert-circle" -> Hugeicons.AlertCircle
            "hgi-share-01" -> Hugeicons.Share01
            "hgi-add-circle" -> Hugeicons.AddCircle
            "hgi-copy-01" -> Hugeicons.Copy01
            "hgi-arrow-up-right-01" -> Hugeicons.ArrowUpRight01
            "hgi-tick-02" -> Hugeicons.Tick02
            else -> Hugeicons.Folder01
        }
    }

    // Directional helpers for Arabic RTL
    @Composable
    fun DirectionalBack(): ImageVector {
        return if (LocalLayoutDirection.current == LayoutDirection.Rtl) ArrowRight else ArrowLeft
    }

    @Composable
    fun DirectionalDisclosure(): ImageVector {
        return if (LocalLayoutDirection.current == LayoutDirection.Rtl) ArrowLeft else ArrowRight
    }
}

@Composable
fun ReelioIcon(
    imageVector: ImageVector,
    contentDescription: String?,
    modifier: Modifier = Modifier,
    size: Dp = 20.dp,
    tint: Color = LocalContentColor.current
) {
    Icon(
        imageVector = imageVector,
        contentDescription = contentDescription,
        modifier = modifier.size(size),
        tint = tint
    )
}
