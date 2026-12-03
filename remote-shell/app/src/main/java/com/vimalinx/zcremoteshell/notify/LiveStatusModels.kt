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
     * Lock-screen safe text (no sensitive prompts, hostnames, or session IDs exposed when locked).
     */
    val publicLockscreenText: String
        get() = when (state) {
            AgentLiveState.SIGN_IN -> "需要登录 ZCode 账号"
            AgentLiveState.CONNECTING -> "正在连接 ZCode 桌面端"
            AgentLiveState.RECONNECTING -> "正在重连 ZCode 桌面端"
            AgentLiveState.IDLE -> "ZCode 桌面端已连接"
            AgentLiveState.RUNNING -> if (runningCount > 1) "$runningCount 个任务正在执行" else "Agent 任务正在执行"
            AgentLiveState.WAITING_APPROVAL -> "有操作等待确认"
            AgentLiveState.COMPLETED -> "任务执行已完成"
            AgentLiveState.ERROR -> "任务执行出现异常"
            AgentLiveState.DISCONNECTED -> "ZCode 桌面端连接已断开"
        }

    private fun defaultTitle(): String = when (state) {
        AgentLiveState.SIGN_IN -> "$deviceLabel · 等待登录"
        AgentLiveState.CONNECTING -> "正在连接 $deviceLabel"
        AgentLiveState.RECONNECTING -> "正在重连 $deviceLabel"
        AgentLiveState.IDLE -> "$deviceLabel · 远控已就绪"
        AgentLiveState.RUNNING -> if (runningCount > 1) "$deviceLabel · $runningCount 个任务运行中" else "$deviceLabel · Agent 执行中"
        AgentLiveState.WAITING_APPROVAL -> "$deviceLabel · 等待你的确认"
        AgentLiveState.COMPLETED -> "$deviceLabel · 任务已完成"
        AgentLiveState.ERROR -> "$deviceLabel · 任务异常"
        AgentLiveState.DISCONNECTED -> "$deviceLabel · 连接已断开"
    }

    private fun defaultDetail(): String = when (state) {
        AgentLiveState.SIGN_IN -> "请完成 ZCode 账号授权登录"
        AgentLiveState.CONNECTING -> "正在建立桌面端加密桥接…"
        AgentLiveState.RECONNECTING -> "网络波动，正在自动恢复会话…"
        AgentLiveState.IDLE -> "切回即续 · 本地静态资源加速已生效"
        AgentLiveState.RUNNING -> "正在处理指令，点击返回实时查看"
        AgentLiveState.WAITING_APPROVAL -> "Agent 请求权限或用户输入，点击立即处理"
        AgentLiveState.COMPLETED -> "点击返回查看最终结果"
        AgentLiveState.ERROR -> "点击返回查看详细错误日志"
        AgentLiveState.DISCONNECTED -> "点击返回检查桌面端状态或重连"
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
) {
    fun summaryText(forceHyperOsExtras: Boolean): String {
        val parts = mutableListOf<String>()
        if (android16LiveSupported) {
            val label = if (isXiaomiDevice && hyperOsProtocol >= 3) {
                "Android 16+ / HyperOS 超级岛实时通知"
            } else {
                "Android 16+ 实时活动"
            }
            parts.add(
                if (android16LiveAllowed) {
                    "$label：已授权（活跃任务自动上岛/状态栏胶囊）"
                } else {
                    "$label：未授权（点击下方「实时通知权限设置」一键开启）"
                },
            )
        }
        if (isXiaomiDevice && hyperOsProtocol >= 1) {
            val focusState = when {
                android16LiveSupported && android16LiveAllowed && !hyperOsCanShowFocus ->
                    "HyperOS 焦点协议 (v$hyperOsProtocol)：已优先走原生实时更新通道"
                hyperOsProtocol == 1 -> if (hyperOsCanShowFocus || forceHyperOsExtras) {
                    "HyperOS 焦点协议 (v1)：已按 v1 模板下发（国内版 HyperOS 1 需系统焦点白名单方可升级顶置焦点卡，未放行时以实时进度+计时通知呈现）"
                } else {
                    "HyperOS 焦点协议 (v1)：未开启焦点参数，已使用原生实时进度+计时通知"
                }
                hyperOsCanShowFocus -> "HyperOS 焦点通知 (v$hyperOsProtocol)：系统已放行（param_v2 超级岛模板）"
                forceHyperOsExtras -> "HyperOS 焦点协议 (v$hyperOsProtocol)：已下发 param_v2 模板（兼顾解锁模块 / 原生降级）"
                else -> "HyperOS 焦点协议 (v$hyperOsProtocol)：未在系统白名单，已自动启用原生实时进度通知"
            }
            parts.add(focusState)
        } else if (!android16LiveSupported) {
            parts.add("实时通知模式：原生实时进度与计时通知")
        }
        if (!notificationsEnabled) {
            parts.add("注意：系统通知权限未开启")
        }
        return parts.joinToString("\n")
    }
}
