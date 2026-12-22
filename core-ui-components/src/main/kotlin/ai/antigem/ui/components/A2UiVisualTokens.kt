package ai.antigem.ui.components

import ai.antigem.theme.AppColors
import ai.antigem.ui.designsystem.DsRoundedIcons
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector

@Composable
internal fun toneForegroundColor(tone: A2UiTone): Color = when (tone) {
    A2UiTone.DEFAULT -> MaterialTheme.colorScheme.onSurface
    A2UiTone.SUCCESS -> AppColors.success
    A2UiTone.INFO -> AppColors.info
    A2UiTone.WARNING -> AppColors.warning
    A2UiTone.ERROR -> AppColors.danger
}

@Composable
internal fun toneAccentColor(tone: A2UiTone): Color = when (tone) {
    A2UiTone.DEFAULT -> MaterialTheme.colorScheme.primary
    A2UiTone.SUCCESS -> AppColors.success
    A2UiTone.INFO -> AppColors.info
    A2UiTone.WARNING -> AppColors.warning
    A2UiTone.ERROR -> AppColors.danger
}

@Composable
internal fun toneContainerColor(tone: A2UiTone): Color = when (tone) {
    A2UiTone.DEFAULT -> MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)
    A2UiTone.SUCCESS -> AppColors.successContainer
    A2UiTone.INFO -> AppColors.infoContainer
    A2UiTone.WARNING -> AppColors.warningContainer
    A2UiTone.ERROR -> AppColors.dangerContainer
}

internal fun toneIcon(tone: A2UiTone): ImageVector = when (tone) {
    A2UiTone.SUCCESS -> DsRoundedIcons.Success
    A2UiTone.ERROR -> DsRoundedIcons.Error
    A2UiTone.WARNING -> DsRoundedIcons.Warning
    A2UiTone.INFO -> DsRoundedIcons.About
    A2UiTone.DEFAULT -> DsRoundedIcons.About
}

/** Maps official A2UI / Material Symbols / Lucide icon names to Agclio's hollow-stroke icon set. */
internal fun resolveA2UiIcon(rawName: String): ImageVector {
    val key = rawName.trim().lowercase().replace("_", "").replace("-", "").replace(" ", "")
    return when (key) {
        "check", "done", "checkmark" -> DsRoundedIcons.Check
        "checkcircle", "success", "verified", "taskalt" -> DsRoundedIcons.Success
        "close", "cancel", "clear", "x" -> DsRoundedIcons.Close
        "error", "erroroutline", "dangerous", "fail", "failed" -> DsRoundedIcons.Error
        "warning", "warningamber", "alert", "alerttriangle", "reportproblem" -> DsRoundedIcons.Warning
        "info", "infooutline", "about", "help", "helpoutline" -> DsRoundedIcons.About
        "search", "find", "magnifyingglass" -> DsRoundedIcons.Search
        "settings", "cog", "gear", "tune" -> DsRoundedIcons.Settings
        "home", "house" -> DsRoundedIcons.Home
        "account", "accountcircle", "person", "user", "profile" -> DsRoundedIcons.Account
        "chat", "message", "comment", "forum" -> DsRoundedIcons.Chat
        "code", "developer", "brackets" -> DsRoundedIcons.Code
        "terminal", "console", "shell", "cli" -> DsRoundedIcons.Terminal
        "folder", "directory" -> DsRoundedIcons.Folder
        "folderopen" -> DsRoundedIcons.FolderOpen
        "file", "document", "description", "article", "note" -> DsRoundedIcons.File
        "link", "url", "chain" -> DsRoundedIcons.Link
        "openinnew", "external", "externallink", "launch" -> DsRoundedIcons.External
        "lock", "locked", "private" -> DsRoundedIcons.Lock
        "unlock", "lockopen", "public" -> DsRoundedIcons.Unlock
        "security", "shield", "verifieduser" -> DsRoundedIcons.Security
        "play", "playarrow", "start", "run" -> DsRoundedIcons.Play
        "stop", "square" -> DsRoundedIcons.Stop
        "refresh", "reload", "sync", "autorenew" -> DsRoundedIcons.Refresh
        "download", "filedownload" -> DsRoundedIcons.Download
        "upload", "fileupload" -> DsRoundedIcons.Upload
        "share", "iosshare" -> DsRoundedIcons.Share
        "save", "bookmark" -> DsRoundedIcons.Save
        "history", "clock", "schedule", "time" -> DsRoundedIcons.History
        "pin", "pushpin", "locationon", "place", "map" -> DsRoundedIcons.Pin
        "archive", "inbox" -> DsRoundedIcons.Archive
        "edit", "pencil", "create" -> DsRoundedIcons.Edit
        "delete", "trash", "removebin" -> DsRoundedIcons.Delete
        "copy", "contentcopy" -> DsRoundedIcons.Copy
        "add", "plus" -> DsRoundedIcons.Add
        "remove", "minus" -> DsRoundedIcons.Remove
        "send", "arrowupward", "arrowup" -> DsRoundedIcons.Send
        "arrowdown", "arrowdownward" -> DsRoundedIcons.ArrowDown
        "arrowback", "back", "chevronleft" -> DsRoundedIcons.Back
        "arrowforward", "forward", "chevronright" -> DsRoundedIcons.Forward
        "cloud", "weather" -> DsRoundedIcons.Cloud
        "server", "database", "storage", "dns" -> DsRoundedIcons.Server
        "device", "phone", "smartphone", "mobile" -> DsRoundedIcons.Device
        "network", "wifi", "signal" -> DsRoundedIcons.Network
        "notifications", "bell", "alarm" -> DsRoundedIcons.Notifications
        "camera", "photocamera" -> DsRoundedIcons.Camera
        "image", "photo", "gallery" -> DsRoundedIcons.Image
        "mic", "microphone", "audio" -> DsRoundedIcons.Mic
        "wallet", "payment", "creditcard", "attachmoney", "money" -> DsRoundedIcons.Wallet
        "agent", "sparkle", "sparkles", "autoawesome", "star", "ai", "smarttoy" -> DsRoundedIcons.Agent
        "book", "books", "skills", "menubook", "school" -> DsRoundedIcons.Skills
        "memory", "brain", "psychology" -> DsRoundedIcons.Memory
        "branch", "gitbranch", "merge" -> DsRoundedIcons.Branch
        "diff", "compare" -> DsRoundedIcons.Diff
        "grid", "dashboard", "apps" -> DsRoundedIcons.Grid
        "list", "menu", "formatlistbulleted" -> DsRoundedIcons.List
        "sort", "filter", "filterlist" -> DsRoundedIcons.Sort
        "eye", "visibility", "preview" -> DsRoundedIcons.Eye
        "eyeoff", "visibilityoff" -> DsRoundedIcons.EyeOff
        "theme", "darkmode", "moon", "nightlight" -> DsRoundedIcons.Theme
        "appearance", "palette", "sliders" -> DsRoundedIcons.Appearance
        "model", "cube", "box", "deployedcode" -> DsRoundedIcons.Model
        "mcp", "plug", "extension", "puzzle" -> DsRoundedIcons.Mcp
        else -> DsRoundedIcons.Agent
    }
}

internal fun formatFraction(value: Double, max: Double): String =
    "${formatNumber(value)}/${formatNumber(max)}"

internal fun formatNumber(value: Double): String {
    val rounded = value.toLong()
    return if (kotlin.math.abs(value - rounded.toDouble()) < 1e-6) {
        rounded.toString()
    } else {
        "%.1f".format(java.util.Locale.US, value)
    }
}
