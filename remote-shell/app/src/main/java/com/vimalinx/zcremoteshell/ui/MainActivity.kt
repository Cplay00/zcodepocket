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
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.animation.DecelerateInterpolator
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
import java.util.Locale
import kotlin.math.hypot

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

        binding.tvShellVersionInfo.text = "v${BuildConfig.VERSION_NAME}"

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
        var downRawX = 0f
        var downRawY = 0f
        var startX = 0f
        var startY = 0f
        var dragging = false

        binding.controlHandleGuideBubble.setOnClickListener {
            dismissHandleGuide(markSeen = true)
        }
        binding.btnDismissHandleGuide.setOnClickListener {
            dismissHandleGuide(markSeen = true)
        }

        binding.rootContainer.addOnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
            if ((right - left) != (oldRight - oldLeft) || (bottom - top) != (oldBottom - oldTop)) {
                applySavedEdgeHandlePosition()
            }
        }
        handle.post { applySavedEdgeHandlePosition() }

        handle.setOnTouchListener { v, event ->
            val bounds = computeHandleDragBounds()
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.animate().cancel()
                    downRawX = event.rawX
                    downRawY = event.rawY
                    startX = v.x
                    startY = v.y
                    dragging = false
                    v.animate().scaleX(1.08f).scaleY(1.08f).alpha(1.0f).setDuration(90L).start()
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    if (!dragging && hypot(dx, dy) > touchSlop) {
                        dragging = true
                        dismissHandleGuide(markSeen = true)
                    }
                    if (dragging) {
                        v.x = (startX + dx).coerceIn(bounds.left, bounds.right)
                        v.y = (startY + dy).coerceIn(bounds.top, bounds.bottom)
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val isTap = !dragging && event.actionMasked == MotionEvent.ACTION_UP
                    if (isTap) {
                        dismissHandleGuide(markSeen = true)
                        v.animate().scaleX(1f).scaleY(1f).alpha(HANDLE_IDLE_ALPHA).setDuration(120L).start()
                        openControlPanel()
                    } else {
                        val centerX = v.x + v.width / 2f
                        val midX = (bounds.left + bounds.right + v.width) / 2f
                        val dockRight = centerX >= midX
                        val snapX = if (dockRight) bounds.right else bounds.left
                        val snapY = v.y.coerceIn(bounds.top, bounds.bottom)
                        val spanY = (bounds.bottom - bounds.top).coerceAtLeast(1f)
                        app.prefs.edgeHandleOnRight = dockRight
                        app.prefs.edgeHandleYFraction = ((snapY - bounds.top) / spanY).coerceIn(0.10f, 0.88f)
                        v.animate()
                            .x(snapX)
                            .y(snapY)
                            .scaleX(1f)
                            .scaleY(1f)
                            .alpha(HANDLE_IDLE_ALPHA)
                            .setDuration(220L)
                            .setInterpolator(DecelerateInterpolator())
                            .withEndAction { updateEdgeHandleGestureExclusion() }
                            .start()
                    }
                    true
                }
                else -> false
            }
        }
    }

    private data class FloatRect(val left: Float, val top: Float, val right: Float, val bottom: Float)

    private fun computeHandleDragBounds(): FloatRect {
        val root = binding.rootContainer
        val handle = binding.edgeHandleContainer
        val density = resources.displayMetrics.density
        val edgeInset = 6f * density
        val topInset = 12f * density
        val bottomInset = 16f * density
        val hw = handle.width.takeIf { it > 0 }?.toFloat() ?: (46f * density)
        val hh = handle.height.takeIf { it > 0 }?.toFloat() ?: (46f * density)

        val minX = root.paddingLeft + edgeInset
        val maxX = (root.width - root.paddingRight - hw - edgeInset).coerceAtLeast(minX)
        val minY = root.paddingTop + topInset
        val maxY = (root.height - root.paddingBottom - hh - bottomInset).coerceAtLeast(minY)
        return FloatRect(minX, minY, maxX, maxY)
    }

    private fun applySavedEdgeHandlePosition() {
        val root = binding.rootContainer
        val handle = binding.edgeHandleContainer
        if (root.width <= 0 || root.height <= 0) return
        val bounds = computeHandleDragBounds()
        val targetX = if (app.prefs.edgeHandleOnRight) bounds.right else bounds.left
        val targetY = (bounds.top + (bounds.bottom - bounds.top) * app.prefs.edgeHandleYFraction)
            .coerceIn(bounds.top, bounds.bottom)
        handle.x = targetX
        handle.y = targetY
        handle.alpha = if (binding.controlHandleGuideBubble.visibility == View.VISIBLE) 1.0f else HANDLE_IDLE_ALPHA
        updateEdgeHandleGestureExclusion()
        if (binding.controlHandleGuideBubble.visibility == View.VISIBLE) {
            positionHandleGuideBubble()
        }
    }

    private fun maybeShowHandleGuide() {
        if (!showingWebMode || !app.prefs.showEdgeHandle || app.prefs.hasSeenHandleGuide || app.webViewHolder.hasActivePopup()) {
            return
        }
        val bubble = binding.controlHandleGuideBubble
        if (bubble.visibility == View.VISIBLE) return
        binding.edgeHandleContainer.postDelayed(
            {
                if (isFinishing || isDestroyed) return@postDelayed
                if (!showingWebMode || !app.prefs.showEdgeHandle || app.prefs.hasSeenHandleGuide || app.webViewHolder.hasActivePopup()) {
                    return@postDelayed
                }
                if (binding.edgeHandleContainer.visibility != View.VISIBLE || binding.rootContainer.width <= 0) {
                    return@postDelayed
                }
                applySavedEdgeHandlePosition()
                binding.edgeHandleContainer.alpha = 1.0f
                val onRight = app.prefs.edgeHandleOnRight
                binding.guideArrowRight.visibility = if (onRight) View.VISIBLE else View.GONE
                binding.guideArrowLeft.visibility = if (onRight) View.GONE else View.VISIBLE
                bubble.alpha = 0f
                bubble.scaleX = 0.94f
                bubble.scaleY = 0.94f
                bubble.visibility = View.VISIBLE
                bubble.post {
                    positionHandleGuideBubble()
                    bubble.animate()
                        .alpha(1f)
                        .scaleX(1f)
                        .scaleY(1f)
                        .setDuration(220L)
                        .setInterpolator(DecelerateInterpolator())
                        .start()
                }
            },
            450L,
        )
    }

    private fun positionHandleGuideBubble() {
        val root = binding.rootContainer
        val handle = binding.edgeHandleContainer
        val bubble = binding.controlHandleGuideBubble
        if (root.width <= 0 || bubble.width <= 0 || handle.width <= 0) return
        val density = resources.displayMetrics.density
        val gap = 6f * density
        val minX = root.paddingLeft + 8f * density
        val maxX = (root.width - root.paddingRight - bubble.width - 8f * density).coerceAtLeast(minX)
        val minY = root.paddingTop + 8f * density
        val maxY = (root.height - root.paddingBottom - bubble.height - 8f * density).coerceAtLeast(minY)

        val desiredX = if (app.prefs.edgeHandleOnRight) {
            handle.x - bubble.width - gap
        } else {
            handle.x + handle.width + gap
        }
        val desiredY = handle.y + (handle.height - bubble.height) / 2f
        bubble.x = desiredX.coerceIn(minX, maxX)
        bubble.y = desiredY.coerceIn(minY, maxY)
    }

    private fun dismissHandleGuide(markSeen: Boolean) {
        if (markSeen && !app.prefs.hasSeenHandleGuide) {
            app.prefs.hasSeenHandleGuide = true
        }
        val bubble = binding.controlHandleGuideBubble
        if (bubble.visibility != View.VISIBLE) return
        bubble.animate().cancel()
        bubble.visibility = View.GONE
        binding.edgeHandleContainer.alpha = HANDLE_IDLE_ALPHA
    }

    private fun updateEdgeHandleGestureExclusion() {
        if (binding.edgeHandleContainer.visibility != View.VISIBLE || binding.edgeHandleContainer.width <= 0) {
            ViewCompat.setSystemGestureExclusionRects(binding.rootContainer, emptyList())
            return
        }
        val handle = binding.edgeHandleContainer
        val pad = (8f * resources.displayMetrics.density).toInt()
        val left = (handle.x.toInt() - pad).coerceAtLeast(0)
        val top = (handle.y.toInt() - pad).coerceAtLeast(0)
        val right = (handle.x + handle.width + pad).toInt().coerceAtMost(binding.rootContainer.width)
        val bottom = (handle.y + handle.height + pad).toInt().coerceAtMost(binding.rootContainer.height)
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
        dismissHandleGuide(markSeen = false)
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
        for (profile in profiles) {
            val row = ItemDeviceProfileBinding.inflate(inflater, container, false)
            row.tvDeviceLabel.text = profile.label
            row.tvDeviceSub.visibility = View.GONE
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
        dismissHandleGuide(markSeen = true)
        if (supportFragmentManager.findFragmentByTag(ControlPanelBottomSheet.TAG) != null) return
        ControlPanelBottomSheet().show(supportFragmentManager, ControlPanelBottomSheet.TAG)
    }

    private fun updateEdgeHandleVisibility() {
        val visible = showingWebMode && app.prefs.showEdgeHandle && !app.webViewHolder.hasActivePopup()
        binding.edgeHandleContainer.visibility = if (visible) View.VISIBLE else View.GONE
        if (!visible) {
            dismissHandleGuide(markSeen = false)
            ViewCompat.setSystemGestureExclusionRects(binding.rootContainer, emptyList())
        } else {
            binding.edgeHandleContainer.post {
                applySavedEdgeHandlePosition()
                maybeShowHandleGuide()
            }
        }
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

        val handleBg = (binding.edgeHandleBar.background?.mutate() as? GradientDrawable)
        if (handleBg != null) {
            val fill = if (isLight) Color.parseColor("#E6FFFFFF") else Color.parseColor("#CC26262A")
            val stroke = if (isLight) Color.parseColor("#24161616") else Color.parseColor("#38FFFFFF")
            handleBg.setColor(fill)
            handleBg.setStroke((1f * resources.displayMetrics.density).toInt().coerceAtLeast(1), stroke)
        }
        val iconTint = if (isLight) Color.parseColor("#161616") else Color.parseColor("#F4F4F5")
        binding.edgeHandleIcon.setColorFilter(iconTint)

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
            val displayTitle = title?.takeIf { it.isNotBlank() && it != url } ?: host.ifBlank { "网页" }
            binding.tvBrowserTitle.text = displayTitle
            binding.tvBrowserHost.text = host
            binding.tvBrowserHost.visibility = if (host.isNotBlank() && host != displayTitle) View.VISIBLE else View.GONE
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
        val displayTitle = title?.takeIf { it.isNotBlank() && it != url } ?: host.ifBlank { "网页" }
        binding.tvPopupTitle.text = displayTitle
        binding.tvPopupHost.text = host
        binding.tvPopupHost.visibility = if (host.isNotBlank() && host != displayTitle) View.VISIBLE else View.GONE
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
        binding.updateBannerText.text = getString(R.string.update_banner_text)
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
        private const val HANDLE_IDLE_ALPHA = 0.78f
        const val ACTION_OPEN_CONTROL_PANEL = "com.vimalinx.zcremoteshell.ACTION_OPEN_CONTROL_PANEL"
        const val ACTION_SCAN_QR = "com.vimalinx.zcremoteshell.ACTION_SCAN_QR"
        const val EXTRA_DEBUG_PAIR_URL = "debug_pair_url"
    }
}
