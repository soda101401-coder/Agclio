package ai.antigem.ui.dsh

import ai.antigem.core.resources.R
import ai.antigem.data.agent.dsh.DshWebConsoleSession
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.components.openAgentSignInBrowser
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsRoundedIcons
import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.webkit.WebResourceResponse
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import java.io.ByteArrayInputStream
import java.util.UUID
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties

internal fun dshConsoleProfileSupported(): Boolean =
    runCatching { WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE) }.getOrDefault(false)

/** Never share the app WebView profile or transfer a native DSH credential into a browser. */
@SuppressLint("SetJavaScriptEnabled")
@Composable
internal fun DshWebConsoleDialog(
    session: DshWebConsoleSession,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val initialUrl = session.baseUrl + "/"
    val origin = remember(initialUrl) { initialUrl.toHttpUrl() }
    val supported = remember { dshConsoleProfileSupported() }
    var webViewRef by remember { mutableStateOf<WebView?>(null) }
    var loadProgress by remember { mutableIntStateOf(0) }
    var canGoBack by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    var attempt by remember { mutableIntStateOf(0) }

    fun allowed(raw: String?): Boolean {
        val target = raw?.toHttpUrlOrNull() ?: return false
        return target.scheme == origin.scheme && target.host == origin.host && target.port == origin.port &&
            target.username.isEmpty() && target.password.isEmpty() && session.isCurrent()
    }

    fun refresh() {
        if (!session.isCurrent()) return onDismiss()
        failed = false
        val view = webViewRef
        if (view == null) attempt++ else view.loadUrl(initialUrl)
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            dismissOnBackPress = true,
            dismissOnClickOutside = false,
        ),
    ) {
        BackHandler(enabled = canGoBack) { webViewRef?.goBack() }
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.background)
                .statusBarsPadding()
                .navigationBarsPadding()
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                DsIconButton(
                    icon = DsRoundedIcons.Close,
                    label = stringResource(R.string.accounts_ui_cancel),
                    onClick = onDismiss,
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.agclio_dsh_ui_web_console_title),
                        style = AgclioDesign.typography.rowTitle,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = session.baseUrl,
                        style = AgclioDesign.typography.rowSubtitle.copy(fontFamily = FontFamily.Monospace),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (canGoBack) {
                    DsIconButton(
                        icon = DsRoundedIcons.Back,
                        label = stringResource(R.string.agclio_dsh_ui_web_console_back),
                        onClick = { webViewRef?.goBack() },
                    )
                }
                DsIconButton(
                    icon = DsRoundedIcons.Refresh,
                    label = stringResource(R.string.agclio_dsh_native_refresh_engine),
                    onClick = ::refresh,
                    enabled = supported,
                )
                DsIconButton(
                    icon = DsRoundedIcons.External,
                    label = stringResource(R.string.agclio_dsh_ui_web_console_external),
                    onClick = { if (session.isCurrent()) openAgentSignInBrowser(context, initialUrl) },
                )
            }

            if (loadProgress in 1..99) {
                LinearProgressIndicator(
                    progress = { loadProgress / 100f },
                    modifier = Modifier.fillMaxWidth().height(2.dp),
                )
            } else {
                DsHairlineDivider()
            }

            Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                if (supported) key(session, attempt) {
                    val profileName = remember { "agclio-dsh-" + UUID.randomUUID() }
                    AndroidView(
                        modifier = Modifier.fillMaxSize(),
                        factory = { ctx ->
                            val view = WebView(ctx)
                            val ready = runCatching {
                                WebViewCompat.setProfile(view, profileName)
                                val profile = WebViewCompat.getProfile(view)
                                check(profile.name == profileName)
                                profile.cookieManager.setAcceptThirdPartyCookies(view, false)
                                profile.serviceWorkerController.serviceWorkerWebSettings.blockNetworkLoads = true
                                view.settings.apply {
                                    allowFileAccess = false
                                    allowContentAccess = false
                                    cacheMode = WebSettings.LOAD_NO_CACHE
                                    mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                                    javaScriptCanOpenWindowsAutomatically = false
                                    javaScriptEnabled = true
                                    domStorageEnabled = true
                                    useWideViewPort = true
                                    loadWithOverviewMode = true
                                }
                            }.isSuccess
                            if (ready && session.isCurrent()) {
                                webViewRef = view
                                view.webChromeClient = object : WebChromeClient() {
                                    override fun onProgressChanged(view: WebView?, newProgress: Int) {
                                        if (view === webViewRef) loadProgress = newProgress
                                    }
                                }
                                view.webViewClient = object : WebViewClient() {
                                    override fun shouldOverrideUrlLoading(
                                        view: WebView, request: WebResourceRequest
                                    ): Boolean = !allowed(request.url.toString())

                                    override fun shouldInterceptRequest(
                                        view: WebView, request: WebResourceRequest
                                    ): WebResourceResponse? {
                                        if (allowed(request.url.toString())) return null
                                        return WebResourceResponse(
                                            "text/plain", "utf-8", 403, "Forbidden", emptyMap(),
                                            ByteArrayInputStream(byteArrayOf())
                                        )
                                    }

                                    override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                                        if (!allowed(url)) {
                                            view.stopLoading()
                                            failed = true
                                        }
                                    }

                                    override fun onPageFinished(view: WebView, url: String?) {
                                        if (view === webViewRef) canGoBack = view.canGoBack()
                                    }

                                    override fun onReceivedError(
                                        view: WebView, request: WebResourceRequest, error: WebResourceError
                                    ) {
                                        if (request.isForMainFrame && view === webViewRef) failed = true
                                    }
                                }
                                view.loadUrl(initialUrl)
                            } else {
                                failed = true
                            }
                            view
                        },
                        onReset = null,
                        onRelease = { view ->
                            if (view === webViewRef) webViewRef = null
                            view.stopLoading()
                            runCatching {
                                val profile = WebViewCompat.getProfile(view)
                                if (profile.name == profileName) {
                                    profile.cookieManager.removeAllCookies(null)
                                    profile.webStorage.deleteAllData()
                                }
                            }
                            view.destroy()
                            // Some WebView versions defer profile deletion. Never reuse the name.
                            runCatching { ProfileStore.getInstance().deleteProfile(profileName) }
                        },
                    )
                }

                if (failed || !supported) {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(MaterialTheme.colorScheme.background.copy(alpha = 0.96f))
                            .padding(24.dp),
                        verticalArrangement = Arrangement.Center,
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Text(
                            text = stringResource(R.string.agclio_dsh_ui_web_console_load_failed),
                            style = AgclioDesign.typography.rowTitle,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Spacer(Modifier.height(6.dp))
                        Text(
                            text = stringResource(R.string.agclio_dsh_ui_web_console_unavailable),
                            style = AgclioDesign.typography.rowSubtitle,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(Modifier.height(16.dp))
                        if (supported) DsButton(
                            text = stringResource(R.string.agclio_dsh_native_refresh_engine),
                            kind = DsButtonKind.PRIMARY,
                            onClick = ::refresh,
                        )
                    }
                }
            }
        }
    }
}
