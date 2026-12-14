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
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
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
    val canScheduleExactAlarms: Boolean
)

data class LiveIslandPostResult(
    val posted: Boolean,
    val usedNativeAndroid16Style: Boolean,
    val canPostPromoted: Boolean,
    val hasPromotableCharacteristics: Boolean
)

/**
 * Builds and posts real-time class, exam, and schedule Live Island notifications:
 * - On Android 16 (API 36+): uses native `Notification.ProgressStyle` + `setShortCriticalText` +
 *   `android.requestPromotedOngoing=true` + native countdown chronometer so ColorOS 16 流体云,
 *   HyperOS 3 超级岛, OriginOS 6 原子岛, One UI 8+ Now Bar, and stock Android 16 render it
 *   directly in the status-bar island capsule and lock screen without requiring OEM whitelists.
 * - On Android 8.0–15 (API 26–35): gracefully degrades to a pinned lock-screen ongoing countdown
 *   notification with a live progress bar.
 */
object LiveIslandNotificationManager {
    const val CHANNEL_ID = "live_schedule_island"
    const val EXTRA_OPEN_TAB_INDEX = "extra_open_tab_index"
    const val EXTRA_REQUEST_PROMOTED_ONGOING = "android.requestPromotedOngoing"
    const val NOTIFICATION_ID_LIVE_ISLAND = 202630

    private const val TAG = "LiveIsland"

    fun ensureChannel(context: Context) {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            "实况灵动岛提醒（上课 / 考试 / 日程）",
            NotificationManager.IMPORTANCE_DEFAULT
        ).apply {
            description = "在系统灵动岛、流体云、原子岛或锁屏实时展示上课、考试与日程倒计时和进度"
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
        return LiveIslandCapabilityStatus(
            sdkInt = Build.VERSION.SDK_INT,
            supportsNativeLiveUpdates = isApi36Plus,
            hasNotificationPermission = hasNotifPerm,
            canPostPromotedNotifications = canPromote,
            canScheduleExactAlarms = canExact
        )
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
                hasPromotableCharacteristics = false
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
        val subText = if (isPreview) {
            "实况预览"
        } else {
            when (event.kind) {
                LiveIslandEventKind.EXAM -> "实况考试"
                LiveIslandEventKind.COURSE -> "实况课程"
                LiveIslandEventKind.CUSTOM_EVENT -> "实况日程"
            }
        }

        val (notification, usedApi36, promotable) = if (Build.VERSION.SDK_INT >= 36) {
            val built = buildAndroid16LiveNotification(
                context = context,
                event = event,
                iconRes = iconRes,
                subText = subText,
                isPreview = isPreview,
                contentPendingIntent = contentPendingIntent,
                dismissPendingIntent = dismissPendingIntent
            )
            val isPromotable = runCatching { built.hasPromotableCharacteristics() }.getOrDefault(false)
            Log.d(
                TAG,
                "Built Android 16 Live Update: kind=${event.kind} phase=${event.phase} progress=${event.progressPercent} pill='${event.shortCriticalText}' promotable=$isPromotable canPostPromoted=${caps.canPostPromotedNotifications}"
            )
            Triple(built, true, isPromotable)
        } else {
            val built = buildLegacyOngoingNotification(
                context = context,
                event = event,
                iconRes = iconRes,
                subText = subText,
                isPreview = isPreview,
                contentPendingIntent = contentPendingIntent,
                dismissPendingIntent = dismissPendingIntent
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

        return LiveIslandPostResult(
            posted = posted,
            usedNativeAndroid16Style = usedApi36,
            canPostPromoted = caps.canPostPromotedNotifications,
            hasPromotableCharacteristics = promotable
        )
    }

    fun cancelLiveNotification(context: Context) {
        runCatching {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.cancel(NOTIFICATION_ID_LIVE_ISLAND)
        }
    }

    private fun buildAndroid16LiveNotification(
        context: Context,
        event: LiveIslandEvent,
        iconRes: Int,
        subText: String,
        isPreview: Boolean,
        contentPendingIntent: PendingIntent,
        dismissPendingIntent: PendingIntent
    ): Notification {
        val (prepColor, activeColor) = segmentColorsForKind(event.kind)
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

        val dismissAction = Notification.Action.Builder(
            null,
            if (isPreview) "关闭预览" else "关闭本次",
            dismissPendingIntent
        ).build()

        val extras = Bundle().apply {
            putBoolean(EXTRA_REQUEST_PROMOTED_ONGOING, true)
        }

        return Notification.Builder(context, CHANNEL_ID)
            .setSmallIcon(iconRes)
            .setContentTitle(event.notificationTitle)
            .setContentText(event.notificationBody)
            .setSubText(subText)
            .setOngoing(true)
            .setOnlyAlertOnce(!isPreview)
            .setCategory(Notification.CATEGORY_EVENT)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setWhen(event.chronometerTargetMs)
            .setShowWhen(true)
            .setUsesChronometer(true)
            .setChronometerCountDown(true)
            .setShortCriticalText(event.shortCriticalText)
            .setStyle(progressStyle)
            .setContentIntent(contentPendingIntent)
            .addAction(dismissAction)
            .addExtras(extras)
            .build()
    }

    private fun buildLegacyOngoingNotification(
        context: Context,
        event: LiveIslandEvent,
        iconRes: Int,
        subText: String,
        isPreview: Boolean,
        contentPendingIntent: PendingIntent,
        dismissPendingIntent: PendingIntent
    ): Notification {
        return NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(iconRes)
            .setContentTitle(event.notificationTitle)
            .setContentText(event.notificationBody)
            .setStyle(NotificationCompat.BigTextStyle().bigText(event.expandedBody))
            .setSubText(subText)
            .setOngoing(true)
            .setOnlyAlertOnce(!isPreview)
            .setCategory(NotificationCompat.CATEGORY_EVENT)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setWhen(event.chronometerTargetMs)
            .setShowWhen(true)
            .setUsesChronometer(true)
            .setChronometerCountDown(true)
            .setProgress(
                LiveIslandScheduleResolver.TOTAL_PROGRESS_MAX,
                event.progressPercent.coerceIn(0, LiveIslandScheduleResolver.TOTAL_PROGRESS_MAX),
                false
            )
            .setContentIntent(contentPendingIntent)
            .addAction(0, if (isPreview) "关闭预览" else "关闭本次", dismissPendingIntent)
            .build()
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
