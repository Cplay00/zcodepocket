package com.vimalinx.zcremoteshell.storage

import android.content.Context
import com.vimalinx.zcremoteshell.model.KeepAliveMode

class ShellPrefs(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    var keepAliveMode: KeepAliveMode
        get() = KeepAliveMode.fromPref(prefs.getString(KEY_KEEP_ALIVE_MODE, KeepAliveMode.SMART_15M.prefValue))
        set(value) = prefs.edit().putString(KEY_KEEP_ALIVE_MODE, value.prefValue).apply()

    var visibilityDebounceSeconds: Int
        get() = prefs.getInt(KEY_VISIBILITY_DEBOUNCE_SEC, 20).coerceIn(0, 120)
        set(value) = prefs.edit().putInt(KEY_VISIBILITY_DEBOUNCE_SEC, value.coerceIn(0, 120)).apply()

    var swrHtmlEnabled: Boolean
        get() = prefs.getBoolean(KEY_SWR_HTML_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_SWR_HTML_ENABLED, value).apply()

    var notifyBridgeEnabled: Boolean
        get() = prefs.getBoolean(KEY_NOTIFY_BRIDGE_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_NOTIFY_BRIDGE_ENABLED, value).apply()

    var liveStatusNotificationEnabled: Boolean
        get() = prefs.getBoolean(KEY_LIVE_STATUS_NOTIF_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_LIVE_STATUS_NOTIF_ENABLED, value).apply()

    var forceHyperOsFocusExtras: Boolean
        get() = prefs.getBoolean(KEY_FORCE_HYPEROS_FOCUS, true)
        set(value) = prefs.edit().putBoolean(KEY_FORCE_HYPEROS_FOCUS, value).apply()

    var showEdgeHandle: Boolean
        get() = prefs.getBoolean(KEY_SHOW_EDGE_HANDLE, true)
        set(value) = prefs.edit().putBoolean(KEY_SHOW_EDGE_HANDLE, value).apply()

    var lastThemeSurface: String
        get() = prefs.getString(KEY_LAST_THEME_SURFACE, "dark") ?: "dark"
        set(value) = prefs.edit().putString(KEY_LAST_THEME_SURFACE, if (value == "light") "light" else "dark").apply()

    var lastThemeColor: String
        get() = prefs.getString(KEY_LAST_THEME_COLOR, "#161616") ?: "#161616"
        set(value) = prefs.edit().putString(KEY_LAST_THEME_COLOR, value).apply()

    var edgeHandleYFraction: Float
        get() = prefs.getFloat(KEY_EDGE_HANDLE_Y, DEFAULT_EDGE_HANDLE_Y).coerceIn(0.10f, 0.88f)
        set(value) = prefs.edit().putFloat(KEY_EDGE_HANDLE_Y, value.coerceIn(0.10f, 0.88f)).apply()

    /**
     * Docked side for the draggable floating control button: true = right edge, false = left edge.
     */
    var edgeHandleOnRight: Boolean
        get() = prefs.getBoolean(KEY_EDGE_HANDLE_ON_RIGHT, true)
        set(value) = prefs.edit().putBoolean(KEY_EDGE_HANDLE_ON_RIGHT, value).apply()

    var hasSeenHandleGuide: Boolean
        get() = prefs.getBoolean(KEY_SEEN_HANDLE_GUIDE, false)
        set(value) = prefs.edit().putBoolean(KEY_SEEN_HANDLE_GUIDE, value).apply()

    var hasRequestedNotificationPermission: Boolean
        get() = prefs.getBoolean(KEY_ASKED_NOTIF_PERM, false)
        set(value) = prefs.edit().putBoolean(KEY_ASKED_NOTIF_PERM, value).apply()

    companion object {
        private const val PREFS_NAME = "zcode_remote_shell_prefs"
        private const val KEY_KEEP_ALIVE_MODE = "keep_alive_mode"
        private const val KEY_VISIBILITY_DEBOUNCE_SEC = "visibility_debounce_sec"
        private const val KEY_SWR_HTML_ENABLED = "swr_html_enabled"
        private const val KEY_NOTIFY_BRIDGE_ENABLED = "notify_bridge_enabled"
        private const val KEY_LIVE_STATUS_NOTIF_ENABLED = "live_status_notif_enabled"
        private const val KEY_FORCE_HYPEROS_FOCUS = "force_hyperos_focus"
        private const val KEY_SHOW_EDGE_HANDLE = "show_edge_handle"
        private const val KEY_LAST_THEME_SURFACE = "last_theme_surface"
        private const val KEY_LAST_THEME_COLOR = "last_theme_color"
        // v2 defaults to upper-right 0.24f to sit cleanly above HyperOS GestureStubRight (y >= 37%)
        private const val KEY_EDGE_HANDLE_Y = "edge_handle_y_fraction_v2"
        private const val DEFAULT_EDGE_HANDLE_Y = 0.24f
        private const val KEY_EDGE_HANDLE_ON_RIGHT = "edge_handle_on_right"
        private const val KEY_SEEN_HANDLE_GUIDE = "seen_control_handle_guide_v1"
        private const val KEY_ASKED_NOTIF_PERM = "asked_notif_perm"
    }
}
