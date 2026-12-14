package cn.gdou.edu.timetable.domain

import cn.gdou.edu.timetable.data.local.AppSettings
import cn.gdou.edu.timetable.data.local.db.CourseEntity
import cn.gdou.edu.timetable.data.local.db.CustomScheduleEventEntity
import cn.gdou.edu.timetable.data.local.db.ExamEntity
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit

enum class LiveIslandEventKind {
    COURSE,
    EXAM,
    CUSTOM_EVENT
}

enum class LiveIslandPhase {
    UPCOMING,
    IN_PROGRESS
}

data class LiveIslandConfig(
    val enabled: Boolean = true,
    val courseEnabled: Boolean = true,
    val examEnabled: Boolean = true,
    val eventEnabled: Boolean = true,
    val courseLeadMinutes: Int = AppSettings.DEFAULT_LIVE_ISLAND_COURSE_LEAD_MINUTES,
    val examLeadMinutes: Int = AppSettings.DEFAULT_LIVE_ISLAND_EXAM_LEAD_MINUTES
) {
    companion object {
        fun fromSettings(settings: AppSettings): LiveIslandConfig = LiveIslandConfig(
            enabled = settings.liveIslandEnabled,
            courseEnabled = settings.liveIslandCourseEnabled,
            examEnabled = settings.liveIslandExamEnabled,
            eventEnabled = settings.liveIslandEventEnabled,
            courseLeadMinutes = settings.liveIslandCourseLeadMinutes,
            examLeadMinutes = settings.liveIslandExamLeadMinutes
        )
    }
}

/**
 * Fully resolved real-time event ready to be rendered into an Android 16 Live Update capsule
 * (ColorOS 16 流体云 / HyperOS 3 超级岛 / OriginOS 6 原子岛 / One UI Now Bar) or an Android 15-
 * pinned lock-screen countdown notification.
 */
data class LiveIslandEvent(
    val eventKey: String,
    val kind: LiveIslandEventKind,
    val phase: LiveIslandPhase,
    val name: String,
    val location: String,
    val extraDetail: String,
    val timeRangeText: String,
    val triggerStartMs: Long,
    val startMs: Long,
    val endMs: Long,
    val chronometerTargetMs: Long,
    val remainingMinutes: Int,
    /**
     * 0..100 unified progress across 2 segments:
     * - 0..30: preparation countdown window (`triggerStartMs` -> `startMs`)
     * - 30..100: active class / exam / event window (`startMs` -> `endMs`)
     */
    val progressPercent: Int,
    val shortCriticalText: String,
    val notificationTitle: String,
    val notificationBody: String,
    val expandedBody: String,
    val targetTabIndex: Int, // 0 = 日程, 1 = 考试
    val compactLocation: String = "",
    val phaseLabel: String = ""
)

data class LiveIslandResolution(
    val activeEvent: LiveIslandEvent?,
    val nextWakeupEpochMs: Long?
)

/**
 * Pure domain scheduler that selects the highest-priority active class, exam, or custom sticky
 * schedule event at [now], computes its 2-segment progress and concise island pill text, and
 * returns the exact next wakeup timestamp for AlarmManager.
 */
object LiveIslandScheduleResolver {
    const val PREP_SEGMENT_WEIGHT = 30
    const val ACTIVE_SEGMENT_WEIGHT = 70
    const val TOTAL_PROGRESS_MAX = PREP_SEGMENT_WEIGHT + ACTIVE_SEGMENT_WEIGHT

    private val SHANGHAI_ZONE = ZoneId.of("Asia/Shanghai")
    private val TIME_FMT = DateTimeFormatter.ofPattern("HH:mm")

    private data class CandidateWindow(
        val eventKey: String,
        val kind: LiveIslandEventKind,
        val priority: Int, // Lower value = higher priority: EXAM (0) > COURSE (1) > CUSTOM_EVENT (2)
        val name: String,
        val location: String,
        val extraDetail: String,
        val timeRangeText: String,
        val triggerStartMs: Long,
        val startMs: Long,
        val endMs: Long,
        val targetTabIndex: Int
    )

    fun resolve(
        now: ZonedDateTime,
        semesterStartDateIso: String,
        schedulePresetId: String,
        courses: List<CourseEntity>,
        exams: List<ExamEntity>,
        customEvents: List<CustomScheduleEventEntity>,
        config: LiveIslandConfig,
        dismissedEventKey: String = ""
    ): LiveIslandResolution {
        if (!config.enabled) {
            return LiveIslandResolution(activeEvent = null, nextWakeupEpochMs = null)
        }

        val zone = now.zone
        val nowMs = now.toInstant().toEpochMilli()
        val today = now.toLocalDate()
        val datesToScan = listOf(today, today.plusDays(1))
        val semesterStart = runCatching { LocalDate.parse(semesterStartDateIso.trim()) }.getOrNull()

        val candidates = mutableListOf<CandidateWindow>()

        // 1. Exams (priority 0)
        if (config.examEnabled) {
            val leadMs = config.examLeadMinutes.coerceIn(
                AppSettings.MIN_EXAM_LEAD_MINUTES,
                AppSettings.MAX_EXAM_LEAD_MINUTES
            ) * 60_000L
            for (exam in exams) {
                val parsed = TimetableExamMapper.parseExamDateTime(exam) ?: continue
                if (parsed.date !in datesToScan) continue
                val startMs = parsed.date.atTime(parsed.startTime).atZone(zone).toInstant().toEpochMilli()
                val endMs = parsed.date.atTime(parsed.endTime).atZone(zone).toInstant().toEpochMilli()
                if (endMs <= nowMs) continue
                val triggerMs = startMs - leadMs
                val roomText = listOf(exam.campus.trim(), exam.classroom.trim())
                    .filter { it.isNotBlank() }
                    .joinToString(" ")
                val seatText = exam.seatNumber.trim().takeIf { it.isNotBlank() }?.let { "座位 $it 号" }.orEmpty()
                val extra = listOf(seatText, exam.examName.trim(), exam.examMode.trim())
                    .filter { it.isNotBlank() }
                    .joinToString(" · ")
                candidates.add(
                    CandidateWindow(
                        eventKey = "EXAM|${parsed.date}|${exam.diffKey()}|${parsed.timeRangeText}",
                        kind = LiveIslandEventKind.EXAM,
                        priority = 0,
                        name = exam.courseName.ifBlank { "考试安排" },
                        location = roomText,
                        extraDetail = extra,
                        timeRangeText = parsed.timeRangeText,
                        triggerStartMs = triggerMs,
                        startMs = startMs,
                        endMs = endMs,
                        targetTabIndex = 1
                    )
                )
            }
        }

        // 2. Courses (priority 1)
        if (config.courseEnabled && semesterStart != null) {
            val leadMs = config.courseLeadMinutes.coerceIn(
                AppSettings.MIN_COURSE_LEAD_MINUTES,
                AppSettings.MAX_COURSE_LEAD_MINUTES
            ) * 60_000L
            for (date in datesToScan) {
                val daysDiff = ChronoUnit.DAYS.between(semesterStart, date)
                if (daysDiff < 0) continue
                val weekNumber = (daysDiff / 7L).toInt() + 1
                if (weekNumber !in 1..25) continue
                val dayOfWeek = date.dayOfWeek.value

                for (course in courses) {
                    if (course.dayOfWeek != dayOfWeek || !course.isActiveInWeek(weekNumber)) continue
                    val effectivePreset = resolveEffectivePresetForCourse(course, schedulePresetId)
                    val startPeriod = GdouPeriodSchedule.periodFor(course.startSection, effectivePreset)
                    val endPeriod = GdouPeriodSchedule.periodFor(course.endSection, effectivePreset)
                    val startMs = date.atTime(startPeriod.start).atZone(zone).toInstant().toEpochMilli()
                    val endMs = date.atTime(endPeriod.end).atZone(zone).toInstant().toEpochMilli()
                    if (endMs <= nowMs) continue
                    val triggerMs = startMs - leadMs
                    val sectionLabel = if (course.startSection == course.endSection) {
                        "第${course.startSection}节"
                    } else {
                        "第${course.startSection}-${course.endSection}节"
                    }
                    val extra = listOf(
                        course.teacher.trim().takeIf { it.isNotBlank() }?.let { "教师：$it" }.orEmpty(),
                        sectionLabel
                    ).filter { it.isNotBlank() }.joinToString(" · ")
                    candidates.add(
                        CandidateWindow(
                            eventKey = "COURSE|$date|${course.diffKey()}",
                            kind = LiveIslandEventKind.COURSE,
                            priority = 1,
                            name = course.courseName.ifBlank { "课程提醒" },
                            location = course.classroom.trim(),
                            extraDetail = extra,
                            timeRangeText = "${startPeriod.startText}-${endPeriod.endText}",
                            triggerStartMs = triggerMs,
                            startMs = startMs,
                            endMs = endMs,
                            targetTabIndex = 0
                        )
                    )
                }
            }
        }

        // 3. Custom sticky-note schedule events (priority 2)
        if (config.eventEnabled) {
            val leadMs = config.courseLeadMinutes.coerceIn(
                AppSettings.MIN_COURSE_LEAD_MINUTES,
                AppSettings.MAX_COURSE_LEAD_MINUTES
            ) * 60_000L
            for (event in customEvents) {
                val anchorDate = runCatching { LocalDate.parse(event.dateIso.trim()) }.getOrNull() ?: continue
                val startTime = parseLocalTime(event.startTime) ?: continue
                val endTime = parseLocalTime(event.endTime)?.takeIf { it.isAfter(startTime) }
                    ?: startTime.plusHours(1).let { if (it.isAfter(startTime)) it else LocalTime.of(23, 59) }

                for (date in datesToScan) {
                    val matchesDate = if (event.repeatWeekly) {
                        !date.isBefore(anchorDate) && date.dayOfWeek == anchorDate.dayOfWeek
                    } else {
                        date == anchorDate
                    }
                    if (!matchesDate) continue
                    val startMs = date.atTime(startTime).atZone(zone).toInstant().toEpochMilli()
                    val endMs = date.atTime(endTime).atZone(zone).toInstant().toEpochMilli()
                    if (endMs <= nowMs) continue
                    val triggerMs = startMs - leadMs
                    candidates.add(
                        CandidateWindow(
                            eventKey = "EVENT|$date|${event.id}|${event.startTime}-${event.endTime}",
                            kind = LiveIslandEventKind.CUSTOM_EVENT,
                            priority = 2,
                            name = event.title.ifBlank { "自定义日程" },
                            location = event.location.trim(),
                            extraDetail = event.note.trim(),
                            timeRangeText = "${startTime.format(TIME_FMT)}-${endTime.format(TIME_FMT)}",
                            triggerStartMs = triggerMs,
                            startMs = startMs,
                            endMs = endMs,
                            targetTabIndex = 0
                        )
                    )
                }
            }
        }

        val activeCandidate = candidates
            .filter { nowMs in it.triggerStartMs until it.endMs && it.eventKey != dismissedEventKey }
            .sortedWith(
                compareBy<CandidateWindow> { it.priority }
                    .thenBy { if (nowMs >= it.startMs) 0 else 1 } // Prefer already-in-progress within same priority
                    .thenBy { it.startMs }
            )
            .firstOrNull()

        val activeEvent = activeCandidate?.let { buildLiveEvent(it, nowMs) }

        val nextWakeup = computeNextWakeupMs(
            nowMs = nowMs,
            nowDate = today,
            zone = zone,
            active = activeCandidate,
            candidates = candidates,
            dismissedEventKey = dismissedEventKey
        )

        return LiveIslandResolution(activeEvent = activeEvent, nextWakeupEpochMs = nextWakeup)
    }

    /**
     * Builds a realistic interactive preview event so users can test how the Live Island /
     * Fluid Cloud / Hyper Island / Lock-Screen Chronometer looks on their phone immediately.
     */
    fun buildPreviewEvent(
        kind: LiveIslandEventKind,
        phase: LiveIslandPhase = LiveIslandPhase.UPCOMING,
        nowMs: Long = System.currentTimeMillis()
    ): LiveIslandEvent {
        val zone = SHANGHAI_ZONE
        val (triggerMs, startMs, endMs) = if (phase == LiveIslandPhase.UPCOMING) {
            val start = nowMs + 12 * 60_000L
            Triple(nowMs - 18 * 60_000L, start, start + 95 * 60_000L)
        } else {
            val start = nowMs - 35 * 60_000L
            Triple(start - 20 * 60_000L, start, nowMs + 60 * 60_000L)
        }
        val startLocal = java.time.Instant.ofEpochMilli(startMs).atZone(zone).toLocalTime()
        val endLocal = java.time.Instant.ofEpochMilli(endMs).atZone(zone).toLocalTime()
        val rangeText = "${startLocal.format(TIME_FMT)}-${endLocal.format(TIME_FMT)}"

        val candidate = when (kind) {
            LiveIslandEventKind.EXAM -> CandidateWindow(
                eventKey = "PREVIEW_EXAM",
                kind = LiveIslandEventKind.EXAM,
                priority = 0,
                name = "高等数学期末考试（预览）",
                location = "主教学楼 A201",
                extraDetail = "座位 18 号 · 闭卷笔试",
                timeRangeText = rangeText,
                triggerStartMs = triggerMs,
                startMs = startMs,
                endMs = endMs,
                targetTabIndex = 1
            )
            LiveIslandEventKind.CUSTOM_EVENT -> CandidateWindow(
                eventKey = "PREVIEW_EVENT",
                kind = LiveIslandEventKind.CUSTOM_EVENT,
                priority = 2,
                name = "小组项目讨论（预览）",
                location = "图书馆三楼研讨室",
                extraDetail = "携带笔记本与阶段汇报文档",
                timeRangeText = rangeText,
                triggerStartMs = triggerMs,
                startMs = startMs,
                endMs = endMs,
                targetTabIndex = 0
            )
            LiveIslandEventKind.COURSE -> CandidateWindow(
                eventKey = "PREVIEW_COURSE",
                kind = LiveIslandEventKind.COURSE,
                priority = 1,
                name = "数据结构与算法（预览）",
                location = "广学楼 302",
                extraDetail = "教师：林明远 · 第3-4节",
                timeRangeText = rangeText,
                triggerStartMs = triggerMs,
                startMs = startMs,
                endMs = endMs,
                targetTabIndex = 0
            )
        }
        return buildLiveEvent(candidate, nowMs)
    }

    private fun buildLiveEvent(candidate: CandidateWindow, nowMs: Long): LiveIslandEvent {
        val isInProgress = nowMs >= candidate.startMs
        val phase = if (isInProgress) LiveIslandPhase.IN_PROGRESS else LiveIslandPhase.UPCOMING
        val targetMs = if (isInProgress) candidate.endMs else candidate.startMs
        val remainingMs = (targetMs - nowMs).coerceAtLeast(0L)
        val remainingMinutes = ((remainingMs + 59_999L) / 60_000L).toInt().coerceAtLeast(1)

        val progress = if (!isInProgress) {
            val prepSpan = (candidate.startMs - candidate.triggerStartMs).coerceAtLeast(1L)
            val elapsed = (nowMs - candidate.triggerStartMs).coerceIn(0L, prepSpan)
            ((elapsed * PREP_SEGMENT_WEIGHT) / prepSpan).toInt().coerceIn(0, PREP_SEGMENT_WEIGHT)
        } else {
            val activeSpan = (candidate.endMs - candidate.startMs).coerceAtLeast(1L)
            val elapsed = (nowMs - candidate.startMs).coerceIn(0L, activeSpan)
            (PREP_SEGMENT_WEIGHT + (elapsed * ACTIVE_SEGMENT_WEIGHT) / activeSpan).toInt()
                .coerceIn(PREP_SEGMENT_WEIGHT, TOTAL_PROGRESS_MAX)
        }

        val compactLocation = compactLocationForPill(candidate.location)
        val shortCriticalText = buildIslandPillText(
            kind = candidate.kind,
            isInProgress = isInProgress,
            compactLocation = compactLocation,
            remainingMinutes = remainingMinutes
        )

        val titlePrefix = when (candidate.kind) {
            LiveIslandEventKind.EXAM -> if (isInProgress) "正在考试" else "即将考试"
            LiveIslandEventKind.COURSE -> if (isInProgress) "正在上课" else "即将上课"
            LiveIslandEventKind.CUSTOM_EVENT -> if (isInProgress) "日程进行中" else "即将开始"
        }
        // Put classroom right inside the bold headline so expanding Super Island shows room + course immediately
        val title = if (candidate.location.isNotBlank()) {
            "${candidate.location} · ${candidate.name}"
        } else {
            "$titlePrefix · ${candidate.name}"
        }

        val countdownPhrase = when (candidate.kind) {
            LiveIslandEventKind.EXAM -> if (isInProgress) "距交卷约 $remainingMinutes 分钟" else "$remainingMinutes 分钟后开考"
            LiveIslandEventKind.COURSE -> if (isInProgress) "距下课约 $remainingMinutes 分钟" else "$remainingMinutes 分钟后上课"
            LiveIslandEventKind.CUSTOM_EVENT -> if (isInProgress) "距结束约 $remainingMinutes 分钟" else "$remainingMinutes 分钟后开始"
        }

        val locationPrefix = when (candidate.kind) {
            LiveIslandEventKind.EXAM -> "考场："
            LiveIslandEventKind.COURSE -> "教室："
            LiveIslandEventKind.CUSTOM_EVENT -> "地点："
        }
        val locationSegment = candidate.location.takeIf { it.isNotBlank() }?.let { "$locationPrefix$it" }.orEmpty()

        val body = listOf(
            countdownPhrase,
            candidate.extraDetail.takeIf { it.isNotBlank() },
            candidate.timeRangeText.takeIf { it.isNotBlank() }
        ).filterNotNull().joinToString(" · ")

        val expandedBody = buildString {
            append(
                listOf(locationSegment, countdownPhrase, candidate.timeRangeText)
                    .filter { it.isNotBlank() }
                    .joinToString(" · ")
            )
            if (candidate.extraDetail.isNotBlank()) {
                append("\n")
                append(candidate.extraDetail)
            }
        }

        return LiveIslandEvent(
            eventKey = candidate.eventKey,
            kind = candidate.kind,
            phase = phase,
            name = candidate.name,
            location = candidate.location,
            extraDetail = candidate.extraDetail,
            timeRangeText = candidate.timeRangeText,
            triggerStartMs = candidate.triggerStartMs,
            startMs = candidate.startMs,
            endMs = candidate.endMs,
            chronometerTargetMs = targetMs,
            remainingMinutes = remainingMinutes,
            progressPercent = progress,
            shortCriticalText = shortCriticalText,
            notificationTitle = title,
            notificationBody = body,
            expandedBody = expandedBody,
            targetTabIndex = candidate.targetTabIndex,
            compactLocation = compactLocation,
            phaseLabel = titlePrefix
        )
    }

    /**
     * Compacts verbose classroom / exam room labels into an unmistakable short token
     * suitable for the collapsed Super Island capsule (e.g. "广学楼 302" -> "广学302",
     * "主教学楼 A201" -> "主楼A201", "钟海楼 02018" -> "钟海02018").
     */
    fun compactLocationForPill(rawLocation: String): String {
        var text = rawLocation.trim()
        if (text.isBlank()) return ""
        text = text.replace(Regex("^(湖光校区|海滨校区|阳江校区|霞山校区|主校区|东校区|西校区|南校区|北校区)\\s*"), "")
        text = text
            .replace("主教学楼", "主楼")
            .replace("第一教学楼", "一教")
            .replace("第二教学楼", "二教")
            .replace("第三教学楼", "三教")
            .replace("教学楼", "")
            .replace("综合实验楼", "实验")
            .replace("实验楼", "实验")
            .replace("多媒体教室", "")
            .replace("研讨室", "")
            .replace("教室", "")
        text = text.replace(Regex("(?<!主)楼\\s*([A-Za-z0-9])"), "$1")
        text = text.replace(Regex("\\s+"), "")
        return text.trim()
    }

    private fun buildIslandPillText(
        kind: LiveIslandEventKind,
        isInProgress: Boolean,
        compactLocation: String,
        remainingMinutes: Int
    ): String {
        val timeTag = if (remainingMinutes >= 60) {
            val h = remainingMinutes / 60
            val m = remainingMinutes % 60
            if (m == 0) "${h}h" else "${h}h${m}m"
        } else if (isInProgress) {
            "剩${remainingMinutes}分"
        } else {
            "${remainingMinutes}分"
        }

        if (compactLocation.isNotBlank()) {
            val full = "$compactLocation·$timeTag"
            if (visualWidthUnits(full) <= 14) return full

            val shortTimeTag = if (remainingMinutes >= 60) timeTag else "${remainingMinutes}分"
            val tighter = "$compactLocation·$shortTimeTag"
            if (visualWidthUnits(tighter) <= 14) return tighter

            val maxRoomUnits = (14 - visualWidthUnits("·$shortTimeTag")).coerceAtLeast(4)
            val trimmedRoom = trimToVisualUnits(compactLocation, maxRoomUnits)
            return "$trimmedRoom·$shortTimeTag"
        }

        return when (kind) {
            LiveIslandEventKind.EXAM -> if (!isInProgress) "${remainingMinutes}分后考" else "考剩${remainingMinutes}分"
            LiveIslandEventKind.COURSE -> if (!isInProgress) "${remainingMinutes}分上课" else "剩${remainingMinutes}分"
            LiveIslandEventKind.CUSTOM_EVENT -> if (!isInProgress) "${remainingMinutes}分后" else "剩${remainingMinutes}分"
        }.take(6)
    }

    private fun visualWidthUnits(text: String): Int =
        text.sumOf { ch -> if (ch.code > 0x7F && ch != '·') 2 else 1 }

    private fun trimToVisualUnits(text: String, maxUnits: Int): String {
        val sb = StringBuilder()
        var used = 0
        for (ch in text) {
            val w = if (ch.code > 0x7F && ch != '·') 2 else 1
            if (used + w > maxUnits) break
            sb.append(ch)
            used += w
        }
        return sb.toString()
    }

    private fun computeNextWakeupMs(
        nowMs: Long,
        nowDate: LocalDate,
        zone: ZoneId,
        active: CandidateWindow?,
        candidates: List<CandidateWindow>,
        dismissedEventKey: String
    ): Long? {
        val futureMilestones = mutableListOf<Long>()

        if (active != null) {
            val phaseTarget = if (nowMs < active.startMs) active.startMs else active.endMs
            val remainingMs = (phaseTarget - nowMs).coerceAtLeast(1_000L)
            // Tick every 1 minute when close to transition (<= 5 min), else every 2 minutes to refresh ProgressStyle & pill text
            val stepMs = if (remainingMs <= 5 * 60_000L) 60_000L else 120_000L
            futureMilestones.add(minOf(phaseTarget, nowMs + stepMs))
            futureMilestones.add(phaseTarget)
        }

        // Also wake up when any higher-priority (or next) non-dismissed event enters its trigger window
        for (c in candidates) {
            if (c.eventKey == dismissedEventKey) continue
            if (c.triggerStartMs > nowMs) {
                futureMilestones.add(c.triggerStartMs)
            } else if (c.startMs > nowMs) {
                futureMilestones.add(c.startMs)
            }
        }

        // Fallback daily morning refresh so multi-day future schedules are always picked up
        val tomorrowMorningMs = nowDate.plusDays(1)
            .atTime(LocalTime.of(6, 0))
            .atZone(zone)
            .toInstant()
            .toEpochMilli()
        if (tomorrowMorningMs > nowMs) {
            futureMilestones.add(tomorrowMorningMs)
        }

        return futureMilestones.filter { it > nowMs }.minOrNull()
    }

    private fun resolveEffectivePresetForCourse(course: CourseEntity, presetId: String): String {
        val isGuangxueOrMingde = course.classroom.contains("广学") || course.classroom.contains("明德")
        return if (presetId == GdouPeriodSchedule.PRESET_GDOU_STANDARD && isGuangxueOrMingde) {
            GdouPeriodSchedule.PRESET_GUANGXUE_MINGDE
        } else {
            presetId
        }
    }

    private fun parseLocalTime(raw: String): LocalTime? {
        val parts = raw.trim().split(":")
        if (parts.size < 2) return null
        val h = parts[0].toIntOrNull() ?: return null
        val m = parts[1].toIntOrNull() ?: return null
        return runCatching { LocalTime.of(h, m) }.getOrNull()
    }
}
