package com.agclio.ui.designsystem

import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import org.junit.Rule
import org.junit.Test

/** Device regression: exercise actual Canvas drawing of the large native path. */
class DsTallBorderDrawingTest {
    @get:Rule val compose = createComposeRule()

    @Test fun tallExecutionCardWithSquircleBorderDrawsWithoutContentSizedImage() {
        compose.setContent {
            MaterialTheme {
                val density = LocalDensity.current
                val width = with(density) { 1032.toDp() }
                val height = with(density) { 229431.toDp() }
                LazyColumn {
                    item {
                        DsCard(
                            modifier = Modifier.requiredSize(width, height).testTag("tall"),
                            borderColor = Color.Black,
                        ) {
                            Text("Execution transcript")
                        }
                    }
                }
            }
        }
        compose.waitForIdle()
        compose.onNodeWithTag("tall").assertExists()
    }
}
