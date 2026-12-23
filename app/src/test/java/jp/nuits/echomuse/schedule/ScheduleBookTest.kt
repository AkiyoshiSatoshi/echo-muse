package jp.nuits.echomuse.schedule

import jp.nuits.muse.protocol.CommandFailure
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.time.LocalDateTime
import java.time.ZoneId

class ScheduleBookTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val tokyo = ZoneId.of("Asia/Tokyo")
    // 2026-12-23 is a Wednesday.
    private var now = at(2026, 12, 23, 5, 0)
    private fun at(y: Int, mo: Int, d: Int, h: Int, mi: Int, s: Int = 0) =
        LocalDateTime.of(y, mo, d, h, mi, s).atZone(tokyo).toInstant().toEpochMilli()

    private fun book(file: java.io.File? = null) = ScheduleBook(file, clock = { now }, zone = { tokyo })
    private fun p(vararg kv: Pair<String, Any>) = JSONObject().apply { kv.forEach { (k, v) -> put(k, v) } }
    private fun failure(block: () -> Unit): CommandFailure {
        try { block() } catch (e: CommandFailure) { return e }
        fail("expected CommandFailure"); throw AssertionError()
    }

    private val news = p("name" to "朝のニュース", "time" to "06:00", "days" to "daily", "type" to "ask_muse",
        "prompt" to "今日の主要ニュースを3件", "volume" to 30)

    // ------------------------------------------------------------ timers

    @Test
    fun timerCountsDownAndExpires() {
        val b = book()
        val t = b.setTimer(p("duration_seconds" to 180, "label" to "パスタ"))
        assertEquals(180, t.getInt("remaining_seconds"))
        now += 179_000
        assertTrue(b.takeExpiredTimers().isEmpty())
        assertEquals(1, b.listTimers().getJSONArray("timers").getJSONObject(0).getInt("remaining_seconds"))
        now += 1_000
        assertEquals("パスタ", b.takeExpiredTimers().single().label)
        assertEquals(0, b.listTimers().getJSONArray("timers").length())
    }

    @Test
    fun timerValidationAndLimits() {
        val b = book()
        assertEquals("invalid_params", failure { b.setTimer(p()) }.code)
        assertEquals("invalid_params", failure { b.setTimer(p("duration_seconds" to 0)) }.code)
        assertEquals("invalid_params", failure { b.setTimer(p("duration_seconds" to 1.5)) }.code)
        repeat(ScheduleBook.MAX_TIMERS) { b.setTimer(p("duration_seconds" to 60)) }
        assertEquals("limit", failure { b.setTimer(p("duration_seconds" to 60)) }.code)
    }

    @Test
    fun cancelTimerByLabelSingleOrAll() {
        val b = book()
        b.setTimer(p("duration_seconds" to 60, "label" to "卵"))
        assertEquals("卵", b.cancelTimer(p()).getJSONArray("cancelled").getString(0))
        b.setTimer(p("duration_seconds" to 60, "label" to "卵"))
        b.setTimer(p("duration_seconds" to 90, "label" to "パスタ"))
        assertEquals("ambiguous", failure { b.cancelTimer(p()) }.code)
        assertEquals("not_found", failure { b.cancelTimer(p("label" to "麺")) }.code)
        b.cancelTimer(p("label" to "パスタ"))
        b.cancelTimer(p("all" to true))
        assertEquals(0, b.activeTimers().size)
    }

    // ------------------------------------------------------------ routines

    @Test
    fun routineFiresOncePerDayWithinWindow() {
        val b = book()
        b.addRoutine(news)
        now = at(2026, 12, 23, 5, 59, 59)
        assertTrue(b.takeDueRoutines().isEmpty())
        now = at(2026, 12, 23, 6, 0, 10)
        val due = b.takeDueRoutines().single()
        assertEquals(RoutineAction.AskMuse("今日の主要ニュースを3件"), due.action)
        assertEquals(30, due.volume)
        now = at(2026, 12, 23, 6, 1)
        assertTrue("must not fire twice", b.takeDueRoutines().isEmpty())
        now = at(2026, 12, 24, 6, 0, 5)
        assertEquals(1, b.takeDueRoutines().size)
    }

    @Test
    fun lateRoutineIsSkippedNotReplayed() {
        val b = book()
        b.addRoutine(news)
        now = at(2026, 12, 23, 6, 16) // device was off at 6:00
        assertTrue(b.takeDueRoutines().isEmpty())
        now = at(2026, 12, 23, 6, 17)
        assertTrue(b.takeDueRoutines().isEmpty())
    }

    @Test
    fun routineAddedAfterItsTimeWaitsUntilTomorrow() {
        now = at(2026, 12, 23, 6, 5)
        val b = book()
        val r = b.addRoutine(news)
        assertEquals("2026-12-24T06:00", r.getString("next_run"))
        assertTrue(b.takeDueRoutines().isEmpty())
    }

    @Test
    fun weekdaysRoutineSkipsWeekend() {
        val b = book()
        b.addRoutine(p("name" to "平日ニュース", "time" to "06:00", "days" to "weekdays", "type" to "chime"))
        now = at(2026, 12, 26, 6, 0, 1) // Saturday
        assertTrue(b.takeDueRoutines().isEmpty())
        assertEquals("2026-12-28T06:00", b.listRoutines().getJSONArray("routines").getJSONObject(0).getString("next_run"))
    }

    @Test
    fun conflictsAndValidation() {
        val b = book()
        b.addRoutine(news)
        assertEquals("conflict", failure { b.addRoutine(JSONObject(news.toString()).put("name", "別")) }.code)
        assertEquals("conflict", failure { b.addRoutine(JSONObject(news.toString()).put("time", "07:00")) }.code)
        // Same time on non-overlapping days is fine.
        b.addRoutine(p("name" to "週末", "time" to "08:00", "days" to "weekends", "type" to "chime"))
        b.addRoutine(p("name" to "平日", "time" to "08:00", "days" to "weekdays", "type" to "chime"))
        assertEquals("invalid_params", failure { b.addRoutine(p("name" to "x", "time" to "25:00", "type" to "chime")) }.code)
        assertEquals("invalid_params", failure { b.addRoutine(p("name" to "x", "time" to "07:30", "type" to "dance")) }.code)
        assertEquals("invalid_params", failure { b.addRoutine(p("name" to "x", "time" to "07:30", "type" to "ask_muse")) }.code)
        assertEquals("invalid_params", failure { b.addRoutine(p("name" to "x", "time" to "07:30", "days" to "funday", "type" to "chime")) }.code)
        assertEquals("invalid_params", failure {
            b.addRoutine(p("name" to "x", "time" to "07:30", "type" to "home_control", "control" to p("device" to "照明")))
        }.code)
    }

    @Test
    fun updateDisableAndRemove() {
        val b = book()
        b.addRoutine(news)
        val u = b.updateRoutine(p("name" to "朝のニュース", "time" to "06:30", "days" to "mon,wed,fri"))
        assertEquals("06:30", u.getString("time"))
        assertEquals("mon,wed,fri", u.getString("days"))
        assertEquals("今日の主要ニュースを3件", u.getString("prompt"))
        b.updateRoutine(p("name" to "朝のニュース", "enabled" to false))
        now = at(2026, 12, 23, 6, 30, 5)
        assertTrue(b.takeDueRoutines().isEmpty())
        b.removeRoutine(p("name" to "朝のニュース"))
        assertEquals(0, b.routineCount())
        assertEquals("not_found", failure { b.removeRoutine(p("name" to "朝のニュース")) }.code)
    }

    @Test
    fun homeControlRoutineKeepsParameters() {
        val b = book()
        b.addRoutine(p("name" to "消灯", "time" to "23:00", "type" to "home_control",
            "control" to p("device" to "リビングの照明", "action" to "off")))
        now = at(2026, 12, 23, 23, 0, 1)
        val a = b.takeDueRoutines().single().action as RoutineAction.HomeControl
        assertEquals("off", a.control.getString("action"))
    }

    @Test
    fun persistsAcrossRestart() {
        val f = tmp.newFile("schedule.json").also { it.delete() }
        val b = book(f)
        b.addRoutine(news)
        b.setTimer(p("duration_seconds" to 600, "label" to "洗濯"))
        now = at(2026, 12, 23, 6, 0, 3)
        assertEquals(1, b.takeDueRoutines().size)

        val reloaded = book(f)
        assertEquals(1, reloaded.routineCount())
        assertEquals("洗濯", reloaded.activeTimers().single().label)
        assertTrue("run marker must survive restart", reloaded.takeDueRoutines().isEmpty())
        assertFalse(reloaded.listRoutines().toString().contains("last_run"))
    }

    @Test
    fun dayParsing() {
        assertEquals(7, ScheduleBook.parseDays("daily").size)
        assertEquals("weekdays", ScheduleBook.formatDays(ScheduleBook.parseDays("mon,tue,wed,thu,fri")))
        assertEquals("sat,sun".let(ScheduleBook::parseDays), ScheduleBook.parseDays("weekends"))
        assertEquals("mon,thu", ScheduleBook.formatDays(ScheduleBook.parseDays("Monday Thursday")))
    }
}
