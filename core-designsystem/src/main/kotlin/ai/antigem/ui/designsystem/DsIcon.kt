package ai.antigem.ui.designsystem

import ai.antigem.theme.isAppInDarkTheme
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.SolidColor
import ai.antigem.theme.AntiGemDesign
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.size

/** Agclio Icon System V2: approved hollow silhouettes, stored once as native vectors. */
object DsRoundedIcons {
    val settingsSize = 23.dp
    val toolbarSize = 22.dp
    val popoverSize = 20.dp
    val messageSize = 20.dp
    val fileTreeSize = 18.dp
    val fileListSize = 28.dp

    @Composable
    fun foreground(): Color = if (isAppInDarkTheme()) Color(0xFFF7F7F7) else Color(0xFF111111)

    fun contains(vector: ImageVector): Boolean = vector.name.startsWith("Agclio.")

    private fun outline(
        name: String,
        path: String,
        width: Float = 24f,
        height: Float = 24f,
        stroke: Float = 1.9f,
        dot: String? = null,
        mirror: Boolean = false
    ): ImageVector {
        val builder = ImageVector.Builder(name = "Agclio." + name,
            defaultWidth = width.dp, defaultHeight = height.dp,
            viewportWidth = width, viewportHeight = height, autoMirror = mirror)
        if (path.isNotEmpty()) builder.addPath(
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
    val Extensions by lazy { outline("Extensions", "M6 3.5H8.5Q11 3.5 11 6V8.5Q11 11 8.5 11H6Q3.5 11 3.5 8.5V6Q3.5 3.5 6 3.5ZM15.5 3.5H18Q20.5 3.5 20.5 6V8.5Q20.5 11 18 11H15.5Q13 11 13 8.5V6Q13 3.5 15.5 3.5ZM6 13H8.5Q11 13 11 15.5V18Q11 20.5 8.5 20.5H6Q3.5 20.5 3.5 18V15.5Q3.5 13 6 13ZM16.75 13.5V20M13.5 16.75H20") }
    val Terminal by lazy { outline("Terminal", "M7 4.5H17Q21 4.5 21 8.5V15.5Q21 19.5 17 19.5H7Q3 19.5 3 15.5V8.5Q3 4.5 7 4.5ZM7.5 9L10.5 12L7.5 15M13 15H17") }
    val Code by lazy { outline("Code", "M8 7L3.5 12L8 17M16 7L20.5 12L16 17M13.8 4.5L10.2 19.5") }
    val Security by lazy { outline("Security", "M10.5 3.7Q12 3 13.5 3.7L19 6Q20 6.5 20 8V11Q20 17.2 13.2 20.5Q12 21.2 10.8 20.5Q4 17.2 4 11V8Q4 6.5 5 6ZM8.5 12L11 14.5L15.5 10") }
    val About by lazy { outline("About", "M21 12A9 9 0 1 1 3 12A9 9 0 1 1 21 12ZM12 11V16", dot = "M13 7.5A1 1 0 1 1 11 7.5A1 1 0 1 1 13 7.5Z") }
    val Folder by lazy { outline("Folder", "M3.5 9V7.5Q3.5 4.5 6.5 4.5H10Q11.2 4.5 12.1 5.7L13.3 7.2Q13.8 7.8 15 7.8H23.5Q26.5 7.8 26.5 10.8V20.5Q26.5 23.5 23.5 23.5H6.5Q3.5 23.5 3.5 20.5Z", width = 30f, height = 28f, stroke = 2f) }
    val Settings by lazy { outline("Settings", "M10.801 3.068 Q11.069 2.546 11.479 2.546 L12.521 2.546 Q12.931 2.546 13.199 3.068 L13.880 4.397 Q14.148 4.919 14.443 5.041 L15.193 5.352 Q15.488 5.474 16.047 5.294 L17.468 4.836 Q18.027 4.656 18.316 4.946 L19.054 5.684 Q19.344 5.973 19.164 6.532 L18.706 7.953 Q18.526 8.512 18.648 8.807 L18.959 9.557 Q19.081 9.852 19.603 10.120 L20.932 10.801 Q21.454 11.069 21.454 11.479 L21.454 12.521 Q21.454 12.931 20.932 13.199 L19.603 13.880 Q19.081 14.148 18.959 14.443 L18.648 15.193 Q18.526 15.488 18.706 16.047 L19.164 17.468 Q19.344 18.027 19.054 18.316 L18.316 19.054 Q18.027 19.344 17.468 19.164 L16.047 18.706 Q15.488 18.526 15.193 18.648 L14.443 18.959 Q14.148 19.081 13.880 19.603 L13.199 20.932 Q12.931 21.454 12.521 21.454 L11.479 21.454 Q11.069 21.454 10.801 20.932 L10.120 19.603 Q9.852 19.081 9.557 18.959 L8.807 18.648 Q8.512 18.526 7.953 18.706 L6.532 19.164 Q5.973 19.344 5.684 19.054 L4.946 18.316 Q4.656 18.027 4.836 17.468 L5.294 16.047 Q5.474 15.488 5.352 15.193 L5.041 14.443 Q4.919 14.148 4.397 13.880 L3.068 13.199 Q2.546 12.931 2.546 12.521 L2.546 11.479 Q2.546 11.069 3.068 10.801 L4.397 10.120 Q4.919 9.852 5.041 9.557 L5.352 8.807 Q5.474 8.512 5.294 7.953 L4.836 6.532 Q4.656 5.973 4.946 5.684 L5.684 4.946 Q5.973 4.656 6.532 4.836 L7.953 5.294 Q8.512 5.474 8.807 5.352 L9.557 5.041 Q9.852 4.919 10.120 4.397 Z M15.5 12A3.5 3.5 0 1 1 8.5 12A3.5 3.5 0 1 1 15.5 12Z") }
    val Mcp by lazy { outline("Mcp", "M7 3.5V8M12 3.5V8M4.5 8H14.5V10.5Q14.5 15.5 9.5 15.5Q4.5 15.5 4.5 10.5ZM9.5 15.5V17Q9.5 21 14 21H15Q19.5 21 19.5 16.5V11") }
    val Account by lazy { outline("Account", "M16 7.5A4 4 0 1 1 8 7.5A4 4 0 1 1 16 7.5ZM4 20V18Q4 13.5 12 13.5Q20 13.5 20 18V20") }
    val Model by lazy { outline("Model", "M12 3.5L20.5 8V16L12 20.5L3.5 16V8ZM3.5 8L12 12.5L20.5 8M12 12.5V20.5") }
    val Skills by lazy { outline("Skills", "M5 5H10Q12 5 12 7Q12 5 14 5H19Q21 5 21 7V19H15Q12 19 12 21Q12 19 9 19H3V7Q3 5 5 5ZM12 7V21") }
    val Memory by lazy { outline("Memory", "M8.5 4C5 4 3.5 7 5 9.5C1 12 4 17 7 17C7 22 12 22 12 18V6C12 2.5 8.5 2 8.5 4ZM15.5 4C19 4 20.5 7 19 9.5C23 12 20 17 17 17C17 22 12 22 12 18") }
    val Context by lazy { outline("Context", "M5.5 4H15Q18 4 18 7V15Q18 18 15 18H5.5Q3 18 3 15.5V6.5Q3 4 5.5 4ZM7 9H14M7 13H11M21 8V18Q21 21 18 21H8") }
    val Search by lazy { outline("Search", "M16 10A6.5 6.5 0 1 1 3 10A6.5 6.5 0 1 1 16 10ZM14.5 15L20.5 21") }
    val CaseSensitive by lazy { outline("CaseSensitive", "M3 18L8 6L13 18M5 14H11M21 18V10M21 12Q19 9 16.5 11Q14 13 15.5 16Q17 19 21 16") }
    val Diff by lazy { outline("Diff", "M4 5.5H20M4 12H10M7 9V15M14 12H20M4 18.5H20") }
    val Back by lazy { outline("Back", "M10 5L3.5 12L10 19M4 12H20.5", mirror = true) }
    val Forward by lazy { outline("Forward", "M14 5L20.5 12L14 19M20 12H3.5", mirror = true) }
    val Close by lazy { outline("Close", "M6 6L18 18M18 6L6 18") }
    val Add by lazy { outline("Add", "M12 5V19M5 12H19") }
    val Remove by lazy { outline("Remove", "M5 12H19") }
    val Success by lazy { outline("Success", "M21 12A9 9 0 1 1 3 12A9 9 0 1 1 21 12ZM7.5 12L10.5 15L16.5 9", stroke = 1.8f) }
    val Warning by lazy { outline("Warning", "M9.8 4.5Q12 1 14.2 4.5L21 17Q23 20.5 19 20.5H5Q1 20.5 3 17ZM12 8.5V13M12 16.5H12.01", stroke = 1.8f) }
    val Error by lazy { outline("Error", "M21 12A9 9 0 1 1 3 12A9 9 0 1 1 21 12ZM12 6.5V13M12 17H12.01", stroke = 1.8f) }
    val Check by lazy { outline("Check", "M5 12L10 17L19 7") }
    val Down by lazy { outline("Down", "M5.5 9L12 15.5L18.5 9") }
    val Up by lazy { outline("Up", "M5.5 15L12 8.5L18.5 15") }
    val ArrowUp by lazy { outline("ArrowUp", "M12 20V4M5.5 10.5L12 4L18.5 10.5", stroke = 2f) }
    val ArrowDown by lazy { outline("ArrowDown", "M12 4V20M5.5 13.5L12 20L18.5 13.5", stroke = 2f) }
    val Right by lazy { outline("Right", "M9 5.5L15.5 12L9 18.5", mirror = true) }
    val Left by lazy { outline("Left", "M15 5.5L8.5 12L15 18.5", mirror = true) }
    val Copy by lazy { outline("Copy", "M10 8H18Q21 8 21 11V18Q21 21 18 21H11Q8 21 8 18V10Q8 8 10 8ZM4 15V6Q4 3 7 3H15") }
    val Edit by lazy { outline("Edit", "M4 16L15.5 4.5Q17 3 18.5 4.5L19.5 5.5Q21 7 19.5 8.5L8 20H4ZM13.5 6.5L17.5 10.5") }
    val Delete by lazy { outline("Delete", "M4 6.5H20M9 6.5V3.5H15V6.5M6 6.5L7 18Q7.2 21 10 21H14Q16.8 21 17 18L18 6.5") }
    val Refresh by lazy { outline("Refresh", "M20 10A8 8 0 1 0 19 17M20 4V10H14") }
    val Download by lazy { outline("Download", "M12 3.5V15M7 10L12 15L17 10M4 17V19Q4 21 6 21H18Q20 21 20 19V17") }
    val Upload by lazy { outline("Upload", "M12 15V3.5M7 8.5L12 3.5L17 8.5M4 17V19Q4 21 6 21H18Q20 21 20 19V17") }
    val Share by lazy { outline("Share", "M9 10L15 6M9 14L15 18M9 12A3 3 0 1 1 3 12A3 3 0 1 1 9 12ZM21 4.5A3 3 0 1 1 15 4.5A3 3 0 1 1 21 4.5ZM21 19.5A3 3 0 1 1 15 19.5A3 3 0 1 1 21 19.5Z") }
    val Save by lazy { outline("Save", "M6 3.5H15L20.5 9V18Q20.5 20.5 18 20.5H6Q3.5 20.5 3.5 18V6Q3.5 3.5 6 3.5ZM8 3.5V9H15V3.5M8 20.5V15H16V20.5") }
    val History by lazy { outline("History", "M4 10A8.5 8.5 0 1 1 6 18.5M4 4V10H10M12 7V12L15.5 14") }
    val Pin by lazy { outline("Pin", "M8 4H16L15 10L18 14H6L9 10ZM12 14V21") }
    val Archive by lazy { outline("Archive", "M5 4H19Q21 4 21 6V8H3V6Q3 4 5 4ZM5 8V18Q5 20 7 20H17Q19 20 19 18V8M10 12H14") }
    val Lock by lazy { outline("Lock", "M7.5 10V7A4.5 4.5 0 0 1 16.5 7V10M6.5 10H17.5Q20 10 20 12.5V18Q20 20.5 17.5 20.5H6.5Q4 20.5 4 18V12.5Q4 10 6.5 10ZM12 14V16.5") }
    val Unlock by lazy { outline("Unlock", "M7.5 10V7A4.5 4.5 0 0 1 16 5M6.5 10H17.5Q20 10 20 12.5V18Q20 20.5 17.5 20.5H6.5Q4 20.5 4 18V12.5Q4 10 6.5 10ZM12 14V16.5") }
    val File by lazy { outline("File", "M7 3.5H13.5L19.5 9.5V18Q19.5 20.5 17 20.5H7Q4.5 20.5 4.5 18V6Q4.5 3.5 7 3.5ZM13.5 3.5V7Q13.5 9.5 16 9.5H19.5") }
    val Play by lazy { outline("Play", "M7 5Q7 3 9 4L19 10.5Q21 12 19 13.5L9 20Q7 21 7 19Z") }
    val Stop by lazy { outline("Stop", "M7.5 5H16.5Q19 5 19 7.5V16.5Q19 19 16.5 19H7.5Q5 19 5 16.5V7.5Q5 5 7.5 5Z") }
    val Sort by lazy { outline("Sort", "M4 5.5H20M4 12H15M4 18.5H10") }
    val List by lazy { outline("List", "M4 5.5H20M4 12H20M4 18.5H20") }
    val Grid by lazy { outline("Grid", "M6 3.5H8.5Q11 3.5 11 6V8.5Q11 11 8.5 11H6Q3.5 11 3.5 8.5V6Q3.5 3.5 6 3.5ZM15.5 3.5H18Q20.5 3.5 20.5 6V8.5Q20.5 11 18 11H15.5Q13 11 13 8.5V6Q13 3.5 15.5 3.5ZM6 13H8.5Q11 13 11 15.5V18Q11 20.5 8.5 20.5H6Q3.5 20.5 3.5 18V15.5Q3.5 13 6 13ZM15.5 13H18Q20.5 13 20.5 15.5V18Q20.5 20.5 18 20.5H15.5Q13 20.5 13 18V15.5Q13 13 15.5 13Z") }
    val Link by lazy { outline("Link", "M10 8L13 5A4 4 0 0 1 19 11L16 14M8 10L5 13A4 4 0 0 0 11 19L14 16M8.5 15.5L15.5 8.5") }
    val Disconnected by lazy { outline("Disconnected", "M9 7L7 5A3.8 3.8 0 0 0 2 10.7L5 13.7A4 4 0 0 0 10 14M15 17L17 19A3.8 3.8 0 0 0 22 13.3L19 10.3A4 4 0 0 0 14 10M13 2.5V5M21 4L19 6M3 20L5 18M11 19V21.5", stroke = 1.8f) }
    val Eye by lazy { outline("Eye", "M2.5 12Q12-1 21.5 12Q12 25 2.5 12ZM15 12A3 3 0 1 1 9 12A3 3 0 1 1 15 12Z") }
    val EyeOff by lazy { outline("EyeOff", "M3 3L21 21M6.5 7Q14 1 21.5 12Q20 14 18.5 15.2M15.5 17.2Q8 21 2.5 12Q4 10 5.1 8.8M9.3 9.3A3.8 3.8 0 0 0 14.7 14.7") }
    val Network by lazy { outline("Network", "M3.5 8Q12 1 20.5 8M6.5 12Q12 7 17.5 12M9.5 15.5Q12 13 14.5 15.5M12 19H12.1") }
    val Server by lazy { outline("Server", "M6 4H18Q21 4 21 7V8Q21 11 18 11H6Q3 11 3 8V7Q3 4 6 4ZM6 13H18Q21 13 21 16V17Q21 20 18 20H6Q3 20 3 17V16Q3 13 6 13Z", dot = "M8.1 7.5A1.1 1.1 0 1 1 5.9 7.5A1.1 1.1 0 1 1 8.1 7.5Z M8.1 16.5A1.1 1.1 0 1 1 5.9 16.5A1.1 1.1 0 1 1 8.1 16.5Z") }
    val Device by lazy { outline("Device", "M8 3H16Q19 3 19 6V18Q19 21 16 21H8Q5 21 5 18V6Q5 3 8 3ZM10 17.5H14") }
    val Hub by lazy { outline("Hub", "M12 3.5A2.5 2.5 0 1 1 12 8.5A2.5 2.5 0 1 1 12 3.5ZM6 15A2.5 2.5 0 1 1 6 20A2.5 2.5 0 1 1 6 15ZM18 15A2.5 2.5 0 1 1 18 20A2.5 2.5 0 1 1 18 15ZM12 8.5V12M6 15V12H18V15") }
    val Cloud by lazy { outline("Cloud", "M6.5 18A4.5 4.5 0 0 1 6 9Q7 3.5 12.5 4Q18 4 19 10A4 4 0 0 1 18.5 18Z") }
    val Mic by lazy { outline("Mic", "M9 6A3 3 0 0 1 15 6V12A3 3 0 0 1 9 12ZM5.5 11V12A6.5 6.5 0 0 0 18.5 12V11M12 18.5V21") }
    val Camera by lazy { outline("Camera", "M6 6.5H8L9.5 4.5Q10 4 11 4H13Q14 4 14.5 4.5L16 6.5H18Q21 6.5 21 9.5V17Q21 20 18 20H6Q3 20 3 17V9.5Q3 6.5 6 6.5ZM16 13A4 4 0 1 1 8 13A4 4 0 1 1 16 13Z") }
    val Image by lazy { outline("Image", "M6 4H18Q21 4 21 7V17Q21 20 18 20H6Q3 20 3 17V7Q3 4 6 4ZM3 16L8.5 10.5L14 16L17 13L21 17", dot = "M17.1 8A1.1 1.1 0 1 1 14.9 8A1.1 1.1 0 1 1 17.1 8Z") }
    val Send by lazy { outline("Send", "M12 20V4M5.5 10.5L12 4L18.5 10.5") }
    val Branch by lazy { outline("Branch", "M6 7A2.5 2.5 0 1 1 6 2A2.5 2.5 0 1 1 6 7ZM6 22A2.5 2.5 0 1 1 6 17A2.5 2.5 0 1 1 6 22ZM18 9A2.5 2.5 0 1 1 18 4A2.5 2.5 0 1 1 18 9ZM6 7V17M18 9Q18 14 6 14") }
    val FolderOpen by lazy { outline("FolderOpen", "M3.5 17V7Q3.5 4.5 6 4.5H9.5L13 8H18Q20.5 8 20.5 10M3.5 17L6 11H21Q22 11 21.5 13L19 19H5.5Q3.5 19 3.5 17Z") }
    val FolderAdd by lazy { outline("FolderAdd", "M3 8V6.5Q3 4 5.5 4H9Q10.2 4 11.2 5.3L12.3 6.5Q13 7 14 7H18.5Q21 7 21 9.5V17.5Q21 20 18.5 20H5.5Q3 20 3 17.5ZM12 10V17M8.5 13.5H15.5") }
    val Menu by lazy { outline("Menu", "M4 6H20M4 12H20M4 18H20") }
    val Home by lazy { outline("Home", "M3.5 11L12 3.5L20.5 11V19Q20.5 21 18.5 21H15V14H9V21H5.5Q3.5 21 3.5 19Z") }
    val External by lazy { outline("External", "M13 4H20V11M20 4L10 14M10 4H6Q4 4 4 6V18Q4 20 6 20H18Q20 20 20 18V14") }
    val Cut by lazy { outline("Cut", "M9 7A3 3 0 1 1 3 7A3 3 0 1 1 9 7ZM9 17A3 3 0 1 1 3 17A3 3 0 1 1 9 17ZM8.5 9L20 20M8.5 15L20 4") }
    val Paste by lazy { outline("Paste", "M9 4H6Q4 4 4 6V19Q4 21 6 21H18Q20 21 20 19V6Q20 4 18 4H15M9 2.5H15V6.5H9Z") }
    val SelectAll by lazy { outline("SelectAll", "M4 9V6Q4 4 6 4H9M15 4H18Q20 4 20 6V9M20 15V18Q20 20 18 20H15M9 20H6Q4 20 4 18V15M8 12L11 15L16 9") }
    val ZoomIn by lazy { outline("ZoomIn", "M16 10A6.5 6.5 0 1 1 3 10A6.5 6.5 0 1 1 16 10ZM14.5 15L20.5 21M9.5 7V13M6.5 10H12.5") }
    val ZoomOut by lazy { outline("ZoomOut", "M16 10A6.5 6.5 0 1 1 3 10A6.5 6.5 0 1 1 16 10ZM14.5 15L20.5 21M6.5 10H12.5") }
    val Fullscreen by lazy { outline("Fullscreen", "M4 9V4H9M15 4H20V9M20 15V20H15M9 20H4V15") }
    val FullscreenExit by lazy { outline("FullscreenExit", "M9 4V9H4M20 9H15V4M15 20V15H20M4 15H9V20") }
    val Undo by lazy { outline("Undo", "M4 5V11H10M4 11Q7 6 13 6Q20 6 20 13Q20 19 14 19", mirror = true) }
    val Redo by lazy { outline("Redo", "M20 5V11H14M20 11Q17 6 11 6Q4 6 4 13Q4 19 10 19", mirror = true) }
    val Unarchive by lazy { outline("Unarchive", "M5 4H19Q21 4 21 6V8H3V6Q3 4 5 4ZM5 8V18Q5 20 7 20H17Q19 20 19 18V8M12 16V10M9 13L12 10L15 13") }
    val More by lazy { outline("More", "", dot = "M13.65 5.5A1.65 1.65 0 1 1 10.35 5.5A1.65 1.65 0 1 1 13.65 5.5Z M13.65 12A1.65 1.65 0 1 1 10.35 12A1.65 1.65 0 1 1 13.65 12Z M13.65 18.5A1.65 1.65 0 1 1 10.35 18.5A1.65 1.65 0 1 1 13.65 18.5Z") }
    val MoreHorizontal by lazy { outline("MoreHorizontal", "", dot = "M7.15 12A1.65 1.65 0 1 1 3.85 12A1.65 1.65 0 1 1 7.15 12Z M13.65 12A1.65 1.65 0 1 1 10.35 12A1.65 1.65 0 1 1 13.65 12Z M20.15 12A1.65 1.65 0 1 1 16.85 12A1.65 1.65 0 1 1 20.15 12Z") }
}

/** Semantic action-to-vector mapping; approved shapes override Material fallbacks.
 * Brand marks and file-type artwork retain their own identity.
 */
enum class DsIconKind(private val provider: () -> ImageVector) {
    Back({ DsRoundedIcons.Back }),
    Close({ DsRoundedIcons.Close }),
    Search({ DsRoundedIcons.Search }),
    More({ DsRoundedIcons.More }),
    Chat({ DsRoundedIcons.Chat }),
    Folder({ DsRoundedIcons.Folder }),
    Terminal({ DsRoundedIcons.Terminal }),
    Code({ DsRoundedIcons.Code }),
    Agent({ DsRoundedIcons.Agent }),
    Settings({ DsRoundedIcons.Settings }),
    Theme({ DsRoundedIcons.Theme }),
    Appearance({ DsRoundedIcons.Appearance }),
    Notifications({ DsRoundedIcons.Notifications }),
    Runtime({ DsRoundedIcons.Runtime }),
    Extensions({ DsRoundedIcons.Extensions }),
    Security({ DsRoundedIcons.Security }),
    About({ DsRoundedIcons.About }),
    Server({ DsRoundedIcons.Server }),
    Connection({ DsRoundedIcons.Hub }),
    Disconnected({ DsRoundedIcons.Disconnected }),
    Pin({ DsRoundedIcons.Pin }),
    Archive({ DsRoundedIcons.Archive }),
    Edit({ DsRoundedIcons.Edit }),
    Copy({ DsRoundedIcons.Copy }),
    Cut({ DsRoundedIcons.Cut }),
    Share({ DsRoundedIcons.Share }),
    Download({ DsRoundedIcons.Download }),
    Add({ DsRoundedIcons.Add }),
    Delete({ DsRoundedIcons.Delete }),
    SelectAll({ DsRoundedIcons.SelectAll }),
    File({ DsRoundedIcons.File }),
    Grid({ DsRoundedIcons.Grid }),
    Mcp({ DsRoundedIcons.Mcp }),
    Account({ DsRoundedIcons.Account }),
    Model({ DsRoundedIcons.Model }),
    Skills({ DsRoundedIcons.Skills }),
    Memory({ DsRoundedIcons.Memory }),
    Context({ DsRoundedIcons.Context }),
    Forward({ DsRoundedIcons.Forward }),
    Remove({ DsRoundedIcons.Remove }),
    Check({ DsRoundedIcons.Check }),
    Success({ DsRoundedIcons.Success }),
    Warning({ DsRoundedIcons.Warning }),
    Error({ DsRoundedIcons.Error }),
    Down({ DsRoundedIcons.Down }),
    Up({ DsRoundedIcons.Up }),
    Right({ DsRoundedIcons.Right }),
    Left({ DsRoundedIcons.Left }),
    Refresh({ DsRoundedIcons.Refresh }),
    Upload({ DsRoundedIcons.Upload }),
    Save({ DsRoundedIcons.Save }),
    History({ DsRoundedIcons.History }),
    Lock({ DsRoundedIcons.Lock }),
    Unlock({ DsRoundedIcons.Unlock }),
    Play({ DsRoundedIcons.Play }),
    Stop({ DsRoundedIcons.Stop }),
    Sort({ DsRoundedIcons.Sort }),
    List({ DsRoundedIcons.List }),
    Link({ DsRoundedIcons.Link }),
    Eye({ DsRoundedIcons.Eye }),
    EyeOff({ DsRoundedIcons.EyeOff }),
    Network({ DsRoundedIcons.Network }),
    Device({ DsRoundedIcons.Device }),
    Hub({ DsRoundedIcons.Hub }),
    Cloud({ DsRoundedIcons.Cloud }),
    Mic({ DsRoundedIcons.Mic }),
    Image({ DsRoundedIcons.Image }),
    Send({ DsRoundedIcons.Send }),
    Branch({ DsRoundedIcons.Branch }),
    FolderOpen({ DsRoundedIcons.FolderOpen }),
    FolderAdd({ DsRoundedIcons.FolderAdd }),
    Menu({ DsRoundedIcons.Menu }),
    Home({ DsRoundedIcons.Home }),
    External({ DsRoundedIcons.External }),
    Paste({ DsRoundedIcons.Paste }),
    ZoomIn({ DsRoundedIcons.ZoomIn }),
    ZoomOut({ DsRoundedIcons.ZoomOut }),
    Fullscreen({ DsRoundedIcons.Fullscreen }),
    FullscreenExit({ DsRoundedIcons.FullscreenExit }),
    Undo({ DsRoundedIcons.Undo }),
    Redo({ DsRoundedIcons.Redo }),
    Unarchive({ DsRoundedIcons.Unarchive }),
    MoreHorizontal({ DsRoundedIcons.MoreHorizontal });

    val vector: ImageVector get() = provider()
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
