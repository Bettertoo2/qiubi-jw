package cn.gdou.edu.timetable.worker

import android.annotation.SuppressLint
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.text.TextUtils
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.DrawableCompat
import cn.gdou.edu.timetable.GdouApplication
import cn.gdou.edu.timetable.MainActivity
import cn.gdou.edu.timetable.R
import cn.gdou.edu.timetable.domain.LiveIslandEvent
import cn.gdou.edu.timetable.domain.LiveIslandEventKind
import cn.gdou.edu.timetable.domain.LiveIslandPhase
import cn.gdou.edu.timetable.domain.LiveIslandScheduleResolver
import kotlin.math.abs

/**
 * Renders an optional, user-consented Dynamic Island floating capsule around the top display
 * camera punch-hole using Android's standard `TYPE_APPLICATION_OVERLAY` window permission.
 *
 * Designed specifically so users on HyperOS / ColorOS / OriginOS / Android 8–16 devices whose
 * OEM ROM restricts third-party access to system islands still get a crisp, 120fps, punch-hole
 * aligned live class/exam/schedule capsule with tap-to-expand and zero idle battery drain.
 */
class LiveIslandOverlayService : Service() {

    private lateinit var windowManager: WindowManager
    private val mainHandler = Handler(Looper.getMainLooper())

    private var rootContainer: FrameLayout? = null
    private var windowParams: WindowManager.LayoutParams? = null

    private var pillContainer: LinearLayout? = null
    private var expandedContainer: LinearLayout? = null

    // Dynamic views updated every second while screen is interactive
    private var pillBadgeView: CircularProgressBadgeView? = null
    private var pillLeftLabel: TextView? = null
    private var pillCountdownText: TextView? = null

    private var expandedBadgeView: CircularProgressBadgeView? = null
    private var expandedPhaseChip: TextView? = null
    private var expandedTimeRange: TextView? = null
    private var expandedTitle: TextView? = null
    private var expandedCountdown: TextView? = null
    private var expandedCountdownHint: TextView? = null
    private var expandedLocation: TextView? = null
    private var expandedExtra: TextView? = null
    private var expandedProgressBar: DualSegmentProgressBarView? = null
    private var expandedProgressCaption: TextView? = null
    private var expandedOpenBtn: TextView? = null
    private var expandedDismissBtn: TextView? = null

    private var currentEvent: LiveIslandEvent? = null
    private var currentIsPreview: Boolean = false
    private var previewExpireAtMs: Long = 0L
    private var isExpanded: Boolean = false
    private var yOffsetDp: Int = 0
    private var triggeredPhaseRefresh: Boolean = false

    private val autoCollapseRunnable = Runnable {
        if (isExpanded) {
            setExpanded(false, animate = true)
        }
    }

    private val tickerRunnable = object : Runnable {
        override fun run() {
            val event = currentEvent ?: return
            val nowMs = System.currentTimeMillis()
            if (currentIsPreview && previewExpireAtMs > 0L && nowMs >= previewExpireAtMs) {
                stopOverlayAndCleanup()
                return
            }
            if (!currentIsPreview && nowMs >= event.endMs) {
                triggerSchedulerRefresh()
                stopOverlayAndCleanup()
                return
            }
            if (!currentIsPreview && event.phase == LiveIslandPhase.UPCOMING &&
                nowMs >= event.startMs && !triggeredPhaseRefresh
            ) {
                triggeredPhaseRefresh = true
                triggerSchedulerRefresh()
            }

            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
            if (pm == null || pm.isInteractive) {
                updateLiveCountdownAndProgress(event, nowMs)
            }
            mainHandler.postDelayed(this, 1_000L)
        }
    }

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action ?: ACTION_SHOW_OR_UPDATE
        val app = application as? GdouApplication
        yOffsetDp = app?.container?.settingsStore?.settings?.value?.liveIslandOverlayYOffsetDp ?: 0

        when (action) {
            ACTION_HIDE -> {
                stopOverlayAndCleanup()
                return START_NOT_STICKY
            }

            ACTION_UPDATE_OFFSET -> {
                val explicitOffset = intent?.getIntExtra(EXTRA_Y_OFFSET_DP, yOffsetDp) ?: yOffsetDp
                yOffsetDp = explicitOffset
                updateWindowPosition()
                return START_NOT_STICKY
            }

            ACTION_SHOW_OR_UPDATE -> {
                val event = activeEventSnapshot
                val isPreview = intent?.getBooleanExtra(EXTRA_IS_PREVIEW, activeIsPreviewSnapshot) ?: activeIsPreviewSnapshot
                val previewExpire = intent?.getLongExtra(EXTRA_PREVIEW_EXPIRE_MS, activePreviewExpireMsSnapshot)
                    ?: activePreviewExpireMsSnapshot

                if (event == null || !Settings.canDrawOverlays(this)) {
                    stopOverlayAndCleanup()
                    return START_NOT_STICKY
                }

                // Promote to foreground immediately reusing the same Live Island notification ID (zero duplicate notifications!)
                val fgNotification = LiveIslandNotificationManager.buildNotificationForEvent(
                    context = this,
                    event = event,
                    isPreview = isPreview
                )
                try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                        startForeground(
                            LiveIslandNotificationManager.NOTIFICATION_ID_LIVE_ISLAND,
                            fgNotification,
                            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                        )
                    } else {
                        startForeground(
                            LiveIslandNotificationManager.NOTIFICATION_ID_LIVE_ISLAND,
                            fgNotification
                        )
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Unable to enter foreground for overlay: ${e.message}")
                    stopOverlayAndCleanup()
                    return START_NOT_STICKY
                }

                val isNewEvent = currentEvent?.eventKey != event.eventKey || currentEvent?.phase != event.phase
                currentEvent = event
                currentIsPreview = isPreview
                previewExpireAtMs = previewExpire
                triggeredPhaseRefresh = false

                ensureOverlayAttached()
                bindEventContent(event, isPreview)
                updateWindowPosition()
                if (isNewEvent) {
                    animateEntryPop()
                }
                mainHandler.removeCallbacks(tickerRunnable)
                mainHandler.post(tickerRunnable)
                return START_NOT_STICKY
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        removeOverlayView()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun stopOverlayAndCleanup() {
        mainHandler.removeCallbacksAndMessages(null)
        removeOverlayView()
        runCatching {
            stopForeground(STOP_FOREGROUND_DETACH)
        }
        stopSelf()
    }

    private fun triggerSchedulerRefresh() {
        val app = application as? GdouApplication ?: return
        app.container.liveIslandScheduler.refreshAsync()
    }

    private fun dismissCurrentEvent() {
        val event = currentEvent
        val isPreview = currentIsPreview
        stopOverlayAndCleanup()
        val app = application as? GdouApplication ?: return
        if (isPreview) {
            app.container.liveIslandScheduler.dismissPreview()
        } else if (event != null) {
            app.container.liveIslandScheduler.dismissEventKey(event.eventKey, isPreview = false)
        }
    }

    private fun openAppTab(tabIndex: Int) {
        setExpanded(false, animate = false)
        val launch = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            putExtra(LiveIslandNotificationManager.EXTRA_OPEN_TAB_INDEX, tabIndex)
        }
        runCatching { startActivity(launch) }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun ensureOverlayAttached() {
        if (rootContainer != null) return

        val (cutoutWidthPx, _) = measureTopCutout()
        val cutoutGapPx = maxOf(dp(26), cutoutWidthPx + dp(7))
        val wingWidthPx = dp(60)

        val root = FrameLayout(this).apply {
            clipChildren = false
            clipToPadding = false
            setOnTouchListener { _, motionEvent ->
                if (motionEvent.action == MotionEvent.ACTION_OUTSIDE && isExpanded) {
                    setExpanded(false, animate = true)
                    true
                } else {
                    false
                }
            }
        }

        // ---- 1. Collapsed Compact Pill (strictly symmetric wings around front camera punch-hole!) ----
        val pill = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = createPillBackground(radiusDp = 17f, bgColor = Color.parseColor("#FF000000"), strokeColor = Color.parseColor("#33FFFFFF"))
            elevation = dp(8).toFloat()
            minimumHeight = dp(34)
            setPadding(dp(6), dp(4), dp(6), dp(4))
        }

        val leftWing = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(wingWidthPx, LinearLayout.LayoutParams.WRAP_CONTENT)
        }
        val leftBadge = CircularProgressBadgeView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(22), dp(22))
        }
        val leftLabel = TextView(this).apply {
            setTextColor(Color.parseColor("#F1F5F9"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginStart = dp(4)
            }
        }
        leftWing.addView(leftBadge)
        leftWing.addView(leftLabel)

        val cameraSpacer = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(cutoutGapPx, dp(1))
        }

        val rightWing = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(wingWidthPx, LinearLayout.LayoutParams.WRAP_CONTENT)
        }
        val rightCountdown = TextView(this).apply {
            setTextColor(Color.parseColor("#38BDF8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.MONOSPACE
            paint.isFakeBoldText = true
            maxLines = 1
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        rightWing.addView(rightCountdown)

        pill.addView(leftWing)
        pill.addView(cameraSpacer)
        pill.addView(rightWing)

        // Tap to expand, swipe up to dismiss, long-press to open app directly
        val touchSlop = ViewConfiguration.get(this).scaledTouchSlop
        var downY = 0f
        var downX = 0f
        var downTime = 0L
        var handledSwipe = false
        pill.setOnTouchListener { v, ev ->
            when (ev.action) {
                MotionEvent.ACTION_DOWN -> {
                    downX = ev.rawX
                    downY = ev.rawY
                    downTime = System.currentTimeMillis()
                    handledSwipe = false
                    v.animate().scaleX(0.95f).scaleY(0.95f).setDuration(90).start()
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dy = ev.rawY - downY
                    if (dy < -dp(26) && !handledSwipe) {
                        handledSwipe = true
                        v.animate().translationY(-dp(42).toFloat()).alpha(0f).setDuration(160)
                            .withEndAction { dismissCurrentEvent() }
                            .start()
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    v.animate().scaleX(1f).scaleY(1f).setDuration(120).start()
                    if (!handledSwipe) {
                        val dx = abs(ev.rawX - downX)
                        val dy = abs(ev.rawY - downY)
                        val elapsed = System.currentTimeMillis() - downTime
                        if (dx < touchSlop * 2 && dy < touchSlop * 2) {
                            if (elapsed >= 450L) {
                                openAppTab(currentEvent?.targetTabIndex ?: 0)
                            } else {
                                setExpanded(true, animate = true)
                            }
                        }
                    }
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    v.animate().scaleX(1f).scaleY(1f).setDuration(120).start()
                    true
                }
                else -> false
            }
        }

        // ---- 2. Expanded Rich Live Island Card ----
        val screenWidthPx = resources.displayMetrics.widthPixels
        val expandedWidthPx = minOf(screenWidthPx - dp(24), dp(352))
        val expanded = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = createPillBackground(
                radiusDp = 28f,
                bgColor = Color.parseColor("#FC050608"),
                strokeColor = Color.parseColor("#36FFFFFF")
            )
            elevation = dp(14).toFloat()
            setPadding(dp(16), computeExpandedTopPaddingPx(), dp(16), dp(14))
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(expandedWidthPx, FrameLayout.LayoutParams.WRAP_CONTENT).apply {
                gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            }
        }

        // Top Header Row: Badge + Phase/Title + Big Live Countdown
        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        val expBadge = CircularProgressBadgeView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(40))
        }
        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(11)
                marginEnd = dp(8)
            }
        }
        val metaRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val phaseChip = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            setPadding(dp(7), dp(2), dp(7), dp(2))
        }
        val timeRangeTv = TextView(this).apply {
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = dp(6) }
        }
        metaRow.addView(phaseChip)
        metaRow.addView(timeRangeTv)

        val expTitle = TextView(this).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(3) }
        }
        titleCol.addView(metaRow)
        titleCol.addView(expTitle)

        val countdownCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.END
        }
        val expCountdown = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f)
            typeface = Typeface.MONOSPACE
            paint.isFakeBoldText = true
            maxLines = 1
        }
        val expCountdownHint = TextView(this).apply {
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            maxLines = 1
        }
        countdownCol.addView(expCountdown)
        countdownCol.addView(expCountdownHint)

        headerRow.addView(expBadge)
        headerRow.addView(titleCol)
        headerRow.addView(countdownCol)

        // Location & Extra Detail
        val expLocation = TextView(this).apply {
            setTextColor(Color.parseColor("#E2E8F0"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        }
        val expExtra = TextView(this).apply {
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(2) }
        }

        // 2-Segment Live Progress Bar
        val expProgress = DualSegmentProgressBarView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(10)
            ).apply { topMargin = dp(11) }
        }
        val expProgressCaption = TextView(this).apply {
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(4) }
        }

        // Bottom Action Row
        val actionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
        }
        val openBtn = createActionPill("查看日程", Color.parseColor("#0077A8"), Color.WHITE).apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(34), 1.2f)
            setOnClickListener { openAppTab(currentEvent?.targetTabIndex ?: 0) }
        }
        val collapseBtn = createActionPill("收起", Color.parseColor("#24FFFFFF"), Color.parseColor("#E2E8F0")).apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(34), 0.85f).apply { marginStart = dp(8) }
            setOnClickListener { setExpanded(false, animate = true) }
        }
        val dismissBtn = createActionPill("关闭本次", Color.parseColor("#33EF4444"), Color.parseColor("#FCA5A5")).apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(34), 1f).apply { marginStart = dp(8) }
            setOnClickListener { dismissCurrentEvent() }
        }
        actionRow.addView(openBtn)
        actionRow.addView(collapseBtn)
        actionRow.addView(dismissBtn)

        expanded.addView(headerRow)
        expanded.addView(expLocation)
        expanded.addView(expExtra)
        expanded.addView(expProgress)
        expanded.addView(expProgressCaption)
        expanded.addView(actionRow)

        root.addView(
            pill,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT).apply {
                gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            }
        )
        root.addView(expanded)

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            x = 0
            y = computeOverlayY()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }

        try {
            windowManager.addView(root, params)
            rootContainer = root
            windowParams = params
            pillContainer = pill
            expandedContainer = expanded
            pillBadgeView = leftBadge
            pillLeftLabel = leftLabel
            pillCountdownText = rightCountdown
            expandedBadgeView = expBadge
            expandedPhaseChip = phaseChip
            expandedTimeRange = timeRangeTv
            expandedTitle = expTitle
            expandedCountdown = expCountdown
            expandedCountdownHint = expCountdownHint
            expandedLocation = expLocation
            expandedExtra = expExtra
            expandedProgressBar = expProgress
            expandedProgressCaption = expProgressCaption
            expandedOpenBtn = openBtn
            expandedDismissBtn = dismissBtn
        } catch (e: Exception) {
            Log.e(TAG, "Failed to attach Live Island overlay window: ${e.message}")
            stopOverlayAndCleanup()
        }
    }

    private fun bindEventContent(event: LiveIslandEvent, isPreview: Boolean) {
        val (prepColor, accentColor) = colorsForKind(event.kind)
        val iconRes = iconForKind(event.kind)

        pillBadgeView?.configure(iconRes, accentColor, event.progressPercent)
        val roomLabel = event.compactLocation.takeIf { it.isNotBlank() }?.take(6)
        pillLeftLabel?.text = roomLabel ?: when (event.kind) {
            LiveIslandEventKind.EXAM -> if (event.phase == LiveIslandPhase.IN_PROGRESS) "考中" else "考试"
            LiveIslandEventKind.COURSE -> if (event.phase == LiveIslandPhase.IN_PROGRESS) "课中" else "上课"
            LiveIslandEventKind.CUSTOM_EVENT -> if (event.phase == LiveIslandPhase.IN_PROGRESS) "进行" else "日程"
        }
        pillCountdownText?.setTextColor(accentColor)

        expandedBadgeView?.configure(iconRes, accentColor, event.progressPercent)
        expandedPhaseChip?.apply {
            text = when (event.kind) {
                LiveIslandEventKind.EXAM -> if (event.phase == LiveIslandPhase.IN_PROGRESS) "正在考试" else "即将考试"
                LiveIslandEventKind.COURSE -> if (event.phase == LiveIslandPhase.IN_PROGRESS) "正在上课" else "即将上课"
                LiveIslandEventKind.CUSTOM_EVENT -> if (event.phase == LiveIslandPhase.IN_PROGRESS) "日程进行中" else "即将开始"
            } + if (isPreview) " · 预览" else ""
            setTextColor(accentColor)
            background = createPillBackground(
                radiusDp = 8f,
                bgColor = Color.argb(46, Color.red(accentColor), Color.green(accentColor), Color.blue(accentColor)),
                strokeColor = Color.TRANSPARENT
            )
        }
        expandedTimeRange?.text = event.timeRangeText
        expandedTitle?.text = event.name
        expandedCountdown?.setTextColor(accentColor)
        expandedCountdownHint?.text = when (event.kind) {
            LiveIslandEventKind.EXAM -> if (event.phase == LiveIslandPhase.IN_PROGRESS) "距交卷" else "后开考"
            LiveIslandEventKind.COURSE -> if (event.phase == LiveIslandPhase.IN_PROGRESS) "距下课" else "后上课"
            LiveIslandEventKind.CUSTOM_EVENT -> if (event.phase == LiveIslandPhase.IN_PROGRESS) "距结束" else "后开始"
        }

        val locPrefix = when (event.kind) {
            LiveIslandEventKind.EXAM -> "考场："
            LiveIslandEventKind.COURSE -> "教室："
            LiveIslandEventKind.CUSTOM_EVENT -> "地点："
        }
        if (event.location.isNotBlank()) {
            expandedLocation?.visibility = View.VISIBLE
            expandedLocation?.text = "$locPrefix${event.location}"
        } else {
            expandedLocation?.visibility = View.GONE
        }
        if (event.extraDetail.isNotBlank()) {
            expandedExtra?.visibility = View.VISIBLE
            expandedExtra?.text = event.extraDetail
        } else {
            expandedExtra?.visibility = View.GONE
        }

        expandedProgressBar?.configure(prepColor, accentColor, event.progressPercent)
        expandedOpenBtn?.apply {
            text = if (event.kind == LiveIslandEventKind.EXAM) "查看考场" else "查看日程"
            background = createPillBackground(radiusDp = 17f, bgColor = accentColor, strokeColor = Color.TRANSPARENT)
        }
        expandedDismissBtn?.text = if (isPreview) "关闭预览" else "关闭本次"

        updateLiveCountdownAndProgress(event, System.currentTimeMillis())
    }

    private fun updateLiveCountdownAndProgress(event: LiveIslandEvent, nowMs: Long) {
        val remainingMs = (event.chronometerTargetMs - nowMs).coerceAtLeast(0L)
        val remainingMins = ((remainingMs + 59_999L) / 60_000L).toInt().coerceAtLeast(1)

        val dynamicProgress = if (nowMs < event.startMs) {
            val prepSpan = (event.startMs - event.triggerStartMs).coerceAtLeast(1L)
            val elapsed = (nowMs - event.triggerStartMs).coerceIn(0L, prepSpan)
            ((elapsed * LiveIslandScheduleResolver.PREP_SEGMENT_WEIGHT) / prepSpan).toInt()
                .coerceIn(0, LiveIslandScheduleResolver.PREP_SEGMENT_WEIGHT)
        } else {
            val activeSpan = (event.endMs - event.startMs).coerceAtLeast(1L)
            val elapsed = (nowMs - event.startMs).coerceIn(0L, activeSpan)
            (LiveIslandScheduleResolver.PREP_SEGMENT_WEIGHT +
                (elapsed * LiveIslandScheduleResolver.ACTIVE_SEGMENT_WEIGHT) / activeSpan).toInt()
                .coerceIn(LiveIslandScheduleResolver.PREP_SEGMENT_WEIGHT, LiveIslandScheduleResolver.TOTAL_PROGRESS_MAX)
        }

        val pillRight = if (remainingMins >= 60) {
            "${remainingMins / 60}h${remainingMins % 60}m"
        } else {
            "${dynamicProgress}%"
        }
        pillCountdownText?.text = pillRight
        expandedCountdown?.text = "${dynamicProgress}%"
        expandedCountdownHint?.text = when (event.kind) {
            LiveIslandEventKind.EXAM -> if (nowMs >= event.startMs) "剩 ${remainingMins} 分" else "${remainingMins} 分后考"
            LiveIslandEventKind.COURSE -> if (nowMs >= event.startMs) "剩 ${remainingMins} 分" else "${remainingMins} 分上课"
            LiveIslandEventKind.CUSTOM_EVENT -> if (nowMs >= event.startMs) "剩 ${remainingMins} 分" else "${remainingMins} 分后"
        }
        pillBadgeView?.updateProgress(dynamicProgress)
        expandedBadgeView?.updateProgress(dynamicProgress)
        expandedProgressBar?.updateProgress(dynamicProgress)

        val stageText = if (nowMs < event.startMs) "课前/考前准备阶段" else "实时进行中"
        expandedProgressCaption?.text = "$stageText · 进度 $dynamicProgress%"
    }

    private fun setExpanded(expand: Boolean, animate: Boolean) {
        if (isExpanded == expand) return
        isExpanded = expand
        mainHandler.removeCallbacks(autoCollapseRunnable)

        val pill = pillContainer ?: return
        val exp = expandedContainer ?: return

        if (expand) {
            pill.visibility = View.GONE
            exp.visibility = View.VISIBLE
            if (animate) {
                exp.pivotX = exp.layoutParams.width / 2f
                exp.pivotY = 0f
                exp.scaleX = 0.65f
                exp.scaleY = 0.55f
                exp.alpha = 0f
                exp.animate()
                    .scaleX(1f)
                    .scaleY(1f)
                    .alpha(1f)
                    .setDuration(240)
                    .setInterpolator(OvershootInterpolator(1.1f))
                    .start()
            } else {
                exp.scaleX = 1f
                exp.scaleY = 1f
                exp.alpha = 1f
            }
            mainHandler.postDelayed(autoCollapseRunnable, AUTO_COLLAPSE_MS)
        } else {
            if (animate) {
                exp.animate()
                    .scaleX(0.7f)
                    .scaleY(0.55f)
                    .alpha(0f)
                    .setDuration(150)
                    .setInterpolator(DecelerateInterpolator())
                    .withEndAction {
                        exp.visibility = View.GONE
                        pill.visibility = View.VISIBLE
                        pill.scaleX = 0.85f
                        pill.scaleY = 0.85f
                        pill.alpha = 0.6f
                        pill.animate().scaleX(1f).scaleY(1f).alpha(1f).setDuration(170)
                            .setInterpolator(OvershootInterpolator(1.15f))
                            .start()
                    }
                    .start()
            } else {
                exp.visibility = View.GONE
                pill.visibility = View.VISIBLE
                pill.scaleX = 1f
                pill.scaleY = 1f
                pill.alpha = 1f
            }
        }
    }

    private fun animateEntryPop() {
        val target = if (isExpanded) expandedContainer else pillContainer
        target?.apply {
            scaleX = 0.5f
            scaleY = 0.7f
            alpha = 0f
            animate()
                .scaleX(1f)
                .scaleY(1f)
                .alpha(1f)
                .setDuration(260)
                .setInterpolator(OvershootInterpolator(1.25f))
                .start()
        }
    }

    private fun updateWindowPosition() {
        val root = rootContainer ?: return
        val params = windowParams ?: return
        val newY = computeOverlayY()
        if (params.y != newY) {
            params.y = newY
            runCatching { windowManager.updateViewLayout(root, params) }
        }
        expandedContainer?.setPadding(dp(16), computeExpandedTopPaddingPx(), dp(16), dp(14))
    }

    private fun computeOverlayY(): Int {
        val (_, cutoutBottomPx) = measureTopCutout()
        val pillHeightPx = dp(34)
        // Align concentrically with the camera punch-hole band (e.g., 48dp cutout -> y = 11dp, bottom = 45dp)
        val autoBaseY = if (cutoutBottomPx > pillHeightPx) {
            (cutoutBottomPx - pillHeightPx - dp(3)).coerceAtLeast(dp(6))
        } else {
            dp(10)
        }
        return (autoBaseY + dp(yOffsetDp)).coerceAtLeast(dp(2))
    }

    /** Keeps expanded card content strictly below the top camera punch-hole while black top bezel absorbs it. */
    private fun computeExpandedTopPaddingPx(): Int {
        val (_, cutoutBottomPx) = measureTopCutout()
        val overlayTopPx = computeOverlayY()
        return (cutoutBottomPx - overlayTopPx + dp(2)).coerceIn(dp(14), dp(42))
    }

    /** Returns Pair(cutoutWidthPx, cutoutBottomPx) for the top camera punch-hole if present. */
    private fun measureTopCutout(): Pair<Int, Int> {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val cutout = runCatching {
                windowManager.currentWindowMetrics.windowInsets.displayCutout
            }.getOrNull()
            if (cutout != null) {
                val topRect = cutout.boundingRectTop
                val bottom = maxOf(topRect.bottom, cutout.safeInsetTop)
                if (bottom > 0) {
                    return topRect.width().coerceAtLeast(0) to bottom
                }
            }
        }
        return dp(22) to dp(44)
    }

    private fun removeOverlayView() {
        val root = rootContainer ?: return
        runCatching { windowManager.removeViewImmediate(root) }
        rootContainer = null
        windowParams = null
        pillContainer = null
        expandedContainer = null
        isExpanded = false
    }

    private fun createActionPill(label: String, bgColor: Int, textColor: Int): TextView =
        TextView(this).apply {
            text = label
            setTextColor(textColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            gravity = Gravity.CENTER
            background = createPillBackground(radiusDp = 17f, bgColor = bgColor, strokeColor = Color.TRANSPARENT)
        }

    private fun createPillBackground(radiusDp: Float, bgColor: Int, strokeColor: Int): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dpF(radiusDp)
            setColor(bgColor)
            if (strokeColor != Color.TRANSPARENT) {
                setStroke(dp(1), strokeColor)
            }
        }

    private fun colorsForKind(kind: LiveIslandEventKind): Pair<Int, Int> = when (kind) {
        LiveIslandEventKind.EXAM -> Color.parseColor("#FBBF24") to Color.parseColor("#FF5252")
        LiveIslandEventKind.COURSE -> Color.parseColor("#60A5FA") to Color.parseColor("#38BDF8")
        LiveIslandEventKind.CUSTOM_EVENT -> Color.parseColor("#86EFAC") to Color.parseColor("#4ADE80")
    }

    private fun iconForKind(kind: LiveIslandEventKind): Int = when (kind) {
        LiveIslandEventKind.EXAM -> R.drawable.ic_stat_live_exam
        LiveIslandEventKind.COURSE -> R.drawable.ic_stat_live_course
        LiveIslandEventKind.CUSTOM_EVENT -> R.drawable.ic_stat_live_event
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
    private fun dpF(value: Float): Float = value * resources.displayMetrics.density

    /** Compact circular icon badge surrounded by a live radial progress ring. */
    private class CircularProgressBadgeView(context: Context) : View(context) {
        private val density = context.resources.displayMetrics.density
        private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = Color.parseColor("#36FFFFFF")
            strokeWidth = 2.2f * density
        }
        private val arcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeWidth = 2.4f * density
        }
        private val arcRect = RectF()
        private var iconRes: Int = R.drawable.ic_stat_live_course
        private var accentColor: Int = Color.parseColor("#38BDF8")
        private var progress: Int = 0

        fun configure(iconRes: Int, accentColor: Int, progress: Int) {
            this.iconRes = iconRes
            this.accentColor = accentColor
            this.progress = progress.coerceIn(0, 100)
            bgPaint.color = Color.argb(46, Color.red(accentColor), Color.green(accentColor), Color.blue(accentColor))
            arcPaint.color = accentColor
            invalidate()
        }

        fun updateProgress(progress: Int) {
            val clamped = progress.coerceIn(0, 100)
            if (this.progress != clamped) {
                this.progress = clamped
                invalidate()
            }
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            val inset = arcPaint.strokeWidth / 2f + 1f
            arcRect.set(inset, inset, w - inset, h - inset)

            canvas.drawCircle(w / 2f, h / 2f, (minOf(w, h) / 2f) - inset, bgPaint)
            canvas.drawOval(arcRect, trackPaint)
            canvas.drawArc(arcRect, -90f, 360f * (progress / 100f), false, arcPaint)

            val d = ContextCompat.getDrawable(context, iconRes)?.mutate() ?: return
            DrawableCompat.setTint(d, Color.WHITE)
            val pad = (minOf(w, h) * 0.27f).toInt()
            d.setBounds(pad, pad, width - pad, height - pad)
            d.draw(canvas)
        }
    }

    /** 2-segment progress bar (Prep 30% + Active 70%) matching Android 16 Live Updates style. */
    private class DualSegmentProgressBarView(context: Context) : View(context) {
        private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#26FFFFFF") }
        private val prepPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#60A5FA") }
        private val activePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#38BDF8") }
        private val milestonePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
        private val rect = RectF()
        private var progress: Int = 0

        fun configure(prepColor: Int, activeColor: Int, progress: Int) {
            prepPaint.color = prepColor
            activePaint.color = activeColor
            this.progress = progress.coerceIn(0, 100)
            invalidate()
        }

        fun updateProgress(progress: Int) {
            val clamped = progress.coerceIn(0, 100)
            if (this.progress != clamped) {
                this.progress = clamped
                invalidate()
            }
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            val r = h / 2f

            rect.set(0f, 0f, w, h)
            canvas.drawRoundRect(rect, r, r, trackPaint)

            val splitX = w * (LiveIslandScheduleResolver.PREP_SEGMENT_WEIGHT / 100f)
            val fillX = w * (progress / 100f)

            if (fillX > 0f) {
                val prepEnd = minOf(fillX, splitX)
                rect.set(0f, 0f, prepEnd, h)
                canvas.drawRoundRect(rect, r, r, prepPaint)
            }
            if (fillX > splitX) {
                rect.set(splitX - r, 0f, fillX, h)
                canvas.drawRoundRect(rect, r, r, activePaint)
            }

            // Milestone dot at 30% (start bell boundary)
            canvas.drawCircle(splitX, h / 2f, h * 0.42f, milestonePaint)
        }
    }

    companion object {
        private const val TAG = "LiveIslandOverlay"
        private const val AUTO_COLLAPSE_MS = 12_000L

        const val ACTION_SHOW_OR_UPDATE = "cn.gdou.edu.timetable.overlay.SHOW_OR_UPDATE"
        const val ACTION_UPDATE_OFFSET = "cn.gdou.edu.timetable.overlay.UPDATE_OFFSET"
        const val ACTION_HIDE = "cn.gdou.edu.timetable.overlay.HIDE"
        const val EXTRA_IS_PREVIEW = "extra_is_preview"
        const val EXTRA_PREVIEW_EXPIRE_MS = "extra_preview_expire_ms"
        const val EXTRA_Y_OFFSET_DP = "extra_y_offset_dp"

        @Volatile
        private var activeEventSnapshot: LiveIslandEvent? = null

        @Volatile
        private var activeIsPreviewSnapshot: Boolean = false

        @Volatile
        private var activePreviewExpireMsSnapshot: Long = 0L

        fun showOrUpdate(
            context: Context,
            event: LiveIslandEvent,
            isPreview: Boolean,
            previewExpireAtMs: Long = 0L
        ): Boolean {
            if (!Settings.canDrawOverlays(context)) return false
            activeEventSnapshot = event
            activeIsPreviewSnapshot = isPreview
            activePreviewExpireMsSnapshot = previewExpireAtMs
            val intent = Intent(context, LiveIslandOverlayService::class.java).apply {
                action = ACTION_SHOW_OR_UPDATE
                putExtra(EXTRA_IS_PREVIEW, isPreview)
                putExtra(EXTRA_PREVIEW_EXPIRE_MS, previewExpireAtMs)
            }
            return runCatching {
                ContextCompat.startForegroundService(context, intent)
                true
            }.onFailure { err ->
                Log.w(TAG, "Failed to start LiveIslandOverlayService: ${err.message}")
            }.getOrDefault(false)
        }

        fun updateOffset(context: Context, offsetDp: Int) {
            if (activeEventSnapshot == null || !Settings.canDrawOverlays(context)) return
            val intent = Intent(context, LiveIslandOverlayService::class.java).apply {
                action = ACTION_UPDATE_OFFSET
                putExtra(EXTRA_Y_OFFSET_DP, offsetDp)
            }
            runCatching { context.startService(intent) }
        }

        fun hide(context: Context) {
            activeEventSnapshot = null
            activeIsPreviewSnapshot = false
            activePreviewExpireMsSnapshot = 0L
            runCatching {
                context.stopService(Intent(context, LiveIslandOverlayService::class.java))
            }
        }
    }
}
