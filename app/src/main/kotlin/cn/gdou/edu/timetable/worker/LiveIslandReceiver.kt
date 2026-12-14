package cn.gdou.edu.timetable.worker

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import cn.gdou.edu.timetable.GdouApplication
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Handles AlarmManager ticks, user manual dismissals from the Live Island action button,
 * preview auto-cleanup, and system boot/time-change events to keep live class/exam reminders armed.
 */
class LiveIslandReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val app = context.applicationContext as? GdouApplication ?: return
        val scheduler = app.container.liveIslandScheduler
        val action = intent?.action.orEmpty()

        when (action) {
            ACTION_DISMISS_CURRENT -> {
                val eventKey = intent?.getStringExtra(EXTRA_EVENT_KEY).orEmpty()
                val isPreview = intent?.getBooleanExtra(EXTRA_IS_PREVIEW, false) == true
                scheduler.dismissEventKey(eventKey, isPreview)
            }

            ACTION_CLEANUP_PREVIEW -> {
                scheduler.dismissPreview()
            }

            ACTION_TICK,
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_TIME_CHANGED,
            Intent.ACTION_TIMEZONE_CHANGED,
            Intent.ACTION_MY_PACKAGE_REPLACED -> {
                val pendingResult = goAsync()
                CoroutineScope(Dispatchers.IO).launch {
                    try {
                        scheduler.refreshNowAndScheduleNext()
                    } finally {
                        pendingResult.finish()
                    }
                }
            }
        }
    }

    companion object {
        const val ACTION_TICK = "cn.gdou.edu.timetable.action.LIVE_ISLAND_TICK"
        const val ACTION_DISMISS_CURRENT = "cn.gdou.edu.timetable.action.LIVE_ISLAND_DISMISS"
        const val ACTION_CLEANUP_PREVIEW = "cn.gdou.edu.timetable.action.LIVE_ISLAND_CLEANUP_PREVIEW"
        const val EXTRA_EVENT_KEY = "extra_event_key"
        const val EXTRA_IS_PREVIEW = "extra_is_preview"
    }
}
