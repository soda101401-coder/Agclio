package ai.antigem.ui.miniapps

import ai.antigem.core.resources.R
import androidx.compose.ui.res.stringResource
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.text.format.Formatter
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.outlined.CloudOff
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import coil.compose.AsyncImage
import ai.antigem.data.miniapps.MiniAppStore
import ai.antigem.data.miniapps.MiniApps
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.theme.GeminiTheme
import ai.antigem.theme.isSystemInDarkThemeRobust
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * "Get apps": the mini apps published in AntiGem's mini app repository (a GitHub repo with signed packages and a
 * catalog). Install, update or open each; installing goes through the normal install screen (signature, version,
 * permissions), after the download was checked against the catalog.
 */
class MiniAppStoreActivity : ComponentActivity() {
    companion object {
        /** Debug builds: another catalog URL (e.g. http://127.0.0.1:8099/antigem-mini-apps.json through adb reverse). */
        const val EXTRA_CATALOG = "catalog"
    }

    private val prefs by lazy { AuthPreferences.getInstance(applicationContext) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val catalog = intent.getStringExtra(EXTRA_CATALOG)?.takeIf { ai.antigem.data.preferences.AppBuildConfig.isDebug } ?: MiniAppStore.CATALOG
        setContent {
            val initial = remember { prefs.getThemeModeSync() }
            val mode by prefs.themeMode.collectAsState(initial = initial)
            val systemDark = isSystemInDarkThemeRobust()
            GeminiTheme(darkTheme = when (mode) { "DARK" -> true; "LIGHT" -> false; else -> systemDark }) {
                StoreScreen(catalog, onBack = { finish() })
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun StoreScreen(catalogUrl: String, onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var catalog by remember { mutableStateOf<MiniAppStore.Catalog?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var loading by remember { mutableStateOf(false) }
    // bumped after an install / uninstall elsewhere: the buttons follow what's installed
    var tick by remember { mutableIntStateOf(0) }
    var installing by remember { mutableStateOf<InstallSource?>(null) }
    var replace by remember { mutableStateOf<Pair<MiniAppStore.Entry, String>?>(null) }

    fun load() = scope.launch {
        loading = true
        runCatching { MiniAppStore.load(catalogUrl) }
            .onSuccess { catalog = it; error = null }
            .onFailure { error = it.message ?: "无法加载应用目录" }
        withContext(Dispatchers.IO) { MiniApps.scan(context) }
        loading = false
        tick++
    }
    LaunchedEffect(Unit) { load() }
    val owner = LocalLifecycleOwner.current
    DisposableEffect(owner) {
        val o = LifecycleEventObserver { _, e -> if (e == Lifecycle.Event.ON_RESUME) tick++ }
        owner.lifecycle.addObserver(o)
        onDispose { owner.lifecycle.removeObserver(o) }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(stringResource(R.string.mini_app_store_activity_get_mini_apps))
                        Text(catalog?.name ?: MiniAppStore.REPO, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.agent_approval_panel_back)) } },
                actions = {
                    IconButton(onClick = { runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(MiniAppStore.PAGE))) } }) {
                        Icon(Icons.AutoMirrored.Outlined.OpenInNew, stringResource(R.string.mini_app_store_activity_open_the_repository))
                    }
                    IconButton(enabled = !loading, onClick = { load() }) { Icon(Icons.Outlined.Refresh, stringResource(R.string.agent_sheet_ui_refresh)) }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background),
            )
        },
        containerColor = MaterialTheme.colorScheme.background,
    ) { pad ->
        val c = catalog
        when {
            c == null && loading -> Box(Modifier.fillMaxSize().padding(pad), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            c == null -> Column(
                Modifier.fillMaxSize().padding(pad).padding(32.dp),
                verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Icon(Icons.Outlined.CloudOff, null, Modifier.size(40.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(stringResource(R.string.mini_app_store_activity_couldn_t_load_the_apps), style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 12.dp))
                Text(error.orEmpty(), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center, modifier = Modifier.padding(top = 8.dp))
                Button(onClick = { load() }, modifier = Modifier.padding(top = 16.dp)) { Text(stringResource(R.string.checkpoint_restore_sheet_try_again)) }
            }
            c.apps.isEmpty() -> Box(Modifier.fillMaxSize().padding(pad).padding(32.dp), contentAlignment = Alignment.Center) {
                Text(stringResource(R.string.mini_app_store_activity_no_apps_in_this_catalog_yet), style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            else -> LazyColumn(
                contentPadding = PaddingValues(start = 12.dp, end = 12.dp, top = pad.calculateTopPadding() + 4.dp, bottom = pad.calculateBottomPadding() + 24.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.fillMaxSize(),
            ) {
                if (error != null) item { Text(error.orEmpty(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(4.dp)) }
                items(c.apps, key = { it.id }) { e ->
                    val (state, detail) = remember(e, tick) { MiniAppStore.state(context, e) }
                    StoreCard(e, state, detail,
                        onInstall = { installing = InstallSource.FromStore(e) },
                        onOpen = { MiniAppActivity.launch(context, e.id) },
                        onReplace = { replace = e to detail.orEmpty() })
                }
            }
        }
    }
    installing?.let { src -> key(src) { PackageInstaller(src) { installing = null; scope.launch { withContext(Dispatchers.IO) { MiniApps.scan(context) }; tick++ } } } }
    replace?.let { (e, folder) ->
        AlertDialog(
            onDismissRequest = { replace = null },
            title = { Text(stringResource(R.string.mini_app_store_activity_replace_the_development_copy)) },
            text = {
                Text("~/mini-apps/$folder 具有相同的 ID（${e.id}），因此已发布的 ${e.name} 无法与它并存安装。" +
                    "要删除该文件夹及其数据，然后安装已发布的应用吗？")
            },
            confirmButton = {
                TextButton(onClick = {
                    replace = null
                    scope.launch {
                        withContext(Dispatchers.IO) { java.io.File(MiniApps.appsDir(context), folder).deleteRecursively(); MiniApps.scan(context) }
                        tick++
                        installing = InstallSource.FromStore(e)
                    }
                }) { Text(stringResource(R.string.mini_app_store_activity_delete_and_install), color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { replace = null }) { Text(stringResource(R.string.accounts_ui_cancel)) } },
        )
    }
}

@Composable
private fun StoreCard(e: MiniAppStore.Entry, state: MiniAppStore.State, detail: String?, onInstall: () -> Unit, onOpen: () -> Unit, onReplace: () -> Unit) {
    val context = LocalContext.current
    val perms = remember(e) { MiniAppStore.permissionTitles(e) }
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer), modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(56.dp).clip(RoundedCornerShape(14.dp)).background(MaterialTheme.colorScheme.primaryContainer), contentAlignment = Alignment.Center) {
                    Text(e.name.take(1).uppercase(), style = MaterialTheme.typography.titleLarge, color = MaterialTheme.colorScheme.onPrimaryContainer)
                    if (e.iconUrl != null) AsyncImage(model = e.iconUrl, contentDescription = null, modifier = Modifier.size(56.dp))
                }
                Column(Modifier.weight(1f).padding(start = 14.dp)) {
                    Text(e.name, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text("${e.developer} · ${e.version} · ${Formatter.formatShortFileSize(context, e.size)}",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Box(Modifier.padding(start = 8.dp)) {
                    when (state) {
                        MiniAppStore.State.INSTALL -> FilledTonalButton(onClick = onInstall) { Text(stringResource(R.string.claude_settings_screen_install)) }
                        MiniAppStore.State.UPDATE -> Button(onClick = onInstall) { Text(stringResource(R.string.claude_settings_screen_update)) }
                        MiniAppStore.State.OPEN -> OutlinedButton(onClick = onOpen) { Text(stringResource(R.string.artifact_download_open)) }
                        MiniAppStore.State.DEV_COPY -> OutlinedButton(onClick = onReplace) { Text(stringResource(R.string.file_explorer_replace_2)) }
                        MiniAppStore.State.OTHER_DEVELOPER -> {}
                    }
                }
            }
            if (e.description.isNotBlank()) Text(e.description, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 10.dp))
            if (perms.isNotEmpty()) Text(stringResource(R.string.mini_app_store_asks_for, perms.joinToString(", ")), style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 6.dp))
            val note = when (state) {
                MiniAppStore.State.UPDATE -> "已安装：$detail → ${e.version}"
                MiniAppStore.State.OPEN -> "已安装"
                MiniAppStore.State.DEV_COPY -> "~/mini-apps/$detail 里有一份开发版"
                MiniAppStore.State.OTHER_DEVELOPER -> "已安装的是另一位开发者的版本（$detail）：要装这个版本，请先卸载它"
                MiniAppStore.State.INSTALL -> null
            }
            note?.let {
                Text(it, style = MaterialTheme.typography.labelSmall, fontFamily = FontFamily.Monospace,
                    color = if (state == MiniAppStore.State.OTHER_DEVELOPER || state == MiniAppStore.State.DEV_COPY) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(top = 6.dp))
            }
        }
    }
}
