package com.vimalinx.zcremoteshell.service

import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import androidx.core.app.ServiceCompat
import com.vimalinx.zcremoteshell.RemoteShellApp
import com.vimalinx.zcremoteshell.model.KeepAliveMode
import com.vimalinx.zcremoteshell.notify.AgentLiveState
import com.vimalinx.zcremoteshell.notify.LiveStatusNotifier
import com.vimalinx.zcremoteshell.notify.LiveStatusSnapshot

/**
 * Unified foreground keep-alive service + real-time notification host.
 *
 * Hardening:
 * - Zero main-thread SystemUI Binder IPC (initial FGS notification uses cached Focus state,
 *   then LiveStatusNotifier refreshes asynchronously on its worker thread).
 * - Exposes immutable @Volatile [hostState] so LiveStatusNotifier updates NOTIFICATION_ID directly
 *   via NotificationManager without background startService TOCTOU races.
 * - Tracks SMART_15M cutoff using SystemClock.elapsedRealtime() so Doze deep sleep cannot stretch
 *   15 minutes into hours.
 */
class KeepAliveService : Service() {
    data class ForegroundHostState(
        val active: Boolean = false,
        val mode: KeepAliveMode = KeepAliveMode.SMART_15M,
        val deviceLabel: String = "ZCode Desktop",
        val isInBackground: Boolean = false,
    ) {
        fun idleSubtitle(): String? = when (mode) {
            KeepAliveMode.SMART_15M -> if (isInBackground) {
                "$deviceLabel · 切回即续，15 分钟闲置后自动休眠"
            } else {
                "$deviceLabel · 智能保活与实时焦点通知已就绪"
            }
            KeepAliveMode.LONG_RUNNING -> "$deviceLabel · 长时挂机保活中"
            KeepAliveMode.POWER_SAVER -> null
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var promotedToForeground = false
    private var backgroundedAtElapsedMs: Long = 0L

    private val autoStopChecker = object : Runnable {
        override fun run() {
            val state = hostState
            if (!state.active || !state.isInBackground || state.mode != KeepAliveMode.SMART_15M) {
                return
            }
            val elapsed = SystemClock.elapsedRealtime() - backgroundedAtElapsedMs
            if (elapsed >= SMART_TIMEOUT_MS) {
                stopCleanly()
            } else {
                val remaining = (SMART_TIMEOUT_MS - elapsed).coerceAtMost(CHECK_INTERVAL_MS)
                mainHandler.postDelayed(this, remaining)
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val shellApp = application as RemoteShellApp
        val action = intent?.action ?: ACTION_START
        val startedViaFgs = intent?.getBooleanExtra(EXTRA_STARTED_VIA_FGS, false) == true

        if (action == ACTION_STOP) {
            if (startedViaFgs && !promotedToForeground) {
                promoteToForegroundInitial(shellApp)
            }
            stopCleanly()
            return START_NOT_STICKY
        }

        val mode = intent?.getStringExtra(EXTRA_MODE)?.let { KeepAliveMode.fromPref(it) }
            ?: shellApp.prefs.keepAliveMode
        val label = intent?.getStringExtra(EXTRA_DEVICE_LABEL)?.takeIf { it.isNotBlank() }
            ?: shellApp.profileRepository.getActiveProfile()?.label
            ?: hostState.deviceLabel

        if (mode == KeepAliveMode.POWER_SAVER) {
            if (startedViaFgs && !promotedToForeground) {
                promoteToForegroundInitial(shellApp)
            }
            stopCleanly()
            return START_NOT_STICKY
        }

        // Always reconcile with authoritative app foreground state to close rapid-background races
        val inBackground = when (action) {
            ACTION_ENTER_BACKGROUND -> true
            ACTION_ENTER_FOREGROUND, ACTION_START -> !shellApp.isAppInForeground
            else -> !shellApp.isAppInForeground
        }

        hostState = ForegroundHostState(
            active = true,
            mode = mode,
            deviceLabel = label,
            isInBackground = inBackground,
        )

        if (!promotedToForeground) {
            promoteToForegroundInitial(shellApp)
        }

        mainHandler.removeCallbacks(autoStopChecker)
        if (inBackground && mode == KeepAliveMode.SMART_15M) {
            if (backgroundedAtElapsedMs == 0L) {
                backgroundedAtElapsedMs = SystemClock.elapsedRealtime()
            }
            mainHandler.postDelayed(autoStopChecker, CHECK_INTERVAL_MS)
        } else {
            backgroundedAtElapsedMs = 0L
        }

        // Cancel any standalone live notification and trigger off-main-thread unified refresh
        (getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager)
            ?.cancel(LiveStatusNotifier.LIVE_NOTIFICATION_ID)
        shellApp.liveStatusNotifier.refreshNow()

        return START_NOT_STICKY
    }

    override fun onDestroy() {
        hostState = ForegroundHostState(active = false)
        promotedToForeground = false
        backgroundedAtElapsedMs = 0L
        mainHandler.removeCallbacks(autoStopChecker)
        super.onDestroy()
    }

    private fun stopCleanly() {
        hostState = ForegroundHostState(active = false)
        backgroundedAtElapsedMs = 0L
        mainHandler.removeCallbacks(autoStopChecker)
        stopSelf()
    }

    private fun promoteToForegroundInitial(shellApp: RemoteShellApp) {
        val state = hostState
        val snapshot = shellApp.liveStatusNotifier.getLatestSnapshot() ?: LiveStatusSnapshot(
            state = AgentLiveState.IDLE,
            deviceLabel = state.deviceLabel,
            taskTitle = "",
            detailText = "",
        )
        // Non-blocking focus check so main thread never performs SystemUI Binder IPC during FGS start
        val notification = shellApp.liveStatusNotifier.buildUnifiedNotification(
            snapshot = snapshot,
            includeStopKeepAliveAction = true,
            keepAliveSubtitleSuffix = state.idleSubtitle(),
            allowBlockingFocusCheck = false,
        )
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                ServiceCompat.startForeground(
                    this,
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            promotedToForeground = true
        } catch (_: Throwable) {
            stopCleanly()
        }
    }

    companion object {
        const val NOTIFICATION_ID = 4101
        private const val SMART_TIMEOUT_MS = 15L * 60L * 1000L
        private const val CHECK_INTERVAL_MS = 60L * 1000L

        @Volatile
        var hostState: ForegroundHostState = ForegroundHostState(active = false)
            private set

        const val ACTION_START = "com.vimalinx.zcremoteshell.KEEP_ALIVE_START"
        const val ACTION_ENTER_BACKGROUND = "com.vimalinx.zcremoteshell.KEEP_ALIVE_BG"
        const val ACTION_ENTER_FOREGROUND = "com.vimalinx.zcremoteshell.KEEP_ALIVE_FG"
        const val ACTION_STOP = "com.vimalinx.zcremoteshell.KEEP_ALIVE_STOP"

        private const val EXTRA_MODE = "extra_mode"
        private const val EXTRA_DEVICE_LABEL = "extra_device_label"
        private const val EXTRA_STARTED_VIA_FGS = "extra_started_via_fgs"

        fun syncForeground(context: Context, mode: KeepAliveMode, deviceLabel: String) {
            if (mode == KeepAliveMode.POWER_SAVER) {
                stop(context)
                return
            }
            val intent = Intent(context, KeepAliveService::class.java).apply {
                action = ACTION_ENTER_FOREGROUND
                putExtra(EXTRA_MODE, mode.prefValue)
                putExtra(EXTRA_DEVICE_LABEL, deviceLabel)
                putExtra(EXTRA_STARTED_VIA_FGS, Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            }
            safeStartForeground(context, intent)
        }

        fun notifyBackground(context: Context, mode: KeepAliveMode, deviceLabel: String) {
            if (mode == KeepAliveMode.POWER_SAVER || !hostState.active) return
            val intent = Intent(context, KeepAliveService::class.java).apply {
                action = ACTION_ENTER_BACKGROUND
                putExtra(EXTRA_MODE, mode.prefValue)
                putExtra(EXTRA_DEVICE_LABEL, deviceLabel)
            }
            runCatching { context.startService(intent) }
        }

        fun stop(context: Context) {
            hostState = ForegroundHostState(active = false)
            runCatching { context.stopService(Intent(context, KeepAliveService::class.java)) }
        }

        private fun safeStartForeground(context: Context, intent: Intent) {
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            } catch (_: Throwable) {
                hostState = ForegroundHostState(active = false)
            }
        }
    }
}
