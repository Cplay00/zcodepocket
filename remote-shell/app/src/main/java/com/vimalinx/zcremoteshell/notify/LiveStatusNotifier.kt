package com.vimalinx.zcremoteshell.notify

import android.app.Activity
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.provider.Settings
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationCompat
import com.vimalinx.zcremoteshell.R
import com.vimalinx.zcremoteshell.RemoteShellApp
import com.vimalinx.zcremoteshell.service.KeepAliveService
import com.vimalinx.zcremoteshell.storage.ShellPrefs
import com.vimalinx.zcremoteshell.ui.MainActivity
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/**
 * Hardened real-time Live Status Notification Engine:
 * - Single-threaded serialized state machine on HandlerThread ("zcode-live-status").
 * - Updates KeepAliveService foreground notification directly from worker thread via NotificationManager
 *   (zero background startService TOCTOU races, zero main-thread SystemUI Binder IPC).
 * - 600ms burst coalesce throttle + structural deduplication + 10m/15s auto-timeout + 4m renewal.
 * - Automatic 3-tier delivery: Android 16+ Promoted Live Updates, Xiaomi HyperOS Focus Notification,
 *   and universal native progress/chronometer notification fallback.
 */
class LiveStatusNotifier(
    private val app: RemoteShellApp,
    private val prefs: ShellPrefs,
) {
    private val workerThread = HandlerThread("zcode-live-status").apply { start() }
    private val worker = Handler(workerThread.looper)

    @Volatile
    private var latestSnapshot: LiveStatusSnapshot? = null

    // Accessed strictly on worker thread
    private var lastPostedSnapshot: LiveStatusSnapshot? = null
    private var lastPostedLiveEnabled: Boolean? = null
    private var lastPostedToFgs: Boolean = false
    private var lastPostElapsedMs: Long = 0L
    private var runningStartWallMs: Long? = null
    private var lastStateForAlert: AgentLiveState? = null
    private var lastAlertFingerprint: String? = null
    private var previewGeneration: Long = 0L

    private val flushRunnable = Runnable { performFlush() }
    private val periodicRefreshRunnable = Runnable {
        val current = latestSnapshot ?: return@Runnable
        if (!current.state.isEnding && current.state != AgentLiveState.IDLE) {
            lastPostedSnapshot = null
            performFlush()
        }
    }

    init {
        // Warm cached SystemUI Focus check off the main thread once at startup
        worker.post {
            XiaomiFocusProtocol.canShowFocus(app)
        }
    }

    fun getLatestSnapshot(): LiveStatusSnapshot? = latestSnapshot

    fun updateFromWeb(
        state: AgentLiveState,
        deviceLabel: String,
        taskTitle: String,
        detailText: String,
        runningCount: Int,
        pendingCount: Int,
    ) {
        worker.post {
            // Cancel any pending preview revert when a real web update arrives
            previewGeneration++
            applyStateOnWorker(
                state = state,
                deviceLabel = deviceLabel,
                taskTitle = taskTitle,
                detailText = detailText,
                runningCount = runningCount,
                pendingCount = pendingCount,
                allowBackgroundAlert = true,
            )
        }
    }

    /**
     * Process-scoped 8-second live notification preview that survives bottom-sheet dismissal
     * and yields immediately if a real web status arrives.
     */
    fun triggerPreview(deviceLabel: String) {
        worker.post {
            val gen = ++previewGeneration
            val previous = latestSnapshot
            applyStateOnWorker(
                state = AgentLiveState.RUNNING,
                deviceLabel = deviceLabel,
                taskTitle = "正在执行实时任务",
                detailText = "",
                runningCount = 1,
                pendingCount = 0,
                allowBackgroundAlert = false,
            )
            worker.postDelayed(
                {
                    if (previewGeneration != gen) return@postDelayed
                    val restoreState = previous?.state ?: AgentLiveState.IDLE
                    applyStateOnWorker(
                        state = restoreState,
                        deviceLabel = previous?.deviceLabel ?: deviceLabel,
                        taskTitle = previous?.taskTitle.orEmpty(),
                        detailText = previous?.detailText.orEmpty(),
                        runningCount = previous?.runningCount ?: 0,
                        pendingCount = previous?.pendingCount ?: 0,
                        allowBackgroundAlert = false,
                    )
                },
                PREVIEW_DURATION_MS,
            )
        }
    }

    fun refreshNow() {
        worker.post {
            lastPostedSnapshot = null
            performFlush()
        }
    }

    fun clearAll() {
        worker.post {
            previewGeneration++
            latestSnapshot = null
            runningStartWallMs = null
            lastStateForAlert = null
            lastAlertFingerprint = null
            lastPostedSnapshot = null
            lastPostedLiveEnabled = null
            worker.removeCallbacks(flushRunnable)
            worker.removeCallbacks(periodicRefreshRunnable)
            notificationManager()?.cancel(LIVE_NOTIFICATION_ID)
        }
    }

    /**
     * Builds the unified real-time notification.
     * Set [allowBlockingFocusCheck] to false when called from main-thread FGS initial start.
     */
    fun buildUnifiedNotification(
        snapshot: LiveStatusSnapshot,
        includeStopKeepAliveAction: Boolean,
        keepAliveSubtitleSuffix: String? = null,
        liveFeaturesEnabled: Boolean = prefs.liveStatusNotificationEnabled,
        allowBlockingFocusCheck: Boolean = true,
    ): Notification {
        val openPending = buildActivityPendingIntent(1101, action = null)
        val panelPending = buildActivityPendingIntent(1102, action = MainActivity.ACTION_OPEN_CONTROL_PANEL)

        // When user disables live status notifications while Keep-Alive FGS is running,
        // emit a clean minimal keep-alive notification with no Focus/LiveUpdate extras.
        if (!liveFeaturesEnabled && includeStopKeepAliveAction) {
            return buildMinimalKeepAliveNotification(
                deviceLabel = snapshot.deviceLabel,
                subtitle = keepAliveSubtitleSuffix ?: "已连接",
                openPending = openPending,
                panelPending = panelPending,
            )
        }

        val accentColor = Color.parseColor(
            when {
                snapshot.state == AgentLiveState.WAITING_APPROVAL -> "#D97706"
                snapshot.state == AgentLiveState.ERROR -> "#DC2626"
                snapshot.state == AgentLiveState.COMPLETED -> "#16A34A"
                else -> "#2563EB"
            },
        )

        val effectiveDetail = if (!keepAliveSubtitleSuffix.isNullOrBlank() && snapshot.state == AgentLiveState.IDLE) {
            keepAliveSubtitleSuffix
        } else {
            snapshot.sanitizedDetail
        }

        val displaySnapshot = snapshot.copy(detailText = effectiveDetail)

        val isActionableLive = displaySnapshot.state != AgentLiveState.IDLE &&
            displaySnapshot.state != AgentLiveState.DISCONNECTED
        val nativePromotedAllowed = Build.VERSION.SDK_INT >= 36 &&
            notificationManager()?.let { Api36LiveHelper.canPostPromoted(it) } == true

        val builder = Notification.Builder(app, RemoteShellApp.CHANNEL_LIVE_STATUS)
            .setSmallIcon(R.drawable.ic_notif_zcode)
            .setColor(accentColor)
            .setContentTitle(displaySnapshot.sanitizedTitle)
            .setContentText(displaySnapshot.sanitizedDetail)
            .setOngoing(!displaySnapshot.state.isEnding || includeStopKeepAliveAction)
            .setOnlyAlertOnce(!displaySnapshot.state.isUrgent)
            .setCategory(
                if (displaySnapshot.state.isBusy) Notification.CATEGORY_PROGRESS else Notification.CATEGORY_STATUS,
            )
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setPublicVersion(buildPublicVersion(displaySnapshot, accentColor, isActionableLive))
            .setContentIntent(openPending)

        if (isActionableLive) {
            // On Android 16+ (SDK >= 36), ProgressStyle + chronometer + concise contentText already form
            // a clean two-line header; setting subText creates an extra redundant middle row on HyperOS 4.
            if (Build.VERSION.SDK_INT < 36) {
                builder.setSubText(displaySnapshot.islandWord)
            }
            builder.addExtras(Bundle().apply { putBoolean(EXTRA_REQUEST_PROMOTED_ONGOING, true) })
        }

        if (!includeStopKeepAliveAction) {
            builder.setTimeoutAfter(
                if (displaySnapshot.state.isEnding) ENDING_TIMEOUT_MS else ACTIVE_TIMEOUT_MS,
            )
        }

        val since = displaySnapshot.sinceMs
        if (since != null && !displaySnapshot.state.isEnding) {
            builder.setWhen(since).setShowWhen(true).setUsesChronometer(true)
        } else {
            builder.setShowWhen(false)
        }

        if (isActionableLive) {
            // 1. Xiaomi HyperOS Focus / Super Island (Didi-style baseInfo + divider + hintInfo CTA)
            XiaomiFocusProtocol.applyFocusExtras(
                context = app,
                builder = builder,
                snapshot = displaySnapshot,
                primaryActionIntent = openPending,
                forceAttachOnHyperOs = prefs.forceHyperOsFocusExtras && !nativePromotedAllowed,
                allowBlockingCheck = allowBlockingFocusCheck,
            )
            // 2. Meizu Flyme live capsule extras (no-op on non-Flyme ROMs)
            OemLiveAdapter.applyFlymeExtrasIfApplicable(builder, displaySnapshot, accentColor)
        }

        // 3. Universal Android 16+ Live Updates (HyperOS 3.1/4, ColorOS 16 Fluid Cloud, OriginOS 6, One UI 8, Pixel)
        if (Build.VERSION.SDK_INT >= 36) {
            Api36LiveHelper.applyLiveStyle(builder, displaySnapshot, accentColor, includeChip = isActionableLive)
        } else if (displaySnapshot.state.isBusy) {
            builder.setProgress(0, 0, true)
        }

        // Keep bottom action bar to 2 clean, balanced pill buttons (no 3-button visual crowding)
        if (isActionableLive) {
            builder.addAction(
                Notification.Action.Builder(null, displaySnapshot.primaryActionLabel, openPending).build(),
            )
            builder.addAction(
                Notification.Action.Builder(null, app.getString(R.string.shortcut_panel_short), panelPending).build(),
            )
        } else {
            builder.addAction(
                Notification.Action.Builder(null, app.getString(R.string.shortcut_panel_short), panelPending).build(),
            )
            if (includeStopKeepAliveAction) {
                builder.addAction(buildStopKeepAliveAction())
            } else {
                builder.addAction(
                    Notification.Action.Builder(null, app.getString(R.string.notif_action_return), openPending).build(),
                )
            }
        }

        return builder.build()
    }

    suspend fun inspectCapabilities(): LiveCapabilityInfo = suspendCancellableCoroutine { cont ->
        worker.post {
            val nm = notificationManager()
            val info = LiveCapabilityInfo(
                isXiaomiDevice = XiaomiFocusProtocol.isXiaomiFamily(),
                hyperOsProtocol = XiaomiFocusProtocol.protocolVersion(app),
                hyperOsCanShowFocus = XiaomiFocusProtocol.canShowFocus(app),
                android16LiveSupported = Build.VERSION.SDK_INT >= 36,
                android16LiveAllowed = if (Build.VERSION.SDK_INT >= 36 && nm != null) {
                    Api36LiveHelper.canPostPromoted(nm)
                } else {
                    false
                },
                notificationsEnabled = nm?.areNotificationsEnabled() == true,
                romFamily = OemLiveAdapter.detectRomFamily(),
            )
            if (cont.isActive) cont.resume(info)
        }
    }

    fun openLiveNotificationSettings(context: Context) {
        val intents = buildList {
            if (Build.VERSION.SDK_INT >= 36) {
                add(
                    Intent("android.settings.APP_NOTIFICATION_PROMOTION_SETTINGS").apply {
                        putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                    },
                )
            }
            add(
                Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS).apply {
                    putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                    putExtra(Settings.EXTRA_CHANNEL_ID, RemoteShellApp.CHANNEL_LIVE_STATUS)
                },
            )
            add(
                Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                    putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                },
            )
            add(
                Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:${context.packageName}"),
                ),
            )
        }
        for (intent in intents) {
            try {
                if (context !is Activity) {
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(intent)
                return
            } catch (_: Throwable) {
                // Try next fallback
            }
        }
    }

    fun postBackgroundAlert(title: String, body: String, tag: String?) {
        worker.post {
            postBackgroundAlertOnWorker(title, body, tag)
        }
    }

    private fun applyStateOnWorker(
        state: AgentLiveState,
        deviceLabel: String,
        taskTitle: String,
        detailText: String,
        runningCount: Int,
        pendingCount: Int,
        allowBackgroundAlert: Boolean,
    ) {
        val nowWall = System.currentTimeMillis()
        val prevState = lastStateForAlert
        val sinceMs = when {
            state == AgentLiveState.RUNNING -> {
                if (runningStartWallMs == null) runningStartWallMs = nowWall
                runningStartWallMs
            }
            state == AgentLiveState.WAITING_APPROVAL -> runningStartWallMs
            else -> {
                runningStartWallMs = null
                null
            }
        }

        val snapshot = LiveStatusSnapshot(
            state = state,
            deviceLabel = deviceLabel.ifBlank { "ZCode Desktop" },
            taskTitle = taskTitle,
            detailText = detailText,
            runningCount = runningCount.coerceAtLeast(0),
            pendingCount = pendingCount.coerceAtLeast(0),
            sinceMs = sinceMs,
        )
        latestSnapshot = snapshot
        lastStateForAlert = state

        if (allowBackgroundAlert) {
            maybePostBackgroundTransitionAlertOnWorker(prevState, snapshot)
        }
        scheduleFlushOnWorker(immediate = state.isUrgent || state.isEnding)
    }

    private fun scheduleFlushOnWorker(immediate: Boolean) {
        worker.removeCallbacks(flushRunnable)
        val elapsed = SystemClock.elapsedRealtime() - lastPostElapsedMs
        val delay = if (immediate || elapsed >= MIN_GAP_MS) 0L else (MIN_GAP_MS - elapsed)
        worker.postDelayed(flushRunnable, delay)
    }

    private fun performFlush() {
        val nm = notificationManager() ?: return
        val host = KeepAliveService.hostState
        val liveEnabled = prefs.liveStatusNotificationEnabled
        val snapshot = latestSnapshot

        if (host.active) {
            // Ensure standalone notification is always cancelled first (no duplicate cards ever!)
            nm.cancel(LIVE_NOTIFICATION_ID)
            val effectiveSnapshot = snapshot ?: LiveStatusSnapshot(
                state = AgentLiveState.IDLE,
                deviceLabel = host.deviceLabel,
                taskTitle = "",
                detailText = "",
            )
            if (lastPostedToFgs &&
                effectiveSnapshot == lastPostedSnapshot &&
                liveEnabled == lastPostedLiveEnabled
            ) {
                return
            }
            if (!nm.areNotificationsEnabled()) return
            val notification = buildUnifiedNotification(
                snapshot = effectiveSnapshot,
                includeStopKeepAliveAction = true,
                keepAliveSubtitleSuffix = host.idleSubtitle(),
                liveFeaturesEnabled = liveEnabled,
                allowBlockingFocusCheck = true,
            )
            nm.notify(KeepAliveService.NOTIFICATION_ID, notification)
            lastPostedSnapshot = effectiveSnapshot
            lastPostedLiveEnabled = liveEnabled
            lastPostedToFgs = true
            lastPostElapsedMs = SystemClock.elapsedRealtime()
            schedulePeriodicRefreshIfNeeded(effectiveSnapshot)
            return
        }

        // Standalone live status mode (Power Saver mode / FGS not active)
        if (snapshot == null || !liveEnabled || snapshot.state == AgentLiveState.IDLE) {
            nm.cancel(LIVE_NOTIFICATION_ID)
            lastPostedSnapshot = null
            lastPostedLiveEnabled = liveEnabled
            lastPostedToFgs = false
            worker.removeCallbacks(periodicRefreshRunnable)
            return
        }

        if (!lastPostedToFgs && snapshot == lastPostedSnapshot && liveEnabled == lastPostedLiveEnabled) {
            return
        }
        if (!nm.areNotificationsEnabled()) return

        val notification = buildUnifiedNotification(
            snapshot = snapshot,
            includeStopKeepAliveAction = false,
            liveFeaturesEnabled = true,
            allowBlockingFocusCheck = true,
        )
        nm.notify(LIVE_NOTIFICATION_ID, notification)
        lastPostedSnapshot = snapshot
        lastPostedLiveEnabled = liveEnabled
        lastPostedToFgs = false
        lastPostElapsedMs = SystemClock.elapsedRealtime()
        schedulePeriodicRefreshIfNeeded(snapshot)
    }

    private fun schedulePeriodicRefreshIfNeeded(snapshot: LiveStatusSnapshot) {
        worker.removeCallbacks(periodicRefreshRunnable)
        if (!snapshot.state.isEnding && snapshot.state != AgentLiveState.IDLE) {
            worker.postDelayed(periodicRefreshRunnable, REFRESH_INTERVAL_MS)
        }
    }

    private fun maybePostBackgroundTransitionAlertOnWorker(
        prevState: AgentLiveState?,
        next: LiveStatusSnapshot,
    ) {
        if (!prefs.notifyBridgeEnabled) return
        if (app.isAppInForeground) return

        val shouldAlert = when (next.state) {
            AgentLiveState.WAITING_APPROVAL -> prevState != AgentLiveState.WAITING_APPROVAL
            AgentLiveState.COMPLETED -> prevState == AgentLiveState.RUNNING || prevState == AgentLiveState.WAITING_APPROVAL
            AgentLiveState.ERROR -> prevState == AgentLiveState.RUNNING || prevState == AgentLiveState.WAITING_APPROVAL
            else -> false
        }
        if (!shouldAlert) return

        val fp = "${next.state.wire}|${next.sanitizedTitle}|${next.sanitizedDetail}"
        if (fp == lastAlertFingerprint) return
        lastAlertFingerprint = fp

        postBackgroundAlertOnWorker(
            title = next.sanitizedTitle,
            body = next.sanitizedDetail,
            tag = "zcode_state_${next.state.wire}",
        )
    }

    private fun postBackgroundAlertOnWorker(title: String, body: String, tag: String?) {
        val nm = notificationManager() ?: return
        if (!nm.areNotificationsEnabled()) return
        val openPending = buildActivityPendingIntent(2101, action = null)
        val publicNotif = NotificationCompat.Builder(app, RemoteShellApp.CHANNEL_REMOTE_EVENTS)
            .setSmallIcon(R.drawable.ic_notif_zcode)
            .setContentTitle(app.getString(R.string.app_name))
            .setContentText("任务状态更新")
            .build()

        val notification = NotificationCompat.Builder(app, RemoteShellApp.CHANNEL_REMOTE_EVENTS)
            .setSmallIcon(R.drawable.ic_notif_zcode)
            .setContentTitle(title.ifBlank { app.getString(R.string.app_name) }.take(80))
            .setContentText(body.ifBlank { "查看详情" }.take(160))
            .setStyle(
                NotificationCompat.BigTextStyle()
                    .bigText(body.ifBlank { "查看详情" }.take(300)),
            )
            .setContentIntent(openPending)
            .setAutoCancel(true)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(publicNotif)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .build()
        val id = (tag?.hashCode() ?: System.currentTimeMillis().toInt()) and 0x7FFFFFFF
        nm.notify(5000 + (id % 500), notification)
    }

    private fun buildMinimalKeepAliveNotification(
        deviceLabel: String,
        subtitle: String,
        openPending: PendingIntent,
        panelPending: PendingIntent,
    ): Notification {
        val publicNotif = Notification.Builder(app, RemoteShellApp.CHANNEL_LIVE_STATUS)
            .setSmallIcon(R.drawable.ic_notif_zcode)
            .setContentTitle(app.getString(R.string.app_name))
            .setContentText("已连接")
            .setOngoing(true)
            .build()
        return Notification.Builder(app, RemoteShellApp.CHANNEL_LIVE_STATUS)
            .setSmallIcon(R.drawable.ic_notif_zcode)
            .setContentTitle(deviceLabel)
            .setContentText(subtitle)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setPublicVersion(publicNotif)
            .setContentIntent(openPending)
            .addAction(
                Notification.Action.Builder(null, app.getString(R.string.notif_action_return), openPending).build(),
            )
            .addAction(
                Notification.Action.Builder(null, app.getString(R.string.shortcut_panel_short), panelPending).build(),
            )
            .addAction(buildStopKeepAliveAction())
            .build()
    }

    private fun buildStopKeepAliveAction(): Notification.Action {
        val stopIntent = Intent(app, KeepAliveService::class.java).apply {
            action = KeepAliveService.ACTION_STOP
        }
        val stopPending = PendingIntent.getService(
            app,
            1103,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Action.Builder(null, app.getString(R.string.notif_action_stop), stopPending).build()
    }

    private fun buildPublicVersion(
        snapshot: LiveStatusSnapshot,
        accentColor: Int,
        includePromotedChip: Boolean,
    ): Notification {
        val builder = Notification.Builder(app, RemoteShellApp.CHANNEL_LIVE_STATUS)
            .setSmallIcon(R.drawable.ic_notif_zcode)
            .setColor(accentColor)
            .setContentTitle(app.getString(R.string.app_name))
            .setContentText(snapshot.publicLockscreenText)
            .setOngoing(!snapshot.state.isEnding)
        if (Build.VERSION.SDK_INT >= 36 && includePromotedChip) {
            snapshot.promotedChipText?.let { Api36LiveHelper.setShortChip(builder, it) }
        }
        return builder.build()
    }

    private fun buildActivityPendingIntent(requestCode: Int, action: String?): PendingIntent {
        val intent = Intent(app, MainActivity::class.java).apply {
            if (action != null) this.action = action
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        return PendingIntent.getActivity(
            app,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun notificationManager(): NotificationManager? =
        app.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager

    @RequiresApi(36)
    private object Api36LiveHelper {
        fun applyLiveStyle(
            builder: Notification.Builder,
            snapshot: LiveStatusSnapshot,
            accentColor: Int,
            includeChip: Boolean,
        ) {
            if (includeChip) {
                try {
                    val segment = Notification.ProgressStyle.Segment(100).setColor(accentColor)
                    val style = Notification.ProgressStyle().setProgressSegments(listOf(segment))
                    when {
                        snapshot.state.isBusy -> style.setProgressIndeterminate(true)
                        snapshot.state == AgentLiveState.WAITING_APPROVAL -> style.setProgress(65)
                        snapshot.state == AgentLiveState.COMPLETED || snapshot.state == AgentLiveState.ERROR ->
                            style.setProgress(100)
                        else -> style.setProgress(35)
                    }
                    builder.setStyle(style)
                } catch (_: Throwable) {
                    if (snapshot.state.isBusy) builder.setProgress(0, 0, true)
                }
                snapshot.promotedChipText?.let { setShortChip(builder, it) }
            }
        }

        fun setShortChip(builder: Notification.Builder, chip: String) {
            runCatching { builder.setShortCriticalText(chip) }
        }

        fun canPostPromoted(nm: NotificationManager): Boolean =
            runCatching { nm.canPostPromotedNotifications() }.getOrDefault(false)
    }

    companion object {
        const val LIVE_NOTIFICATION_ID = 4102
        private const val EXTRA_REQUEST_PROMOTED_ONGOING = "android.requestPromotedOngoing"
        private const val MIN_GAP_MS = 600L
        private const val ACTIVE_TIMEOUT_MS = 10L * 60L * 1000L
        private const val ENDING_TIMEOUT_MS = 15L * 1000L
        private const val REFRESH_INTERVAL_MS = 4L * 60L * 1000L
        private const val PREVIEW_DURATION_MS = 8L * 1000L
    }
}
