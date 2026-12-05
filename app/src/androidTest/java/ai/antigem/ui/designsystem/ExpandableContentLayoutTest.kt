package ai.antigem.ui.designsystem

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class ExpandableContentLayoutTest {
    @get:Rule val compose = createComposeRule()

    @Test fun expandedSiblingsAndFollowingRowDoNotOverlap() {
        val expanded = mutableStateOf(false)
        compose.setContent {
            MaterialTheme {
                Column {
                    DsExpandableContent(expanded.value) {
                        Text("Tool version and description", Modifier.testTag("first"))
                        Text("Second line of details", Modifier.testTag("second"))
                        Text("Check for updates", Modifier.testTag("third"))
                    }
                    Text("Following row", Modifier.testTag("following"))
                }
            }
        }
        repeat(2) {
            compose.runOnIdle { expanded.value = true }
            compose.waitForIdle()
            val bounds = listOf("first", "second", "third", "following").map {
                compose.onNodeWithTag(it).fetchSemanticsNode().boundsInRoot
            }
            bounds.zipWithNext().forEach { (above, below) ->
                assertTrue("Expanded content overlaps", above.bottom <= below.top)
            }
            compose.runOnIdle { expanded.value = false }
            compose.waitForIdle()
        }
    }
}
