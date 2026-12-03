package com.vimalinx.zcremoteshell.notify

/**
 * Pure Kotlin state model for real-time ZCode Remote agent/task notifications,
 * Xiaomi HyperOS Focus Notification (焦点通知 / 超级岛), and Android 16+ Live Updates.
 */
enum class AgentLiveState(
    val wire: String,
    val defaultChip: String,
    val isBusy: Boolean,
    val isEnding: Boolean,
    val isUrgent: Boolean,
) {
    SIGN_IN("sign_in", "待登录", isBusy = false, isEnding = false, isUrgent = false),
    CONNECTING("connecting", "连接中", isBusy = true, isEnding = false, isUrgent = false),
    RECONNECTING("reconnecting", "重连中", isBusy = true, isEnding = false, isUrgent = false),
    IDLE("idle", "已就绪", isBusy = false, isEnding = false, isUrgent = false),
    RUNNING("running", "执行中", isBusy = true, isEnding = false, isUrgent = false),
    WAITING_APPROVAL("waiting", "待确认", isBusy = false, isEnding = false, isUrgent = true),
    COMPLETED("done", "已完成", isBusy = false, isEnding = true, isUrgent = false),
    ERROR("failed", "异常", isBusy = false, isEnding = true, isUrgent = true),
    DISCONNECTED("offline", "已断开", isBusy = false, isEnding = false, isUrgent = false);

    companion object {
        fun fromWire(value: String?): AgentLiveState =
            entries.firstOrNull { it.wire == value } ?: IDLE
    }
}

data class LiveStatusSnapshot(
    val state: AgentLiveState,
    val deviceLabel: String,
    val taskTitle: String,
    val detailText: String,
    val runningCount: Int = 0,
    val pendingCount: Int = 0,
    val sinceMs: Long? = null,
) {
    val sanitizedTitle: String
        get() = taskTitle.ifBlank { defaultTitle() }.trim().take(TITLE_MAX)

    val sanitizedDetail: String
        get() = detailText.ifBlank { defaultDetail() }.trim().take(TEXT_MAX)

    /**
     * Concise chip word (<= 6 chars) for HyperOS Focus Island / AOD.
     */
    val islandWord: String
        get() = when {
            state == AgentLiveState.WAITING_APPROVAL && pendingCount > 1 -> "${pendingCount}项待确认"
            state == AgentLiveState.RUNNING && runningCount > 1 -> "${runningCount}项运行"
            else -> state.defaultChip
        }.take(ISLAND_CHARS)

    /**
     * Android 16+ short critical text. Returns null while RUNNING with a live chronometer
     * so the status-bar chip displays the ticking elapsed timer instead of static text.
     */
    val promotedChipText: String?
        get() = if (state == AgentLiveState.RUNNING && sinceMs != null) {
            null
        } else {
            islandWord.take(CHIP_MAX)
        }

    /**
     * Bottom-left concise hint text for two-zone live cards (Didi-inspired split layout).
     */
    val bottomHintText: String
        get() = when (state) {
            AgentLiveState.SIGN_IN -> "需要账号授权"
            AgentLiveState.CONNECTING -> "建立连接中"
            AgentLiveState.RECONNECTING -> "恢复连接中"
            AgentLiveState.IDLE -> "随时可切回"
            AgentLiveState.RUNNING -> if (runningCount > 1) "$runningCount 个任务同步中" else "任务进行中"
            AgentLiveState.WAITING_APPROVAL -> if (pendingCount > 1) "$pendingCount 项等待确认" else "需要你的确认"
            AgentLiveState.COMPLETED -> "任务已结束"
            AgentLiveState.ERROR -> "请查看详情"
            AgentLiveState.DISCONNECTED -> "连接已中断"
        }

    /**
     * Concise pill button label for two-zone live cards (right side of bottom row).
     */
    val primaryActionLabel: String
        get() = when (state) {
            AgentLiveState.SIGN_IN -> "去登录"
            AgentLiveState.WAITING_APPROVAL -> "去确认"
            AgentLiveState.COMPLETED -> "查看结果"
            AgentLiveState.ERROR -> "查看日志"
            AgentLiveState.DISCONNECTED -> "重连"
            else -> "查看会话"
        }

    /**
     * Lock-screen safe text (no sensitive prompts, hostnames, or session IDs exposed when locked).
     */
    val publicLockscreenText: String
        get() = when (state) {
            AgentLiveState.SIGN_IN -> "等待登录"
            AgentLiveState.CONNECTING -> "正在连接"
            AgentLiveState.RECONNECTING -> "正在重连"
            AgentLiveState.IDLE -> "已连接"
            AgentLiveState.RUNNING -> if (runningCount > 1) "$runningCount 个任务执行中" else "任务执行中"
            AgentLiveState.WAITING_APPROVAL -> "等待确认"
            AgentLiveState.COMPLETED -> "任务已完成"
            AgentLiveState.ERROR -> "任务异常"
            AgentLiveState.DISCONNECTED -> "连接已断开"
        }

    private fun defaultTitle(): String = when (state) {
        AgentLiveState.SIGN_IN -> "等待登录"
        AgentLiveState.CONNECTING -> "正在连接"
        AgentLiveState.RECONNECTING -> "正在重连"
        AgentLiveState.IDLE -> deviceLabel
        AgentLiveState.RUNNING -> if (runningCount > 1) "$runningCount 个任务运行中" else "任务执行中"
        AgentLiveState.WAITING_APPROVAL -> "等待操作确认"
        AgentLiveState.COMPLETED -> "任务已完成"
        AgentLiveState.ERROR -> "任务异常"
        AgentLiveState.DISCONNECTED -> "连接已断开"
    }

    private fun defaultDetail(): String = when (state) {
        AgentLiveState.SIGN_IN -> "$deviceLabel · 等待登录"
        AgentLiveState.CONNECTING -> "$deviceLabel · 连接中"
        AgentLiveState.RECONNECTING -> "$deviceLabel · 重连中"
        AgentLiveState.IDLE -> "已连接"
        AgentLiveState.RUNNING -> if (runningCount > 1) "$deviceLabel · ${runningCount}个任务" else "$deviceLabel · 执行中"
        AgentLiveState.WAITING_APPROVAL -> "$deviceLabel · 待确认"
        AgentLiveState.COMPLETED -> "$deviceLabel · 已完成"
        AgentLiveState.ERROR -> "$deviceLabel · 异常"
        AgentLiveState.DISCONNECTED -> "$deviceLabel · 已断开"
    }

    companion object {
        const val TITLE_MAX = 80
        const val TEXT_MAX = 160
        const val CHIP_MAX = 12
        const val ISLAND_CHARS = 6
    }
}

data class LiveCapabilityInfo(
    val isXiaomiDevice: Boolean,
    val hyperOsProtocol: Int,
    val hyperOsCanShowFocus: Boolean,
    val android16LiveSupported: Boolean,
    val android16LiveAllowed: Boolean,
    val notificationsEnabled: Boolean,
    val romFamily: OemLiveAdapter.RomFamily = OemLiveAdapter.RomFamily.AOSP,
) {
    /**
     * Ultra-concise single status label for the Control Panel (zero paragraph clutter).
     */
    fun shortStatusBadge(): String {
        if (!notificationsEnabled) return "通知未开启"
        return when {
            android16LiveSupported && android16LiveAllowed -> "${romFamily.displayLabel}已就绪"
            isXiaomiDevice && hyperOsCanShowFocus -> "焦点通知已就绪"
            android16LiveSupported -> "未授权实时通知"
            romFamily == OemLiveAdapter.RomFamily.FLYME -> "实况胶囊模式"
            else -> "标准实时通知"
        }
    }

    fun summaryText(forceHyperOsExtras: Boolean): String {
        if (!notificationsEnabled) return "系统通知权限未开启"
        if (android16LiveSupported && android16LiveAllowed) {
            return "${romFamily.displayLabel} · 已授权"
        }
        if (android16LiveSupported) {
            return "${romFamily.displayLabel} · 未授权"
        }
        if (isXiaomiDevice && hyperOsProtocol >= 1) {
            return when {
                hyperOsCanShowFocus -> "HyperOS 焦点 · 已放行"
                forceHyperOsExtras -> "HyperOS 焦点 (v$hyperOsProtocol)"
                else -> "标准实时通知"
            }
        }
        return romFamily.displayLabel
    }
}
