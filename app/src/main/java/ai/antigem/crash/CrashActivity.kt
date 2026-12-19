package ai.antigem.crash

import ai.antigem.ui.designsystem.DsInsetBlock
import ai.antigem.ui.designsystem.DsJoinedActionPair
import ai.antigem.ui.designsystem.DsRoundedIcons

import ai.antigem.core.resources.R
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppMotion
import ai.antigem.theme.GeminiTheme
import ai.antigem.theme.applyAgclioWindowEdgeToEdge
import ai.antigem.ui.designsystem.DsActionPair
import ai.antigem.ui.designsystem.DsAction
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsDisclosureHeader
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsPageFrame
import ai.antigem.ui.designsystem.DsStatusTone
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.annotation.StringRes
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.keyframes
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.cos
import kotlin.math.sin

/**
 * Shown (in the `:crash` process) after the app crashed: a dizzy little character, the error, and buttons to report
 * it as a GitHub issue, copy or share the report, or restart the app. The report comes from [CrashHandler].
 */
class CrashActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.auto(
                android.graphics.Color.TRANSPARENT,
                android.graphics.Color.TRANSPARENT
            ),
            navigationBarStyle = SystemBarStyle.auto(
                android.graphics.Color.TRANSPARENT,
                android.graphics.Color.TRANSPARENT
            )
        )
        super.onCreate(savedInstanceState)
        ai.antigem.theme.ThemeManager.init(applicationContext)
        applyAgclioWindowEdgeToEdge(window)
        val report = runCatching { CrashHandler.reportFile(this).readText() }.getOrNull()
            ?.takeIf { it.isNotBlank() } ?: getString(R.string.crash_report_missing)
        // The error line (like "java.lang.OutOfMemoryError: …") is the first line after the header block.
        val errorLine = report.substringAfter("\n\n", report).lineSequence().firstOrNull { it.isNotBlank() }.orEmpty()
        setContent {
            val themeMode = remember {
                runCatching {
                    ai.antigem.data.preferences.AuthPreferences.getInstance(applicationContext).getThemeModeSync()
                }.getOrDefault("SYSTEM")
            }
            val systemDark = isSystemInDarkTheme()
            val dark = when (themeMode) {
                "DARK" -> true
                "LIGHT" -> false
                else -> systemDark
            }
            GeminiTheme(darkTheme = dark, groupedSystemBars = true) {
                DsPageFrame {
                    CrashScreen(
                        errorLine = errorLine,
                        report = report,
                        onReport = { reportOnGitHub(report, errorLine) },
                        onCopy = { copy(report); toast(R.string.crash_report_copied) },
                        onShare = { share(report) },
                        onRestart = { restartApp() },
                        onClose = { finishAndRemoveTask() }
                    )
                }
            }
        }
    }

    /** Copies the full report and opens a new GitHub issue with it filled in (cut to fit the link if it is long). */
    private fun reportOnGitHub(report: String, errorLine: String) {
        copy(report)
        val title = "Crash: " + errorLine.ifBlank { "the app crashed" }.take(120)
        fun body(text: String, cut: Boolean) = buildString {
            appendLine("**What were you doing when it crashed?**")
            appendLine()
            appendLine("<!-- for example: typing a message in a chat -->")
            appendLine()
            appendLine("**Crash report**")
            appendLine()
            appendLine("```")
            appendLine(text)
            appendLine("```")
            if (cut) {
                appendLine()
                appendLine("_The report was cut to fit. The full report is in your clipboard: paste it here._")
            }
        }
        fun url(body: String) = "$ISSUES_URL?title=${Uri.encode(title)}&body=${Uri.encode(body)}"
        // Browsers and GitHub refuse very long links: drop lines from the end until it fits.
        var lines = report.lines()
        var link = url(body(report, cut = false))
        while (link.length > MAX_URL_CHARS && lines.size > 10) {
            lines = lines.dropLast(maxOf(1, lines.size / 10))
            link = url(body(lines.joinToString("\n") + "\n…", cut = true))
        }
        val opened = runCatching {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(link)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }.isSuccess
        toast(if (opened) R.string.crash_report_copied_to_issue else R.string.crash_report_no_browser)
    }

    private fun copy(text: String) {
        runCatching {
            (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
                .setPrimaryClip(ClipData.newPlainText(getString(R.string.crash_report_subject), text))
        }
    }

    private fun share(text: String) {
        runCatching {
            startActivity(
                Intent.createChooser(
                    Intent(Intent.ACTION_SEND).setType("text/plain")
                        .putExtra(Intent.EXTRA_SUBJECT, getString(R.string.crash_report_subject))
                        .putExtra(Intent.EXTRA_TEXT, text),
                    getString(R.string.crash_report_share)
                )
            )
        }.onFailure { toast(R.string.crash_report_no_share_target) }
    }

    private fun restartApp() {
        packageManager.getLaunchIntentForPackage(packageName)?.let {
            startActivity(it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
        }
        finishAndRemoveTask()
    }

    private fun toast(@StringRes message: Int) = Toast.makeText(this, message, Toast.LENGTH_LONG).show()

    private companion object {
        const val ISSUES_URL = "https://github.com/soda101401-coder/Agclio/issues/new"
        const val MAX_URL_CHARS = 7500
    }
}

private val Terracotta = Color(0xFFD97757)

@Composable
private fun CrashScreen(
    errorLine: String,
    report: String,
    onReport: () -> Unit,
    onCopy: () -> Unit,
    onShare: () -> Unit,
    onRestart: () -> Unit,
    onClose: () -> Unit
) {
    var showDetails by remember { mutableStateOf(false) }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 24.dp, vertical = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Spacer(Modifier.height(12.dp))
        DizzyBlob(Modifier.size(190.dp))
        Text(
            stringResource(R.string.crash_screen_title),
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.Bold,
            textAlign = TextAlign.Center
        )
        Spacer(Modifier.height(8.dp))
        Text(
            stringResource(R.string.crash_screen_body),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center
        )
        if (errorLine.isNotBlank()) {
            Spacer(Modifier.height(16.dp))
            DsHintBanner(
                text = errorLine,
                icon = DsRoundedIcons.Error,
                tone = DsStatusTone.DANGER
            )
        }
        Spacer(Modifier.height(20.dp))
        DsButton(
            text = stringResource(R.string.crash_screen_report_on_github),
            onClick = onReport,
            kind = DsButtonKind.SECONDARY,
            leadingIcon = DsRoundedIcons.Bug,
            modifier = Modifier.fillMaxWidth()
        )
        Spacer(Modifier.height(8.dp))
        DsJoinedActionPair(
            first = DsAction(
                label = stringResource(R.string.copy_text),
                leadingIcon = DsRoundedIcons.Copy,
                onClick = onCopy
            ),
            second = DsAction(
                label = stringResource(R.string.share_text),
                leadingIcon = DsRoundedIcons.Share,
                onClick = onShare
            ),
            modifier = Modifier.fillMaxWidth()
        )
        Spacer(Modifier.height(8.dp))
        DsActionPair(
            secondaryLabel = stringResource(R.string.crash_screen_close),
            primaryLabel = stringResource(R.string.crash_screen_restart),
            onSecondary = onClose,
            onPrimary = onRestart
        )
        Spacer(Modifier.height(12.dp))
        Text(
            stringResource(R.string.crash_screen_report_review),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center
        )
        Spacer(Modifier.height(12.dp))
        DsGroupedCard {
            DsDisclosureHeader(
                title = stringResource(if (showDetails) R.string.crash_screen_hide_details else R.string.crash_screen_show_details),
                expanded = showDetails,
                onToggle = { showDetails = !showDetails }
            )
            DsExpandableContent(expanded = showDetails) {
                DsInsetBlock(
                    modifier = Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, bottom = 12.dp)
                ) {
                    SelectionContainer {
                        Text(
                            report,
                            modifier = Modifier.horizontalScroll(rememberScrollState()),
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            lineHeight = 15.sp,
                            softWrap = false,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }
        Spacer(Modifier.height(16.dp))
    }
}

/** A round little character that bobs, blinks, sweats and has stars circling its head. */
@Composable
private fun DizzyBlob(modifier: Modifier = Modifier) {
    val reduced = AgclioDesign.reducedMotion
    val t = if (reduced) null else rememberInfiniteTransition(label = "dizzyBlob")
    val bobAnim = t?.animateFloat(
        0f, 1f, infiniteRepeatable(tween(AppMotion.Durations.CRASH_BOB_HALF_CYCLE, easing = FastOutSlowInEasing), RepeatMode.Reverse), label = "bob"
    )
    val spinAnim = t?.animateFloat(0f, 360f, infiniteRepeatable(tween(AppMotion.Durations.CRASH_STAR_CYCLE, easing = LinearEasing)), label = "spin")
    val blinkAnim = t?.animateFloat(
        1f, 1f,
        infiniteRepeatable(keyframes {
            durationMillis = AppMotion.Durations.CRASH_BLINK_CYCLE
            1f at 0
            1f at 3050
            0.1f at 3150
            1f at 3250
        }),
        label = "blink"
    )
    val dropAnim = t?.animateFloat(0f, 1f, infiniteRepeatable(tween(AppMotion.Durations.CRASH_DROP_CYCLE, easing = LinearEasing)), label = "drop")
    val ink = MaterialTheme.colorScheme.onBackground

    Canvas(modifier) {
        val bob = bobAnim?.value ?: 0.5f
        val spin = spinAnim?.value ?: 0f
        val blink = blinkAnim?.value ?: 1f
        val drop = dropAnim?.value ?: 0.3f
        val w = size.width
        val h = size.height
        val cx = w / 2f
        val r = w * 0.27f
        val cy = h * 0.6f - bob * h * 0.06f

        // shadow: smaller while the body is up
        val s = 1f - bob * 0.3f
        drawOval(
            ink.copy(alpha = 0.12f),
            topLeft = Offset(cx - r * s, h * 0.93f - r * 0.1f),
            size = Size(r * 2 * s, r * 0.2f)
        )

        rotate(degrees = (bob - 0.5f) * 10f, pivot = Offset(cx, cy)) {
            drawCircle(Terracotta, r, Offset(cx, cy))
            drawCircle(Color.White.copy(alpha = 0.25f), r * 0.22f, Offset(cx - r * 0.45f, cy - r * 0.5f)) // shine
            // cheeks
            drawCircle(Color(0x66FF6F91), r * 0.13f, Offset(cx - r * 0.58f, cy + r * 0.18f))
            drawCircle(Color(0x66FF6F91), r * 0.13f, Offset(cx + r * 0.58f, cy + r * 0.18f))
            // eyes (blinking)
            val eyeW = r * 0.17f
            val eyeH = r * 0.28f * blink
            listOf(-1f, 1f).forEach { side ->
                drawOval(
                    Color(0xFF2B2B2B),
                    topLeft = Offset(cx + side * r * 0.33f - eyeW / 2, cy - r * 0.12f - eyeH / 2),
                    size = Size(eyeW, eyeH)
                )
            }
            // wobbly frown
            val mouth = Path().apply {
                moveTo(cx - r * 0.24f, cy + r * 0.42f)
                cubicTo(cx - r * 0.1f, cy + r * 0.22f, cx + r * 0.1f, cy + r * 0.22f, cx + r * 0.24f, cy + r * 0.42f)
            }
            drawPath(mouth, Color(0xFF2B2B2B), style = Stroke(width = r * 0.08f, cap = StrokeCap.Round))
            // sweat drop sliding down and fading
            drawDrop(cx + r * 0.78f, cy - r * 0.55f + drop * r * 0.55f, r * 0.11f, Color(0xFF7EC8F2).copy(alpha = 1f - drop))
        }

        // stars circling the head
        repeat(3) { i ->
            val a = Math.toRadians((spin + i * 120f).toDouble())
            drawStar(
                cx + cos(a).toFloat() * r * 0.85f,
                cy - r * 1.2f + sin(a).toFloat() * r * 0.22f,
                r * (0.12f + 0.04f * sin(a).toFloat()),
                Color(0xFFFFC94D)
            )
        }
    }
}

private fun DrawScope.drawStar(x: Float, y: Float, radius: Float, color: Color) {
    val path = Path()
    for (i in 0 until 10) {
        val rr = if (i % 2 == 0) radius else radius * 0.45f
        val a = Math.toRadians(-90.0 + i * 36.0)
        val px = x + cos(a).toFloat() * rr
        val py = y + sin(a).toFloat() * rr
        if (i == 0) path.moveTo(px, py) else path.lineTo(px, py)
    }
    path.close()
    drawPath(path, color)
}

private fun DrawScope.drawDrop(x: Float, y: Float, r: Float, color: Color) {
    val path = Path().apply {
        moveTo(x, y - r * 1.7f)
        cubicTo(x + r, y - r * 0.4f, x + r, y + r, x, y + r)
        cubicTo(x - r, y + r, x - r, y - r * 0.4f, x, y - r * 1.7f)
        close()
    }
    drawPath(path, color)
}
