package com.vimalinx.zcremoteshell.notify

import android.app.KeyguardManager
import android.app.Notification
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
 *   (`protocol=1`, `scene="templateBaseScene"`, `title`, `content`, `desc1`, `ticker`, `pic_large`)
 *   matching `MIUISystemUIPlugin`'s `FocusTemplate` / `TemplateBase`.
 * - HyperOS 2 / 3 (`notification_focus_protocol >= 2`): emits `param_v2` + `param_island`
 *   (`baseInfo`, `hintInfo`, `picInfo`, `bigIslandArea` / `smallIslandArea`, `pic_icon`).
 * - Strictly enforces the 3072-byte UTF-8 cap, lockscreen privacy redaction, compact icon bitmaps
 *   (<= 128px), and off-main-thread cached SystemUI IPC checks.
 */
object XiaomiFocusProtocol {
    const val EXTRA_PARAM = "miui.focus.param"
    const val EXTRA_PICS = "miui.focus.pics"
    const val PIC_ICON = "miui.focus.pic_icon"
    const val PIC_LARGE = "miui.focus.pic_large"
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
     * Returns 1 (HyperOS 1), 2 (HyperOS 2), 3+ (HyperOS 3/超级岛), or 0 elsewhere.
     */
    fun protocolVersion(context: Context): Int {
        if (!isXiaomiFamily()) return 0
        return runCatching {
            Settings.System.getInt(context.contentResolver, PROTOCOL_SETTING, 0)
        }.getOrDefault(0)
    }

    /**
     * Non-blocking cached lookup safe for main-thread startup paths.
     */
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
     * - [protocolVersion] == 1 -> HyperOS 1 top-level `templateBaseScene` schema.
     * - [protocolVersion] >= 2 -> HyperOS 2 / 3 `param_v2` + `param_island` schema.
     */
    fun buildParamJson(
        snapshot: LiveStatusSnapshot,
        protocolVersion: Int = 2,
        redactForLockscreen: Boolean = false,
    ): String {
        val word = snapshot.islandWord
        var title = (if (redactForLockscreen) "ZCode Remote" else snapshot.sanitizedTitle)
            .ifBlank { "ZCode Remote" }
        var content = (if (redactForLockscreen) snapshot.publicLockscreenText else snapshot.sanitizedDetail)
            .ifBlank { word }
        while (true) {
            val json = if (protocolVersion <= 1) {
                encodeProtocolV1(snapshot, word, title, content)
            } else {
                encodeParamV2(snapshot, word, title, content)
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
        forceAttachOnHyperOs: Boolean,
        allowBlockingCheck: Boolean,
    ): Boolean {
        // Keep main-thread FGS startup completely IPC-free; worker thread refreshes Focus extras immediately after
        if (!allowBlockingCheck) return false
        val proto = protocolVersion(context)
        if (proto < 1) return false
        val shouldAttach = forceAttachOnHyperOs || canShowFocus(context)
        if (!shouldAttach) return false

        val isLocked = runCatching {
            val km = context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
            km != null && (km.isDeviceLocked || km.isKeyguardLocked)
        }.getOrDefault(false)

        val icon = getOrCreateIslandIcon(context)
        val picsBundle = Bundle().apply {
            // HyperOS 1 TemplateBase reads miui.focus.pic_large; HyperOS 2/3 param_island reads miui.focus.pic_icon
            putParcelable(PIC_LARGE, icon)
            putParcelable(PIC_ICON, icon)
        }
        builder.addExtras(
            Bundle().apply {
                putString(
                    EXTRA_PARAM,
                    buildParamJson(snapshot, protocolVersion = proto, redactForLockscreen = isLocked),
                )
                putBundle(EXTRA_PICS, picsBundle)
            },
        )
        return true
    }

    fun getOrCreateIslandBitmap(context: Context): Bitmap {
        cachedIconBitmap?.let { if (!it.isRecycled) return it }
        synchronized(this) {
            cachedIconBitmap?.let { if (!it.isRecycled) return it }
            val density = context.resources.displayMetrics.density
            // Cap at 128px (<= 64 KiB raw) to keep Notification Binder transactions lightweight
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

            val strokeWidth = px / 40f
            val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = 0x26FFFFFF
                style = Paint.Style.STROKE
                this.strokeWidth = strokeWidth
            }
            val insetRect = RectF(
                strokeWidth / 2f,
                strokeWidth / 2f,
                px - strokeWidth / 2f,
                px - strokeWidth / 2f,
            )
            canvas.drawRoundRect(insetRect, radius, radius, strokePaint)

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
     * (`FocusTemplateKt.covert` -> `TemplateBase`).
     */
    private fun encodeProtocolV1(
        snapshot: LiveStatusSnapshot,
        word: String,
        title: String,
        content: String,
    ): String {
        val tickerText = if (title.startsWith(word)) title else "$word · $title"
        val (lightColor, darkColor) = when (snapshot.state) {
            AgentLiveState.WAITING_APPROVAL -> "#D97706" to "#FBBF24"
            AgentLiveState.ERROR -> "#DC2626" to "#F87171"
            AgentLiveState.COMPLETED -> "#16A34A" to "#4ADE80"
            else -> "#2563EB" to "#60A5FA"
        }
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
     * HyperOS 2 / HyperOS 3 (`protocol >= 2`) `param_v2` + `param_island` payload.
     */
    private fun encodeParamV2(
        snapshot: LiveStatusSnapshot,
        word: String,
        title: String,
        content: String,
    ): String {
        val picInfo = JSONObject().apply {
            put("type", 1)
            put("pic", PIC_ICON)
        }
        val imageTextInfoLeft = JSONObject().apply {
            put("type", 1)
            put("picInfo", picInfo)
            put("textInfo", JSONObject().put("title", word))
        }
        val paramIsland = JSONObject().apply {
            put("islandProperty", 1)
            put("bigIslandArea", JSONObject().put("imageTextInfoLeft", imageTextInfoLeft))
            put("smallIslandArea", JSONObject().put("picInfo", JSONObject().put("type", 1).put("pic", PIC_ICON)))
        }
        val baseInfo = JSONObject().apply {
            put("type", 2)
            put("title", title)
            put("content", content)
        }
        val hintInfo = JSONObject().apply {
            put("type", 1)
            put("title", word)
        }
        val tickerText = if (title.startsWith(word)) title else "$word · $title"
        val paramV2 = JSONObject().apply {
            put("protocol", 1)
            put("business", "zcode_live_${snapshot.state.wire}")
            put("updatable", true)
            put("enableFloat", snapshot.state.isUrgent)
            put("ticker", tickerText)
            put("aodTitle", word)
            put("picInfo", JSONObject().put("type", 1).put("pic", PIC_ICON))
            put("param_island", paramIsland)
            put("baseInfo", baseInfo)
            put("hintInfo", hintInfo)
        }
        return JSONObject().put("param_v2", paramV2).toString()
    }
}
