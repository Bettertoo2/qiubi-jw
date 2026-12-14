package cn.gdou.edu.timetable.domain

import cn.gdou.edu.timetable.data.local.db.CourseEntity
import cn.gdou.edu.timetable.data.local.db.CustomScheduleEventEntity
import cn.gdou.edu.timetable.data.local.db.ExamEntity
import cn.gdou.edu.timetable.worker.HyperOsFocusPayloadBuilder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime

class LiveIslandScheduleResolverTest {
    private val zone = ZoneId.of("Asia/Shanghai")
    private val semesterStart = "2026-09-07" // Monday of Week 1

    private fun sampleCourse(
        name: String = "数据结构与算法",
        classroom: String = "主楼302",
        dayOfWeek: Int = 1,
        startSection: Int = 1,
        endSection: Int = 2,
        weeksCsv: String = "1,2,3"
    ) = CourseEntity(
        id = 1L,
        xnm = "2026",
        xqm = "3",
        courseCode = "CS101",
        courseName = name,
        teacher = "林老师",
        classroom = classroom,
        campus = "湖光校区",
        dayOfWeek = dayOfWeek,
        startSection = startSection,
        endSection = endSection,
        weeksRaw = "1-3周",
        weeksCsv = weeksCsv,
        credits = "3.0",
        courseNature = "必修",
        classGroup = "计科1班",
        assessmentType = "考试",
        colorIndex = 0
    )

    private fun sampleExam(
        name: String = "高等数学",
        rawTime: String = "2026-09-07(08:30-10:30)",
        classroom: String = "主楼A201",
        seat: String = "18"
    ) = ExamEntity(
        id = 10L,
        xnm = "2026",
        xqm = "3",
        courseCode = "MATH101",
        courseName = name,
        examName = "期末考试",
        examTimeRaw = rawTime,
        startTimestamp = null,
        classroom = classroom,
        campus = "湖光校区",
        seatNumber = seat,
        credits = "4.0",
        examMode = "闭卷",
        classGroup = "计科1班",
        isCustom = false
    )

    private fun sampleStickyEvent(
        id: Long = 20L,
        title: String = "小组讨论",
        dateIso: String = "2026-09-07",
        startTime: String = "08:10",
        endTime: String = "09:45",
        repeatWeekly: Boolean = false
    ) = CustomScheduleEventEntity(
        id = id,
        title = title,
        dateIso = dateIso,
        startTime = startTime,
        endTime = endTime,
        location = "图书馆305",
        note = "带电脑",
        stickyColorIndex = 0,
        repeatWeekly = repeatWeekly
    )

    @Test
    fun customCourseLeadMinutes_controlsExactTriggerWindowAndPhases() {
        val course = sampleCourse() // Section 1-2 on standard schedule: 08:10 - 09:45
        val config = LiveIslandConfig(
            enabled = true,
            courseEnabled = true,
            examEnabled = true,
            eventEnabled = true,
            courseLeadMinutes = 35
        )

        // 36 minutes before 08:10 -> 07:34: not yet active, wakeup scheduled at 07:35
        val beforeTrigger = ZonedDateTime.of(LocalDate.of(2026, 9, 7), LocalTime.of(7, 34), zone)
        val resBefore = LiveIslandScheduleResolver.resolve(
            now = beforeTrigger,
            semesterStartDateIso = semesterStart,
            schedulePresetId = GdouPeriodSchedule.PRESET_GDOU_STANDARD,
            courses = listOf(course),
            exams = emptyList(),
            customEvents = emptyList(),
            config = config
        )
        assertNull(resBefore.activeEvent)
        val expectedTriggerMs = ZonedDateTime.of(LocalDate.of(2026, 9, 7), LocalTime.of(7, 35), zone)
            .toInstant().toEpochMilli()
        assertEquals(expectedTriggerMs, resBefore.nextWakeupEpochMs)

        // 15 minutes before 08:10 -> 07:55: UPCOMING phase, progress inside 0..30
        val duringLead = ZonedDateTime.of(LocalDate.of(2026, 9, 7), LocalTime.of(7, 55), zone)
        val resUpcoming = LiveIslandScheduleResolver.resolve(
            now = duringLead,
            semesterStartDateIso = semesterStart,
            schedulePresetId = GdouPeriodSchedule.PRESET_GDOU_STANDARD,
            courses = listOf(course),
            exams = emptyList(),
            customEvents = emptyList(),
            config = config
        )
        val upcoming = resUpcoming.activeEvent
        assertNotNull(upcoming)
        assertEquals(LiveIslandEventKind.COURSE, upcoming!!.kind)
        assertEquals(LiveIslandPhase.UPCOMING, upcoming.phase)
        assertEquals(15, upcoming.remainingMinutes)
        assertTrue(upcoming.progressPercent in 1..30)
        assertTrue("shortCriticalText should include room: ${upcoming.shortCriticalText}", upcoming.shortCriticalText.contains("主楼302"))
        assertTrue(upcoming.notificationTitle.contains("主楼302"))
        assertEquals("即将上课", upcoming.phaseLabel)

        // During class at 08:50: IN_PROGRESS phase, progress inside 30..100
        val duringClass = ZonedDateTime.of(LocalDate.of(2026, 9, 7), LocalTime.of(8, 50), zone)
        val resInClass = LiveIslandScheduleResolver.resolve(
            now = duringClass,
            semesterStartDateIso = semesterStart,
            schedulePresetId = GdouPeriodSchedule.PRESET_GDOU_STANDARD,
            courses = listOf(course),
            exams = emptyList(),
            customEvents = emptyList(),
            config = config
        )
        val active = resInClass.activeEvent
        assertNotNull(active)
        assertEquals(LiveIslandPhase.IN_PROGRESS, active!!.phase)
        assertEquals(55, active.remainingMinutes)
        assertTrue(active.progressPercent in 31..99)
        assertEquals("正在上课", active.phaseLabel)
        assertTrue(active.notificationTitle.contains("主楼302"))

        // Right after class ends at 09:46: auto-dismissed (null active event)
        val afterClass = ZonedDateTime.of(LocalDate.of(2026, 9, 7), LocalTime.of(9, 46), zone)
        val resAfter = LiveIslandScheduleResolver.resolve(
            now = afterClass,
            semesterStartDateIso = semesterStart,
            schedulePresetId = GdouPeriodSchedule.PRESET_GDOU_STANDARD,
            courses = listOf(course),
            exams = emptyList(),
            customEvents = emptyList(),
            config = config
        )
        assertNull(resAfter.activeEvent)
    }

    @Test
    fun priorityOrder_examOverridesCourse_courseOverridesCustomEvent() {
        val now = ZonedDateTime.of(LocalDate.of(2026, 9, 7), LocalTime.of(8, 15), zone)
        val course = sampleCourse()
        val exam = sampleExam(rawTime = "2026-09-07(08:30-10:30)")
        val sticky = sampleStickyEvent(dateIso = "2026-09-07", startTime = "08:10", endTime = "09:45")
        val config = LiveIslandConfig(courseLeadMinutes = 20, examLeadMinutes = 60)

        // Exam vs Course vs Sticky -> Exam wins
        val resExam = LiveIslandScheduleResolver.resolve(
            now = now,
            semesterStartDateIso = semesterStart,
            schedulePresetId = GdouPeriodSchedule.PRESET_GDOU_STANDARD,
            courses = listOf(course),
            exams = listOf(exam),
            customEvents = listOf(sticky),
            config = config
        )
        assertEquals(LiveIslandEventKind.EXAM, resExam.activeEvent?.kind)
        assertEquals(1, resExam.activeEvent?.targetTabIndex)
        assertTrue(resExam.activeEvent!!.expandedBody.contains("座位 18 号"))

        // Course vs Sticky -> Course wins
        val resCourse = LiveIslandScheduleResolver.resolve(
            now = now,
            semesterStartDateIso = semesterStart,
            schedulePresetId = GdouPeriodSchedule.PRESET_GDOU_STANDARD,
            courses = listOf(course),
            exams = emptyList(),
            customEvents = listOf(sticky),
            config = config
        )
        assertEquals(LiveIslandEventKind.COURSE, resCourse.activeEvent?.kind)
    }

    @Test
    fun customExamLeadMinutes_andWeeklyRepeatingStickyEvent_andDismissalWork() {
        val exam = sampleExam(rawTime = "2026-09-07(14:00-16:00)")
        val nowExam = ZonedDateTime.of(LocalDate.of(2026, 9, 7), LocalTime.of(12, 10), zone)
        // With 120-minute custom exam lead time, 12:10 is 110 min before 14:00 -> active!
        val resExam = LiveIslandScheduleResolver.resolve(
            now = nowExam,
            semesterStartDateIso = semesterStart,
            schedulePresetId = GdouPeriodSchedule.PRESET_GDOU_STANDARD,
            courses = emptyList(),
            exams = listOf(exam),
            customEvents = emptyList(),
            config = LiveIslandConfig(examLeadMinutes = 120)
        )
        assertNotNull(resExam.activeEvent)
        assertEquals(110, resExam.activeEvent!!.remainingMinutes)

        // Dismissing that exact eventKey suppresses it cleanly
        val dismissed = LiveIslandScheduleResolver.resolve(
            now = nowExam,
            semesterStartDateIso = semesterStart,
            schedulePresetId = GdouPeriodSchedule.PRESET_GDOU_STANDARD,
            courses = emptyList(),
            exams = listOf(exam),
            customEvents = emptyList(),
            config = LiveIslandConfig(examLeadMinutes = 120),
            dismissedEventKey = resExam.activeEvent.eventKey
        )
        assertNull(dismissed.activeEvent)

        // Weekly repeating custom event on Week 2 Monday (2026-09-14)
        val weekly = sampleStickyEvent(
            dateIso = "2026-09-07",
            startTime = "19:00",
            endTime = "20:00",
            repeatWeekly = true
        )
        val week2Now = ZonedDateTime.of(LocalDate.of(2026, 9, 14), LocalTime.of(18, 45), zone)
        val resWeekly = LiveIslandScheduleResolver.resolve(
            now = week2Now,
            semesterStartDateIso = semesterStart,
            schedulePresetId = GdouPeriodSchedule.PRESET_GDOU_STANDARD,
            courses = emptyList(),
            exams = emptyList(),
            customEvents = listOf(weekly),
            config = LiveIslandConfig(courseLeadMinutes = 20)
        )
        assertEquals(LiveIslandEventKind.CUSTOM_EVENT, resWeekly.activeEvent?.kind)
        assertEquals(15, resWeekly.activeEvent?.remainingMinutes)
    }

    @Test
    fun previewEvents_includeClassroomAndCompactPillText() {
        assertEquals("广学302", LiveIslandScheduleResolver.compactLocationForPill("湖光校区 广学楼 302"))
        assertEquals("主楼A201", LiveIslandScheduleResolver.compactLocationForPill("主教学楼 A201"))
        assertEquals("钟海02018", LiveIslandScheduleResolver.compactLocationForPill("钟海楼 02018"))

        for (kind in LiveIslandEventKind.entries) {
            for (phase in LiveIslandPhase.entries) {
                val preview = LiveIslandScheduleResolver.buildPreviewEvent(kind, phase)
                assertTrue(preview.progressPercent in 1..99)
                assertTrue(preview.shortCriticalText.isNotBlank())
                assertTrue("shortCriticalText too long: ${preview.shortCriticalText}", preview.shortCriticalText.length <= 12)
                assertTrue("classroom missing from title: ${preview.notificationTitle}", preview.notificationTitle.contains(preview.location))
                if (kind == LiveIslandEventKind.COURSE) {
                    assertTrue("classroom missing from pill: ${preview.shortCriticalText}", preview.shortCriticalText.contains("广学302"))
                } else if (kind == LiveIslandEventKind.EXAM) {
                    assertTrue("exam room missing from pill: ${preview.shortCriticalText}", preview.shortCriticalText.contains("主楼A201"))
                }
            }
        }
    }

    @Test
    fun hyperOsFocusPayloadJson_isValidProtocol3WithProgressAndNoTimer() {
        val json = Json { ignoreUnknownKeys = true }
        for (kind in LiveIslandEventKind.entries) {
            val event = LiveIslandScheduleResolver.buildPreviewEvent(kind, LiveIslandPhase.UPCOMING)
            val raw = HyperOsFocusPayloadBuilder.buildFocusParamJson(
                event = event,
                isPreview = true,
                targetActivityClass = "cn.gdou.edu.timetable.MainActivity"
            )
            assertTrue("JSON exceeds Xiaomi 3072B cap", raw.toByteArray(Charsets.UTF_8).size <= 3000)
            val root = json.parseToJsonElement(raw).jsonObject
            val paramV2 = root["param_v2"]!!.jsonObject
            assertEquals(3, paramV2["protocol"]!!.jsonPrimitive.int)
            assertTrue(paramV2["enableFloat"]!!.jsonPrimitive.boolean)
            assertTrue(paramV2["islandFirstFloat"]!!.jsonPrimitive.boolean)
            assertNotNull(paramV2["progressInfo"])
            val paramIsland = paramV2["param_island"]!!.jsonObject
            assertNotNull(paramIsland["smallIslandArea"])
            val bigArea = paramIsland["bigIslandArea"]!!.jsonObject
            assertNull(bigArea["sameWidthDigitInfo"])
            val rightTitle = bigArea["imageTextInfoRight"]!!.jsonObject["textInfo"]!!.jsonObject["title"]!!.jsonPrimitive.content
            assertTrue("Expected progress percentage on right wing: $rightTitle", rightTitle.endsWith("%"))
        }
    }
}
