package ai.antigem.ui.designsystem

import ai.antigem.theme.isAppInDarkTheme
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.SolidColor
import ai.antigem.theme.AntiGemDesign
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.Dp
import androidx.compose.foundation.layout.size

/** Agclio Icon System V1: approved hollow silhouettes, stored once as native vectors. */
object DsRoundedIcons {
    val settingsSize = 23.dp

    @Composable
    fun foreground(): Color = if (isAppInDarkTheme()) Color(0xFFF7F7F7) else Color(0xFF111111)

    fun contains(vector: ImageVector): Boolean = vector.name.startsWith("Agclio.")

    private fun outline(
        name: String,
        path: String,
        width: Float = 24f,
        height: Float = 24f,
        stroke: Float = 1.85f,
        dot: String? = null
    ): ImageVector {
        val builder = ImageVector.Builder(name = "Agclio.$"+"name",
            defaultWidth = width.dp, defaultHeight = height.dp,
            viewportWidth = width, viewportHeight = height)
        builder.addPath(
            pathData = PathParser().parsePathString(path).toNodes(),
            fill = null, stroke = SolidColor(Color.Black), strokeLineWidth = stroke,
            strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round
        )
        if (dot != null) builder.addPath(
            pathData = PathParser().parsePathString(dot).toNodes(),
            fill = SolidColor(Color.Black)
        )
        return builder.build()
    }

    val Theme by lazy { outline("Theme", "M20.8 13.2A8.9 8.9 0 1 1 10.8 3.2A7.1 7.1 0 0 0 20.8 13.2Z") }
    val Appearance by lazy { outline("Appearance", "M3.5 7.5H8M13 7.5H20.5M3.5 16.5H13M18 16.5H20.5M13 7.5A2.5 2.5 0 1 1 8 7.5A2.5 2.5 0 1 1 13 7.5ZM18 16.5A2.5 2.5 0 1 1 13 16.5A2.5 2.5 0 1 1 18 16.5Z") }
    val Chat by lazy { outline("Chat", "M7.5 4H16.5Q20.5 4 20.5 8V13.5Q20.5 17.5 16.5 17.5H10L5 21V17Q3.5 16 3.5 13.5V8Q3.5 4 7.5 4Z") }
    val Notifications by lazy { outline("Notifications", "M5 16.5H19Q20.5 16.5 19.5 15.3C18 13.8 18 12.3 18 9.5A6 6 0 0 0 6 9.5C6 12.3 6 13.8 4.5 15.3Q3.5 16.5 5 16.5ZM9.5 20A2.8 2.8 0 0 0 14.5 20") }
    val Agent by lazy { outline("Agent", "M11.3 3.8Q12 2 12.7 3.8Q14.4 9.6 20.2 11.3Q22 12 20.2 12.7Q14.4 14.4 12.7 20.2Q12 22 11.3 20.2Q9.6 14.4 3.8 12.7Q2 12 3.8 11.3Q9.6 9.6 11.3 3.8Z") }
    val Runtime by lazy { outline("Runtime", "M12 3.5L20.5 8L12 12.5L3.5 8ZM3.5 12.5L12 17L20.5 12.5M3.5 17L12 21.5L20.5 17") }
    val Extensions by lazy { outline("Extensions", "M6 3.5H9Q11.5 3.5 11.5 6V9Q11.5 11.5 9 11.5H6Q3.5 11.5 3.5 9V6Q3.5 3.5 6 3.5ZM15 3.5H18Q20.5 3.5 20.5 6V9Q20.5 11.5 18 11.5H15Q12.5 11.5 12.5 9V6Q12.5 3.5 15 3.5ZM6 12.5H9Q11.5 12.5 11.5 15V18Q11.5 20.5 9 20.5H6Q3.5 20.5 3.5 18V15Q3.5 12.5 6 12.5ZM16.5 13.5V19.5M13.5 16.5H19.5") }
    val Terminal by lazy { outline("Terminal", "M7 4.5H17Q21 4.5 21 8.5V15.5Q21 19.5 17 19.5H7Q3 19.5 3 15.5V8.5Q3 4.5 7 4.5ZM7.5 9L10.5 12L7.5 15M13 15H17") }
    val Code by lazy { outline("Code", "M8 7L3.5 12L8 17M16 7L20.5 12L16 17M13.8 4.5L10.2 19.5") }
    val Security by lazy { outline("Security", "M10.5 3.7Q12 3 13.5 3.7L19 6Q20 6.5 20 8V11Q20 17.2 13.2 20.5Q12 21.2 10.8 20.5Q4 17.2 4 11V8Q4 6.5 5 6ZM8.5 12L11 14.5L15.5 10") }
    val About by lazy { outline("About", "M21 12A9 9 0 1 1 3 12A9 9 0 1 1 21 12ZM12 11V16", dot = "M13 7.5A1 1 0 1 1 11 7.5A1 1 0 1 1 13 7.5Z") }
    val Folder by lazy { outline("Folder", "M3.5 9V7.5Q3.5 4.5 6.5 4.5H10Q11.2 4.5 12.1 5.7L13.3 7.2Q13.8 7.8 15 7.8H23.5Q26.5 7.8 26.5 10.8V20.5Q26.5 23.5 23.5 23.5H6.5Q3.5 23.5 3.5 20.5Z", width = 30f, height = 28f, stroke = 2f) }
}

/** Semantic action-to-vector mapping; approved shapes override Material fallbacks.
 * Brand marks and file-type artwork retain their own identity.
 */
enum class DsIconKind(val vector: ImageVector) {
    Back(Icons.AutoMirrored.Outlined.ArrowBack),
    Close(Icons.Outlined.Close),
    Search(Icons.Outlined.Search),
    More(Icons.Outlined.MoreVert),
    Chat(DsRoundedIcons.Chat),
    Folder(DsRoundedIcons.Folder),
    Terminal(DsRoundedIcons.Terminal),
    Code(DsRoundedIcons.Code),
    Agent(DsRoundedIcons.Agent),
    Settings(Icons.Outlined.Settings),
    Theme(DsRoundedIcons.Theme),
    Appearance(DsRoundedIcons.Appearance),
    Notifications(DsRoundedIcons.Notifications),
    Runtime(DsRoundedIcons.Runtime),
    Extensions(DsRoundedIcons.Extensions),
    Security(DsRoundedIcons.Security),
    About(DsRoundedIcons.About),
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
