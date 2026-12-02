package ai.antigem.ui.designsystem

import ai.antigem.theme.AntiGemDesign
import ai.antigem.theme.GeminiTheme
import ai.antigem.theme.LocalReducedMotion
import android.content.res.Configuration
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp

@Preview(name = "DsSlidingSelector · Light", widthDp = 400, heightDp = 820, showBackground = true)
@Preview(
    name = "DsSlidingSelector · Dark",
    widthDp = 400,
    heightDp = 820,
    uiMode = Configuration.UI_MODE_NIGHT_YES,
    showBackground = true
)
@Composable
private fun DsSlidingSelectorCatalogPreview() {
    val isDark = LocalConfiguration.current.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
    GeminiTheme(darkTheme = isDark) {
        Surface(color = MaterialTheme.colorScheme.background) {
            Column(
                modifier = Modifier
                    .verticalScroll(rememberScrollState())
                    .padding(AntiGemDesign.spacing.lg),
                verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.lg)
            ) {
                // 1. Two options (equal width)
                var twoSelected by rememberSaveable { mutableStateOf("5h") }
                PreviewBlock("2 项 · 等宽") {
                    DsSlidingSelector(
                        options = listOf(
                            DsSegmentOption("5h", "5 小时"),
                            DsSegmentOption("7d", "7 天")
                        ),
                        selected = twoSelected,
                        onSelect = { twoSelected = it },
                        equalWidth = true
                    )
                }

                PreviewBlock("紧凑 36dp / 标准 44dp") {
                    DsSlidingSelector(
                        options = listOf(DsSegmentOption("5h", "5 小时"), DsSegmentOption("7d", "7 天")),
                        selected = twoSelected,
                        onSelect = { twoSelected = it },
                        size = DsSlidingSelectorSize.Compact,
                        equalWidth = true
                    )
                    DsSlidingSelector(
                        options = listOf(DsSegmentOption("5h", "5 小时"), DsSegmentOption("7d", "7 天")),
                        selected = twoSelected,
                        onSelect = { twoSelected = it },
                        size = DsSlidingSelectorSize.Standard,
                        equalWidth = true
                    )
                }

                // 2. Three options (variable width)
                var threeSelected by rememberSaveable { mutableStateOf("auto") }
                PreviewBlock("3 项 · 不等宽") {
                    DsSlidingSelector(
                        options = listOf(
                            DsSegmentOption("low", "快"),
                            DsSegmentOption("auto", "自动平衡"),
                            DsSegmentOption("high", "深度推理模式")
                        ),
                        selected = threeSelected,
                        onSelect = { threeSelected = it },
                        equalWidth = false
                    )
                }

                // 3. Four options (ChatTopBar capsule scenario + external state sync + commit counter)
                val fourOptions = remember {
                    listOf(
                        DsSegmentOption("agy", "AGY"),
                        DsSegmentOption("opencode", "OpenCode"),
                        DsSegmentOption("codex", "Codex"),
                        DsSegmentOption("claude", "Claude")
                    )
                }
                var fourSelected by rememberSaveable { mutableStateOf("agy") }
                var commitCount by rememberSaveable { mutableIntStateOf(0) }
                var settledCount by rememberSaveable { mutableIntStateOf(0) }
                PreviewBlock("4 项 · 顶部胶囊 & 外部状态同步 (commits=$commitCount, settled=$settledCount)") {
                    DsSlidingSelector(
                        options = fourOptions,
                        selected = fourSelected,
                        onSelect = {
                            fourSelected = it
                            commitCount++
                        },
                        onSelectionSettled = { settledCount++ },
                        equalWidth = false
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedButton(onClick = { fourSelected = "agy" }) { Text("外部切 AGY") }
                        OutlinedButton(onClick = { fourSelected = "claude" }) { Text("外部切 Claude") }
                    }
                }

                var adaptiveSelected by rememberSaveable { mutableStateOf("auto") }
                PreviewBlock("自适应 · 长标签自动横向滚动") {
                    DsAdaptiveSlidingSelector(
                        options = listOf(
                            DsSegmentOption("manual", "手动确认所有操作"),
                            DsSegmentOption("auto", "自动批准常规操作"),
                            DsSegmentOption("read", "仅允许读取与搜索")
                        ),
                        selected = adaptiveSelected,
                        onSelect = { adaptiveSelected = it }
                    )
                }

                // 4. Disabled option & whole-component disabled
                var disabledOptionSelected by rememberSaveable { mutableStateOf("a") }
                PreviewBlock("部分禁用与整体禁用") {
                    DsSlidingSelector(
                        options = listOf(
                            DsSegmentOption("a", "可用"),
                            DsSegmentOption("b", "维护中", enabled = false),
                            DsSegmentOption("c", "备用")
                        ),
                        selected = disabledOptionSelected,
                        onSelect = { disabledOptionSelected = it },
                        equalWidth = true
                    )
                    DsSlidingSelector(
                        options = listOf(
                            DsSegmentOption("x", "禁用态 A"),
                            DsSegmentOption("y", "禁用态 B")
                        ),
                        selected = "x",
                        onSelect = {},
                        enabled = false,
                        equalWidth = true
                    )
                }

                // 5. Reduced motion mode
                var reducedSelected by rememberSaveable { mutableStateOf("first") }
                PreviewBlock("减少动态效果 (LocalReducedMotion = true)") {
                    CompositionLocalProvider(LocalReducedMotion provides true) {
                        DsSlidingSelector(
                            options = listOf(
                                DsSegmentOption("first", "AGY"),
                                DsSegmentOption("second", "OpenCode"),
                                DsSegmentOption("third", "Codex")
                            ),
                            selected = reducedSelected,
                            onSelect = { reducedSelected = it },
                            equalWidth = false
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun PreviewBlock(
    title: String,
    content: @Composable () -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            text = title,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        content()
    }
}
