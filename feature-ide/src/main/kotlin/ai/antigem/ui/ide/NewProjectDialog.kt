package ai.antigem.ui.ide

import ai.antigem.ui.designsystem.DsRoundedIcons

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
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsTextField

data class ProjectTemplate(
    val id: String,
    val title: String,
    val description: String,
    val icon: ImageVector
)

val PROJECT_TEMPLATES = listOf(
    ProjectTemplate("python", "Python 项目", "Main.py 和示例代码", DsRoundedIcons.Code),
    ProjectTemplate("node", "Node.js 项目", "Index.js 和 package.json", Icons.Default.Javascript),
    ProjectTemplate("web", "Web 应用（HTML/CSS/JS）", "Index.html、style.css、app.js", Icons.Default.Html),
    ProjectTemplate("cpp", "C++ 项目", "Main.cpp（含 iostream）", DsRoundedIcons.Terminal),
    ProjectTemplate("blank", "空白项目", "只含 README.md 的空目录", DsRoundedIcons.FolderOpen)
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NewProjectDialog(
    onDismiss: () -> Unit,
    onCreateProject: (name: String, template: String) -> Unit
) {
    var projectName by remember { mutableStateOf("") }
    var selectedTemplate by remember { mutableStateOf("python") }

    DsConfirmDialog(
        title = stringResource(R.string.new_project_dialog_create_new_project),
        confirmLabel = stringResource(R.string.workspace_folder_browser_dialog_create),
        dismissLabel = stringResource(R.string.accounts_ui_cancel),
        confirmEnabled = projectName.isNotBlank(),
        onConfirm = {
            if (projectName.isNotBlank()) {
                onCreateProject(projectName.trim(), selectedTemplate)
            }
        },
        onDismiss = onDismiss
    ) {
        DsTextField(
            value = projectName,
            onValueChange = { projectName = it },
            placeholder = stringResource(R.string.new_project_dialog_project_name_e_g_my_awesome_app),
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )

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
}
