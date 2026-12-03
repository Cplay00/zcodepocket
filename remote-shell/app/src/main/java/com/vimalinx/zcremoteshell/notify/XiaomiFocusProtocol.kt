package com.vimalinx.zcremoteshell.notify

import android.app.KeyguardManager
import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import androidx.core.content.ContextCompat
import com.vimalinx.zcremoteshell.R
import org.json.JSONObject
import java.nio.charset.StandardCharsets
import java.util.Locale

/**
 * Dual-generation Xiaomi HyperOS Focus Notification (焦点通知 / 超级岛) protocol encoder & detector.
 *
 * - HyperOS 1 (`notification_focus_protocol == 1`): emits Focus Protocol v1 top-level template
 *   (`protocol=1`, `scene="templateBaseScene"`, `title`, `content`, `desc1`, `ticker`) with NO
 *   right-side large icon.
 * - HyperOS 2 / 3 / 4 (`notification_focus_protocol >= 2`): emits a clean Didi-inspired two-zone
 *   `param_v2` layout (`baseInfo` + hairline divider + `hintInfo` with rounded capsule `actionInfo`
 *   bound via `miui.focus.actions`) + `param_island`, intentionally omitting top-level `picInfo`
 *   so no right-side "Z" icon clutters the card.
 * - Strictly enforces the 3072-byte UTF-8 cap, lockscreen privacy redaction, compact island bitmaps
 *   (<= 128px), and off-main-thread cached SystemUI IPC checks.
 */
object XiaomiFocusProtocol {
    const val EXTRA_PARAM = "miui.focus.param"
    const val EXTRA_PICS = "miui.focus.pics"
    const val EXTRA_ACTIONS = "miui.focus.actions"
    const val PIC_ICON = "miui.focus.pic_icon"
    const val ACTION_PRIMARY = "miui.focus.action_primary"
    const val SCENE_TEMPLATE_BASE = "templateBaseScene"
    const val PARAM_MAX_BYTES = 3072

    private const val PROTOCOL_SETTING = "notification_focus_protocol"
    private const val FOCUS_PROVIDER_URI = "content://miui.statusbar.notification.public"
    private const val CHECK_TTL_MS = 60_000L

    @Volatile
    private var cachedCanShow: Pair<Long, Boolean>? = null

    @Volatile
    private var cachedIconBitmap: Bitmap? = null

    @Volatile
    private var cachedIcon: Icon? = null

    fun isXiaomiFamily(
        manufacturer: String = Build.MANUFACTURER.orEmpty(),
        brand: String = Build.BRAND.orEmpty(),
    ): Boolean {
        fun match(v: String): Boolean {
            val s = v.trim().lowercase(Locale.ROOT)
            return s.startsWith("xiaomi") || s.startsWith("redmi") || s.startsWith("poco")
        }
        return match(manufacturer) || match(brand)
    }

    /**
     * Returns 1 (HyperOS 1), 2 (HyperOS 2), 3+ (HyperOS 3/4 超级岛), or 0 elsewhere.
     */
    fun protocolVersion(context: Context): Int {
        if (!isXiaomiFamily()) return 0
        return runCatching {
            Settings.System.getInt(context.contentResolver, PROTOCOL_SETTING, 0)
        }.getOrDefault(0)
    }

    fun cachedCanShowFocusOrFalse(): Boolean = cachedCanShow?.second == true

    /**
     * Must be invoked off the main thread (performs a synchronous Binder IPC to SystemUI).
     */
    fun canShowFocus(context: Context): Boolean {
        if (protocolVersion(context) < 1) return false
        val now = SystemClock.elapsedRealtime()
        cachedCanShow?.let { (at, allowed) ->
            if (now - at < CHECK_TTL_MS) return allowed
        }
        val allowed = runCatching {
            val extras = Bundle().apply { putString("package", context.packageName) }
            context.contentResolver.call(
                Uri.parse(FOCUS_PROVIDER_URI),
                "canShowFocus",
                null,
                extras,
            )?.getBoolean("canShowFocus", false) == true
        }.getOrDefault(false)
        cachedCanShow = now to allowed
        return allowed
    }

    /**
     * Encodes `miui.focus.param` using the protocol generation matching the target HyperOS build:
     * - [protocolVersion] == 1 -> HyperOS 1 top-level `templateBaseScene` schema (no right-side icon).
     * - [protocolVersion] >= 2 -> HyperOS 2 / 3 / 4 Didi-style two-zone `param_v2` + `param_island`
     *   (no right-side `picInfo`, crisp `baseInfo` + divider + `hintInfo` pill action).
     */
    fun buildParamJson(
        snapshot: LiveStatusSnapshot,
        protocolVersion: Int = 2,
        redactForLockscreen: Boolean = false,
        includePrimaryAction: Boolean = true,
    ): String {
        val word = snapshot.islandWord
        var title = (if (redactForLockscreen) "ZCode Remote" else snapshot.sanitizedTitle)
            .ifBlank { "ZCode Remote" }
        var content = (if (redactForLockscreen) snapshot.publicLockscreenText else snapshot.sanitizedDetail)
            .ifBlank { word }
        val hintText = if (redactForLockscreen) word else snapshot.bottomHintText
        val actionTitle = snapshot.primaryActionLabel
        while (true) {
            val json = if (protocolVersion <= 1) {
                encodeProtocolV1(snapshot, word, title, content)
            } else {
                encodeParamV2(
                    snapshot = snapshot,
                    word = word,
                    title = title,
                    content = content,
                    hintText = hintText,
                    actionTitle = if (includePrimaryAction) actionTitle else null,
                )
            }
            val byteSize = json.toByteArray(StandardCharsets.UTF_8).size
            if (byteSize <= PARAM_MAX_BYTES || (title.length <= 8 && content.length <= 4)) {
                return json
            }
            if (content.length > 4) {
                content = content.take((content.length / 2).coerceAtLeast(4))
            } else {
                title = title.take((title.length / 2).coerceAtLeast(8))
            }
        }
    }

    fun applyFocusExtras(
        context: Context,
        builder: Notification.Builder,
        snapshot: LiveStatusSnapshot,
        primaryActionIntent: PendingIntent?,
        forceAttachOnHyperOs: Boolean,
        allowBlockingCheck: Boolean,
    ): Boolean {
        if (!allowBlockingCheck) return false
        val proto = protocolVersion(context)
        if (proto < 1) return false
        val shouldAttach = forceAttachOnHyperOs || canShowFocus(context)
        if (!shouldAttach) return false

        val isLocked = runCatching {
            val km = context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
            km != null && (km.isDeviceLocked || km.isKeyguardLocked)
        }.getOrDefault(false)

        val extras = Bundle().apply {
            putString(
                EXTRA_PARAM,
                buildParamJson(
                    snapshot = snapshot,
                    protocolVersion = proto,
                    redactForLockscreen = isLocked,
                    includePrimaryAction = primaryActionIntent != null,
                ),
            )
            // Only supply compact island icon for HyperOS 2/3/4 smallIslandArea/left pill;
            // intentionally omit pic_large and top-level picInfo so no right-side "Z" icon appears.
            if (proto >= 2) {
                val picsBundle = Bundle().apply {
                    putParcelable(PIC_ICON, getOrCreateIslandIcon(context))
                }
                putBundle(EXTRA_PICS, picsBundle)
                if (primaryActionIntent != null) {
                    val action = Notification.Action.Builder(
                        null,
                        snapshot.primaryActionLabel,
                        primaryActionIntent,
                    ).build()
                    val actionsBundle = Bundle().apply {
                        putParcelable(ACTION_PRIMARY, action)
                    }
                    putBundle(EXTRA_ACTIONS, actionsBundle)
                }
            }
        }
        builder.addExtras(extras)
        return true
    }

    fun getOrCreateIslandBitmap(context: Context): Bitmap {
        cachedIconBitmap?.let { if (!it.isRecycled) return it }
        synchronized(this) {
            cachedIconBitmap?.let { if (!it.isRecycled) return it }
            val density = context.resources.displayMetrics.density
            val px = (48f * density).toInt().coerceIn(72, 128)
            val bitmap = Bitmap.createBitmap(px, px, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            val rect = RectF(0f, 0f, px.toFloat(), px.toFloat())
            val radius = px * 0.235f

            val clipPath = Path().apply { addRoundRect(rect, radius, radius, Path.Direction.CW) }
            canvas.save()
            canvas.clipPath(clipPath)

            val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.parseColor("#161616")
                style = Paint.Style.FILL
            }
            canvas.drawRect(rect, bgPaint)

            val mark = ContextCompat.getDrawable(context, R.drawable.ic_notif_zcode)
            if (mark != null) {
                val inset = (px * 0.22f).toInt()
                mark.setBounds(inset, inset, px - inset, px - inset)
                mark.draw(canvas)
            }
            canvas.restore()

            cachedIconBitmap = bitmap
            cachedIcon = Icon.createWithBitmap(bitmap)
            return bitmap
        }
    }

    fun getOrCreateIslandIcon(context: Context): Icon {
        cachedIcon?.let { return it }
        val bmp = getOrCreateIslandBitmap(context)
        return Icon.createWithBitmap(bmp).also { cachedIcon = it }
    }

    /**
     * HyperOS 1 (`protocol == 1`) Focus Protocol v1 payload consumed by `MIUISystemUIPlugin`
     * (`FocusTemplateKt.covert` -> `TemplateBase`). No right-side `pic_large`.
     */
    private fun encodeProtocolV1(
        snapshot: LiveStatusSnapshot,
        word: String,
        title: String,
        content: String,
    ): String {
        val tickerText = if (title.startsWith(word)) title else "$word · $title"
        val (lightColor, darkColor) = stateTitleColors(snapshot.state)
        return JSONObject().apply {
            put("protocol", 1)
            put("scene", SCENE_TEMPLATE_BASE)
            put("title", title)
            put("content", content)
            put("desc1", word)
            put("ticker", tickerText)
            put("updatable", true)
            put("enableFloat", snapshot.state.isUrgent)
            put("showSmallIcon", false)
            put("colorTitle", lightColor)
            put("colorTitleDark", darkColor)
        }.toString()
    }

    /**
     * HyperOS 2 / 3 / 4 (`protocol >= 2`) Didi-inspired two-zone `param_v2` + `param_island`:
     * - Top zone (`baseInfo` type=1): bold primary title + muted subtitle + subtle divider, NO right-side icon.
     * - Bottom zone (`hintInfo` type=1): concise left status hint + right rounded capsule action pill.
     */
    private fun encodeParamV2(
        snapshot: LiveStatusSnapshot,
        word: String,
        title: String,
        content: String,
        hintText: String,
        actionTitle: String?,
    ): String {
        val accentHex = stateAccentHex(snapshot.state)
        val (lightTitleColor, darkTitleColor) = stateTitleColors(snapshot.state)

        val islandPic = JSONObject().apply {
            put("type", 1)
            put("pic", PIC_ICON)
        }
        val imageTextInfoLeft = JSONObject().apply {
            put("type", 1)
            put("picInfo", islandPic)
            put("textInfo", JSONObject().put("title", word))
        }
        val bigIslandArea = JSONObject().apply {
            put("imageTextInfoLeft", imageTextInfoLeft)
            val rightLabel = title.take(8)
            if (rightLabel.isNotBlank() && rightLabel != word) {
                put(
                    "textInfo",
                    JSONObject().apply {
                        put("title", rightLabel)
                        put("narrowFont", true)
                    },
                )
            }
        }
        val paramIsland = JSONObject().apply {
            put("islandProperty", 1)
            put("highlightColor", accentHex)
            put("bigIslandArea", bigIslandArea)
            put("smallIslandArea", JSONObject().put("picInfo", JSONObject().put("type", 1).put("pic", PIC_ICON)))
        }

        val baseInfo = JSONObject().apply {
            put("type", 1)
            put("title", title)
            put("content", content)
            put("colorTitle", lightTitleColor)
            put("colorTitleDark", darkTitleColor)
            put("colorContent", "#737373")
            put("colorContentDark", "#A1A1AA")
            put("showDivider", true)
        }

        val hintInfo = JSONObject().apply {
            put("type", 1)
            put("title", hintText)
            if (!actionTitle.isNullOrBlank()) {
                val actionInfo = JSONObject().apply {
                    put("action", ACTION_PRIMARY)
                    put("actionTitle", actionTitle)
                    if (snapshot.state == AgentLiveState.WAITING_APPROVAL) {
                        put("actionBgColor", "#D97706")
                        put("actionBgColorDark", "#F59E0B")
                        put("actionTitleColor", "#FFFFFF")
                        put("actionTitleColorDark", "#161616")
                    } else {
                        put("actionBgColor", "#14000000")
                        put("actionBgColorDark", "#29FFFFFF")
                        put("actionTitleColor", "#161616")
                        put("actionTitleColorDark", "#FFFFFF")
                    }
                }
                put("actionInfo", actionInfo)
            }
        }

        val tickerText = if (title.startsWith(word)) title else "$word · $title"
        val paramV2 = JSONObject().apply {
            put("protocol", 1)
            put("business", "zcode_live_${snapshot.state.wire}")
            put("updatable", true)
            put("enableFloat", snapshot.state.isUrgent)
            put("showSmallIcon", false)
            put("ticker", tickerText)
            put("aodTitle", word)
            put("param_island", paramIsland)
            put("baseInfo", baseInfo)
            put("hintInfo", hintInfo)
        }
        return JSONObject().put("param_v2", paramV2).toString()
    }

    private fun stateAccentHex(state: AgentLiveState): String = when (state) {
        AgentLiveState.WAITING_APPROVAL -> "#D97706"
        AgentLiveState.ERROR -> "#DC2626"
        AgentLiveState.COMPLETED -> "#16A34A"
        else -> "#2563EB"
    }

    private fun stateTitleColors(state: AgentLiveState): Pair<String, String> = when (state) {
        AgentLiveState.WAITING_APPROVAL -> "#B45309" to "#FBBF24"
        AgentLiveState.ERROR -> "#DC2626" to "#F87171"
        AgentLiveState.COMPLETED -> "#15803D" to "#4ADE80"
        else -> "#161616" to "#FFFFFF"
    }
}
