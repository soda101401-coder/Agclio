package com.agclio.ui.settings

import com.agclio.core.resources.R
import com.agclio.theme.AgclioDesign
import com.agclio.ui.designsystem.DsClearMaterialBackdrop
import com.agclio.ui.designsystem.DsProgress
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsTopBar
import com.agclio.ui.designsystem.DsTopBarActionCapsule
import com.agclio.ui.designsystem.DsTopBarCapsuleAction
import com.agclio.ui.designsystem.DsButton
import com.agclio.ui.designsystem.DsButtonKind
import com.agclio.ui.designsystem.DsFullScreenDialog
import com.agclio.ui.designsystem.DsTopBarIconButton
import android.annotation.SuppressLint
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.displayCutoutPadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.unit.dp
import androidx.webkit.WebViewFeature
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import android.graphics.Bitmap
import android.webkit.HttpAuthHandler
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.viewinterop.AndroidView
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewCompat
import com.agclio.ui.components.ChatWebViewCache
import com.agclio.ui.components.PreviewWebViewHost
import com.agclio.ui.components.RendererSafeWebViewClient
import java.io.ByteArrayInputStream
import java.util.UUID

/** The native WebView stays below the header; never sample a backdrop from the previous window. */
@Composable
internal fun AgentWebConsoleHeader(
    title: String,
    baseUrl: String,
    onDismiss: () -> Unit,
    webBack: DsTopBarCapsuleAction?,
    refresh: DsTopBarCapsuleAction,
    loadProgress: Int,
    external: DsTopBarCapsuleAction? = null,
) {
    DsClearMaterialBackdrop {
        DsTopBar(
            title = title,
            navigationIcon = DsRoundedIcons.Close,
            navigationDescription = stringResource(R.string.accounts_ui_cancel),
            onNavigateBack = onDismiss,
            containerColor = MaterialTheme.colorScheme.background,
            applyEdgeMaterial = false,
            centerContent = {
                Column {
                    Text(title, style = AgclioDesign.typography.rowTitle, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(
                        text = baseUrl,
                        style = AgclioDesign.typography.rowSubtitle.copy(fontFamily = FontFamily.Monospace),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        ) {
            if (webBack == null && external == null) {
                DsTopBarIconButton(refresh.icon, refresh.contentDescription, refresh.onClick, enabled = refresh.enabled)
            } else {
                DsTopBarActionCapsule(actions = listOfNotNull(webBack, refresh, external))
            }
        }
        val height = AgclioDesign.borders.strong
        if (loadProgress in 1..99) {
            DsProgress(loadProgress / 100f, modifier = Modifier.fillMaxWidth(), trackHeight = height)
        } else {
            Spacer(Modifier.height(height))
        }
    }
}

/** Shared ephemeral WebView with an isolated profile for local agent web consoles. */
@Composable
internal fun IsolatedAgentWebConsoleView(
    profilePrefix: String,
    initialUrl: String,
    isCurrentSession: () -> Boolean,
    isAllowedUrl: (String?) -> Boolean,
    currentWebView: () -> WebView?,
    onAttachWebView: (WebView) -> Unit,
    onReleaseWebView: (WebView) -> Unit,
    onLoadProgress: (Int) -> Unit,
    onCanGoBackChange: (Boolean) -> Unit,
    onFailed: () -> Unit,
    onReceivedHttpAuthRequest: ((HttpAuthHandler) -> Unit)? = null,
    onReceivedHttpError: ((WebResourceRequest, WebResourceResponse) -> Unit)? = null,
) {
    val profileName = remember { profilePrefix + UUID.randomUUID() }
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
            view.webViewClient = object : RendererSafeWebViewClient({ lost ->
                if (lost === currentWebView()) {
                    onReleaseWebView(lost)
                    onFailed()
                }
            }) {
                override fun shouldOverrideUrlLoading(
                    view: WebView, request: WebResourceRequest
                ): Boolean = !isAllowedUrl(request.url.toString())

                override fun shouldInterceptRequest(
                    view: WebView, request: WebResourceRequest
                ): WebResourceResponse? {
                    if (isAllowedUrl(request.url.toString())) return null
                    return WebResourceResponse(
                        "text/plain", "utf-8", 403, "Forbidden", emptyMap(),
                        ByteArrayInputStream(byteArrayOf())
                    )
                }

                override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                    if (isActive && view === currentWebView() && !isAllowedUrl(url)) {
                        view.stopLoading()
                        onFailed()
                    }
                }

                override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) {
                    if (isActive && view === currentWebView()) onCanGoBackChange(view.canGoBack())
                }

                override fun onReceivedHttpAuthRequest(
                    view: WebView, handler: HttpAuthHandler,
                    host: String, realm: String,
                ) {
                    if (onReceivedHttpAuthRequest != null) {
                        handler.cancel()
                        if (isActive && view === currentWebView()) onReceivedHttpAuthRequest(handler)
                    } else {
                        super.onReceivedHttpAuthRequest(view, handler, host, realm)
                    }
                }

                override fun onReceivedHttpError(
                    view: WebView, request: WebResourceRequest, response: WebResourceResponse,
                ) {
                    if (isActive && onReceivedHttpError != null && view === currentWebView()) {
                        onReceivedHttpError(request, response)
                    } else {
                        super.onReceivedHttpError(view, request, response)
                    }
                }

                override fun onReceivedError(
                    view: WebView, request: WebResourceRequest, error: WebResourceError
                ) {
                    if (isActive && request.isForMainFrame && view === currentWebView()) onFailed()
                }
            }
            if (ready && isCurrentSession()) {
                onAttachWebView(view)
                view.webChromeClient = object : WebChromeClient() {
                    override fun onProgressChanged(view: WebView?, newProgress: Int) {
                        if (view === currentWebView()) onLoadProgress(newProgress)
                    }
                }
                view.loadUrl(initialUrl)
            } else {
                onFailed()
            }
            PreviewWebViewHost(ctx, view)
        },
        onReset = null,
        onRelease = { host ->
            host.mountedWebView()?.let { view ->
                (view.webViewClient as? RendererSafeWebViewClient)?.retire()
                host.releaseWebView()
                onReleaseWebView(view)
                view.onPause()
                view.stopLoading()
                view.webChromeClient = null
                view.clearHistory()
                runCatching {
                    val profile = WebViewCompat.getProfile(view)
                    if (profile.name == profileName) {
                        profile.cookieManager.removeAllCookies(null)
                        profile.webStorage.deleteAllData()
                    }
                }
                ChatWebViewCache.destroyView(view)
            }
            // Some WebView versions defer profile deletion. Never reuse the name.
            runCatching { ProfileStore.getInstance().deleteProfile(profileName) }
        },
    )
}

internal fun agentConsoleProfileSupported(): Boolean =
    runCatching { WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE) }.getOrDefault(false)

/** Shared full-screen isolated WebView console dialog used by DSH and OpenCode consoles. */
@SuppressLint("SetJavaScriptEnabled")
@Composable
internal fun AgentWebConsoleDialog(
    sessionKey: Any,
    baseUrl: String,
    isCurrentSession: () -> Boolean,
    profilePrefix: String,
    title: String,
    backLabel: String,
    refreshLabel: String,
    loadFailedTitle: String,
    unavailableMessage: String,
    authRequiredMessage: String? = null,
    externalAction: DsTopBarCapsuleAction? = null,
    handleHttpAuth: Boolean = false,
    hideWebViewOnFailure: Boolean = false,
    onDismiss: () -> Unit,
) {
    val initialUrl = baseUrl + "/"
    val origin = remember(initialUrl) { initialUrl.toHttpUrl() }
    val supported = remember { agentConsoleProfileSupported() }
    var webViewRef by remember { mutableStateOf<WebView?>(null) }
    var loadProgress by remember { mutableIntStateOf(0) }
    var canGoBack by remember { mutableStateOf(false) }
    var authRequired by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    var attempt by remember { mutableIntStateOf(0) }

    fun allowed(raw: String?): Boolean {
        val target = raw?.toHttpUrlOrNull() ?: return false
        return target.scheme == origin.scheme && target.host == origin.host && target.port == origin.port &&
            target.username.isEmpty() && target.password.isEmpty() && isCurrentSession()
    }

    fun refresh() {
        if (!isCurrentSession()) return onDismiss()
        authRequired = false
        failed = false
        val view = webViewRef
        if (view == null) attempt++ else view.loadUrl(initialUrl)
    }

    fun goBackInConsole() {
        val view = webViewRef
        if (view?.canGoBack() != true) return onDismiss()
        failed = false
        view.goBack()
    }

    DsFullScreenDialog(
        onDismissRequest = ::goBackInConsole,
        dismissOnBackPress = !canGoBack,
    ) {
        BackHandler(enabled = canGoBack, onBack = ::goBackInConsole)
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.background)
                .statusBarsPadding()
                .navigationBarsPadding()
                .displayCutoutPadding()
        ) {
            AgentWebConsoleHeader(
                title = title,
                baseUrl = baseUrl,
                onDismiss = onDismiss,
                webBack = if (canGoBack) DsTopBarCapsuleAction(
                    DsRoundedIcons.Back,
                    backLabel,
                    onClick = ::goBackInConsole
                ) else null,
                refresh = DsTopBarCapsuleAction(
                    DsRoundedIcons.Refresh,
                    refreshLabel,
                    onClick = ::refresh,
                    enabled = supported
                ),
                external = externalAction,
                loadProgress = loadProgress
            )

            Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                if (supported && (!hideWebViewOnFailure || !failed)) key(sessionKey, attempt) {
                    IsolatedAgentWebConsoleView(
                        profilePrefix = profilePrefix,
                        initialUrl = initialUrl,
                        isCurrentSession = isCurrentSession,
                        isAllowedUrl = ::allowed,
                        currentWebView = { webViewRef },
                        onAttachWebView = { webViewRef = it },
                        onReleaseWebView = { view ->
                            if (view === webViewRef) {
                                webViewRef = null
                                canGoBack = false
                                loadProgress = 0
                            }
                        },
                        onLoadProgress = { loadProgress = it },
                        onCanGoBackChange = { canGoBack = it },
                        onFailed = { failed = true },
                        onReceivedHttpAuthRequest = if (handleHttpAuth) {
                            {
                                authRequired = true
                                failed = true
                            }
                        } else null,
                        onReceivedHttpError = if (handleHttpAuth) {
                            { request, response ->
                                if (request.isForMainFrame || response.statusCode == 401) {
                                    authRequired = response.statusCode == 401
                                    failed = true
                                }
                            }
                        } else null,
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
                            text = loadFailedTitle,
                            style = AgclioDesign.typography.rowTitle,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Spacer(Modifier.height(6.dp))
                        Text(
                            text = if (authRequired && authRequiredMessage != null) authRequiredMessage else unavailableMessage,
                            style = AgclioDesign.typography.rowSubtitle,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(Modifier.height(16.dp))
                        if (supported) DsButton(
                            text = refreshLabel,
                            kind = DsButtonKind.PRIMARY,
                            onClick = ::refresh,
                        )
                    }
                }
            }
        }
    }
}
