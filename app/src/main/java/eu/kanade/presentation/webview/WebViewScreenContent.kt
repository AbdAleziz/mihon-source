package eu.kanade.presentation.webview

import android.content.pm.ApplicationInfo
import android.graphics.Bitmap
import android.os.Message
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import com.kevinnzou.web.AccompanistWebChromeClient
import com.kevinnzou.web.AccompanistWebViewClient
import com.kevinnzou.web.LoadingState
import com.kevinnzou.web.WebContent
import com.kevinnzou.web.WebView
import com.kevinnzou.web.WebViewNavigator
import com.kevinnzou.web.WebViewState
import eu.kanade.presentation.components.AppBar
import eu.kanade.presentation.components.AppBarActions
import eu.kanade.presentation.components.WarningBanner
import eu.kanade.tachiyomi.BuildConfig
import eu.kanade.tachiyomi.ui.webview.AdBlocker
import eu.kanade.tachiyomi.ui.webview.WebViewViewModel
import eu.kanade.tachiyomi.util.system.WebPageLink
import eu.kanade.tachiyomi.util.system.cookieNames
import eu.kanade.tachiyomi.util.system.getHtml
import eu.kanade.tachiyomi.util.system.getLoginState
import eu.kanade.tachiyomi.util.system.getPageEntries
import eu.kanade.tachiyomi.util.system.setDefaultSettings
import eu.kanade.tachiyomi.util.system.setUserAgent
import eu.kanade.tachiyomi.util.system.toast
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import logcat.LogPriority
import mihon.icons.materialsymbols.MaterialSymbols
import mihon.icons.materialsymbols.automirroredrounded.ArrowBack
import mihon.icons.materialsymbols.automirroredrounded.ArrowForward
import mihon.icons.materialsymbols.rounded.Close
import mihon.icons.materialsymbols.rounded.TabClose
import tachiyomi.core.common.util.system.logcat
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.components.material.Scaffold
import tachiyomi.presentation.core.i18n.stringResource
import java.util.concurrent.atomic.AtomicReference
import tachiyomi.core.common.i18n.stringResource as contextStringResource

class WebViewWindow(webContent: WebContent, val navigator: WebViewNavigator) {
    var state by mutableStateOf(WebViewState(webContent))
    var popupMessage: Message? = null
        private set
    var webView: WebView? = null

    constructor(popupMessage: Message, navigator: WebViewNavigator) : this(WebContent.NavigatorOnly, navigator) {
        this.popupMessage = popupMessage
    }
}

@Composable
fun WebViewScreenContent(
    onNavigateUp: () -> Unit,
    initialTitle: String?,
    url: String,
    defaultUserAgentProvider: () -> String,
    onShare: (String) -> Unit,
    onOpenInBrowser: (String) -> Unit,
    onClearCookies: (String) -> Unit,
    onImportFavorites: (suspend (List<WebPageLink>, String?) -> WebViewViewModel.ImportResult)? = null,
    headers: Map<String, String> = emptyMap(),
    onUrlChange: (String) -> Unit = {},
) {
    val coroutineScope = rememberCoroutineScope()

    val windowStack = remember {
        mutableStateListOf(
            WebViewWindow(
                WebContent.Url(url = url, additionalHttpHeaders = headers),
                WebViewNavigator(coroutineScope),
            ),
        )
    }

    val currentWindow = windowStack.last()
    val navigator = currentWindow.navigator

    val uriHandler = LocalUriHandler.current
    val scope = rememberCoroutineScope()

    var currentUrl by remember { mutableStateOf(url) }
    var showCloudflareHelp by remember { mutableStateOf(false) }
    var isActive by remember { mutableStateOf(true) }

    DisposableEffect(Unit) {
        onDispose { isActive = false }
    }

    val headersHost = remember { url.toUri().host }

    // Auto import: armed once the user goes from logged-out to logged-in on this site
    var sawLoggedOut by remember { mutableStateOf(false) }
    var cookiesAtLogout by remember { mutableStateOf(emptySet<String>()) }
    var awaitingFavoritesPage by remember { mutableStateOf(false) }
    var favoritesTargetPath by remember { mutableStateOf<String?>(null) }
    var manualSyncPending by remember { mutableStateOf(false) }
    var autoImportDone by remember { mutableStateOf(false) }
    var importing by remember { mutableStateOf(false) }
    var importedPages by remember { mutableStateOf(0) }
    var totalAdded by remember { mutableStateOf(0) }
    var totalSkipped by remember { mutableStateOf(0) }
    val visitedPages = remember { mutableSetOf<String>() }
    val pageHostRef = remember { AtomicReference(headersHost) }

    fun toastMessage(webView: WebView, message: String) {
        webView.context.toast(message, Toast.LENGTH_LONG)
    }

    fun finishImport(webView: WebView) {
        importing = false
        toastMessage(
            webView,
            webView.context.contextStringResource(MR.strings.import_favorites_result, totalAdded, totalSkipped),
        )
    }

    fun startImport(webView: WebView) {
        importing = true
        importedPages = 0
        totalAdded = 0
        totalSkipped = 0
        visitedPages.clear()
        visitedPages.add(webView.url.orEmpty())
    }

    // Imports the entries of the page currently shown, then follows "next page" until there are none left
    suspend fun importCurrentPage(webView: WebView) {
        val import = onImportFavorites ?: return
        var page = webView.getPageEntries()
        // Script-rendered lists can appear a few seconds after the page finished loading
        var retries = 0
        while (page.links.isEmpty() && retries < 4) {
            delay(1000)
            page = webView.getPageEntries()
            retries++
        }
        val pageHost = webView.url?.toUri()?.host
        val links = page.links.filter { AdBlocker.isSameSite(it.url.toUri().host, pageHost) }
        if (links.isEmpty() && importedPages == 0) {
            importing = false
            toastMessage(webView, webView.context.contextStringResource(MR.strings.import_favorites_no_entries))
            return
        }
        val result = import(links, pageHost)
        if (!result.sourceFound) {
            importing = false
            toastMessage(webView, webView.context.contextStringResource(MR.strings.import_favorites_no_source))
            return
        }
        totalAdded += result.added
        totalSkipped += result.skipped
        importedPages++
        val next = page.nextUrl
        if (next != null && importedPages < MAX_IMPORT_PAGES && visitedPages.add(next)) {
            webView.loadUrl(next, headers)
        } else {
            finishImport(webView)
        }
    }

    // Finds the favorites page from the current page's links, opens it with the saved login and imports it.
    // Works whenever the site is already logged in, no login detection needed.
    fun syncFavorites(webView: WebView) {
        scope.launch {
            val target = webView.getLoginState().favoritesUrl
            if (target == null) {
                toastMessage(
                    webView,
                    webView.context.contextStringResource(MR.strings.import_favorites_link_missing),
                )
                return@launch
            }
            favoritesTargetPath = target.toUri().path
            if (webView.url?.toUri()?.path == favoritesTargetPath) {
                startImport(webView)
                importCurrentPage(webView)
            } else {
                manualSyncPending = true
                webView.loadUrl(target, headers)
            }
        }
    }

    val webClient = remember {
        object : AccompanistWebViewClient() {
            override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                super.onPageStarted(view, url, favicon)
                pageHostRef.set(url?.toUri()?.host)
                view.evaluateJavascript(AdBlocker.cosmeticScript, null)
                url?.let {
                    currentUrl = it
                    onUrlChange(it)
                }
            }

            override fun onPageFinished(view: WebView, url: String?) {
                super.onPageFinished(view, url)
                view.evaluateJavascript(AdBlocker.cosmeticScript, null)
                scope.launch {
                    val html = view.getHtml()
                    showCloudflareHelp = "window._cf_chl_opt" in html || "Ray ID is" in html
                }
                if (onImportFavorites != null && AdBlocker.isSameSite(view.url?.toUri()?.host, headersHost)) {
                    scope.launch {
                        // Give script-rendered pages a moment to draw their lists
                        delay(1000)
                        if (importing) {
                            importCurrentPage(view)
                            return@launch
                        }
                        if (manualSyncPending) {
                            if (view.url?.toUri()?.path == favoritesTargetPath) {
                                manualSyncPending = false
                                startImport(view)
                                importCurrentPage(view)
                            }
                            return@launch
                        }
                        if (autoImportDone) return@launch

                        val state = view.getLoginState()
                        val names = cookieNames(view.url.orEmpty())
                        // Remember the logged-out cookies once, and refresh them only while a login form is
                        // visible. Overwriting them on every page without a logout link made the cookies from
                        // a successful login look like the "logged-out" ones, so the login was never noticed.
                        if (!state.loggedIn && (state.hasPasswordField || !sawLoggedOut)) {
                            sawLoggedOut = true
                            cookiesAtLogout = names
                        }
                        val justLoggedIn = sawLoggedOut &&
                            (state.loggedIn || (!state.hasPasswordField && !cookiesAtLogout.containsAll(names)))
                        when {
                            !justLoggedIn -> Unit
                            awaitingFavoritesPage -> {
                                // Redirects after the login can fire this callback for other pages first
                                if (view.url?.toUri()?.path != favoritesTargetPath) return@launch
                                autoImportDone = true
                                awaitingFavoritesPage = false
                                startImport(view)
                                importCurrentPage(view)
                            }
                            else -> {
                                val favoritesUrl = state.favoritesUrl
                                if (favoritesUrl != null) {
                                    awaitingFavoritesPage = true
                                    favoritesTargetPath = favoritesUrl.toUri().path
                                    view.loadUrl(favoritesUrl, headers)
                                } else {
                                    autoImportDone = true
                                    toastMessage(
                                        view,
                                        view.context.contextStringResource(MR.strings.import_favorites_not_found),
                                    )
                                }
                            }
                        }
                    }
                }
            }

            override fun doUpdateVisitedHistory(
                view: WebView,
                url: String?,
                isReload: Boolean,
            ) {
                super.doUpdateVisitedHistory(view, url, isReload)
                url?.let {
                    currentUrl = it
                    onUrlChange(it)
                }
            }

            override fun shouldInterceptRequest(
                view: WebView,
                request: WebResourceRequest,
            ): WebResourceResponse? {
                val host = request.url.host
                // Clicks made by the user are never blocked, only automatic redirects and subrequests
                if (request.isForMainFrame && request.hasGesture()) return super.shouldInterceptRequest(view, request)
                return if (AdBlocker.shouldBlock(view.context, request.url.toString(), host, pageHostRef.get())) {
                    AdBlocker.blockedResponse()
                } else {
                    super.shouldInterceptRequest(view, request)
                }
            }

            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?,
            ): Boolean {
                val url = request?.url?.toString() ?: return false

                // Ignore intents urls
                if (url.startsWith("intent://")) return true

                // Only send source headers to the source itself
                if (request.url.host != headersHost) return false

                // Only open valid web urls
                if (url.startsWith("http") || url.startsWith("https")) {
                    if (url != view?.url) {
                        view?.loadUrl(url, headers)
                        return true
                    }
                }

                return false
            }

            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                // Not handling it kills the app along with the page
                logcat(LogPriority.ERROR) {
                    "WebView renderer gone: crashed=${detail.didCrash()}, " +
                        "priority=${detail.rendererPriorityAtExit()}, url=$currentUrl"
                }
                view.context.toast(MR.strings.information_webview_crashed, Toast.LENGTH_LONG)
                onNavigateUp()
                return true
            }
        }
    }

    val webChromeClient = remember {
        object : AccompanistWebChromeClient() {
            override fun onCreateWindow(
                view: WebView,
                isDialog: Boolean,
                isUserGesture: Boolean,
                resultMsg: Message,
            ): Boolean {
                // if it wasn't initiated by a user gesture, we should ignore it like a normal browser would
                if (isUserGesture) {
                    windowStack.add(WebViewWindow(resultMsg, WebViewNavigator(coroutineScope)))
                    return true
                }
                return false
            }

            override fun onJsAlert(view: WebView, url: String?, message: String?, result: JsResult): Boolean {
                if (!isActive) {
                    result.confirm()
                    return true
                }
                return super.onJsAlert(view, url, message, result)
            }

            override fun onJsConfirm(view: WebView, url: String?, message: String?, result: JsResult): Boolean {
                if (!isActive) {
                    result.cancel()
                    return true
                }
                return super.onJsConfirm(view, url, message, result)
            }

            override fun onJsPrompt(
                view: WebView,
                url: String?,
                message: String?,
                defaultValue: String?,
                result: JsPromptResult,
            ): Boolean {
                if (!isActive) {
                    result.cancel()
                    return true
                }
                return super.onJsPrompt(view, url, message, defaultValue, result)
            }
        }
    }

    fun initializePopup(webView: WebView, message: Message): WebView {
        val transport = message.obj as WebView.WebViewTransport
        transport.webView = webView
        message.sendToTarget()
        return webView
    }

    val popState = remember<() -> Unit> {
        {
            if (windowStack.size == 1) {
                onNavigateUp()
            } else {
                windowStack.removeAt(windowStack.lastIndex)
            }
        }
    }

    BackHandler(windowStack.size > 1, popState)

    Scaffold(
        topBar = {
            Box {
                Column {
                    AppBar(
                        title = currentWindow.state.pageTitle ?: initialTitle,
                        subtitle = currentUrl,
                        navigateUp = onNavigateUp,
                        navigationIcon = MaterialSymbols.Rounded.Close,
                        actions = {
                            AppBarActions(
                                listOfNotNull(
                                    AppBar.Action(
                                        title = stringResource(MR.strings.action_webview_back),
                                        icon = MaterialSymbols.AutoMirroredRounded.ArrowBack,
                                        onClick = {
                                            if (navigator.canGoBack) {
                                                navigator.navigateBack()
                                            }
                                        },
                                        enabled = navigator.canGoBack,
                                    ),
                                    AppBar.Action(
                                        title = stringResource(MR.strings.action_webview_forward),
                                        icon = MaterialSymbols.AutoMirroredRounded.ArrowForward,
                                        onClick = {
                                            if (navigator.canGoForward) {
                                                navigator.navigateForward()
                                            }
                                        },
                                        enabled = navigator.canGoForward,
                                    ),
                                    AppBar.OverflowAction(
                                        title = stringResource(MR.strings.action_webview_refresh),
                                        onClick = { navigator.reload() },
                                    ),
                                    AppBar.OverflowAction(
                                        title = stringResource(MR.strings.action_sync_favorites),
                                        onClick = { currentWindow.webView?.let { syncFavorites(it) } },
                                    ).takeIf { onImportFavorites != null },
                                    AppBar.OverflowAction(
                                        title = stringResource(MR.strings.action_import_favorites_from_page),
                                        onClick = {
                                            currentWindow.webView?.let {
                                                startImport(it)
                                                scope.launch { importCurrentPage(it) }
                                            }
                                        },
                                    ).takeIf { onImportFavorites != null },
                                    AppBar.OverflowAction(
                                        title = stringResource(MR.strings.action_share),
                                        onClick = { onShare(currentUrl) },
                                    ),
                                    AppBar.OverflowAction(
                                        title = stringResource(MR.strings.action_open_in_browser),
                                        onClick = { onOpenInBrowser(currentUrl) },
                                    ),
                                    AppBar.OverflowAction(
                                        title = stringResource(MR.strings.pref_clear_cookies),
                                        onClick = { onClearCookies(currentUrl) },
                                    ),
                                ).toMutableList().apply {
                                    if (windowStack.size > 1) {
                                        add(
                                            0,
                                            AppBar.Action(
                                                title = stringResource(MR.strings.action_webview_close_tab),
                                                icon = MaterialSymbols.Rounded.TabClose,
                                                onClick = popState,
                                            ),
                                        )
                                    }
                                },
                            )
                        },
                    )

                    if (showCloudflareHelp) {
                        Surface(
                            modifier = Modifier.padding(8.dp),
                        ) {
                            WarningBanner(
                                textRes = MR.strings.information_cloudflare_help,
                                modifier = Modifier
                                    .clip(MaterialTheme.shapes.small)
                                    .clickable {
                                        uriHandler.openUri(
                                            "https://mihon.app/docs/guides/troubleshooting/#cloudflare",
                                        )
                                    },
                            )
                        }
                    }
                }
                when (val loadingState = currentWindow.state.loadingState) {
                    is LoadingState.Initializing -> LinearProgressIndicator(
                        modifier = Modifier
                            .fillMaxWidth()
                            .align(Alignment.BottomCenter),
                    )
                    is LoadingState.Loading -> LinearProgressIndicator(
                        progress = { loadingState.progress },
                        modifier = Modifier
                            .fillMaxWidth()
                            .align(Alignment.BottomCenter),
                    )
                    else -> {}
                }
            }
        },
    ) { contentPadding ->
        // We need to key the WebView composable to the window object since simply updating the WebView composable will
        // not cause it to re-invoke the WebView factory and render the new current window's WebView. This lets us
        // completely reset the WebView composable when the current window switches.
        key(currentWindow) {
            WebView(
                state = currentWindow.state,
                modifier = Modifier
                    .fillMaxSize()
                    .padding(contentPadding),
                navigator = navigator,
                onCreated = { webView ->
                    webView.setDefaultSettings()

                    // Debug mode (chrome://inspect/#devices)
                    if (BuildConfig.DEBUG &&
                        0 != webView.context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE
                    ) {
                        WebView.setWebContentsDebuggingEnabled(true)
                    }

                    webView.setUserAgent(headers["user-agent"] ?: defaultUserAgentProvider())
                },
                onDispose = { webView ->
                    val window = windowStack.find { it.webView == webView }
                    if (window == null) {
                        // If we couldn't find any window on the stack that owns this WebView, it means that we can
                        // safely dispose of it because the window containing it has been closed.
                        webView.destroy()
                    } else {
                        // The composable is being disposed but the WebView object is not.
                        // When the WebView element is recomposed, we will want the WebView to resume from its state
                        // before it was unmounted, we won't want it to reset back to its original target.
                        window.state.content = WebContent.NavigatorOnly
                    }
                },
                client = webClient,
                chromeClient = webChromeClient,
                factory = { context ->
                    currentWindow.webView
                        ?: WebView(context).also { webView ->
                            currentWindow.webView = webView
                            currentWindow.popupMessage?.let {
                                initializePopup(webView, it)
                            }
                        }
                },
            )
        }
    }
}

private const val MAX_IMPORT_PAGES = 30
