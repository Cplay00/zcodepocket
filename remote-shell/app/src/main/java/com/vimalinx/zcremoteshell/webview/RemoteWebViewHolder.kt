package com.vimalinx.zcremoteshell.webview

import android.annotation.SuppressLint
import android.app.Activity
import android.content.ContentValues
import android.content.Intent
import android.content.MutableContextWrapper
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.os.SystemClock
import android.provider.MediaStore
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.DownloadListener
import android.webkit.RenderProcessGoneDetail
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.browser.customtabs.CustomTabsIntent
import com.vimalinx.zcremoteshell.BuildConfig
import com.vimalinx.zcremoteshell.R
import com.vimalinx.zcremoteshell.RemoteShellApp
import com.vimalinx.zcremoteshell.cache.AssetCacheEngine
import com.vimalinx.zcremoteshell.model.DeviceProfile
import com.vimalinx.zcremoteshell.model.PageRuntimeState
import com.vimalinx.zcremoteshell.notify.AgentLiveState
import com.vimalinx.zcremoteshell.notify.LiveStatusNotifier
import com.vimalinx.zcremoteshell.security.OfficialLinkParser
import com.vimalinx.zcremoteshell.security.UrlSafetyGuard
import com.vimalinx.zcremoteshell.storage.ShellPrefs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Hardened process-scoped single persistent WebView holder:
 * - Blocks subresource SSRF (rejects unsafe/private/cleartext subresources with 403).
 * - Hardened single-shot popup interceptor with watchdog teardown.
 * - In-app HTTPS-only OkHttp downloader with safeDns, hop-by-hop redirect validation,
 *   and zero cross-origin cookie leakage.
 * - Safe renderer-crash recovery with retry cap and foreground gating.
 */
class RemoteWebViewHolder(
    private val app: RemoteShellApp,
    private val prefs: ShellPrefs,
    private val assetCache: AssetCacheEngine,
    private val liveStatusNotifier: LiveStatusNotifier,
) {
    interface HostCallbacks {
        fun onProgressChanged(progress: Int)
        fun onThemeChanged(surface: String, colorHex: String)
        fun onUpstreamUpdateReady(cacheKey: String, prefetchedCount: Int)
        fun onShowFileChooser(
            callback: ValueCallback<Array<Uri>>,
            params: WebChromeClient.FileChooserParams,
        ): Boolean
        fun onStatusToast(message: String)
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val downloadScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private var contextWrapper: MutableContextWrapper? = null
    private var webView: WebView? = null
    private var hostCallbacks: HostCallbacks? = null
    private var attachedActivity: Activity? = null

    private var currentProfile: DeviceProfile? = null
    private var clearHistoryOnNextPageFinished = false
    private var needsDeferredRecoveryReload = false
    private var recentCrashCount = 0
    private var lastCrashElapsedMs = 0L

    private var runtimeState = PageRuntimeState(
        themeSurface = prefs.lastThemeSurface,
        themeColor = prefs.lastThemeColor,
    )

    @Volatile
    var pendingUpdateKey: String? = null
        private set

    private val downloadHttpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .dns(UrlSafetyGuard.safeDns)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }

    fun getRuntimeState(): PageRuntimeState = runtimeState

    fun getCurrentProfile(): DeviceProfile? = currentProfile

    fun attach(container: ViewGroup, activity: Activity, callbacks: HostCallbacks) {
        attachedActivity = activity
        hostCallbacks = callbacks

        val view = ensureWebView(activity)
        contextWrapper?.baseContext = activity

        val currentParent = view.parent as? ViewGroup
        if (currentParent != null && currentParent !== container) {
            currentParent.removeView(view)
        }
        if (view.parent == null) {
            container.addView(
                view,
                ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                ),
            )
        }

        if (needsDeferredRecoveryReload) {
            needsDeferredRecoveryReload = false
            currentProfile?.let { loadProfileIfNeeded(it, forceReload = true) }
        }
    }

    fun detach(activity: Activity) {
        if (attachedActivity === activity) {
            attachedActivity = null
            hostCallbacks = null
            (webView?.parent as? ViewGroup)?.removeView(webView)
            contextWrapper?.baseContext = app.applicationContext
        }
    }

    fun loadProfileIfNeeded(profile: DeviceProfile, forceReload: Boolean = false) {
        val view = webView ?: return
        val sameTarget = currentProfile?.id == profile.id && currentProfile?.rawUrl == profile.rawUrl
        if (sameTarget && !forceReload && !view.url.isNullOrBlank()) {
            return
        }
        currentProfile = profile
        runtimeState = runtimeState.copy(isDocumentReady = false)
        liveStatusNotifier.updateFromWeb(
            state = AgentLiveState.CONNECTING,
            deviceLabel = profile.label,
            taskTitle = "",
            detailText = "正在载入 ZCode Remote…",
            runningCount = 0,
            pendingCount = 0,
        )
        view.loadUrl(profile.rawUrl)
    }

    fun reloadCurrent(bypassHtmlCache: Boolean = false) {
        val view = webView ?: return
        val profile = currentProfile
        if (bypassHtmlCache) {
            assetCache.requestBypassNextHtmlLoad()
        }
        if (bypassHtmlCache && profile != null) {
            view.loadUrl(profile.rawUrl)
        } else {
            view.reload()
        }
    }

    fun applyStagedUpdateAndReload() {
        assetCache.applyPendingUpdate()
        pendingUpdateKey = null
        val profile = currentProfile
        if (profile != null) {
            webView?.loadUrl(profile.rawUrl)
        } else {
            webView?.reload()
        }
    }

    fun canGoBack(): Boolean = webView?.canGoBack() == true

    fun goBack() {
        webView?.goBack()
    }

    fun pushRuntimeSettings() {
        mainHandler.post {
            val view = webView ?: return@post
            DocumentStartBridge.pushRuntimeConfig(
                webView = view,
                debounceSec = prefs.visibilityDebounceSeconds,
                notifyBridge = prefs.notifyBridgeEnabled,
            )
        }
    }

    fun onAppBackgroundChanged(isBackground: Boolean) {
        mainHandler.post {
            val view = webView ?: return@post
            DocumentStartBridge.notifyAppForegroundChanged(view, isBackground)
        }
    }

    fun notifyUpstreamUpdateReady(cacheKey: String, prefetchedCount: Int) {
        pendingUpdateKey = cacheKey
        mainHandler.post {
            hostCallbacks?.onUpstreamUpdateReady(cacheKey, prefetchedCount)
        }
    }

    fun resetSession() {
        currentProfile = null
        liveStatusNotifier.clearAll()
        mainHandler.post {
            clearHistoryOnNextPageFinished = true
            webView?.apply {
                stopLoading()
                loadUrl("about:blank")
                clearHistory()
                clearFormData()
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun ensureWebView(hostActivity: Activity): WebView {
        webView?.let { return it }

        if (BuildConfig.DEBUG) {
            WebView.setWebContentsDebuggingEnabled(true)
        }

        val wrapper = MutableContextWrapper(hostActivity)
        contextWrapper = wrapper

        val created = WebView(wrapper).apply {
            overScrollMode = View.OVER_SCROLL_NEVER
            isHorizontalScrollBarEnabled = false
            isVerticalScrollBarEnabled = true
            setBackgroundColor(parseColorOrDefault(prefs.lastThemeColor, Color.parseColor("#161616")))

            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                cacheMode = WebSettings.LOAD_DEFAULT
                useWideViewPort = true
                loadWithOverviewMode = true
                setSupportZoom(false)
                builtInZoomControls = false
                displayZoomControls = false
                setSupportMultipleWindows(true)
                javaScriptCanOpenWindowsAutomatically = false
                allowFileAccess = false
                allowContentAccess = false
                mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                mediaPlaybackRequiresUserGesture = false
                textZoom = 100
            }

            val currentWebView = this
            CookieManager.getInstance().apply {
                setAcceptCookie(true)
                setAcceptThirdPartyCookies(currentWebView, false)
            }

            webViewClient = createWebViewClient()
            webChromeClient = createWebChromeClient()
            setDownloadListener(createDownloadListener())
        }

        DocumentStartBridge.install(
            webView = created,
            initialDebounceSec = prefs.visibilityDebounceSeconds,
            initialNotifyBridge = prefs.notifyBridgeEnabled,
            listener = object : DocumentStartBridge.BridgeListener {
                override fun onThemeChanged(surface: String, color: String) {
                    prefs.lastThemeSurface = surface
                    prefs.lastThemeColor = color
                    runtimeState = runtimeState.copy(themeSurface = surface, themeColor = color)
                    mainHandler.post {
                        val activeView = webView ?: return@post
                        activeView.setBackgroundColor(parseColorOrDefault(color, Color.parseColor("#161616")))
                        hostCallbacks?.onThemeChanged(surface, color)
                    }
                }

                override fun onPageTitleChanged(title: String) {
                    runtimeState = runtimeState.copy(pageTitle = title)
                }

                override fun onWebNotification(title: String, body: String, tag: String?) {
                    if (!prefs.notifyBridgeEnabled) return
                    if (!app.isAppInForeground) {
                        liveStatusNotifier.postBackgroundAlert(title, body, tag)
                    }
                }

                override fun onLiveStatusChanged(
                    state: AgentLiveState,
                    taskTitle: String,
                    detailText: String,
                    runningCount: Int,
                    pendingCount: Int,
                ) {
                    val label = currentProfile?.label ?: "ZCode Desktop"
                    liveStatusNotifier.updateFromWeb(
                        state = state,
                        deviceLabel = label,
                        taskTitle = taskTitle,
                        detailText = detailText,
                        runningCount = runningCount,
                        pendingCount = pendingCount,
                    )
                }

                override fun onDocumentReady() {
                    runtimeState = runtimeState.copy(isDocumentReady = true)
                    pushRuntimeSettings()
                }
            },
        )

        webView = created
        return created
    }

    private fun createWebViewClient(): WebViewClient = object : WebViewClient() {
        override fun shouldInterceptRequest(
            view: WebView,
            request: WebResourceRequest,
        ): WebResourceResponse? {
            val uri = request.url ?: return null
            val scheme = uri.scheme?.lowercase().orEmpty()
            // Allow browser-internal data/blob subresources; block cleartext or private/local SSRF
            if (scheme == "data" || scheme == "blob" || scheme == "about") {
                return null
            }
            if (!UrlSafetyGuard.isSafeUrl(uri.toString(), requireHttps = true)) {
                return forbiddenEmptyResponse()
            }
            return assetCache.shouldIntercept(request)
        }

        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            val uri = request.url ?: return true
            if (OfficialLinkParser.isInAppAllowedNavigation(uri)) {
                return false
            }
            if (!request.isForMainFrame) {
                return true
            }
            val scheme = uri.scheme?.lowercase().orEmpty()
            if ((scheme == "mailto" || scheme == "tel") && !request.hasGesture()) {
                return true
            }
            openExternalUri(uri)
            return true
        }

        override fun onPageFinished(view: WebView, url: String?) {
            super.onPageFinished(view, url)
            if (clearHistoryOnNextPageFinished) {
                clearHistoryOnNextPageFinished = false
                view.clearHistory()
            }
            runCatching { CookieManager.getInstance().flush() }
            val loadedHost = url?.let { runCatching { Uri.parse(it).host }.getOrNull() }
            if (OfficialLinkParser.OFFICIAL_HOST.equals(loadedHost, ignoreCase = true)) {
                pushRuntimeSettings()
            } else if (!loadedHost.isNullOrBlank()) {
                // OAuth pages (zchat.z.ai / chat.z.ai / bigmodel.cn) don't load DocumentStartBridge;
                // dynamically match status bar to the OAuth page's real surface brightness.
                syncNonOfficialPageSurface(view)
            }
        }

        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
            mainHandler.post {
                if (view !== webView) return@post
                val parent = view.parent as? ViewGroup
                val activity = attachedActivity
                val callbacks = hostCallbacks
                val active = currentProfile
                parent?.removeView(view)
                runCatching { view.destroy() }
                webView = null
                contextWrapper = null

                val now = SystemClock.elapsedRealtime()
                if (now - lastCrashElapsedMs < CRASH_WINDOW_MS) {
                    recentCrashCount++
                } else {
                    recentCrashCount = 1
                }
                lastCrashElapsedMs = now

                if (recentCrashCount > MAX_AUTO_CRASH_RETRIES) {
                    callbacks?.onStatusToast("渲染进程连续异常，请在控制面板手动刷新")
                    return@post
                }

                if (parent != null &&
                    activity != null &&
                    !activity.isFinishing &&
                    !activity.isDestroyed &&
                    app.isAppInForeground &&
                    callbacks != null
                ) {
                    attach(parent, activity, callbacks)
                    if (active != null) {
                        loadProfileIfNeeded(active, forceReload = true)
                    }
                    callbacks.onStatusToast(app.getString(R.string.msg_renderer_recovered))
                } else {
                    needsDeferredRecoveryReload = active != null
                }
            }
            return true
        }
    }

    private fun createWebChromeClient(): WebChromeClient = object : WebChromeClient() {
        override fun onProgressChanged(view: WebView?, newProgress: Int) {
            mainHandler.post {
                hostCallbacks?.onProgressChanged(newProgress)
            }
        }

        override fun onShowFileChooser(
            webView: WebView?,
            filePathCallback: ValueCallback<Array<Uri>>,
            fileChooserParams: FileChooserParams,
        ): Boolean {
            return hostCallbacks?.onShowFileChooser(filePathCallback, fileChooserParams) ?: false
        }

        override fun onCreateWindow(
            view: WebView,
            isDialog: Boolean,
            isUserGesture: Boolean,
            resultMsg: Message?,
        ): Boolean {
            if (!isUserGesture) return false
            val transport = resultMsg?.obj as? WebView.WebViewTransport ?: return false
            val handled = AtomicBoolean(false)
            lateinit var tempWebView: WebView

            val destroyOnce = Runnable {
                runCatching {
                    tempWebView.stopLoading()
                    tempWebView.destroy()
                }
            }

            fun routeAndDestroy(target: Uri?) {
                if (!handled.compareAndSet(false, true)) return
                mainHandler.removeCallbacks(destroyOnce)
                if (target != null) {
                    if (OfficialLinkParser.isInAppAllowedNavigation(target)) {
                        webView?.loadUrl(target.toString())
                    } else {
                        openExternalUri(target)
                    }
                }
                mainHandler.post(destroyOnce)
            }

            tempWebView = WebView(app.applicationContext).apply {
                settings.apply {
                    javaScriptEnabled = false
                    allowFileAccess = false
                    allowContentAccess = false
                    mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                }
                val popupRef = this
                runCatching { CookieManager.getInstance().setAcceptThirdPartyCookies(popupRef, false) }
                webViewClient = object : WebViewClient() {
                    override fun shouldInterceptRequest(v: WebView, request: WebResourceRequest): WebResourceResponse {
                        return forbiddenEmptyResponse()
                    }

                    override fun shouldOverrideUrlLoading(v: WebView, request: WebResourceRequest): Boolean {
                        routeAndDestroy(request.url)
                        return true
                    }

                    override fun onPageStarted(v: WebView, url: String?, favicon: android.graphics.Bitmap?) {
                        routeAndDestroy(url?.let { runCatching { Uri.parse(it) }.getOrNull() })
                    }
                }
            }

            // Guarantee teardown even if popup never triggers navigation
            mainHandler.postDelayed(destroyOnce, POPUP_WATCHDOG_MS)
            transport.webView = tempWebView
            resultMsg.sendToTarget()
            return true
        }
    }

    private fun createDownloadListener(): DownloadListener =
        DownloadListener { url, userAgent, contentDisposition, mimeType, _ ->
            if (!UrlSafetyGuard.isSafeUrl(url, requireHttps = true)) return@DownloadListener
            val safeFileName = sanitizeFileName(URLUtil.guessFileName(url, contentDisposition, mimeType))
            val safeMime = mimeType?.takeIf { it.isNotBlank() } ?: "application/octet-stream"
            mainHandler.post {
                hostCallbacks?.onStatusToast(app.getString(R.string.msg_download_started))
            }
            downloadScope.launch {
                val ok = downloadFileSecurely(url, userAgent, safeFileName, safeMime)
                mainHandler.post {
                    val msg = if (ok) "已保存文件：$safeFileName" else "下载失败：链接受限或网络异常"
                    hostCallbacks?.onStatusToast(msg)
                }
            }
        }

    /**
     * In-app HTTPS-only downloader enforcing UrlSafetyGuard + safeDns on every hop,
     * attaching official cookies only for zcode.z.ai (stripped on cross-origin redirects).
     */
    private fun downloadFileSecurely(
        initialUrl: String,
        userAgent: String?,
        fileName: String,
        mimeType: String,
    ): Boolean {
        return try {
            var currentUrl = initialUrl
            for (hop in 0..MAX_DOWNLOAD_REDIRECTS) {
                if (!UrlSafetyGuard.isSafeUrl(currentUrl, requireHttps = true)) return false
                val reqBuilder = Request.Builder().url(currentUrl)
                if (!userAgent.isNullOrBlank()) reqBuilder.header("User-Agent", userAgent)
                val parsedHost = runCatching { java.net.URI(currentUrl).host }.getOrNull()
                if (OfficialLinkParser.OFFICIAL_HOST.equals(parsedHost, ignoreCase = true)) {
                    val cookie = runCatching { CookieManager.getInstance().getCookie(currentUrl) }.getOrNull()
                    if (!cookie.isNullOrBlank()) reqBuilder.header("Cookie", cookie)
                }

                downloadHttpClient.newCall(reqBuilder.build()).execute().use { resp ->
                    if (resp.code in 301..308) {
                        val location = resp.header("Location") ?: return false
                        val nextUrl = resp.request.url.resolve(location)?.toString() ?: return false
                        currentUrl = nextUrl
                        return@use
                    }
                    if (resp.code != 200) return false
                    val body = resp.body ?: return false
                    if (body.contentLength() > MAX_DOWNLOAD_BYTES) return false
                    return saveStreamToDownloads(body.byteStream(), fileName, mimeType)
                }
            }
            false
        } catch (_: Throwable) {
            false
        }
    }

    private fun saveStreamToDownloads(
        input: java.io.InputStream,
        fileName: String,
        mimeType: String,
    ): Boolean {
        val buf = ByteArray(16_384)
        var written = 0L
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                put(MediaStore.Downloads.MIME_TYPE, mimeType)
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val resolver = app.contentResolver
            val itemUri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return false
            try {
                resolver.openOutputStream(itemUri)?.use { out ->
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        written += n
                        if (written > MAX_DOWNLOAD_BYTES) throw IOException("File too large")
                        out.write(buf, 0, n)
                    }
                } ?: throw IOException("Cannot open MediaStore stream")
                values.clear()
                values.put(MediaStore.Downloads.IS_PENDING, 0)
                resolver.update(itemUri, values, null, null)
                return true
            } catch (_: Throwable) {
                resolver.delete(itemUri, null, null)
                return false
            }
        } else {
            val dir = app.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: return false
            val target = File(dir, fileName)
            try {
                FileOutputStream(target).use { out ->
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        written += n
                        if (written > MAX_DOWNLOAD_BYTES) throw IOException("File too large")
                        out.write(buf, 0, n)
                    }
                }
                return true
            } catch (_: Throwable) {
                target.delete()
                return false
            }
        }
    }

    private fun sanitizeFileName(raw: String): String {
        val cleaned = raw.substringAfterLast('/').substringAfterLast('\\')
            .replace(Regex("[^A-Za-z0-9._-]"), "_")
            .trimStart('.')
            .take(120)
        return cleaned.ifEmpty { "zcode_download_${System.currentTimeMillis()}" }
    }

    private fun openExternalUri(uri: Uri) {
        val context = attachedActivity ?: app.applicationContext
        val scheme = uri.scheme?.lowercase().orEmpty()
        try {
            if (scheme == "https") {
                if (!UrlSafetyGuard.isSafeUrl(uri.toString(), requireHttps = true)) return
                val customTabs = CustomTabsIntent.Builder().setShowTitle(true).build()
                if (context !is Activity) {
                    customTabs.intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                customTabs.launchUrl(context, uri)
                return
            }
            if (scheme == "mailto" || scheme == "tel") {
                val intent = Intent(Intent.ACTION_VIEW, uri).apply {
                    if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(intent)
            }
        } catch (_: Throwable) {
            if (scheme == "https" && UrlSafetyGuard.isSafeUrl(uri.toString(), requireHttps = true)) {
                runCatching {
                    val fallback = Intent(Intent.ACTION_VIEW, uri).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    app.startActivity(fallback)
                }
            }
        }
    }

    private fun syncNonOfficialPageSurface(view: WebView) {
        val probeJs = """
            (() => {
              try {
                const bg = getComputedStyle(document.body || document.documentElement).backgroundColor || '';
                const m = bg.match(/rgba?\((\d+),\s*(\d+),\s*(\d+)/);
                if (!m) return 'light|#f5f5f7';
                const r = Number(m[1]), g = Number(m[2]), b = Number(m[3]);
                const luma = 0.299 * r + 0.587 * g + 0.114 * b;
                const hex = '#' + [r, g, b].map(v => v.toString(16).padStart(2, '0')).join('');
                return (luma >= 140 ? 'light' : 'dark') + '|' + hex;
              } catch (_) {
                return 'light|#f5f5f7';
              }
            })();
        """.trimIndent()
        view.evaluateJavascript(probeJs) { raw ->
            val cleaned = raw?.trim()?.trim('"').orEmpty()
            val parts = cleaned.split('|')
            val surface = if (parts.getOrNull(0) == "dark") "dark" else "light"
            val fallback = if (surface == "light") "#f5f5f7" else "#161616"
            val color = parts.getOrNull(1)?.takeIf { it.matches(Regex("^#[0-9a-fA-F]{6}$")) } ?: fallback
            mainHandler.post {
                hostCallbacks?.onThemeChanged(surface, color)
            }
        }
    }

    private fun forbiddenEmptyResponse(): WebResourceResponse =
        WebResourceResponse("text/plain", "utf-8", 403, "Forbidden", emptyMap(), ByteArrayInputStream(ByteArray(0)))

    private fun parseColorOrDefault(hex: String, fallback: Int): Int {
        return try {
            Color.parseColor(hex)
        } catch (_: Throwable) {
            fallback
        }
    }

    companion object {
        private const val CRASH_WINDOW_MS = 30_000L
        private const val MAX_AUTO_CRASH_RETRIES = 2
        private const val POPUP_WATCHDOG_MS = 8_000L
        private const val MAX_DOWNLOAD_REDIRECTS = 5
        private const val MAX_DOWNLOAD_BYTES = 100L * 1024L * 1024L
    }
}
