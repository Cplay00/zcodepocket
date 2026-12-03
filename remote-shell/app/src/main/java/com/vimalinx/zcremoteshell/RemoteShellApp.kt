package com.vimalinx.zcremoteshell

import android.app.Activity
import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Bundle
import androidx.core.content.ContextCompat
import com.vimalinx.zcremoteshell.cache.AssetCacheEngine
import com.vimalinx.zcremoteshell.notify.LiveStatusNotifier
import com.vimalinx.zcremoteshell.security.KeystoreVault
import com.vimalinx.zcremoteshell.service.KeepAliveService
import com.vimalinx.zcremoteshell.storage.ProfileRepository
import com.vimalinx.zcremoteshell.storage.ShellPrefs
import com.vimalinx.zcremoteshell.webview.RemoteWebViewHolder
import java.util.concurrent.atomic.AtomicInteger

class RemoteShellApp : Application() {
    lateinit var prefs: ShellPrefs
        private set
    lateinit var profileRepository: ProfileRepository
        private set
    lateinit var assetCache: AssetCacheEngine
        private set
    lateinit var liveStatusNotifier: LiveStatusNotifier
        private set
    lateinit var webViewHolder: RemoteWebViewHolder
        private set

    private val startedActivities = AtomicInteger(0)
    private var isChangingConfig = false

    @Volatile
    var isAppInForeground: Boolean = false
        private set

    override fun onCreate() {
        super.onCreate()
        createNotificationChannels()

        prefs = ShellPrefs(this)
        val vault = KeystoreVault(this)
        profileRepository = ProfileRepository(vault)
        liveStatusNotifier = LiveStatusNotifier(this, prefs)
        assetCache = AssetCacheEngine(
            context = this,
            isSwrEnabled = { prefs.swrHtmlEnabled },
            onUpdateStaged = { cacheKey, prefetchedCount ->
                webViewHolder.notifyUpstreamUpdateReady(cacheKey, prefetchedCount)
            },
        )
        webViewHolder = RemoteWebViewHolder(this, prefs, assetCache, liveStatusNotifier)
        registerLockStateReceiver()

        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityStarted(activity: Activity) {
                val count = startedActivities.incrementAndGet()
                if (count == 1 && !isChangingConfig) {
                    isAppInForeground = true
                    onEnterForeground()
                }
                isChangingConfig = false
            }

            override fun onActivityStopped(activity: Activity) {
                isChangingConfig = activity.isChangingConfigurations
                val count = startedActivities.decrementAndGet().coerceAtLeast(0)
                if (count == 0) {
                    startedActivities.set(0)
                    if (!isChangingConfig) {
                        isAppInForeground = false
                        onEnterBackground()
                    }
                }
            }

            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
            override fun onActivityResumed(activity: Activity) = Unit
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        })
    }

    fun syncKeepAliveForActiveSession(forceForegroundAssumption: Boolean = false) {
        val active = profileRepository.getActiveProfile()
        if (active == null) {
            KeepAliveService.stop(this)
            liveStatusNotifier.clearAll()
            return
        }
        if (isAppInForeground || forceForegroundAssumption) {
            KeepAliveService.syncForeground(this, prefs.keepAliveMode, active.label)
        }
        liveStatusNotifier.refreshNow()
    }

    private fun onEnterForeground() {
        webViewHolder.onAppBackgroundChanged(false)
        val active = profileRepository.getActiveProfile()
        if (active != null) {
            KeepAliveService.syncForeground(this, prefs.keepAliveMode, active.label)
        }
    }

    private fun onEnterBackground() {
        webViewHolder.onAppBackgroundChanged(true)
        val active = profileRepository.getActiveProfile()
        if (active != null) {
            KeepAliveService.notifyBackground(this, prefs.keepAliveMode, active.label)
        }
    }

    private fun registerLockStateReceiver() {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                // Re-evaluate lockscreen redaction on HyperOS Focus Notification immediately on lock/unlock
                liveStatusNotifier.refreshNow()
            }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        runCatching {
            ContextCompat.registerReceiver(this, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        }
    }

    private fun createNotificationChannels() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(NotificationManager::class.java) ?: return

        // IMPORTANCE_DEFAULT (silenced) is required for Android 16 Live Updates & HyperOS Focus promotion
        val liveStatusChannel = NotificationChannel(
            CHANNEL_LIVE_STATUS,
            getString(R.string.notif_channel_live_status),
            NotificationManager.IMPORTANCE_DEFAULT,
        ).apply {
            description = "实时显示 ZCode Agent 运行状态、计时与 HyperOS 焦点通知 / 实时活动"
            setSound(null, null)
            enableLights(false)
            enableVibration(false)
            setShowBadge(false)
        }

        val remoteEventsChannel = NotificationChannel(
            CHANNEL_REMOTE_EVENTS,
            getString(R.string.notif_channel_remote_events),
            NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            description = "接收 ZCode Remote 后台任务完成、异常或权限审批提醒"
        }

        nm.createNotificationChannel(liveStatusChannel)
        nm.createNotificationChannel(remoteEventsChannel)
    }

    companion object {
        const val CHANNEL_LIVE_STATUS = "zcode_shell_live_status"
        const val CHANNEL_REMOTE_EVENTS = "zcode_shell_remote_events"
    }
}
