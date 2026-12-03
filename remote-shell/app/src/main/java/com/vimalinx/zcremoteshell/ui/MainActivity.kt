package com.vimalinx.zcremoteshell.ui

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.webkit.MimeTypeMap
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.view.ViewGroup
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.vimalinx.zcremoteshell.BuildConfig
import com.vimalinx.zcremoteshell.R
import com.vimalinx.zcremoteshell.RemoteShellApp
import com.vimalinx.zcremoteshell.databinding.ActivityMainBinding
import com.vimalinx.zcremoteshell.databinding.ItemDeviceProfileBinding
import com.vimalinx.zcremoteshell.model.DeviceProfile
import com.vimalinx.zcremoteshell.security.OfficialLinkParser
import com.vimalinx.zcremoteshell.webview.RemoteWebViewHolder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

class MainActivity : AppCompatActivity(), RemoteWebViewHolder.HostCallbacks, ControlPanelBottomSheet.Listener {
    private lateinit var binding: ActivityMainBinding

    private val app: RemoteShellApp
        get() = application as RemoteShellApp

    private var pendingFileCallback: ValueCallback<Array<Uri>>? = null
    private var showingWebMode = false
    private var pendingOpenControlPanel = false

    private val qrScannerLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val rawUrl = result.data?.getStringExtra(QrScannerActivity.EXTRA_QR_URL)
            if (!rawUrl.isNullOrBlank()) {
                pairAndLaunch(rawUrl)
            }
        }
    }

    private val fileChooserLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        val callback = pendingFileCallback
        pendingFileCallback = null
        if (callback == null) return@registerForActivityResult

        val uris = extractSelectedUris(result.resultCode, result.data)
        callback.onReceiveValue(uris)
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { _ ->
        app.syncKeepAliveForActiveSession(forceForegroundAssumption = true)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        setupInsets()
        setupOnboardingControls()
        setupInAppBrowserControls()
        setupUpdateBanner()
        setupEdgeHandle()
        setupBackNavigation()

        binding.tvShellVersionInfo.text = "v${BuildConfig.VERSION_NAME} · Android System WebView 常驻壳"

        handleIncomingIntent(intent)
        syncModeFromRepository()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        // Never reload WebView on resume; keep DOM/WSS alive seamlessly!
        if (showingWebMode) {
            if (app.webViewHolder.hasActivePopup()) {
                applyOnboardingTheme()
            } else {
                val state = app.webViewHolder.getRuntimeState()
                applySystemBarsTheme(state.themeSurface, state.themeColor)
            }
            updateEdgeHandleVisibility()
            if (app.webViewHolder.pendingUpdateKey != null) {
                binding.updateBanner.visibility = View.VISIBLE
            }
        } else {
            applyOnboardingTheme()
            renderOnboardingSavedProfiles()
        }

        if (pendingOpenControlPanel) {
            pendingOpenControlPanel = false
            openControlPanel()
        }
    }

    override fun onDestroy() {
        cancelPendingFileChooser()
        app.webViewHolder.detach(this)
        super.onDestroy()
    }

    private fun setupInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.rootContainer) { view, windowInsets ->
            val combined = windowInsets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime(),
            )
            view.setPadding(combined.left, combined.top, combined.right, combined.bottom)
            windowInsets
        }
    }

    private fun setupOnboardingControls() {
        binding.btnScanQr.setOnClickListener {
            launchQrScanner()
        }
        binding.btnPasteLink.setOnClickListener {
            pasteAndPairFromClipboard()
        }
        binding.btnAccountLogin.setOnClickListener {
            pairAndLaunch(OfficialLinkParser.DEFAULT_ACCOUNT_ENTRY_URL)
        }
        binding.btnConnectManual.setOnClickListener {
            val raw = binding.etManualUrl.text?.toString()?.trim().orEmpty()
            if (raw.isEmpty()) {
                binding.manualUrlLayout.error = getString(R.string.msg_invalid_link)
                return@setOnClickListener
            }
            binding.manualUrlLayout.error = null
            pairAndLaunch(raw)
        }
    }

    private fun setupUpdateBanner() {
        binding.btnApplyUpdate.setOnClickListener {
            binding.updateBanner.visibility = View.GONE
            app.webViewHolder.applyStagedUpdateAndReload()
        }
        binding.btnDismissUpdate.setOnClickListener {
            binding.updateBanner.visibility = View.GONE
        }
    }

    private fun setupInAppBrowserControls() {
        binding.btnBrowserBack.setOnClickListener {
            if (app.webViewHolder.canGoBack()) {
                app.webViewHolder.goBack()
            } else {
                app.webViewHolder.returnToActiveProfile()
            }
        }
        binding.btnReturnToZcode.setOnClickListener {
            app.webViewHolder.returnToActiveProfile()
        }
        binding.btnBrowserReload.setOnClickListener {
            app.webViewHolder.reloadCurrent(bypassHtmlCache = false)
        }

        binding.btnPopupBack.setOnClickListener {
            if (app.webViewHolder.canPopupGoBack()) {
                app.webViewHolder.goPopupBack()
            } else {
                app.webViewHolder.closePopupWebView()
            }
        }
        binding.btnPopupReload.setOnClickListener {
            app.webViewHolder.reloadPopup()
        }
        binding.btnPopupClose.setOnClickListener {
            app.webViewHolder.closePopupWebView()
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupEdgeHandle() {
        val handle = binding.edgeHandleContainer
        val touchSlop = ViewConfiguration.get(this).scaledTouchSlop.toFloat()
        val swipeOpenThreshold = 20f * resources.displayMetrics.density
        var downRawX = 0f
        var downRawY = 0f
        var startTranslationY = 0f
        var moved = false
        var draggedVertically = false

        binding.rootContainer.addOnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
            if ((bottom - top) != (oldBottom - oldTop)) {
                applySavedEdgeHandlePosition()
            }
        }
        handle.post { applySavedEdgeHandlePosition() }

        handle.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = event.rawX
                    downRawY = event.rawY
                    startTranslationY = v.translationY
                    moved = false
                    draggedVertically = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    if (!moved && (abs(dx) > touchSlop || abs(dy) > touchSlop)) {
                        moved = true
                    }
                    if (moved && abs(dy) > abs(dx)) {
                        draggedVertically = true
                        val parentHeight = binding.rootContainer.height.toFloat().coerceAtLeast(1f)
                        val maxOffset = parentHeight * 0.38f
                        v.translationY = (startTranslationY + dy).coerceIn(-maxOffset, maxOffset)
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    if (!moved || (!draggedVertically && dx < -swipeOpenThreshold && abs(dx) > abs(dy))) {
                        openControlPanel()
                    } else if (draggedVertically) {
                        val parentHeight = binding.rootContainer.height.toFloat().coerceAtLeast(1f)
                        val centerY = v.y + v.height / 2f
                        app.prefs.edgeHandleYFraction = (centerY / parentHeight).coerceIn(0.12f, 0.85f)
                        updateEdgeHandleGestureExclusion()
                    }
                    true
                }
                else -> false
            }
        }
    }

    private fun applySavedEdgeHandlePosition() {
        val parentHeight = binding.rootContainer.height
        if (parentHeight <= 0) return
        val desiredCenter = parentHeight * app.prefs.edgeHandleYFraction
        val defaultCenter = parentHeight / 2f
        val maxOffset = parentHeight * 0.38f
        binding.edgeHandleContainer.translationY = (desiredCenter - defaultCenter).coerceIn(-maxOffset, maxOffset)
        updateEdgeHandleGestureExclusion()
    }

    private fun updateEdgeHandleGestureExclusion() {
        if (binding.edgeHandleContainer.visibility != View.VISIBLE || binding.edgeHandleContainer.width <= 0) {
            ViewCompat.setSystemGestureExclusionRects(binding.rootContainer, emptyList())
            return
        }
        val handle = binding.edgeHandleContainer
        val left = handle.x.toInt().coerceAtLeast(0)
        val top = handle.y.toInt().coerceAtLeast(0)
        val right = (handle.x + handle.width).toInt().coerceAtMost(binding.rootContainer.width)
        val bottom = (handle.y + handle.height).toInt().coerceAtMost(binding.rootContainer.height)
        if (right > left && bottom > top) {
            ViewCompat.setSystemGestureExclusionRects(binding.rootContainer, listOf(Rect(left, top, right, bottom)))
        }
    }

    private fun setupBackNavigation() {
        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    val existingSheet = supportFragmentManager.findFragmentByTag(ControlPanelBottomSheet.TAG)
                    if (existingSheet is ControlPanelBottomSheet && existingSheet.isVisible) {
                        existingSheet.dismiss()
                        return
                    }
                    if (app.webViewHolder.hasActivePopup()) {
                        if (app.webViewHolder.canPopupGoBack()) {
                            app.webViewHolder.goPopupBack()
                        } else {
                            app.webViewHolder.closePopupWebView()
                        }
                        return
                    }
                    if (showingWebMode) {
                        if (app.webViewHolder.canGoBack()) {
                            app.webViewHolder.goBack()
                            return
                        }
                        // Root of WebView: move task to background instead of finish() so next launch is 0ms!
                        moveTaskToBack(true)
                        return
                    }
                    moveTaskToBack(true)
                }
            },
        )
    }

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent == null) return
        if (BuildConfig.DEBUG) {
            val debugPairUrl = intent.getStringExtra(EXTRA_DEBUG_PAIR_URL)
            if (!debugPairUrl.isNullOrBlank()) {
                intent.removeExtra(EXTRA_DEBUG_PAIR_URL)
                pairAndLaunch(debugPairUrl)
                return
            }
        }
        when (intent.action) {
            ACTION_OPEN_CONTROL_PANEL -> {
                intent.action = null
                if (supportFragmentManager.isStateSaved) {
                    pendingOpenControlPanel = true
                } else {
                    binding.rootContainer.post { openControlPanel() }
                }
            }
            ACTION_SCAN_QR -> {
                intent.action = null
                binding.rootContainer.post {
                    if (!isFinishing && !isDestroyed) launchQrScanner()
                }
            }
        }
    }

    private fun syncModeFromRepository() {
        val active = app.profileRepository.getActiveProfile()
        if (active != null) {
            enterWebMode(active)
        } else {
            enterOnboardingMode()
        }
    }

    private fun enterWebMode(profile: DeviceProfile, forceReload: Boolean = false) {
        showingWebMode = true
        binding.onboardingContainer.visibility = View.GONE
        binding.webContentColumn.visibility = View.VISIBLE
        updateEdgeHandleVisibility()

        val state = app.webViewHolder.getRuntimeState()
        applySystemBarsTheme(state.themeSurface, state.themeColor)

        app.webViewHolder.attach(binding.webViewContainer, this, this)
        app.webViewHolder.loadProfileIfNeeded(profile, forceReload = forceReload)

        requestNotificationPermissionIfNeeded()
        app.syncKeepAliveForActiveSession(forceForegroundAssumption = true)
    }

    private fun enterOnboardingMode() {
        showingWebMode = false
        app.webViewHolder.closePopupWebView()
        binding.webContentColumn.visibility = View.GONE
        binding.inAppBrowserBar.visibility = View.GONE
        binding.popupBrowserOverlay.visibility = View.GONE
        binding.topProgressBar.visibility = View.GONE
        binding.updateBanner.visibility = View.GONE
        binding.edgeHandleContainer.visibility = View.GONE
        binding.onboardingContainer.visibility = View.VISIBLE

        applyOnboardingTheme()
        renderOnboardingSavedProfiles()
    }

    private fun renderOnboardingSavedProfiles() {
        val profiles = app.profileRepository.listProfiles()
        val container = binding.savedProfilesList
        container.removeAllViews()
        binding.savedProfilesSection.visibility = if (profiles.isEmpty()) View.GONE else View.VISIBLE

        val inflater = LayoutInflater.from(this)
        val timeFmt = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())
        for (profile in profiles) {
            val row = ItemDeviceProfileBinding.inflate(inflater, container, false)
            row.tvDeviceLabel.text = profile.label
            val usedAt = if (profile.lastUsedAt > 0L) timeFmt.format(Date(profile.lastUsedAt)) else "未知"
            row.tvDeviceSub.text = "${profile.redactedSid()} · 最近使用 $usedAt"
            row.root.setOnClickListener {
                app.profileRepository.activateProfile(profile.id)?.let { enterWebMode(it) }
            }
            row.btnDeleteDevice.setOnClickListener {
                app.profileRepository.deleteProfile(profile.id)
                renderOnboardingSavedProfiles()
            }
            container.addView(row.root)
        }
    }

    private fun pairAndLaunch(rawUrl: String) {
        val parsed = OfficialLinkParser.parseOrNull(rawUrl)
        if (parsed == null) {
            Toast.makeText(this, R.string.msg_invalid_link, Toast.LENGTH_LONG).show()
            binding.manualUrlLayout.error = getString(R.string.msg_invalid_link)
            return
        }
        binding.manualUrlLayout.error = null
        binding.etManualUrl.setText("")
        val profile = app.profileRepository.upsertAndActivate(parsed)
        enterWebMode(profile, forceReload = true)
    }

    private fun pasteAndPairFromClipboard() {
        val clip = (getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager)
            ?.primaryClip
            ?.takeIf { it.itemCount > 0 }
            ?.getItemAt(0)
            ?.coerceToText(this)
            ?.toString()
            ?.trim()
        if (clip.isNullOrEmpty()) {
            Toast.makeText(this, R.string.msg_clipboard_empty, Toast.LENGTH_SHORT).show()
            return
        }
        pairAndLaunch(clip)
    }

    private fun launchQrScanner() {
        qrScannerLauncher.launch(Intent(this, QrScannerActivity::class.java))
    }

    private fun openControlPanel() {
        if (isFinishing || isDestroyed) return
        if (supportFragmentManager.isStateSaved) {
            pendingOpenControlPanel = true
            return
        }
        if (supportFragmentManager.findFragmentByTag(ControlPanelBottomSheet.TAG) != null) return
        ControlPanelBottomSheet().show(supportFragmentManager, ControlPanelBottomSheet.TAG)
    }

    private fun updateEdgeHandleVisibility() {
        val visible = showingWebMode && app.prefs.showEdgeHandle && !app.webViewHolder.hasActivePopup()
        binding.edgeHandleContainer.visibility = if (visible) View.VISIBLE else View.GONE
        binding.edgeHandleContainer.post { updateEdgeHandleGestureExclusion() }
    }

    private fun applySystemBarsTheme(surface: String, colorHex: String) {
        val isLight = surface == "light"
        val fallback = if (isLight) Color.parseColor("#F8F8F8") else Color.parseColor("#161616")
        val parsedColor = runCatching { Color.parseColor(colorHex) }.getOrDefault(fallback)

        binding.rootContainer.setBackgroundColor(parsedColor)
        window.decorView.setBackgroundColor(parsedColor)

        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.isAppearanceLightStatusBars = isLight
        controller.isAppearanceLightNavigationBars = isLight

        val pillTint = if (isLight) Color.parseColor("#7A161616") else Color.parseColor("#88FFFFFF")
        binding.edgeHandleBar.background?.mutate()?.setTint(pillTint)

        val barBg = if (isLight) Color.parseColor("#F4F4F6") else Color.parseColor("#1F1F1F")
        val barPrimary = if (isLight) Color.parseColor("#161616") else Color.parseColor("#F4F4F5")
        val barSecondary = if (isLight) Color.parseColor("#666666") else Color.parseColor("#A1A1AA")
        binding.inAppBrowserBar.setBackgroundColor(barBg)
        binding.btnBrowserBack.setTextColor(barPrimary)
        binding.tvBrowserTitle.setTextColor(barPrimary)
        binding.tvBrowserHost.setTextColor(barSecondary)
        binding.btnBrowserReload.setTextColor(barPrimary)
    }

    private fun applyOnboardingTheme() {
        val nightFlags = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        val isLight = nightFlags != Configuration.UI_MODE_NIGHT_YES
        val bg = ContextCompat.getColor(this, R.color.shell_bg)
        binding.rootContainer.setBackgroundColor(bg)
        window.decorView.setBackgroundColor(bg)
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.isAppearanceLightStatusBars = isLight
        controller.isAppearanceLightNavigationBars = isLight
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        if (app.prefs.hasRequestedNotificationPermission) return
        app.prefs.hasRequestedNotificationPermission = true
        notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    private fun cancelPendingFileChooser() {
        pendingFileCallback?.onReceiveValue(null)
        pendingFileCallback = null
    }

    private fun extractSelectedUris(resultCode: Int, data: Intent?): Array<Uri>? {
        if (resultCode != Activity.RESULT_OK || data == null) return null
        val clip = data.clipData
        if (clip != null && clip.itemCount > 0) {
            return Array(clip.itemCount) { i -> clip.getItemAt(i).uri }
        }
        return data.data?.let { arrayOf(it) }
    }

    private fun normalizeAcceptMimeTypes(rawTypes: Array<String>?): List<String> {
        if (rawTypes.isNullOrEmpty()) return emptyList()
        val mimeMap = MimeTypeMap.getSingleton()
        val resolved = LinkedHashSet<String>()
        for (raw in rawTypes) {
            val token = raw.trim().lowercase(Locale.ROOT)
            if (token.isEmpty() || token == "*/*") return emptyList()
            if (token.contains('/')) {
                resolved.add(token)
            } else if (token.startsWith('.')) {
                val ext = token.removePrefix(".")
                val mapped = mimeMap.getMimeTypeFromExtension(ext)
                if (mapped.isNullOrBlank()) return emptyList() // fallback to */* so valid files aren't greyed out
                resolved.add(mapped)
            } else {
                return emptyList()
            }
        }
        return resolved.toList()
    }

    // --- RemoteWebViewHolder.HostCallbacks ---

    override fun onProgressChanged(progress: Int) {
        if (!showingWebMode) return
        if (progress in 1..99) {
            binding.topProgressBar.visibility = View.VISIBLE
            binding.topProgressBar.setProgressCompat(progress, true)
        } else {
            binding.topProgressBar.visibility = View.GONE
        }
    }

    override fun onThemeChanged(surface: String, colorHex: String) {
        if (showingWebMode) {
            applySystemBarsTheme(surface, colorHex)
        }
    }

    override fun onMainPageStateChanged(
        url: String?,
        title: String?,
        isOfficialHost: Boolean,
        canGoBack: Boolean,
    ) {
        if (!showingWebMode) return
        val showBar = !isOfficialHost && !url.isNullOrBlank() && !url.equals("about:blank", ignoreCase = true)
        binding.inAppBrowserBar.visibility = if (showBar) View.VISIBLE else View.GONE
        if (showBar) {
            val host = runCatching { Uri.parse(url).host.orEmpty() }.getOrDefault("")
            binding.tvBrowserHost.text = host
            binding.tvBrowserTitle.text = title?.takeIf { it.isNotBlank() && it != url } ?: host.ifBlank { "应用内网页" }
            binding.btnBrowserBack.alpha = if (canGoBack) 1.0f else 0.72f
        }
    }

    override fun onOpenPopupWebView(popupWebView: WebView) {
        if (!showingWebMode) return
        val currentParent = popupWebView.parent as? ViewGroup
        if (currentParent != null && currentParent !== binding.popupWebViewContainer) {
            currentParent.removeView(popupWebView)
        }
        binding.popupWebViewContainer.removeAllViews()
        binding.popupWebViewContainer.addView(
            popupWebView,
            ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
        binding.popupBrowserOverlay.visibility = View.VISIBLE
        binding.popupProgressBar.visibility = View.GONE
        updateEdgeHandleVisibility()
        applyOnboardingTheme()
    }

    override fun onPopupPageStateChanged(url: String?, title: String?, canGoBack: Boolean) {
        val host = url?.let { runCatching { Uri.parse(it).host.orEmpty() }.getOrDefault("") }.orEmpty()
        binding.tvPopupHost.text = host
        binding.tvPopupTitle.text = title?.takeIf { it.isNotBlank() && it != url } ?: host.ifBlank { "应用内页面" }
        binding.btnPopupBack.alpha = if (canGoBack) 1.0f else 0.45f
    }

    override fun onPopupProgressChanged(progress: Int) {
        if (binding.popupBrowserOverlay.visibility != View.VISIBLE) return
        if (progress in 1..99) {
            binding.popupProgressBar.visibility = View.VISIBLE
            binding.popupProgressBar.setProgressCompat(progress, true)
        } else {
            binding.popupProgressBar.visibility = View.GONE
        }
    }

    override fun onClosePopupWebView() {
        binding.popupWebViewContainer.removeAllViews()
        binding.popupBrowserOverlay.visibility = View.GONE
        binding.popupProgressBar.visibility = View.GONE
        updateEdgeHandleVisibility()
    }

    override fun onUpstreamUpdateReady(cacheKey: String, prefetchedCount: Int) {
        if (!showingWebMode) return
        binding.updateBannerText.text = if (prefetchedCount > 0) {
            "发现 ZCode Remote 新版本（已预热 $prefetchedCount 个资源）"
        } else {
            getString(R.string.update_banner_text)
        }
        binding.updateBanner.visibility = View.VISIBLE
    }

    override fun onShowFileChooser(
        callback: ValueCallback<Array<Uri>>,
        params: WebChromeClient.FileChooserParams,
    ): Boolean {
        cancelPendingFileChooser()
        pendingFileCallback = callback

        val mimeTypes = normalizeAcceptMimeTypes(params.acceptTypes)
        val pickerIntent = Intent(Intent.ACTION_GET_CONTENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = if (mimeTypes.size == 1) mimeTypes[0] else "*/*"
            if (mimeTypes.size > 1) {
                putExtra(Intent.EXTRA_MIME_TYPES, mimeTypes.toTypedArray())
            }
            if (params.mode == WebChromeClient.FileChooserParams.MODE_OPEN_MULTIPLE) {
                putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
            }
        }
        return try {
            fileChooserLauncher.launch(Intent.createChooser(pickerIntent, "选择要上传的文件"))
            true
        } catch (_: Throwable) {
            cancelPendingFileChooser()
            false
        }
    }

    override fun onStatusToast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    // --- ControlPanelBottomSheet.Listener ---

    override fun onRequestRefresh() {
        app.webViewHolder.reloadCurrent(bypassHtmlCache = true)
    }

    override fun onRequestScanNew() {
        launchQrScanner()
    }

    override fun onRequestPasteNew() {
        pasteAndPairFromClipboard()
    }

    override fun onSelectProfile(profile: DeviceProfile) {
        val activated = app.profileRepository.activateProfile(profile.id) ?: return
        enterWebMode(activated, forceReload = true)
    }

    override fun onDeleteProfile(profile: DeviceProfile) {
        val wasActive = app.profileRepository.getActiveProfile()?.id == profile.id
        app.profileRepository.deleteProfile(profile.id)
        if (wasActive) {
            val next = app.profileRepository.getActiveProfile()
            if (next != null) {
                enterWebMode(next, forceReload = true)
            } else {
                app.webViewHolder.resetSession()
                app.syncKeepAliveForActiveSession()
                enterOnboardingMode()
            }
        }
    }

    override fun onRequestBackToOnboarding() {
        app.profileRepository.clearActiveSelection()
        app.webViewHolder.resetSession()
        app.syncKeepAliveForActiveSession()
        enterOnboardingMode()
    }

    override fun onShellSettingsChanged() {
        updateEdgeHandleVisibility()
    }

    companion object {
        const val ACTION_OPEN_CONTROL_PANEL = "com.vimalinx.zcremoteshell.ACTION_OPEN_CONTROL_PANEL"
        const val ACTION_SCAN_QR = "com.vimalinx.zcremoteshell.ACTION_SCAN_QR"
        const val EXTRA_DEBUG_PAIR_URL = "debug_pair_url"
    }
}
