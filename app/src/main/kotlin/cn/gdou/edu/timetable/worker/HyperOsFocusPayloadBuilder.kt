package cn.gdou.edu.timetable.worker

import android.annotation.SuppressLint
import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.DrawableCompat
import cn.gdou.edu.timetable.MainActivity
import cn.gdou.edu.timetable.domain.LiveIslandEvent
import cn.gdou.edu.timetable.domain.LiveIslandEventKind
import cn.gdou.edu.timetable.domain.LiveIslandPhase
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

data class HyperOsIslandStatus(
    val isXiaomiHyperOs: Boolean,
    val hyperOsVersion: String,
    val focusProtocolVersion: Int,
    val supportsIslandFeature: Boolean,
    val canShowFocus: Boolean
)

/**
 * Standards-compliant Xiaomi HyperOS Focus Notification / Hyper Island (`miui.focus.param`)
 * diagnostics and payload builder.
 *
 * Uses only Xiaomi's documented Focus/Island protocol (`param_v2` protocol 3 + `param_island` +
 * `miui.focus.pics` + `miui.focus.actions`) and official status query
 * (`content://miui.statusbar.notification.public` -> `canShowFocus`). Never spoofs system apps
 * or attempts to bypass OS whitelist checks.
 */
object HyperOsFocusPayloadBuilder {
    const val EXTRA_FOCUS_PARAM = "miui.focus.param"
    const val EXTRA_FOCUS_PICS = "miui.focus.pics"
    const val EXTRA_FOCUS_ACTIONS = "miui.focus.actions"

    private const val PIC_KEY_MAIN = "miui.focus.pic_live_icon"
    private const val ACTION_KEY_DISMISS = "miui.focus.action_dismiss"
    private const val MAX_JSON_BYTES = 3000

    fun inspectHyperOs(context: Context): HyperOsIslandStatus {
        val mfg = Build.MANUFACTURER.orEmpty()
        val brand = Build.BRAND.orEmpty()
        val uiVersion = getSystemProperty("ro.miui.ui.version.name").orEmpty()
        val isXiaomi = mfg.equals("Xiaomi", ignoreCase = true) ||
            mfg.equals("Redmi", ignoreCase = true) ||
            mfg.equals("POCO", ignoreCase = true) ||
            brand.equals("Xiaomi", ignoreCase = true) ||
            brand.equals("Redmi", ignoreCase = true) ||
            brand.equals("POCO", ignoreCase = true) ||
            uiVersion.isNotBlank()

        if (!isXiaomi) {
            return HyperOsIslandStatus(
                isXiaomiHyperOs = false,
                hyperOsVersion = "",
                focusProtocolVersion = 0,
                supportsIslandFeature = false,
                canShowFocus = false
            )
        }

        val protocolVer = runCatching {
            Settings.System.getInt(context.contentResolver, "notification_focus_protocol", 0)
        }.getOrDefault(0)

        val islandProp = getSystemPropertyBoolean("persist.sys.feature.island", false)
        val supportsIsland = islandProp || protocolVer >= 3

        val canFocus = runCatching {
            val result = context.contentResolver.call(
                Uri.parse("content://miui.statusbar.notification.public"),
                "canShowFocus",
                null,
                Bundle().apply { putString("package", context.packageName) }
            )
            result?.getBoolean("canShowFocus", false) ?: false
        }.getOrDefault(false)

        return HyperOsIslandStatus(
            isXiaomiHyperOs = true,
            hyperOsVersion = uiVersion.ifBlank { "HyperOS" },
            focusProtocolVersion = protocolVer,
            supportsIslandFeature = supportsIsland,
            canShowFocus = canFocus
        )
    }

    /**
     * Builds the complete HyperOS 3 `miui.focus.param` JSON string (`param_v2` protocol 3 with
     * `param_island` small circular-progress capsule + big countdown island + expanded card).
     */
    fun buildFocusParamJson(
        event: LiveIslandEvent,
        isPreview: Boolean,
        nowMs: Long = System.currentTimeMillis(),
        targetActivityClass: String = MainActivity::class.java.name
    ): String {
        val accentHex = accentHexForKind(event.kind)
        val business = when (event.kind) {
            LiveIslandEventKind.EXAM -> "qiubi_exam"
            LiveIslandEventKind.COURSE -> "qiubi_course"
            LiveIslandEventKind.CUSTOM_EVENT -> "qiubi_event"
        }
        val phaseShort = when (event.kind) {
            LiveIslandEventKind.EXAM -> if (event.phase == LiveIslandPhase.IN_PROGRESS) "考试中" else "即将开考"
            LiveIslandEventKind.COURSE -> if (event.phase == LiveIslandPhase.IN_PROGRESS) "上课中" else "即将上课"
            LiveIslandEventKind.CUSTOM_EVENT -> if (event.phase == LiveIslandPhase.IN_PROGRESS) "进行中" else "即将开始"
        }
        val bigIslandLeftTitle = event.location
            .takeIf { it.isNotBlank() }
            ?.replace("教学楼", "")
            ?.trim()
            ?.take(8)
            ?: event.name.take(8)

        val baseContent = listOf(
            event.location.takeIf { it.isNotBlank() },
            event.timeRangeText.takeIf { it.isNotBlank() }
        ).filterNotNull().joinToString(" · ").ifBlank { event.notificationBody }

        val payload: JsonObject = buildJsonObject {
            put("param_v2", buildJsonObject {
                put("protocol", 3)
                put("business", business)
                put("updatable", true)
                put("ticker", event.shortCriticalText.take(8))
                put("enableFloat", true)
                put("isShowNotification", true)
                put("islandFirstFloat", true)
                put("aodTitle", event.notificationTitle.take(28))
                put("smallWindowInfo", buildJsonObject {
                    put("targetPage", targetActivityClass)
                })
                put("baseInfo", buildJsonObject {
                    put("type", 2)
                    put("title", event.notificationTitle.take(32))
                    put("subTitle", event.timeRangeText)
                    put("content", baseContent.take(48))
                    if (event.extraDetail.isNotBlank()) {
                        put("subContent", event.extraDetail.take(48))
                    }
                    put("picFunction", PIC_KEY_MAIN)
                    put("colorSubTitle", accentHex)
                })
                put("progressInfo", buildJsonObject {
                    put("progress", event.progressPercent.coerceIn(0, 100))
                    put("colorProgress", accentHex)
                    put("colorProgressEnd", "#34C759")
                })
                put("param_island", buildJsonObject {
                    put("islandProperty", 1)
                    put("islandPriority", 2)
                    put("dismissIsland", false)
                    put("needCloseAnimation", true)
                    put("highlightColor", accentHex)
                    put("smallIslandArea", buildJsonObject {
                        put("combinePicInfo", buildJsonObject {
                            put("picInfo", buildJsonObject {
                                put("type", 1)
                                put("pic", PIC_KEY_MAIN)
                            })
                            put("progressInfo", buildJsonObject {
                                put("progress", event.progressPercent.coerceIn(0, 100))
                                put("colorReach", accentHex)
                                put("isCCW", false)
                            })
                        })
                    })
                    put("bigIslandArea", buildJsonObject {
                        put("imageTextInfoLeft", buildJsonObject {
                            put("type", 1)
                            put("picInfo", buildJsonObject {
                                put("type", 1)
                                put("pic", PIC_KEY_MAIN)
                            })
                            put("textInfo", buildJsonObject {
                                put("title", bigIslandLeftTitle)
                                put("content", phaseShort)
                                put("showHighlightColor", false)
                            })
                        })
                        put("sameWidthDigitInfo", buildJsonObject {
                            put("timerInfo", buildJsonObject {
                                put("timerType", -1)
                                put("timerWhen", event.chronometerTargetMs)
                                put("timerTotal", nowMs)
                                put("timerSystemCurrent", nowMs)
                            })
                            put("showHighlightColor", true)
                        })
                    })
                })
                put("textButton", buildJsonArray {
                    add(buildJsonObject {
                        put("type", 1)
                        put("actionTitle", if (isPreview) "关闭预览" else "关闭本次")
                        put("actionBgColor", "#ECEFF1")
                        put("actionBgColorDark", "#2C2C2E")
                        put("actionTitleColor", "#1C1C1E")
                        put("actionTitleColorDark", "#FFFFFF")
                        put("actionIntentType", 2) // 2 = Broadcast
                        put("actionIntent", ACTION_KEY_DISMISS)
                        put("action", ACTION_KEY_DISMISS)
                    })
                })
            })
            put("isShowNotification", true)
        }

        val jsonStr = payload.toString()
        // Keep well within Xiaomi's documented 3072-byte JSON limit
        return if (jsonStr.toByteArray(Charsets.UTF_8).size <= MAX_JSON_BYTES) {
            jsonStr
        } else {
            // Ultra-compact fallback without extra subContent
            buildJsonObject {
                put("param_v2", buildJsonObject {
                    put("protocol", 3)
                    put("business", business)
                    put("updatable", true)
                    put("ticker", event.shortCriticalText.take(6))
                    put("enableFloat", true)
                    put("isShowNotification", true)
                    put("islandFirstFloat", true)
                    put("baseInfo", buildJsonObject {
                        put("type", 2)
                        put("title", event.notificationTitle.take(24))
                        put("content", baseContent.take(32))
                        put("picFunction", PIC_KEY_MAIN)
                    })
                    put("param_island", buildJsonObject {
                        put("islandProperty", 1)
                        put("islandPriority", 2)
                        put("smallIslandArea", buildJsonObject {
                            put("picInfo", buildJsonObject {
                                put("type", 1)
                                put("pic", PIC_KEY_MAIN)
                            })
                        })
                    })
                })
                put("isShowNotification", true)
            }.toString()
        }
    }

    /**
     * Packages `miui.focus.param`, `miui.focus.pics`, and `miui.focus.actions` into an extras
     * Bundle ready to attach via `Notification.Builder.addExtras(...)`.
     */
    fun buildExtrasBundle(
        context: Context,
        event: LiveIslandEvent,
        iconRes: Int,
        dismissPendingIntent: PendingIntent,
        isPreview: Boolean
    ): Bundle {
        val extras = Bundle()
        extras.putString(EXTRA_FOCUS_PARAM, buildFocusParamJson(event, isPreview = isPreview))

        val badgeIcon = createCircularBadgeIcon(
            context = context,
            drawableRes = iconRes,
            backgroundColor = Color.parseColor(accentHexForKind(event.kind))
        )
        val picsBundle = Bundle().apply {
            putParcelable(PIC_KEY_MAIN, badgeIcon)
        }
        extras.putBundle(EXTRA_FOCUS_PICS, picsBundle)

        val transparentIcon = Icon.createWithResource(
            context,
            android.R.drawable.screen_background_light_transparent
        )
        val dismissAction = Notification.Action.Builder(
            transparentIcon,
            if (isPreview) "关闭预览" else "关闭本次",
            dismissPendingIntent
        ).build()
        val actionsBundle = Bundle().apply {
            putParcelable(ACTION_KEY_DISMISS, dismissAction)
        }
        extras.putBundle(EXTRA_FOCUS_ACTIONS, actionsBundle)
        return extras
    }

    private fun createCircularBadgeIcon(
        context: Context,
        drawableRes: Int,
        backgroundColor: Int
    ): Icon {
        val size = 128
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = backgroundColor
            style = Paint.Style.FILL
        }
        canvas.drawCircle(size / 2f, size / 2f, size / 2f, bgPaint)
        val drawable = ContextCompat.getDrawable(context, drawableRes)?.mutate()
        if (drawable != null) {
            val pad = (size * 0.24f).toInt()
            drawable.setBounds(pad, pad, size - pad, size - pad)
            DrawableCompat.setTint(drawable, Color.WHITE)
            drawable.draw(canvas)
        }
        return Icon.createWithBitmap(bitmap)
    }

    private fun accentHexForKind(kind: LiveIslandEventKind): String = when (kind) {
        LiveIslandEventKind.EXAM -> "#E53935"
        LiveIslandEventKind.COURSE -> "#0077A8"
        LiveIslandEventKind.CUSTOM_EVENT -> "#2E7D32"
    }

    @SuppressLint("PrivateApi")
    private fun getSystemProperty(key: String): String? = runCatching {
        val clazz = Class.forName("android.os.SystemProperties")
        val method = clazz.getMethod("get", String::class.java)
        (method.invoke(null, key) as? String)?.trim()?.takeIf { it.isNotEmpty() }
    }.getOrNull()

    @SuppressLint("PrivateApi")
    private fun getSystemPropertyBoolean(key: String, defaultValue: Boolean): Boolean = runCatching {
        val clazz = Class.forName("android.os.SystemProperties")
        val method = clazz.getMethod("getBoolean", String::class.java, Boolean::class.javaPrimitiveType)
        method.invoke(null, key, defaultValue) as? Boolean ?: defaultValue
    }.getOrDefault(defaultValue)
}
