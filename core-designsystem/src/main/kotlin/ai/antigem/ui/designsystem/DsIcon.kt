package ai.antigem.ui.designsystem

import ai.antigem.theme.isAppInDarkTheme
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.SolidColor
import ai.antigem.theme.AgclioDesign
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
        mirror: Boolean = false,
        extraPath: String? = null,
        extraStroke: Float = 1.9f
    ): ImageVector {
        val builder = ImageVector.Builder(name = "Agclio." + name,
            defaultWidth = width.dp, defaultHeight = height.dp,
            viewportWidth = width, viewportHeight = height, autoMirror = mirror)
        if (path.isNotEmpty()) builder.addPath(
            pathData = PathParser().parsePathString(path).toNodes(),
            fill = null, stroke = SolidColor(Color.Black), strokeLineWidth = stroke,
            strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round
        )
        if (extraPath != null) builder.addPath(
            pathData = PathParser().parsePathString(extraPath).toNodes(),
            fill = null, stroke = SolidColor(Color.Black), strokeLineWidth = extraStroke,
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
    val Slash by lazy { outline("Slash", "M15.5 4.5L8.5 19.5", stroke = 2.2f) }
    val Command by lazy { outline("Command", "M8 8V5.5A2.5 2.5 0 1 0 5.5 8H18.5A2.5 2.5 0 1 0 16 5.5V18.5A2.5 2.5 0 1 0 18.5 16H5.5A2.5 2.5 0 1 0 8 18.5Z") }
    val Terminal by lazy { outline("Terminal", "M7 4.5H17Q21 4.5 21 8.5V15.5Q21 19.5 17 19.5H7Q3 19.5 3 15.5V8.5Q3 4.5 7 4.5ZM7.5 9L10.5 12L7.5 15M13 15H17") }
    val Code by lazy { outline("Code", "M8 7L3.5 12L8 17M16 7L20.5 12L16 17M13.8 4.5L10.2 19.5") }
    val Security by lazy { outline("Security", "M10.5 3.7Q12 3 13.5 3.7L19 6Q20 6.5 20 8V11Q20 17.2 13.2 20.5Q12 21.2 10.8 20.5Q4 17.2 4 11V8Q4 6.5 5 6ZM8.5 12L11 14.5L15.5 10") }
    val About by lazy { outline("About", "M21 12A9 9 0 1 1 3 12A9 9 0 1 1 21 12ZM12 11V16", dot = "M13 7.5A1 1 0 1 1 11 7.5A1 1 0 1 1 13 7.5Z") }
    val Folder by lazy { outline("Folder", "M3.5 9V7.5Q3.5 4.5 6.5 4.5H10Q11.2 4.5 12.1 5.7L13.3 7.2Q13.8 7.8 15 7.8H23.5Q26.5 7.8 26.5 10.8V20.5Q26.5 23.5 23.5 23.5H6.5Q3.5 23.5 3.5 20.5Z", width = 30f, height = 28f, stroke = 2f) }
    val Settings by lazy { outline("Settings", "M10.801 3.068 Q11.069 2.546 11.479 2.546 L12.521 2.546 Q12.931 2.546 13.199 3.068 L13.880 4.397 Q14.148 4.919 14.443 5.041 L15.193 5.352 Q15.488 5.474 16.047 5.294 L17.468 4.836 Q18.027 4.656 18.316 4.946 L19.054 5.684 Q19.344 5.973 19.164 6.532 L18.706 7.953 Q18.526 8.512 18.648 8.807 L18.959 9.557 Q19.081 9.852 19.603 10.120 L20.932 10.801 Q21.454 11.069 21.454 11.479 L21.454 12.521 Q21.454 12.931 20.932 13.199 L19.603 13.880 Q19.081 14.148 18.959 14.443 L18.648 15.193 Q18.526 15.488 18.706 16.047 L19.164 17.468 Q19.344 18.027 19.054 18.316 L18.316 19.054 Q18.027 19.344 17.468 19.164 L16.047 18.706 Q15.488 18.526 15.193 18.648 L14.443 18.959 Q14.148 19.081 13.880 19.603 L13.199 20.932 Q12.931 21.454 12.521 21.454 L11.479 21.454 Q11.069 21.454 10.801 20.932 L10.120 19.603 Q9.852 19.081 9.557 18.959 L8.807 18.648 Q8.512 18.526 7.953 18.706 L6.532 19.164 Q5.973 19.344 5.684 19.054 L4.946 18.316 Q4.656 18.027 4.836 17.468 L5.294 16.047 Q5.474 15.488 5.352 15.193 L5.041 14.443 Q4.919 14.148 4.397 13.880 L3.068 13.199 Q2.546 12.931 2.546 12.521 L2.546 11.479 Q2.546 11.069 3.068 10.801 L4.397 10.120 Q4.919 9.852 5.041 9.557 L5.352 8.807 Q5.474 8.512 5.294 7.953 L4.836 6.532 Q4.656 5.973 4.946 5.684 L5.684 4.946 Q5.973 4.656 6.532 4.836 L7.953 5.294 Q8.512 5.474 8.807 5.352 L9.557 5.041 Q9.852 4.919 10.120 4.397 Z M15.5 12A3.5 3.5 0 1 1 8.5 12A3.5 3.5 0 1 1 15.5 12Z") }
    val Mcp by lazy { outline("Mcp", "M7 3.5V8M12 3.5V8M4.5 8H14.5V10.5Q14.5 15.5 9.5 15.5Q4.5 15.5 4.5 10.5ZM9.5 15.5V17Q9.5 21 14 21H15Q19.5 21 19.5 16.5V11") }
    val Account by lazy { outline("Account", "M16 7.5A4 4 0 1 1 8 7.5A4 4 0 1 1 16 7.5ZM4 20V18Q4 13.5 12 13.5Q20 13.5 20 18V20") }
    val Wallet by lazy { outline("Wallet", "M3.5 7.5V6Q3.5 3.5 6 3.5H17Q19.5 3.5 19.5 6V7.5M6 7.5H18Q20.5 7.5 20.5 10V17.5Q20.5 20 18 20H6Q3.5 20 3.5 17.5V7.5ZM20.5 11.5H16Q13.5 11.5 13.5 14Q13.5 16.5 16 16.5H20.5", dot = "M17 14A1 1 0 1 1 15 14A1 1 0 1 1 17 14Z") }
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
    val CircleAdd by lazy { outline("CircleAdd", "M21 12A9 9 0 1 1 3 12A9 9 0 1 1 21 12ZM12 8V16M8 12H16") }
    val Receipt by lazy { outline("Receipt", "M7 3.5H17Q20 3.5 20 6.5V21L16 18.5L12 21L8 18.5L4 21V6.5Q4 3.5 7 3.5ZM8 8H16M8 12H13") }
    val Remove by lazy { outline("Remove", "M5 12H19") }
    val Success by lazy { outline("Success", "M21 12A9 9 0 1 1 3 12A9 9 0 1 1 21 12ZM7.5 12L10.5 15L16.5 9", stroke = 1.8f) }
    val Warning by lazy { outline("Warning", "M8.8 5.8Q12 0.8 15.2 5.8L20.4 15.8Q23 20.5 17.7 20.5H6.3Q1 20.5 3.6 15.8ZM12 9V13.5", dot = "M13 17A1 1 0 1 1 11 17A1 1 0 1 1 13 17Z") }
    val Error by lazy { outline("Error", "M21 12A9 9 0 1 1 3 12A9 9 0 1 1 21 12ZM12 6.5V13M12 17H12.01", stroke = 1.8f) }
    val ExecutionFailed by lazy { outline("ExecutionFailed", "M20.1 8.2A9 9 0 1 1 15.8 3.9M9 9L15 15M15 9L9 15") }
    val Check by lazy { outline("Check", "M5 12L10 17L19 7") }
    val Down by lazy { outline("Down", "M6.5 9L12 14.5L17.5 9") }
    val Up by lazy { outline("Up", "M6.5 15L12 9.5L17.5 15") }
    val ArrowUp: ImageVector get() = Send
    val ArrowDown by lazy { outline("ArrowDown", "M12 4V20M5.5 13.5L12 20L18.5 13.5", stroke = 2f) }
    val Right by lazy { outline("Right", "M9 6.5L14.5 12L9 17.5", mirror = true) }
    val Left by lazy { outline("Left", "M15 6.5L9.5 12L15 17.5", mirror = true) }
    val Copy by lazy { outline("Copy", "M11 8H17Q20 8 20 11V17Q20 20 17 20H11Q8 20 8 17V11Q8 8 11 8ZM4.5 15V7.5Q4.5 4.5 7.5 4.5H15") }
    val Edit by lazy { outline("Edit", "M4.5 16.5L15.4 5.6Q17.3 3.7 19.2 5.6Q21.1 7.5 19.2 9.4L8.3 20.3L4.5 20.3ZM13.6 7.4L17.4 11.2") }
    val Delete by lazy { outline("Delete", "M4 6.5H20M9 6.5V3.5H15V6.5M6 6.5L7 18Q7.2 21 10 21H14Q16.8 21 17 18L18 6.5") }
    val Refresh by lazy { outline("Refresh", "M20 10A8 8 0 1 0 19 17M20 4V10H14") }
    val Download by lazy { outline("Download", "M12 3.5V14.5M7.5 10L12 14.5L16.5 10M4.5 16V17.5Q4.5 20.5 7.5 20.5H16.5Q19.5 20.5 19.5 17.5V16") }
    val Upload by lazy { outline("Upload", "M12 14.5V3.5M7.5 8L12 3.5L16.5 8M4.5 16V17.5Q4.5 20.5 7.5 20.5H16.5Q19.5 20.5 19.5 17.5V16") }
    val Share by lazy { outline("Share", "M9 10L15 6M9 14L15 18M9 12A3 3 0 1 1 3 12A3 3 0 1 1 9 12ZM21 4.5A3 3 0 1 1 15 4.5A3 3 0 1 1 21 4.5ZM21 19.5A3 3 0 1 1 15 19.5A3 3 0 1 1 21 19.5Z") }
    val Save by lazy { outline("Save", "M6 3.5H15L20.5 9V18Q20.5 20.5 18 20.5H6Q3.5 20.5 3.5 18V6Q3.5 3.5 6 3.5ZM8 3.5V9H15V3.5M8 20.5V15H16V20.5") }
    val History by lazy { outline("History", "M4 10A8.5 8.5 0 1 1 6 18.5M4 4V10H10M12 7V12L15.5 14") }
    val Pin by lazy { outline("Pin", "M8 4H16L15 10L18 14H6L9 10ZM12 14V21") }
    val Archive by lazy { outline("Archive", "M5 4H19Q21 4 21 6V8H3V6Q3 4 5 4ZM5 8V18Q5 20 7 20H17Q19 20 19 18V8M10 12H14") }
    val Lock by lazy { outline("Lock", "M7.5 10V7A4.5 4.5 0 0 1 16.5 7V10M6.5 10H17.5Q20 10 20 12.5V18Q20 20.5 17.5 20.5H6.5Q4 20.5 4 18V12.5Q4 10 6.5 10ZM12 14V16.5") }
    val Unlock by lazy { outline("Unlock", "M7.5 10V7A4.5 4.5 0 0 1 16 5M6.5 10H17.5Q20 10 20 12.5V18Q20 20.5 17.5 20.5H6.5Q4 20.5 4 18V12.5Q4 10 6.5 10ZM12 14V16.5") }
    val File by lazy { outline("File", "M7.5 3.5H13.2Q14 3.5 14.6 4.1L19.4 8.9Q20 9.5 20 10.3V17.5Q20 20.5 17 20.5H7.5Q4.5 20.5 4.5 17.5V6.5Q4.5 3.5 7.5 3.5ZM13.5 3.7V7Q13.5 10 16.5 10H19.8") }
    val Play by lazy { outline("Play", "M7 5Q7 3 9 4L19 10.5Q21 12 19 13.5L9 20Q7 21 7 19Z") }
    val Stop by lazy { outline("Stop", "M7.5 5H16.5Q19 5 19 7.5V16.5Q19 19 16.5 19H7.5Q5 19 5 16.5V7.5Q5 5 7.5 5Z") }
    val Sort by lazy { outline("Sort", "M4 5.5H20M4 12H15M4 18.5H10") }
    val List by lazy { outline("List", "M4 5.5H20M4 12H20M4 18.5H20") }
    /** Connected execution nodes; the filled terminal node marks the end of the trace. */
    val ExecutionTrace by lazy {
        outline("ExecutionTrace",
            "M7.8 5.5A2.3 2.3 0 1 1 3.2 5.5A2.3 2.3 0 1 1 7.8 5.5ZM7.8 12A2.3 2.3 0 1 1 3.2 12A2.3 2.3 0 1 1 7.8 12Z",
            stroke = 1.6f,
            extraPath = "M5.5 7.8V9.7M5.5 14.3V16.2M12 5.5H20M12 12H17M12 18.5H20",
            extraStroke = 1.8f,
            dot = "M7.8 18.5A2.3 2.3 0 1 1 3.2 18.5A2.3 2.3 0 1 1 7.8 18.5Z")
    }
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
    val MicOff by lazy { outline("MicOff", "M3 3L21 21M9 9V12A3 3 0 0 0 14.12 14.12M15 9.34V6A3 3 0 0 0 9.88 3.88M5.5 11V12A6.5 6.5 0 0 0 16.59 16.59M18.5 12V11M12 18.5V21") }
    val Camera by lazy { outline("Camera", "M6 6.5H8L9.5 4.5Q10 4 11 4H13Q14 4 14.5 4.5L16 6.5H18Q21 6.5 21 9.5V17Q21 20 18 20H6Q3 20 3 17V9.5Q3 6.5 6 6.5ZM16 13A4 4 0 1 1 8 13A4 4 0 1 1 16 13Z") }
    val Image by lazy { outline("Image", "M6 4H18Q21 4 21 7V17Q21 20 18 20H6Q3 20 3 17V7Q3 4 6 4ZM3 16L8.5 10.5L14 16L17 13L21 17", dot = "M17.1 8A1.1 1.1 0 1 1 14.9 8A1.1 1.1 0 1 1 17.1 8Z") }
    val Send by lazy { outline("Send", "M12 20V4M5.5 10.5L12 4L18.5 10.5") }
    val SendEarly by lazy { outline("SendEarly", "M9.8 4.5 Q12 0.5 14.2 4.5 L20 18 Q21.5 22 17.5 20 L13.5 17.8 Q12 17 10.5 17.8 L6.5 20 Q2.5 22 4 18 Z", stroke = 0.8f, dot = "M9.8 4.5 Q12 0.5 14.2 4.5 L20 18 Q21.5 22 17.5 20 L13.5 17.8 Q12 17 10.5 17.8 L6.5 20 Q2.5 22 4 18 Z") }
    val Branch by lazy { outline("Branch", "M6 7A2.5 2.5 0 1 1 6 2A2.5 2.5 0 1 1 6 7ZM6 22A2.5 2.5 0 1 1 6 17A2.5 2.5 0 1 1 6 22ZM18 9A2.5 2.5 0 1 1 18 4A2.5 2.5 0 1 1 18 9ZM6 7V17M18 9Q18 14 6 14") }
    val FolderOpen by lazy { outline("FolderOpen", "M3.5 17V7Q3.5 4.5 6 4.5H9.5L13 8H18Q20.5 8 20.5 10M3.5 17L6 11H21Q22 11 21.5 13L19 19H5.5Q3.5 19 3.5 17Z") }
    val FolderAdd by lazy { outline("FolderAdd", "M3 8V6.5Q3 4 5.5 4H9Q10.2 4 11.2 5.3L12.3 6.5Q13 7 14 7H18.5Q21 7 21 9.5V17.5Q21 20 18.5 20H5.5Q3 20 3 17.5ZM12 10V17M8.5 13.5H15.5") }
    val Menu: ImageVector get() = List
    val Home by lazy { outline("Home", "M3.5 11L12 3.5L20.5 11V19Q20.5 21 18.5 21H15V14H9V21H5.5Q3.5 21 3.5 19Z") }
    val External by lazy { outline("External", "M14 4H20V10M19.5 4.5L11 13M10 5H7Q4 5 4 8V17Q4 20 7 20H16Q19 20 19 17V14") }
    val Cut by lazy { outline("Cut", "M9 7A3 3 0 1 1 3 7A3 3 0 1 1 9 7ZM9 17A3 3 0 1 1 3 17A3 3 0 1 1 9 17ZM8.5 9L20 20M8.5 15L20 4") }
    val Paste by lazy { outline("Paste", "M9 4H6Q4 4 4 6V19Q4 21 6 21H18Q20 21 20 19V6Q20 4 18 4H15M9 2.5H15V6.5H9Z") }
    val SelectAll by lazy { outline("SelectAll", "M4 9V6Q4 4 6 4H9M15 4H18Q20 4 20 6V9M20 15V18Q20 20 18 20H15M9 20H6Q4 20 4 18V15M8 12L11 15L16 9") }
    val ZoomIn by lazy { outline("ZoomIn", "M16 10A6.5 6.5 0 1 1 3 10A6.5 6.5 0 1 1 16 10ZM14.5 15L20.5 21M9.5 7V13M6.5 10H12.5") }
    val ZoomOut by lazy { outline("ZoomOut", "M16 10A6.5 6.5 0 1 1 3 10A6.5 6.5 0 1 1 16 10ZM14.5 15L20.5 21M6.5 10H12.5") }
    val Fullscreen by lazy { outline("Fullscreen", "M4.5 9V7Q4.5 4.5 7 4.5H9M15 4.5H17Q19.5 4.5 19.5 7V9M19.5 15V17Q19.5 19.5 17 19.5H15M9 19.5H7Q4.5 19.5 4.5 17V15") }
    val FullscreenExit by lazy { outline("FullscreenExit", "M9 4.5V7Q9 9 7 9H4.5M15 4.5V7Q15 9 17 9H19.5M19.5 15H17Q15 15 15 17V19.5M4.5 15H7Q9 15 9 17V19.5") }
    val Undo by lazy { outline("Undo", "M4 5V11H10M4 11Q7 6 13 6Q20 6 20 13Q20 19 14 19", mirror = true) }
    val Redo by lazy { outline("Redo", "M20 5V11H14M20 11Q17 6 11 6Q4 6 4 13Q4 19 10 19", mirror = true) }
    val Unarchive by lazy { outline("Unarchive", "M5 4H19Q21 4 21 6V8H3V6Q3 4 5 4ZM5 8V18Q5 20 7 20H17Q19 20 19 18V8M12 16V10M9 13L12 10L15 13") }
    val More by lazy { outline("More", "", dot = "M13.65 5.5A1.65 1.65 0 1 1 10.35 5.5A1.65 1.65 0 1 1 13.65 5.5Z M13.65 12A1.65 1.65 0 1 1 10.35 12A1.65 1.65 0 1 1 13.65 12Z M13.65 18.5A1.65 1.65 0 1 1 10.35 18.5A1.65 1.65 0 1 1 13.65 18.5Z") }
    val MoreHorizontal by lazy { outline("MoreHorizontal", "", dot = "M7.15 12A1.65 1.65 0 1 1 3.85 12A1.65 1.65 0 1 1 7.15 12Z M13.65 12A1.65 1.65 0 1 1 10.35 12A1.65 1.65 0 1 1 13.65 12Z M20.15 12A1.65 1.65 0 1 1 16.85 12A1.65 1.65 0 1 1 20.15 12Z") }

    // V2 supplemental icons — approved geometry in docs/ui-design-system-v1.md.
    val Storage by lazy { outline("Storage", "M7 4H17Q18.5 4 19.2 5.6L21.2 12Q21.5 13 21.5 14V17.5Q21.5 20 19 20H5Q2.5 20 2.5 17.5V14Q2.5 13 2.8 12L4.8 5.6Q5.5 4 7 4ZM3 13H21", dot = "M18.55 16.5A1.05 1.05 0 1 1 16.45 16.5A1.05 1.05 0 1 1 18.55 16.5Z") }
    val SdCard by lazy { outline("SdCard", "M11 3H18Q20 3 20 5V19Q20 21 18 21H6Q4 21 4 19V11ZM12 6V9M16 6V9") }
    val Package by lazy { outline("Package", "M7 3H17Q20 3 20 6V18Q20 21 17 21H7Q4 21 4 18V6Q4 3 7 3ZM12 3V13M9.5 13H14.5") }
    val Attachment by lazy { outline("Attachment", "M18.4663 13.7853L13.7823 18.9874A6 6 0 0 1 4.8646 10.9578L10.8868 4.2695A4 4 0 0 1 16.8319 9.6225L10.8098 16.3108A2 2 0 0 1 7.8372 13.6343L12.6549 8.2837") }
    val FolderOff by lazy { outline("FolderOff", "M8 4H9L12 7H19Q21 7 21 9V14M3 9V18Q3 20 5 20H16M3 3L21 21") }
    val ImageOff by lazy { outline("ImageOff", "M9 3H18Q21 3 21 6V15M3 9V18Q3 21 6 21H16M3 17L7.5 12.5M15 9L17 7L21 11M3 3L21 21") }
    val WrapText by lazy { outline("WrapText", "M4 5H20M20 10V14Q20 17 17 17H4M8 13L4 17L8 21") }
    val AutoFix by lazy { outline("AutoFix", "M4.5 19.5L12.5 11.5M18 3.5V9.5M15 6.5H21") }
    val Bolt by lazy { outline("Bolt", "M13.5 3Q14 2.5 13.8 4L12.5 10H18.5Q20 10 19 11.5L10.5 21Q9.5 22 10 20.5L11.5 14H5.5Q4 14 5 12.5Z") }
    val RouteSwitch by lazy { outline("RouteSwitch", "M4 6H7C11 6 13 18 17 18H20M17 15L20 18L17 21M4 18H7Q8.5 18 9.5 15.5M14.5 8.5Q15.5 6 17 6H20M17 3L20 6L17 9") }
    val Ethernet by lazy { outline("Ethernet", "M9 4H15A4 4 0 0 1 19 8V11A4 4 0 0 1 15 15H9A4 4 0 0 1 5 11V8A4 4 0 0 1 9 4ZM9 9.5H15M12 15V21") }
    val DragHandle by lazy { outline("DragHandle", "", dot = "M10.65 6A1.65 1.65 0 1 1 7.35 6A1.65 1.65 0 1 1 10.65 6Z M10.65 12A1.65 1.65 0 1 1 7.35 12A1.65 1.65 0 1 1 10.65 12Z M10.65 18A1.65 1.65 0 1 1 7.35 18A1.65 1.65 0 1 1 10.65 18Z M16.65 6A1.65 1.65 0 1 1 13.35 6A1.65 1.65 0 1 1 16.65 6Z M16.65 12A1.65 1.65 0 1 1 13.35 12A1.65 1.65 0 1 1 16.65 12Z M16.65 18A1.65 1.65 0 1 1 13.35 18A1.65 1.65 0 1 1 16.65 18Z") }
    val Pause by lazy { outline("Pause", "", dot = "M8 4.5H8A1.5 1.5 0 0 1 9.5 6V18A1.5 1.5 0 0 1 8 19.5H8A1.5 1.5 0 0 1 6.5 18V6A1.5 1.5 0 0 1 8 4.5ZM16 4.5H16A1.5 1.5 0 0 1 17.5 6V18A1.5 1.5 0 0 1 16 19.5H16A1.5 1.5 0 0 1 14.5 18V6A1.5 1.5 0 0 1 16 4.5Z") }
    val FastForward by lazy { outline("FastForward", "", dot = "M3.5 7Q3.5 5.5 5 6.5L11 11Q12.5 12 11 13L5 17.5Q3.5 18.5 3.5 17ZM13 7Q13 5.5 14.5 6.5L20.5 11Q22 12 20.5 13L14.5 17.5Q13 18.5 13 17Z") }
    val FastRewind by lazy { outline("FastRewind", "", dot = "M20.5 7Q20.5 5.5 19 6.5L13 11Q11.5 12 13 13L19 17.5Q20.5 18.5 20.5 17ZM11 7Q11 5.5 9.5 6.5L3.5 11Q2 12 3.5 13L9.5 17.5Q11 18.5 11 17Z") }
    val VolumeUp by lazy { outline("VolumeUp", "M4 9H7L12 5Q13 4.3 13 6V18Q13 19.7 12 19L7 15H4Q3 15 3 14V10Q3 9 4 9ZM16.5 8Q21 12 16.5 16") }
    val VolumeOff by lazy { outline("VolumeOff", "M4 9H7L12 5Q13 4.3 13 6V18Q13 19.7 12 19L7 15H4Q3 15 3 14V10Q3 9 4 9ZM17 9.5L22 14.5M22 9.5L17 14.5") }
    val PlaybackSpeed by lazy { outline("PlaybackSpeed", "M4.5 18A9 9 0 1 1 19.5 18M12 13L17 7") }
    val Replay by lazy { outline("Replay", "M5 7A8.5 8.5 0 1 1 3.8 15M5 2.5V7H9.5M10 9L15 12L10 15Z") }
    val Replay10 by lazy { outline("Replay10", "M6 5.5A9 9 0 1 1 3 13M6 1.8V5.5H9.7", extraPath = "M8.3 10.1L10 9V15M14 9Q16.2 9 16.2 12Q16.2 15 14 15Q11.8 15 11.8 12Q11.8 9 14 9Z", extraStroke = 1.1f) }
    val Forward10 by lazy { outline("Forward10", "M18 5.5A9 9 0 1 0 21 13M18 1.8V5.5H14.3", extraPath = "M8.3 10.1L10 9V15M14 9Q16.2 9 16.2 12Q16.2 15 14 15Q11.8 15 11.8 12Q11.8 9 14 9Z", extraStroke = 1.1f) }
    val AudioWave by lazy { outline("AudioWave", "M6 8V16M12 3V21M18 8V16") }
    val Headset by lazy { outline("Headset", "M4 13V11A8 8 0 0 1 20 11V16Q20 20 16 20H13", extraPath = "M4 12.5V17M20 12.5V17", extraStroke = 3.8f) }
    val ScreenRotation by lazy { outline("ScreenRotation", "M10.8 6.75H13.2A1.8 1.8 0 0 1 15 8.55V15.45A1.8 1.8 0 0 1 13.2 17.25H10.8A1.8 1.8 0 0 1 9 15.45V8.55A1.8 1.8 0 0 1 10.8 6.75ZM3 12A9 9 0 0 1 12 3M8.5 1.5L12 3L9.5 4.2M21 12A9 9 0 0 1 12 21M15.5 22.5L12 21L14.5 19.8") }
    val BackupRestore by lazy { outline("BackupRestore", "M20 7A8 4 0 1 1 4 7A8 4 0 1 1 20 7ZM4 7V17A8 4 0 0 0 20 17V7M4 12A8 4 0 0 0 20 12") }
    val Workspace by lazy { outline("Workspace", "M3.5 10V7Q3.5 3.5 7 3.5H17Q20.5 3.5 20.5 7V10M3.5 14V17Q3.5 20.5 7 20.5H17Q20.5 20.5 20.5 17V14M8 12H16") }
    val Login by lazy { outline("Login", "M15 4H18Q21 4 21 7V17Q21 20 18 20H15M4 12H12M8 8L12 12L8 16") }
    val Logout by lazy { outline("Logout", "M15 4H18Q21 4 21 7V17Q21 20 18 20H15M4 12H12M8 8L4 12L8 16") }
    val Filter by lazy { outline("Filter", "M3.5 6H20.5M7 12H17M10.5 18H13.5") }
    val SidebarCollapsed by lazy { outline("SidebarCollapsed", "M6.5 4H17.5A3.5 3.5 0 0 1 21 7.5V16.5A3.5 3.5 0 0 1 17.5 20H6.5A3.5 3.5 0 0 1 3 16.5V7.5A3.5 3.5 0 0 1 6.5 4Z", dot = "M6.95 7H6.95A0.95 0.95 0 0 1 7.9 7.95V16.05A0.95 0.95 0 0 1 6.95 17H6.95A0.95 0.95 0 0 1 6 16.05V7.95A0.95 0.95 0 0 1 6.95 7Z") }
    val SidebarExpanded by lazy { outline("SidebarExpanded", "M6.5 4H17.5A3.5 3.5 0 0 1 21 7.5V16.5A3.5 3.5 0 0 1 17.5 20H6.5A3.5 3.5 0 0 1 3 16.5V7.5A3.5 3.5 0 0 1 6.5 4Z", dot = "M7.6 7H9.4A1.6 1.6 0 0 1 11 8.6V15.4A1.6 1.6 0 0 1 9.4 17H7.6A1.6 1.6 0 0 1 6 15.4V8.6A1.6 1.6 0 0 1 7.6 7Z") }
    // Lucide-derived V2 supplement; ISC/MIT notices in docs/licenses/lucide.txt.
    val Reasoning by lazy { outline("Reasoning", "M12 13h4 M12 18h6a2 2 0 0 1 2 2v1 M12 8h8 M12 9a4.17 4.17 0 0 1-3 4 M16 8V5a2 2 0 0 1 2-2 M6 18a4 4 0 0 1-2-7.465 M6.004 5.125a4 4 0 0 0-2.526 5.77 M6.294 6.294A3 3 0 1 1 12 5v13a4 4 0 1 1-7.967-.518", dot = "M15.4 13a0.6 0.6 0 1 0 1.2 0a0.6 0.6 0 1 0 -1.2 0Z M17.4 3a0.6 0.6 0 1 0 1.2 0a0.6 0.6 0 1 0 -1.2 0Z M19.4 21a0.6 0.6 0 1 0 1.2 0a0.6 0.6 0 1 0 -1.2 0Z M19.4 8a0.6 0.6 0 1 0 1.2 0a0.6 0.6 0 1 0 -1.2 0Z") }
    val Lightbulb by lazy { outline("Lightbulb", "M15 14c.2-1 .7-1.7 1.5-2.5 1-.9 1.5-2.2 1.5-3.5A6 6 0 0 0 6 8c0 1 .2 2.2 1.5 3.5.7.7 1.3 1.5 1.5 2.5 M9 18h6 M10 22h4") }
    val Plan by lazy { outline("Plan", "M14.106 5.553a2 2 0 0 0 1.788 0l3.659-1.83A1 1 0 0 1 21 4.619v12.764a1 1 0 0 1-.553.894l-4.553 2.277a2 2 0 0 1-1.788 0l-4.212-2.106a2 2 0 0 0-1.788 0l-3.659 1.83A1 1 0 0 1 3 19.381V6.618a1 1 0 0 1 .553-.894l4.553-2.277a2 2 0 0 1 1.788 0z M15 5.764v15 M9 3.236v15") }
    val Reply by lazy { outline("Reply", "M20 18v-2a4 4 0 0 0-4-4H4 M9 17l-5-5 5-5", mirror = true) }
    val Hand by lazy { outline("Hand", "M18 11V6a2 2 0 0 0-2-2a2 2 0 0 0-2 2 M14 10V4a2 2 0 0 0-2-2a2 2 0 0 0-2 2v2 M10 10.5V6a2 2 0 0 0-2-2a2 2 0 0 0-2 2v8 M18 8a2 2 0 1 1 4 0v6a8 8 0 0 1-8 8h-2c-2.8 0-4.5-.86-5.99-2.34l-3.6-3.6a2 2 0 0 1 2.83-2.82L7 15") }
    val CircleMinus by lazy { outline("CircleMinus", "M3 12a9 9 0 1 0 18 0a9 9 0 1 0 -18 0Z M8 12h8") }
    val Help by lazy { outline("Help", "M3 12a9 9 0 1 0 18 0a9 9 0 1 0 -18 0Z M9 9.5a3 2.5 0 0 1 6 0c0 2-2 2-3 3.5", dot = "M11.1 17a0.9 0.9 0 1 0 1.8 0a0.9 0.9 0 1 0 -1.8 0Z") }
    val Wrench by lazy { outline("Wrench", "M14.7 6.3a1 1 0 0 0 0 1.4l1.6 1.6a1 1 0 0 0 1.4 0l3.106-3.105c.32-.322.863-.22.983.218a6 6 0 0 1-8.259 7.057l-7.91 7.91a1 1 0 0 1-2.999-3l7.91-7.91a6 6 0 0 1 7.057-8.259c.438.12.54.662.219.984z") }
    val FolderArchive by lazy { outline("FolderArchive", "M13 19a2 2 0 1 0 4 0a2 2 0 1 0 -4 0Z M20.9 19.8A2 2 0 0 0 22 18V8a2 2 0 0 0-2-2h-7.9a2 2 0 0 1-1.69-.9L9.6 3.9A2 2 0 0 0 7.93 3H4a2 2 0 0 0-2 2v13a2 2 0 0 0 2 2h5.1 M15 11v-1 M15 17v-2") }
    val FolderMove by lazy { outline("FolderMove", "M2 13h8 M2 9V5a2 2 0 0 1 2-2h3.9a2 2 0 0 1 1.69.9l.81 1.2a2 2 0 0 0 1.67.9H20a2 2 0 0 1 2 2v10a2 2 0 0 1-2 2H4a2 2 0 0 1-2-2v-1 M7 16l3-3-3-3", mirror = true) }
    val FolderRestore by lazy { outline("FolderRestore", "M2 13h8 M2 7.37V5a2 2 0 0 1 2-2h3.9a2 2 0 0 1 1.69.9l.81 1.2a2 2 0 0 0 1.67.9H20a2 2 0 0 1 2 2v10a2 2 0 0 1-2 2H4a2 2 0 0 1-1.796-1 M5 10l-3 3 3 3", mirror = true) }
    val Tabs by lazy { outline("Tabs", "M5 3H19Q21 3 21 5V19Q21 21 19 21H5Q3 21 3 19V5Q3 3 5 3Z M3 9h18 M9 21V9") }
    val SearchOff by lazy { outline("SearchOff", "M3 11a8 8 0 1 0 16 0a8 8 0 1 0 -16 0Z M13.5 8.5l-5 5 M8.5 8.5l5 5 M21 21l-4.3-4.3") }
    val Deselect by lazy { outline("Deselect", "M5 3a2 2 0 0 0-2 2 M19 3a2 2 0 0 1 2 2 M21 19a2 2 0 0 1-2 2 M5 21a2 2 0 0 1-2-2 M9 3h1 M9 21h1 M14 3h1 M14 21h1 M3 9v1 M21 9v1 M3 14v1 M21 14v1") }
    val Monitor by lazy { outline("Monitor", "M4 3H20Q22 3 22 5V15Q22 17 20 17H4Q2 17 2 15V5Q2 3 4 3Z M8 21H16 M12 17V21") }
    val Skip by lazy { outline("Skip", "M21 4v16 M6.029 4.285A2 2 0 0 0 3 6v12a2 2 0 0 0 3.029 1.715l9.997-5.998a2 2 0 0 0 .003-3.432z") }
    val Replace by lazy { outline("Replace", "M14 4a1 1 0 0 1 1-1 M15 10a1 1 0 0 1-1-1 M21 4a1 1 0 0 0-1-1 M21 9a1 1 0 0 1-1 1 M3 7l3 3 3-3 M6 10V5a2 2 0 0 1 2-2h2 M4 14H9Q10 14 10 15V20Q10 21 9 21H4Q3 21 3 20V15Q3 14 4 14Z") }
    val Clock by lazy { outline("Clock", "M3 12a9 9 0 1 0 18 0a9 9 0 1 0 -18 0Z M12 6v6l4 2") }
    val Rocket by lazy { outline("Rocket", "M12 15v5s3.03-.55 4-2c1.08-1.62 0-5 0-5 M4.5 16.5c-1.5 1.26-2 5-2 5s3.74-.5 5-2c.71-.84.7-2.13-.09-2.91a2.18 2.18 0 0 0-2.91-.09 M9 12a22 22 0 0 1 2-3.95A12.88 12.88 0 0 1 22 2c0 2.72-.78 7.5-6 11a22.4 22.4 0 0 1-4 2z M9 12H4s.55-3.03 2-4c1.62-1.08 5 .05 5 .05") }
    val Contrast by lazy { outline("Contrast", "M3 12a9 9 0 1 0 18 0a9 9 0 1 0 -18 0Z M12 18a6 6 0 0 0 0-12v12z") }
    val Vibrate by lazy { outline("Vibrate", "M10 5H14Q16 5 16 7V17Q16 19 14 19H10Q8 19 8 17V7Q8 5 10 5Z M2 8l2 2-2 2 2 2-2 2 M22 8l-2 2 2 2-2 2 2 2") }
    val Cable by lazy { outline("Cable", "M17 19a1 1 0 0 1-1-1v-2a2 2 0 0 1 2-2h2a2 2 0 0 1 2 2v2a1 1 0 0 1-1 1z M17 21v-2 M19 14V6.5a3.5 3.5 0 0 0-7 0v11a3.5 3.5 0 0 1-7 0V10 M21 21v-2 M3 5V3 M4 10a2 2 0 0 1-2-2V6a1 1 0 0 1 1-1h4a1 1 0 0 1 1 1v2a2 2 0 0 1-2 2z M7 5V3") }
    val Brush by lazy { outline("Brush", "M11 10l3 3 M6.5 21A3.5 3.5 0 1 0 3 17.5a2.62 2.62 0 0 1-.708 1.792A1 1 0 0 0 3 21z M9.969 17.031 21.378 5.624a1 1 0 0 0-3.002-3.002L6.967 14.031") }
    val Store by lazy { outline("Store", "M15 21v-5a1 1 0 0 0-1-1h-4a1 1 0 0 0-1 1v5 M17.774 10.31a1.12 1.12 0 0 0-1.549 0 2.5 2.5 0 0 1-3.451 0 1.12 1.12 0 0 0-1.548 0 2.5 2.5 0 0 1-3.452 0 1.12 1.12 0 0 0-1.549 0 2.5 2.5 0 0 1-3.77-3.248l2.889-4.184A2 2 0 0 1 7 2h10a2 2 0 0 1 1.653.873l2.895 4.192a2.5 2.5 0 0 1-3.774 3.244 M4 10.95V19a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2v-8.05") }
    val Palette by lazy { outline("Palette", "M12 22a1 1 0 0 1 0-20 10 9 0 0 1 10 9 5 5 0 0 1-5 5h-2.25a1.75 1.75 0 0 0-1.4 2.8l.3.4a1.75 1.75 0 0 1-1.4 2.8z", dot = "M12.5 6.5a1 1 0 1 0 2 0a1 1 0 1 0 -2 0Z M16.5 10.5a1 1 0 1 0 2 0a1 1 0 1 0 -2 0Z M5.5 12.5a1 1 0 1 0 2 0a1 1 0 1 0 -2 0Z M7.5 7.5a1 1 0 1 0 2 0a1 1 0 1 0 -2 0Z") }
    val Sun by lazy { outline("Sun", "M8 12a4 4 0 1 0 8 0a4 4 0 1 0 -8 0Z M12 2v2 M12 20v2 M4.93 4.93l1.41 1.41 M17.66 17.66l1.41 1.41 M2 12h2 M20 12h2 M6.34 17.66l-1.41 1.41 M19.07 4.93l-1.41 1.41") }
    val SystemTheme by lazy { outline("SystemTheme", "M12 2v2 M14.837 16.385a6 6 0 1 1-7.223-7.222c.624-.147.97.66.715 1.248a4 4 0 0 0 5.26 5.259c.589-.255 1.396.09 1.248.715 M16 12a4 4 0 0 0-4-4 M19 5l-1.256 1.256 M20 12h2") }
    val NotificationsOff by lazy { outline("NotificationsOff", "M10.268 21a2 2 0 0 0 3.464 0 M17 17H4a1 1 0 0 1-.74-1.673C4.59 13.956 6 12.499 6 8a6 6 0 0 1 .258-1.742 M2 2l20 20 M8.668 3.01A6 6 0 0 1 18 8c0 2.687.77 4.653 1.707 6.05") }
    val Key by lazy { outline("Key", "M2.586 17.414A2 2 0 0 0 2 18.828V21a1 1 0 0 0 1 1h3a1 1 0 0 0 1-1v-1a1 1 0 0 1 1-1h1a1 1 0 0 0 1-1v-1a1 1 0 0 1 1-1h.172a2 2 0 0 0 1.414-.586l.814-.814a6.5 6.5 0 1 0-4-4z", dot = "M15.6 7.5a0.9 0.9 0 1 0 1.8 0a0.9 0.9 0 1 0 -1.8 0Z") }
    val Globe by lazy { outline("Globe", "M2 12a10 10 0 1 0 20 0a10 10 0 1 0 -20 0Z M12 2a14.5 14.5 0 0 0 0 20 14.5 14.5 0 0 0 0-20 M2 12h20") }
    val Gauge by lazy { outline("Gauge", "M12 14l4-4 M3.34 19a10 10 0 1 1 17.32 0") }
    val Usage by lazy { outline("Usage", "M3 12H7L9.5 6L14.5 18L17 12H21") }
    val Bug by lazy { outline("Bug", "M12 20v-9 M14 7a4 4 0 0 1 4 4v3a6 6 0 0 1-12 0v-3a4 4 0 0 1 4-4z M14.12 3.88 16 2 M21 21a4 4 0 0 0-3.81-4 M21 5a4 4 0 0 1-3.55 3.97 M22 13h-4 M3 21a4 4 0 0 1 3.81-4 M3 5a4 4 0 0 0 3.55 3.97 M6 13H2 M8 2l1.88 1.88 M9 7.13V6a3 3 0 1 1 6 0v1.13") }
    val Touch by lazy { outline("Touch", "M14 4.1 12 6 M5.1 8l-2.9-.8 M6 12l-1.9 2 M7.2 2.2 8 5.1 M9.037 9.69a.498.498 0 0 1 .653-.653l11 4.5a.5.5 0 0 1-.074.949l-4.349 1.041a1 1 0 0 0-.74.739l-1.04 4.35a.5.5 0 0 1-.95.074z") }
    val Repository by lazy { outline("Repository", "M9 18a3 3 0 1 0 6 0a3 3 0 1 0 -6 0Z M3 6a3 3 0 1 0 6 0a3 3 0 1 0 -6 0Z M15 6a3 3 0 1 0 6 0a3 3 0 1 0 -6 0Z M18 9v2c0 .6-.4 1-1 1H7c-.6 0-1-.4-1-1V9 M12 12v3") }
    val Power by lazy { outline("Power", "M12 2v10 M18.4 6.6a9 9 0 1 1-12.77.04") }
    val ClearList by lazy { outline("ClearList", "M16 5H3 M11 12H3 M16 19H3 M15.5 9.5l5 5 M20.5 9.5l-5 5") }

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
    CircleAdd({ DsRoundedIcons.CircleAdd }),
    Receipt({ DsRoundedIcons.Receipt }),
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
    MicOff({ DsRoundedIcons.MicOff }),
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
    MoreHorizontal({ DsRoundedIcons.MoreHorizontal }),
    Camera({ DsRoundedIcons.Camera }),
    CaseSensitive({ DsRoundedIcons.CaseSensitive }),
    Diff({ DsRoundedIcons.Diff }),
    ArrowUp({ DsRoundedIcons.ArrowUp }),
    ArrowDown({ DsRoundedIcons.ArrowDown }),
    Storage({ DsRoundedIcons.Storage }),
    SdCard({ DsRoundedIcons.SdCard }),
    Package({ DsRoundedIcons.Package }),
    Attachment({ DsRoundedIcons.Attachment }),
    FolderOff({ DsRoundedIcons.FolderOff }),
    ImageOff({ DsRoundedIcons.ImageOff }),
    WrapText({ DsRoundedIcons.WrapText }),
    AutoFix({ DsRoundedIcons.AutoFix }),
    Bolt({ DsRoundedIcons.Bolt }),
    RouteSwitch({ DsRoundedIcons.RouteSwitch }),
    Ethernet({ DsRoundedIcons.Ethernet }),
    DragHandle({ DsRoundedIcons.DragHandle }),
    Pause({ DsRoundedIcons.Pause }),
    FastForward({ DsRoundedIcons.FastForward }),
    FastRewind({ DsRoundedIcons.FastRewind }),
    VolumeUp({ DsRoundedIcons.VolumeUp }),
    VolumeOff({ DsRoundedIcons.VolumeOff }),
    PlaybackSpeed({ DsRoundedIcons.PlaybackSpeed }),
    Replay({ DsRoundedIcons.Replay }),
    Replay10({ DsRoundedIcons.Replay10 }),
    Forward10({ DsRoundedIcons.Forward10 }),
    AudioWave({ DsRoundedIcons.AudioWave }),
    Headset({ DsRoundedIcons.Headset }),
    ScreenRotation({ DsRoundedIcons.ScreenRotation }),
    BackupRestore({ DsRoundedIcons.BackupRestore }),
    Workspace({ DsRoundedIcons.Workspace }),
    Login({ DsRoundedIcons.Login }),
    Logout({ DsRoundedIcons.Logout }),
    Filter({ DsRoundedIcons.Filter }),
    SidebarCollapsed({ DsRoundedIcons.SidebarCollapsed }),
    SidebarExpanded({ DsRoundedIcons.SidebarExpanded }),
    Reasoning({ DsRoundedIcons.Reasoning }),
    Lightbulb({ DsRoundedIcons.Lightbulb }),
    Plan({ DsRoundedIcons.Plan }),
    Reply({ DsRoundedIcons.Reply }),
    Hand({ DsRoundedIcons.Hand }),
    CircleMinus({ DsRoundedIcons.CircleMinus }),
    Help({ DsRoundedIcons.Help }),
    Wrench({ DsRoundedIcons.Wrench }),
    FolderArchive({ DsRoundedIcons.FolderArchive }),
    FolderMove({ DsRoundedIcons.FolderMove }),
    FolderRestore({ DsRoundedIcons.FolderRestore }),
    Tabs({ DsRoundedIcons.Tabs }),
    SearchOff({ DsRoundedIcons.SearchOff }),
    Deselect({ DsRoundedIcons.Deselect }),
    Monitor({ DsRoundedIcons.Monitor }),
    Skip({ DsRoundedIcons.Skip }),
    Replace({ DsRoundedIcons.Replace }),
    Clock({ DsRoundedIcons.Clock }),
    Rocket({ DsRoundedIcons.Rocket }),
    Contrast({ DsRoundedIcons.Contrast }),
    Vibrate({ DsRoundedIcons.Vibrate }),
    Cable({ DsRoundedIcons.Cable }),
    Brush({ DsRoundedIcons.Brush }),
    Store({ DsRoundedIcons.Store }),
    Palette({ DsRoundedIcons.Palette }),
    Sun({ DsRoundedIcons.Sun }),
    SystemTheme({ DsRoundedIcons.SystemTheme }),
    NotificationsOff({ DsRoundedIcons.NotificationsOff }),
    Key({ DsRoundedIcons.Key }),
    Globe({ DsRoundedIcons.Globe }),
    Gauge({ DsRoundedIcons.Gauge }),
    Usage({ DsRoundedIcons.Usage }),
    Bug({ DsRoundedIcons.Bug }),
    Touch({ DsRoundedIcons.Touch }),
    Repository({ DsRoundedIcons.Repository }),
    Power({ DsRoundedIcons.Power }),
    ClearList({ DsRoundedIcons.ClearList });

    val vector: ImageVector get() = provider()
}

@Composable
fun DsIcon(
    kind: DsIconKind,
    contentDescription: String? = null,
    modifier: Modifier = Modifier,
    size: Dp = AgclioDesign.iconSizes.md,
    tint: Color = MaterialTheme.colorScheme.onSurface
) {
    Icon(kind.vector, contentDescription, modifier.size(size), tint)
}
