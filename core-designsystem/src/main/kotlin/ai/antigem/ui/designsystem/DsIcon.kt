package ai.antigem.ui.designsystem

import ai.antigem.theme.AntiGemDesign
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.Chat
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.Dp
import androidx.compose.foundation.layout.size

/**
 * Semantic action-to-vector mapping using the existing Material outlined icon dependency.
 * Brand marks and file-type artwork are separate, and may be supplied via leading slots.
 */
enum class DsIconKind(val vector: ImageVector) {
    Back(Icons.AutoMirrored.Outlined.ArrowBack),
    Close(Icons.Outlined.Close),
    Search(Icons.Outlined.Search),
    More(Icons.Outlined.MoreVert),
    Chat(Icons.AutoMirrored.Outlined.Chat),
    Folder(Icons.Outlined.Folder),
    Terminal(Icons.Outlined.Terminal),
    Code(Icons.Outlined.Code),
    Agent(Icons.Outlined.SmartToy),
    Settings(Icons.Outlined.Settings),
    Server(Icons.Outlined.Dns),
    Connection(Icons.Outlined.Hub),
    Pin(Icons.Outlined.PushPin),
    Archive(Icons.Outlined.Archive),
    Edit(Icons.Outlined.Edit),
    Copy(Icons.Outlined.ContentCopy),
    Cut(Icons.Outlined.ContentCut),
    Share(Icons.Outlined.Share),
    Download(Icons.Outlined.FileDownload),
    Add(Icons.Outlined.Add),
    Delete(Icons.Outlined.Delete),
    SelectAll(Icons.Outlined.SelectAll),
    File(Icons.Outlined.Description),
    Grid(Icons.Outlined.GridView)
}

@Composable
fun DsIcon(
    kind: DsIconKind,
    contentDescription: String? = null,
    modifier: Modifier = Modifier,
    size: Dp = AntiGemDesign.iconSizes.md,
    tint: Color = MaterialTheme.colorScheme.onSurface
) {
    Icon(kind.vector, contentDescription, modifier.size(size), tint)
}
