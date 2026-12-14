package cn.gdou.edu.timetable.worker

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import cn.gdou.edu.timetable.data.local.AppSettingsStore
import cn.gdou.edu.timetable.data.local.SecureCredentialStore
import cn.gdou.edu.timetable.data.local.db.GdouDatabase
import cn.gdou.edu.timetable.domain.LiveIslandConfig
import cn.gdou.edu.timetable.domain.LiveIslandEventKind
import cn.gdou.edu.timetable.domain.LiveIslandPhase
import cn.gdou.edu.timetable.domain.LiveIslandScheduleResolver
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.ZoneId
import java.time.ZonedDateTime

/**
 * Coordinates Live Island evaluation and AlarmManager scheduling so upcoming/ongoing classes,
 * exams, and custom schedule notes appear on time in the status-bar island & lock screen and
 * disappear automatically once finished.
 */
class LiveIslandScheduler(
    private val appContext: Context,
    private val database: GdouDatabase,
    private val settingsStore: AppSettingsStore,
    private val credentialStore: SecureCredentialStore
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var previewActiveUntilMs: Long = 0L

    fun isPreviewActive(): Boolean = previewActiveUntilMs > System.currentTimeMillis()

    fun refreshAsync() {
        scope.launch {
            refreshNowAndScheduleNext()
        }
    }

    suspend fun refreshNowAndScheduleNext() = withContext(Dispatchers.IO) {
        val settings = settingsStore.settings.value
        val session = credentialStore.sessionState.value

        if (!session.isLoggedIn || !settings.liveIslandEnabled) {
            if (!isPreviewActive()) {
                LiveIslandOverlayService.hide(appContext)
                LiveIslandNotificationManager.cancelLiveNotification(appContext)
            }
            cancelScheduledAlarm()
            return@withContext
        }

        val now = ZonedDateTime.now(ZoneId.of("Asia/Shanghai"))
        val courses = database.courseDao().getCoursesForTermOnce(settings.selectedXnm, settings.selectedXqm)
        val exams = database.examDao().getExamsForTermOnce(settings.selectedXnm, settings.selectedXqm)
        val customEvents = database.customEventDao().getAllOnce()

        val dismissedKey = settingsStore.getDismissedLiveEventKey()
        val resolution = LiveIslandScheduleResolver.resolve(
            now = now,
            semesterStartDateIso = settings.semesterStartDate,
            schedulePresetId = settings.schedulePresetId,
            courses = courses,
            exams = exams,
            customEvents = customEvents,
            config = LiveIslandConfig.fromSettings(settings),
            dismissedEventKey = dismissedKey
        )

        if (resolution.activeEvent != null) {
            previewActiveUntilMs = 0L
            LiveIslandNotificationManager.postLiveEvent(
                context = appContext,
                event = resolution.activeEvent,
                isPreview = false
            )
            if (settings.liveIslandOverlayEnabled && LiveIslandNotificationManager.hasOverlayPermission(appContext)) {
                LiveIslandOverlayService.showOrUpdate(
                    context = appContext,
                    event = resolution.activeEvent,
                    isPreview = false
                )
            } else {
                LiveIslandOverlayService.hide(appContext)
            }
        } else if (!isPreviewActive()) {
            LiveIslandOverlayService.hide(appContext)
            LiveIslandNotificationManager.cancelLiveNotification(appContext)
        }

        val nextWakeup = resolution.nextWakeupEpochMs
        if (nextWakeup != null) {
            scheduleWakeupAlarm(nextWakeup)
        } else {
            cancelScheduledAlarm()
        }
    }

    fun showPreview(
        kind: LiveIslandEventKind,
        phase: LiveIslandPhase = LiveIslandPhase.UPCOMING
    ): LiveIslandPostResult {
        val nowMs = System.currentTimeMillis()
        val previewEvent = LiveIslandScheduleResolver.buildPreviewEvent(
            kind = kind,
            phase = phase,
            nowMs = nowMs
        )
        val result = LiveIslandNotificationManager.postLiveEvent(
            context = appContext,
            event = previewEvent,
            isPreview = true
        )
        val expireAt = nowMs + PREVIEW_TTL_MS
        val settings = settingsStore.settings.value
        val overlayShown = if (settings.liveIslandOverlayEnabled &&
            LiveIslandNotificationManager.hasOverlayPermission(appContext)
        ) {
            LiveIslandOverlayService.showOrUpdate(
                context = appContext,
                event = previewEvent,
                isPreview = true,
                previewExpireAtMs = expireAt
            )
        } else {
            false
        }
        if (result.posted || overlayShown) {
            previewActiveUntilMs = expireAt
            schedulePreviewCleanupAlarm(expireAt)
        }
        return result.copy(overlayShown = overlayShown)
    }

    fun updateOverlayOffset(offsetDp: Int) {
        LiveIslandOverlayService.updateOffset(appContext, offsetDp)
    }

    fun hideOverlayOnly() {
        LiveIslandOverlayService.hide(appContext)
    }

    fun dismissPreview() {
        previewActiveUntilMs = 0L
        cancelPreviewCleanupAlarm()
        LiveIslandOverlayService.hide(appContext)
        LiveIslandNotificationManager.cancelLiveNotification(appContext)
        refreshAsync()
    }

    fun dismissEventKey(eventKey: String, isPreview: Boolean) {
        if (isPreview) {
            dismissPreview()
            return
        }
        if (eventKey.isNotBlank()) {
            settingsStore.setDismissedLiveEventKey(eventKey)
        }
        LiveIslandOverlayService.hide(appContext)
        LiveIslandNotificationManager.cancelLiveNotification(appContext)
        refreshAsync()
    }

    fun cancelAll() {
        previewActiveUntilMs = 0L
        settingsStore.setDismissedLiveEventKey("")
        LiveIslandOverlayService.hide(appContext)
        LiveIslandNotificationManager.cancelLiveNotification(appContext)
        cancelScheduledAlarm()
        cancelPreviewCleanupAlarm()
    }

    private fun scheduleWakeupAlarm(triggerAtEpochMs: Long) {
        val am = appContext.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val pending = tickPendingIntent()
        val safeTrigger = triggerAtEpochMs.coerceAtLeast(System.currentTimeMillis() + 5_000L)
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                if (am.canScheduleExactAlarms()) {
                    am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, safeTrigger, pending)
                } else {
                    am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, safeTrigger, pending)
                }
            } else {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, safeTrigger, pending)
            }
        }.onFailure { err ->
            Log.w(TAG, "Failed to schedule Live Island wakeup alarm: ${err.message}")
        }
    }

    private fun cancelScheduledAlarm() {
        val am = appContext.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        runCatching { am.cancel(tickPendingIntent()) }
    }

    private fun schedulePreviewCleanupAlarm(triggerAtEpochMs: Long) {
        val am = appContext.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        runCatching {
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtEpochMs, previewCleanupPendingIntent())
        }
    }

    private fun cancelPreviewCleanupAlarm() {
        val am = appContext.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        runCatching { am.cancel(previewCleanupPendingIntent()) }
    }

    private fun tickPendingIntent(): PendingIntent {
        val intent = Intent(appContext, LiveIslandReceiver::class.java).apply {
            action = LiveIslandReceiver.ACTION_TICK
        }
        return PendingIntent.getBroadcast(
            appContext,
            REQ_CODE_TICK,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun previewCleanupPendingIntent(): PendingIntent {
        val intent = Intent(appContext, LiveIslandReceiver::class.java).apply {
            action = LiveIslandReceiver.ACTION_CLEANUP_PREVIEW
        }
        return PendingIntent.getBroadcast(
            appContext,
            REQ_CODE_PREVIEW_CLEANUP,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    companion object {
        private const val TAG = "LiveIsland"
        private const val REQ_CODE_TICK = 202631
        private const val REQ_CODE_PREVIEW_CLEANUP = 202632
        private const val PREVIEW_TTL_MS = 2 * 60_000L
    }
}
