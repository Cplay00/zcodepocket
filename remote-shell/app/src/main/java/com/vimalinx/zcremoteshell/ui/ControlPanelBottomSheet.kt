package com.vimalinx.zcremoteshell.ui

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.text.format.Formatter
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.Toast
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.vimalinx.zcremoteshell.R
import com.vimalinx.zcremoteshell.RemoteShellApp
import com.vimalinx.zcremoteshell.databinding.BottomSheetControlPanelBinding
import com.vimalinx.zcremoteshell.databinding.ItemDeviceProfileBinding
import com.vimalinx.zcremoteshell.model.DeviceProfile
import com.vimalinx.zcremoteshell.model.KeepAliveMode
import com.vimalinx.zcremoteshell.model.RevalidateOutcome
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class ControlPanelBottomSheet : BottomSheetDialogFragment() {
    interface Listener {
        fun onRequestRefresh()
        fun onRequestScanNew()
        fun onRequestPasteNew()
        fun onSelectProfile(profile: DeviceProfile)
        fun onDeleteProfile(profile: DeviceProfile)
        fun onRequestBackToOnboarding()
        fun onShellSettingsChanged()
    }

    private var _binding: BottomSheetControlPanelBinding? = null
    private val binding get() = _binding!!

    private val app: RemoteShellApp
        get() = requireActivity().application as RemoteShellApp

    private val listener: Listener?
        get() = activity as? Listener

    private var updatingControls = false

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        _binding = BottomSheetControlPanelBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onStart() {
        super.onStart()
        val sheetDialog = dialog as? BottomSheetDialog ?: return
        sheetDialog.behavior.skipCollapsed = true
        val bottomSheet = sheetDialog.findViewById<FrameLayout>(com.google.android.material.R.id.design_bottom_sheet)
        bottomSheet?.post {
            if (_binding != null && sheetDialog.isShowing) {
                sheetDialog.behavior.state = BottomSheetBehavior.STATE_EXPANDED
            }
        }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val baseBottomPad = binding.root.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { v, insets ->
            val nav = insets.getInsets(WindowInsetsCompat.Type.navigationBars())
            v.setPadding(v.paddingLeft, v.paddingTop, v.paddingRight, baseBottomPad + nav.bottom)
            insets
        }
        bindState()
        bindActions()
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }

    private fun bindState() {
        updatingControls = true
        val active = app.profileRepository.getActiveProfile()
        binding.tvActiveDeviceMeta.text = if (active != null) {
            val ver = active.appVersion?.let { " · v$it" }.orEmpty()
            "${active.label} · ${active.redactedSid()}$ver"
        } else {
            "未连接设备"
        }

        renderCacheTelemetryAsync()
        renderLiveCapabilitiesAsync()

        val modeButtonId = when (app.prefs.keepAliveMode) {
            KeepAliveMode.POWER_SAVER -> R.id.btnKeepPowerSaver
            KeepAliveMode.SMART_15M -> R.id.btnKeepSmart
            KeepAliveMode.LONG_RUNNING -> R.id.btnKeepLong
        }
        binding.toggleKeepAlive.check(modeButtonId)

        val debounceButtonId = when (app.prefs.visibilityDebounceSeconds) {
            0 -> R.id.btnDebounceOff
            in 1..30 -> R.id.btnDebounce20
            else -> R.id.btnDebounce45
        }
        binding.toggleDebounce.check(debounceButtonId)

        binding.switchLiveStatus.isChecked = app.prefs.liveStatusNotificationEnabled
        binding.switchForceFocus.isChecked = app.prefs.forceHyperOsFocusExtras
        binding.switchSwrHtml.isChecked = app.prefs.swrHtmlEnabled
        binding.switchNotifyBridge.isChecked = app.prefs.notifyBridgeEnabled
        binding.switchEdgeHandle.isChecked = app.prefs.showEdgeHandle

        renderSavedDevices(active?.id)
        updatingControls = false
    }

    private fun bindActions() {
        binding.btnPanelRefresh.setOnClickListener {
            listener?.onRequestRefresh()
            dismiss()
        }
        binding.btnPanelScanNew.setOnClickListener {
            dismiss()
            listener?.onRequestScanNew()
        }
        binding.btnPanelPasteNew.setOnClickListener {
            dismiss()
            listener?.onRequestPasteNew()
        }

        binding.btnCheckUpdate.setOnClickListener {
            binding.btnCheckUpdate.isEnabled = false
            binding.btnCheckUpdate.text = "检查中…"
            viewLifecycleOwner.lifecycleScope.launch {
                val outcome = app.assetCache.revalidateNow()
                if (_binding == null) return@launch
                binding.btnCheckUpdate.isEnabled = true
                binding.btnCheckUpdate.text = getString(R.string.panel_check_update)
                renderCacheTelemetryAsync()
                when (outcome) {
                    RevalidateOutcome.UpToDate ->
                        Toast.makeText(requireContext(), R.string.msg_up_to_date, Toast.LENGTH_SHORT).show()
                    is RevalidateOutcome.UpdateStaged ->
                        Toast.makeText(
                            requireContext(),
                            "发现新版本，已预热 ${outcome.prefetchedAssets} 个静态资源",
                            Toast.LENGTH_LONG,
                        ).show()
                    is RevalidateOutcome.Failed ->
                        Toast.makeText(requireContext(), "检查更新失败：${outcome.reason}", Toast.LENGTH_SHORT).show()
                }
            }
        }

        binding.btnClearCache.setOnClickListener {
            binding.btnClearCache.isEnabled = false
            viewLifecycleOwner.lifecycleScope.launch {
                app.assetCache.clearAllAsync()
                app.webViewHolder.clearWebViewDiskCache()
                if (_binding == null) return@launch
                binding.btnClearCache.isEnabled = true
                renderCacheTelemetryAsync()
                Toast.makeText(requireContext(), R.string.msg_cache_cleared, Toast.LENGTH_SHORT).show()
            }
        }

        binding.toggleKeepAlive.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked || updatingControls) return@addOnButtonCheckedListener
            val mode = when (checkedId) {
                R.id.btnKeepPowerSaver -> KeepAliveMode.POWER_SAVER
                R.id.btnKeepLong -> KeepAliveMode.LONG_RUNNING
                else -> KeepAliveMode.SMART_15M
            }
            app.prefs.keepAliveMode = mode
            app.syncKeepAliveForActiveSession(forceForegroundAssumption = true)
            listener?.onShellSettingsChanged()
        }

        binding.toggleDebounce.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked || updatingControls) return@addOnButtonCheckedListener
            val sec = when (checkedId) {
                R.id.btnDebounceOff -> 0
                R.id.btnDebounce45 -> 45
                else -> 20
            }
            app.prefs.visibilityDebounceSeconds = sec
            app.webViewHolder.pushRuntimeSettings()
            listener?.onShellSettingsChanged()
        }

        binding.btnBatterySettings.setOnClickListener {
            openBatteryOptimizationSettings()
        }

        binding.switchLiveStatus.setOnCheckedChangeListener { _, isChecked ->
            if (updatingControls) return@setOnCheckedChangeListener
            app.prefs.liveStatusNotificationEnabled = isChecked
            app.liveStatusNotifier.refreshNow()
            renderLiveCapabilitiesAsync()
            listener?.onShellSettingsChanged()
        }

        binding.switchForceFocus.setOnCheckedChangeListener { _, isChecked ->
            if (updatingControls) return@setOnCheckedChangeListener
            app.prefs.forceHyperOsFocusExtras = isChecked
            app.liveStatusNotifier.refreshNow()
            renderLiveCapabilitiesAsync()
            listener?.onShellSettingsChanged()
        }

        binding.btnTestLiveNotif.setOnClickListener {
            val label = app.profileRepository.getActiveProfile()?.label ?: "ZCode Desktop"
            // Process-scoped 8s auto-revert timer survives dismissing this sheet cleanly
            app.liveStatusNotifier.triggerPreview(label)
            Toast.makeText(requireContext(), "已推送实时状态预览（8 秒后自动恢复）", Toast.LENGTH_SHORT).show()
        }

        binding.btnLiveNotifSettings.setOnClickListener {
            app.liveStatusNotifier.openLiveNotificationSettings(requireContext())
        }

        binding.switchSwrHtml.setOnCheckedChangeListener { _, isChecked ->
            if (updatingControls) return@setOnCheckedChangeListener
            app.prefs.swrHtmlEnabled = isChecked
            listener?.onShellSettingsChanged()
        }

        binding.switchNotifyBridge.setOnCheckedChangeListener { _, isChecked ->
            if (updatingControls) return@setOnCheckedChangeListener
            app.prefs.notifyBridgeEnabled = isChecked
            app.webViewHolder.pushRuntimeSettings()
            listener?.onShellSettingsChanged()
        }

        binding.switchEdgeHandle.setOnCheckedChangeListener { _, isChecked ->
            if (updatingControls) return@setOnCheckedChangeListener
            app.prefs.showEdgeHandle = isChecked
            if (!isChecked) {
                Toast.makeText(requireContext(), R.string.msg_edge_handle_hidden, Toast.LENGTH_LONG).show()
            }
            listener?.onShellSettingsChanged()
        }

        binding.btnBackToOnboarding.setOnClickListener {
            dismiss()
            listener?.onRequestBackToOnboarding()
        }
    }

    private fun renderLiveCapabilitiesAsync() {
        viewLifecycleOwner.lifecycleScope.launch {
            val currentState = app.liveStatusNotifier.getLatestSnapshot()?.state?.defaultChip ?: "未连接"
            val info = app.liveStatusNotifier.inspectCapabilities()
            if (_binding == null) return@launch
            binding.tvLiveStatusCapability.text = buildString {
                appendLine("当前观测状态：$currentState")
                append(info.summaryText(app.prefs.forceHyperOsFocusExtras))
            }
        }
    }

    private fun renderCacheTelemetryAsync() {
        viewLifecycleOwner.lifecycleScope.launch {
            val stats = app.assetCache.getStatsAsync()
            if (_binding == null) return@launch
            val diskReadable = Formatter.formatShortFileSize(requireContext(), stats.diskBytes)
            val totalCacheReadable = Formatter.formatShortFileSize(requireContext(), stats.totalAppCacheBytes)
            val total = stats.assetHitCount + stats.assetMissCount
            val hitText = if (total > 0) {
                "${stats.assetHitCount} / $total (${stats.hitRatePercent}%)"
            } else {
                "0（等待页面请求）"
            }
            val htmlFlag = if (stats.hasCachedHtml) "已缓存 (瞬开命中 ${stats.htmlCacheHits} 次)" else "未缓存"
            val compressHint = if (stats.compressedEntryCount > 0) " · GZIP 压缩" else ""
            binding.tvCacheTelemetry.text = buildString {
                appendLine("本次静态资源命中：$hitText")
                appendLine("静态磁盘缓存：${stats.assetEntryCount} 个模块 · $diskReadable$compressHint")
                appendLine("应用总缓存：$totalCacheReadable · 入口 HTML：$htmlFlag")
                append("版本检查：${stats.lastRevalidateStatus}")
            }
        }
    }

    private fun renderSavedDevices(activeId: String?) {
        val list = app.profileRepository.listProfiles()
        val container = binding.panelDevicesList
        container.removeAllViews()
        binding.panelDevicesSection.visibility = if (list.isEmpty()) View.GONE else View.VISIBLE

        val inflater = LayoutInflater.from(requireContext())
        val timeFmt = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())
        for (profile in list) {
            val row = ItemDeviceProfileBinding.inflate(inflater, container, false)
            row.tvDeviceLabel.text = profile.label
            val isActive = profile.id == activeId
            row.tvActiveBadge.visibility = if (isActive) View.VISIBLE else View.GONE
            val usedAt = if (profile.lastUsedAt > 0L) timeFmt.format(Date(profile.lastUsedAt)) else "未知"
            row.tvDeviceSub.text = "${profile.redactedSid()} · 最近使用 $usedAt"
            row.root.setOnClickListener {
                dismiss()
                listener?.onSelectProfile(profile)
            }
            row.btnDeleteDevice.setOnClickListener {
                listener?.onDeleteProfile(profile)
                bindState()
            }
            container.addView(row.root)
        }
    }

    private fun openBatteryOptimizationSettings() {
        val pkgUri = Uri.parse("package:${requireContext().packageName}")
        val intents = listOf(
            Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkgUri),
        )
        for (intent in intents) {
            try {
                startActivity(intent)
                return
            } catch (_: Throwable) {
                // Try next fallback
            }
        }
    }

    companion object {
        const val TAG = "ControlPanelBottomSheet"
    }
}
