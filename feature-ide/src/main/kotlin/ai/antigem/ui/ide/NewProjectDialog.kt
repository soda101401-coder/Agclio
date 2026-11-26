package ai.antigem.ui.ide

import ai.antigem.core.resources.R
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ai.antigem.theme.AntiGemDesign
import ai.antigem.ui.designsystem.DsChoiceRow
import ai.antigem.ui.designsystem.DsPrimaryPillButton
import ai.antigem.ui.designsystem.dsGroupedCardColor
import ai.antigem.ui.designsystem.dsSoftSelectedFill

data class ProjectTemplate(
    val id: String,
    val title: String,
    val description: String,
    val icon: ImageVector
)

val PROJECT_TEMPLATES = listOf(
    ProjectTemplate("python", "Python 项目", "Main.py 和示例代码", Icons.Default.Code),
    ProjectTemplate("node", "Node.js 项目", "Index.js 和 package.json", Icons.Default.Javascript),
    ProjectTemplate("web", "Web 应用（HTML/CSS/JS）", "Index.html、style.css、app.js", Icons.Default.Html),
    ProjectTemplate("cpp", "C++ 项目", "Main.cpp（含 iostream）", Icons.Default.Terminal),
    ProjectTemplate("blank", "空白项目", "只含 README.md 的空目录", Icons.Default.FolderOpen)
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NewProjectDialog(
    onDismiss: () -> Unit,
    onCreateProject: (name: String, template: String) -> Unit
) {
    var projectName by remember { mutableStateOf("") }
    var selectedTemplate by remember { mutableStateOf("python") }

    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(AntiGemDesign.radii.popover),
        containerColor = dsGroupedCardColor(),
        title = {
            Text(stringResource(R.string.new_project_dialog_create_new_project), style = AntiGemDesign.typography.pageTitle)
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 4.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Surface(
                    shape = RoundedCornerShape(AntiGemDesign.radii.md),
                    color = dsSoftSelectedFill(),
                    border = androidx.compose.foundation.BorderStroke(
                        AntiGemDesign.borders.thin,
                        if (projectName.isNotBlank()) MaterialTheme.colorScheme.onSurface.copy(alpha = 0.28f)
                        else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)
                    ),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    androidx.compose.foundation.text.BasicTextField(
                        value = projectName,
                        onValueChange = { projectName = it },
                        singleLine = true,
                        textStyle = androidx.compose.ui.text.TextStyle(
                            color = MaterialTheme.colorScheme.onSurface,
                            fontSize = 14.sp,
                            lineHeight = 19.sp
                        ),
                        cursorBrush = androidx.compose.ui.graphics.SolidColor(MaterialTheme.colorScheme.onSurface),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 12.dp),
                        decorationBox = { innerTextField ->
                            Box(contentAlignment = Alignment.CenterStart) {
                                if (projectName.isEmpty()) {
                                    Text(
                                        text = stringResource(R.string.new_project_dialog_project_name_e_g_my_awesome_app),
                                        fontSize = 14.sp,
                                        lineHeight = 19.sp,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.65f)
                                    )
                                }
                                innerTextField()
                            }
                        }
                    )
                }

                Text(
                    stringResource(R.string.new_project_dialog_choose_template),
                    style = AntiGemDesign.typography.sectionTitle,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    PROJECT_TEMPLATES.forEach { template ->
                        DsChoiceRow(
                            title = template.title,
                            subtitle = template.description,
                            icon = template.icon,
                            selected = selectedTemplate == template.id,
                            onClick = { selectedTemplate = template.id }
                        )
                    }
                }
            }
        },
        confirmButton = {
            DsPrimaryPillButton(
                text = stringResource(R.string.workspace_folder_browser_dialog_create),
                enabled = projectName.isNotBlank(),
                onClick = {
                    if (projectName.isNotBlank()) {
                        onCreateProject(projectName.trim(), selectedTemplate)
                    }
                }
            )
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.accounts_ui_cancel))
            }
        }
    )
}
