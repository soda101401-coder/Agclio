package ai.antigem.ui.settings

import ai.antigem.core.resources.R
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.DsClearMaterialBackdrop
import ai.antigem.ui.designsystem.DsProgress
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsTopBar
import ai.antigem.ui.designsystem.DsTopBarActionCapsule
import ai.antigem.ui.designsystem.DsTopBarCapsuleAction
import ai.antigem.ui.designsystem.DsTopBarIconButton
import android.graphics.Bitmap
import android.webkit.HttpAuthHandler
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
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
            if (ready && isCurrentSession()) {
                onAttachWebView(view)
                view.webChromeClient = object : WebChromeClient() {
                    override fun onProgressChanged(view: WebView?, newProgress: Int) {
                        if (view === currentWebView()) onLoadProgress(newProgress)
                    }
                }
                view.webViewClient = object : WebViewClient() {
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
                        if (!isAllowedUrl(url)) {
                            view.stopLoading()
                            onFailed()
                        }
                    }

                    override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) {
                        if (view === currentWebView()) onCanGoBackChange(view.canGoBack())
                    }

                    override fun onReceivedHttpAuthRequest(
                        view: WebView, handler: HttpAuthHandler,
                        host: String, realm: String,
                    ) {
                        if (onReceivedHttpAuthRequest != null) {
                            handler.cancel()
                            if (view === currentWebView()) onReceivedHttpAuthRequest(handler)
                        } else {
                            super.onReceivedHttpAuthRequest(view, handler, host, realm)
                        }
                    }

                    override fun onReceivedHttpError(
                        view: WebView, request: WebResourceRequest, response: WebResourceResponse,
                    ) {
                        if (onReceivedHttpError != null && view === currentWebView()) {
                            onReceivedHttpError(request, response)
                        } else {
                            super.onReceivedHttpError(view, request, response)
                        }
                    }

                    override fun onReceivedError(
                        view: WebView, request: WebResourceRequest, error: WebResourceError
                    ) {
                        if (request.isForMainFrame && view === currentWebView()) onFailed()
                    }
                }
                view.loadUrl(initialUrl)
            } else {
                onFailed()
            }
            view
        },
        onReset = null,
        onRelease = { view ->
            onReleaseWebView(view)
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
