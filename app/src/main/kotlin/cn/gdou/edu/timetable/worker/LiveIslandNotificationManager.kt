package cn.gdou.edu.timetable.worker

import android.Manifest
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.DrawableCompat
import cn.gdou.edu.timetable.MainActivity
import cn.gdou.edu.timetable.R
import cn.gdou.edu.timetable.domain.LiveIslandEvent
import cn.gdou.edu.timetable.domain.LiveIslandEventKind
import cn.gdou.edu.timetable.domain.LiveIslandScheduleResolver

data class LiveIslandCapabilityStatus(
    val sdkInt: Int,
    val supportsNativeLiveUpdates: Boolean,
    val hasNotificationPermission: Boolean,
    val canPostPromotedNotifications: Boolean,
    val canScheduleExactAlarms: Boolean,
    val canDrawOverlays: Boolean,
    val hyperOs: HyperOsIslandStatus
)

data class LiveIslandPostResult(
    val posted: Boolean,
    val usedNativeAndroid16Style: Boolean,
    val canPostPromoted: Boolean,
    val hasPromotableCharacteristics: Boolean,
    val promotedOngoingGranted: Boolean,
    val attachedHyperOsFocusParam: Boolean,
    val hyperOsCanShowFocus: Boolean,
    val overlayShown: Boolean = false
)

/**
 * Builds and posts real-time class, exam, and schedule Live Island notifications:
 * - Uses an `IMPORTANCE_HIGH` silent channel so OEM island surfaces (HyperOS, ColorOS, OriginOS,
 *   One UI, stock Android 16) allow floating & island promotion without audible spam.
 * - On Android 16 (API 36+): uses native `Notification.ProgressStyle` + concise `setShortCriticalText`
 *   (<= 6 chars) + `android.requestPromotedOngoing=true` + native countdown chronometer.
 * - On Xiaomi HyperOS devices: additionally attaches Xiaomi's documented `miui.focus.param`
 *   (`param_v2` protocol 3 + `param_island`) + `miui.focus.pics` + `miui.focus.actions` extras and
 *   reports honest `canShowFocus` / `FLAG_PROMOTED_ONGOING` diagnostics.
 * - On Android 8.0–15 (API 26–35): gracefully degrades to a pinned lock-screen ongoing countdown
 *   notification with a live progress bar (plus HyperOS focus extras on Xiaomi devices).
 */
object LiveIslandNotificationManager {
    private const val LEGACY_CHANNEL_ID = "live_schedule_island"
    const val CHANNEL_ID = "live_schedule_island_v2"
    const val EXTRA_OPEN_TAB_INDEX = "extra_open_tab_index"
    const val EXTRA_REQUEST_PROMOTED_ONGOING = "android.requestPromotedOngoing"
    const val NOTIFICATION_ID_LIVE_ISLAND = 202630

    private const val TAG = "LiveIsland"

    fun ensureChannel(context: Context) {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        runCatching { manager.deleteNotificationChannel(LEGACY_CHANNEL_ID) }
        val channel = NotificationChannel(
            CHANNEL_ID,
            "实况灵动岛提醒（上课 / 考试 / 日程）",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "在系统灵动岛、流体云、超级岛、原子岛或锁屏实时展示上课、考试与日程倒计时和进度"
            setSound(null, null)
            enableVibration(false)
            setShowBadge(false)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        }
        manager.createNotificationChannel(channel)
    }

    fun inspectCapabilities(context: Context): LiveIslandCapabilityStatus {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val hasNotifPerm = hasNotificationPermission(context)
        val isApi36Plus = Build.VERSION.SDK_INT >= 36
        val canPromote = if (isApi36Plus) {
            runCatching { nm.canPostPromotedNotifications() }.getOrDefault(false)
        } else {
            false
        }
        val canExact = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
            runCatching { am?.canScheduleExactAlarms() ?: false }.getOrDefault(false)
        } else {
            true
        }
        val canDrawOverlays = hasOverlayPermission(context)
        val hyperOs = HyperOsFocusPayloadBuilder.inspectHyperOs(context)
        return LiveIslandCapabilityStatus(
            sdkInt = Build.VERSION.SDK_INT,
            supportsNativeLiveUpdates = isApi36Plus,
            hasNotificationPermission = hasNotifPerm,
            canPostPromotedNotifications = canPromote,
            canScheduleExactAlarms = canExact,
            canDrawOverlays = canDrawOverlays,
            hyperOs = hyperOs
        )
    }

    fun hasOverlayPermission(context: Context): Boolean =
        runCatching { Settings.canDrawOverlays(context) }.getOrDefault(false)

    fun openOverlayPermissionSettings(context: Context) {
        val intent = Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.parse("package:${context.packageName}")
        ).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { context.startActivity(intent) }.onFailure {
            openAppNotificationSettings(context)
        }
    }

    fun hasNotificationPermission(context: Context): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) return false
        }
        return NotificationManagerCompat.from(context).areNotificationsEnabled()
    }

    fun openPromotedNotificationSettings(context: Context) {
        val intents = buildList {
            if (Build.VERSION.SDK_INT >= 36) {
                add(
                    Intent(Settings.ACTION_APP_NOTIFICATION_PROMOTION_SETTINGS).apply {
                        putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                )
            }
            add(
                Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                    putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            )
            add(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                    data = Uri.fromParts("package", context.packageName, null)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            )
        }
        for (intent in intents) {
            val launched = runCatching {
                context.startActivity(intent)
                true
            }.getOrDefault(false)
            if (launched) return
        }
    }

    fun openAppNotificationSettings(context: Context) {
        val intents = listOf(
            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            },
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.fromParts("package", context.packageName, null)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        )
        for (intent in intents) {
            val launched = runCatching {
                context.startActivity(intent)
                true
            }.getOrDefault(false)
            if (launched) return
        }
    }

    fun openExactAlarmSettings(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val intent = Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM).apply {
                data = Uri.fromParts("package", context.packageName, null)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            runCatching { context.startActivity(intent) }.onFailure {
                openPromotedNotificationSettings(context)
            }
        } else {
            openPromotedNotificationSettings(context)
        }
    }

    fun postLiveEvent(
        context: Context,
        event: LiveIslandEvent,
        isPreview: Boolean = false
    ): LiveIslandPostResult {
        val caps = inspectCapabilities(context)
        if (!caps.hasNotificationPermission) {
            return LiveIslandPostResult(
                posted = false,
                usedNativeAndroid16Style = caps.supportsNativeLiveUpdates,
                canPostPromoted = caps.canPostPromotedNotifications,
                hasPromotableCharacteristics = false,
                promotedOngoingGranted = false,
                attachedHyperOsFocusParam = false,
                hyperOsCanShowFocus = caps.hyperOs.canShowFocus
            )
        }

        ensureChannel(context)
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

        val openIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(EXTRA_OPEN_TAB_INDEX, event.targetTabIndex)
        }
        val contentPendingIntent = PendingIntent.getActivity(
            context,
            NOTIFICATION_ID_LIVE_ISLAND,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val dismissIntent = Intent(context, LiveIslandReceiver::class.java).apply {
            action = LiveIslandReceiver.ACTION_DISMISS_CURRENT
            putExtra(LiveIslandReceiver.EXTRA_EVENT_KEY, event.eventKey)
            putExtra(LiveIslandReceiver.EXTRA_IS_PREVIEW, isPreview)
        }
        val dismissPendingIntent = PendingIntent.getBroadcast(
            context,
            NOTIFICATION_ID_LIVE_ISLAND + 1,
            dismissIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val iconRes = iconForKind(event.kind)
        val subText = buildSubText(event, isPreview)

        val hyperOsExtras = if (caps.hyperOs.isXiaomiHyperOs) {
            runCatching {
                HyperOsFocusPayloadBuilder.buildExtrasBundle(
                    context = context,
                    event = event,
                    iconRes = iconRes,
                    dismissPendingIntent = dismissPendingIntent,
                    isPreview = isPreview
                )
            }.getOrNull()
        } else {
            null
        }

        val (notification, usedApi36, promotable) = if (Build.VERSION.SDK_INT >= 36) {
            val built = buildAndroid16LiveNotification(
                context = context,
                event = event,
                iconRes = iconRes,
                subText = subText,
                isPreview = isPreview,
                contentPendingIntent = contentPendingIntent,
                dismissPendingIntent = dismissPendingIntent,
                extraBundle = hyperOsExtras
            )
            val isPromotable = runCatching { built.hasPromotableCharacteristics() }.getOrDefault(false)
            Triple(built, true, isPromotable)
        } else {
            val built = buildLegacyOngoingNotification(
                context = context,
                event = event,
                iconRes = iconRes,
                subText = subText,
                isPreview = isPreview,
                contentPendingIntent = contentPendingIntent,
                dismissPendingIntent = dismissPendingIntent,
                extraBundle = hyperOsExtras
            )
            Triple(built, false, false)
        }

        val posted = runCatching {
            nm.notify(NOTIFICATION_ID_LIVE_ISLAND, notification)
            true
        }.getOrElse { err ->
            Log.w(TAG, "Failed to post Live Island notification: ${err.message}")
            false
        }

        val promotedFlagGranted = if (posted && Build.VERSION.SDK_INT >= 36) {
            runCatching {
                nm.activeNotifications
                    .firstOrNull { it.id == NOTIFICATION_ID_LIVE_ISLAND }
                    ?.notification
                    ?.let { (it.flags and Notification.FLAG_PROMOTED_ONGOING) != 0 }
                    ?: false
            }.getOrDefault(false)
        } else {
            false
        }

        Log.d(
            TAG,
            "Posted Live Island: posted=$posted api36=$usedApi36 promotable=$promotable promotedFlag=$promotedFlagGranted canPostPromoted=${caps.canPostPromotedNotifications} hyperOs=${caps.hyperOs.isXiaomiHyperOs} canShowFocus=${caps.hyperOs.canShowFocus} pill='${event.shortCriticalText}'"
        )

        return LiveIslandPostResult(
            posted = posted,
            usedNativeAndroid16Style = usedApi36,
            canPostPromoted = caps.canPostPromotedNotifications,
            hasPromotableCharacteristics = promotable,
            promotedOngoingGranted = promotedFlagGranted,
            attachedHyperOsFocusParam = hyperOsExtras != null,
            hyperOsCanShowFocus = caps.hyperOs.canShowFocus
        )
    }

    fun buildNotificationForEvent(
        context: Context,
        event: LiveIslandEvent,
        isPreview: Boolean = false
    ): Notification {
        ensureChannel(context)
        val caps = inspectCapabilities(context)
        val openIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(EXTRA_OPEN_TAB_INDEX, event.targetTabIndex)
        }
        val contentPendingIntent = PendingIntent.getActivity(
            context,
            NOTIFICATION_ID_LIVE_ISLAND,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val dismissIntent = Intent(context, LiveIslandReceiver::class.java).apply {
            action = LiveIslandReceiver.ACTION_DISMISS_CURRENT
            putExtra(LiveIslandReceiver.EXTRA_EVENT_KEY, event.eventKey)
            putExtra(LiveIslandReceiver.EXTRA_IS_PREVIEW, isPreview)
        }
        val dismissPendingIntent = PendingIntent.getBroadcast(
            context,
            NOTIFICATION_ID_LIVE_ISLAND + 1,
            dismissIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val iconRes = iconForKind(event.kind)
        val subText = buildSubText(event, isPreview)
        val hyperOsExtras = if (caps.hyperOs.isXiaomiHyperOs) {
            runCatching {
                HyperOsFocusPayloadBuilder.buildExtrasBundle(
                    context = context,
                    event = event,
                    iconRes = iconRes,
                    dismissPendingIntent = dismissPendingIntent,
                    isPreview = isPreview
                )
            }.getOrNull()
        } else null

        return if (Build.VERSION.SDK_INT >= 36) {
            buildAndroid16LiveNotification(
                context = context,
                event = event,
                iconRes = iconRes,
                subText = subText,
                isPreview = isPreview,
                contentPendingIntent = contentPendingIntent,
                dismissPendingIntent = dismissPendingIntent,
                extraBundle = hyperOsExtras
            )
        } else {
            buildLegacyOngoingNotification(
                context = context,
                event = event,
                iconRes = iconRes,
                subText = subText,
                isPreview = isPreview,
                contentPendingIntent = contentPendingIntent,
                dismissPendingIntent = dismissPendingIntent,
                extraBundle = hyperOsExtras
            )
        }
    }

    fun cancelLiveNotification(context: Context) {
        runCatching {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.cancel(NOTIFICATION_ID_LIVE_ISLAND)
        }
    }

    private fun buildSubText(event: LiveIslandEvent, isPreview: Boolean): String {
        val phase = event.phaseLabel.ifBlank {
            when (event.kind) {
                LiveIslandEventKind.EXAM -> "实况考试"
                LiveIslandEventKind.COURSE -> "实况课程"
                LiveIslandEventKind.CUSTOM_EVENT -> "实况日程"
            }
        }
        val pct = "进度 ${event.progressPercent.coerceIn(0, 100)}%"
        return if (isPreview) "$phase · $pct · 预览" else "$phase · $pct"
    }

    private fun buildAndroid16LiveNotification(
        context: Context,
        event: LiveIslandEvent,
        iconRes: Int,
        subText: String,
        isPreview: Boolean,
        contentPendingIntent: PendingIntent,
        dismissPendingIntent: PendingIntent,
        extraBundle: Bundle?
    ): Notification {
        val dismissAction = Notification.Action.Builder(
            null,
            if (isPreview) "关闭预览" else "关闭本次",
            dismissPendingIntent
        ).build()

        val extras = Bundle().apply {
            putBoolean(EXTRA_REQUEST_PROMOTED_ONGOING, true)
            if (extraBundle != null) {
                putAll(extraBundle)
            }
        }

        val (prepColor, activeColor) = segmentColorsForKind(event.kind)
        val trackerIcon = runCatching {
            createProgressTrackerIcon(context, iconRes, activeColor)
        }.getOrNull()

        val progressStyle = Notification.ProgressStyle()
            .setStyledByProgress(true)
            .addProgressSegment(
                Notification.ProgressStyle.Segment(LiveIslandScheduleResolver.PREP_SEGMENT_WEIGHT)
                    .setColor(prepColor)
            )
            .addProgressSegment(
                Notification.ProgressStyle.Segment(LiveIslandScheduleResolver.ACTIVE_SEGMENT_WEIGHT)
                    .setColor(activeColor)
            )
            .addProgressPoint(
                Notification.ProgressStyle.Point(LiveIslandScheduleResolver.PREP_SEGMENT_WEIGHT)
                    .setColor(activeColor)
            )
            .setProgress(event.progressPercent.coerceIn(0, LiveIslandScheduleResolver.TOTAL_PROGRESS_MAX))
        if (trackerIcon != null) {
            progressStyle.setProgressTrackerIcon(trackerIcon)
        }

        val builder = Notification.Builder(context, CHANNEL_ID)
            .setSmallIcon(iconRes)
            .setContentTitle(event.notificationTitle)
            .setContentText(event.notificationBody)
            .setSubText(subText)
            .setOngoing(true)
            .setOnlyAlertOnce(!isPreview)
            .setCategory(Notification.CATEGORY_EVENT)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setShowWhen(false)
            .setUsesChronometer(false)
            .setShortCriticalText(event.shortCriticalText)
            .setStyle(progressStyle)
            .setContentIntent(contentPendingIntent)
            .addAction(dismissAction)
            .addExtras(extras)

        return builder.build()
    }

    private fun createProgressTrackerIcon(
        context: Context,
        drawableRes: Int,
        backgroundColor: Int
    ): Icon {
        val size = 72
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = backgroundColor
            style = Paint.Style.FILL
        }
        canvas.drawCircle(size / 2f, size / 2f, size / 2f, paint)
        val drawable = ContextCompat.getDrawable(context, drawableRes)?.mutate()
        if (drawable != null) {
            val pad = (size * 0.24f).toInt()
            drawable.setBounds(pad, pad, size - pad, size - pad)
            DrawableCompat.setTint(drawable, Color.WHITE)
            drawable.draw(canvas)
        }
        return Icon.createWithBitmap(bitmap)
    }

    private fun buildLegacyOngoingNotification(
        context: Context,
        event: LiveIslandEvent,
        iconRes: Int,
        subText: String,
        isPreview: Boolean,
        contentPendingIntent: PendingIntent,
        dismissPendingIntent: PendingIntent,
        extraBundle: Bundle?
    ): Notification {
        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(iconRes)
            .setContentTitle(event.notificationTitle)
            .setContentText(event.notificationBody)
            .setStyle(NotificationCompat.BigTextStyle().bigText(event.expandedBody))
            .setSubText(subText)
            .setOngoing(true)
            .setOnlyAlertOnce(!isPreview)
            .setCategory(NotificationCompat.CATEGORY_EVENT)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setShowWhen(false)
            .setUsesChronometer(false)
            .setProgress(
                LiveIslandScheduleResolver.TOTAL_PROGRESS_MAX,
                event.progressPercent.coerceIn(0, LiveIslandScheduleResolver.TOTAL_PROGRESS_MAX),
                false
            )
            .setContentIntent(contentPendingIntent)
            .addAction(0, if (isPreview) "关闭预览" else "关闭本次", dismissPendingIntent)

        if (extraBundle != null) {
            builder.addExtras(extraBundle)
        }
        return builder.build()
    }

    private fun iconForKind(kind: LiveIslandEventKind): Int = when (kind) {
        LiveIslandEventKind.EXAM -> R.drawable.ic_stat_live_exam
        LiveIslandEventKind.COURSE -> R.drawable.ic_stat_live_course
        LiveIslandEventKind.CUSTOM_EVENT -> R.drawable.ic_stat_live_event
    }

    private fun segmentColorsForKind(kind: LiveIslandEventKind): Pair<Int, Int> = when (kind) {
        LiveIslandEventKind.EXAM -> Color.parseColor("#FFB74D") to Color.parseColor("#E53935")
        LiveIslandEventKind.COURSE -> Color.parseColor("#64B5F6") to Color.parseColor("#0077A8")
        LiveIslandEventKind.CUSTOM_EVENT -> Color.parseColor("#81C784") to Color.parseColor("#2E7D32")
    }
}
