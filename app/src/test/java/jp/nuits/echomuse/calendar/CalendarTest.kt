package jp.nuits.echomuse.calendar

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId

class CalendarTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val tokyo = ZoneId.of("Asia/Tokyo")
    private fun at(text: String): Instant = LocalDateTime.parse(text).atZone(tokyo).toInstant()

    private fun event(vararg lines: String) = (listOf("BEGIN:VEVENT") + lines + "END:VEVENT").joinToString("\r\n")

    private fun parse(vararg events: String, from: String = "2026-12-25", days: Long = 8): List<CalendarEvent> {
        val ics = "BEGIN:VCALENDAR\r\nX-WR-TIMEZONE:Asia/Tokyo\r\n" + events.joinToString("\r\n") + "\r\nEND:VCALENDAR\r\n"
        val start = LocalDate.parse(from)
        return IcsParser(tokyo).parse(
            ics.reader(),
            start.atStartOfDay(tokyo).toInstant(),
            start.plusDays(days).atStartOfDay(tokyo).toInstant(),
        )
    }

    private fun starts(events: List<CalendarEvent>) =
        events.map { Instant.ofEpochMilli(it.startMs).atZone(tokyo).toLocalDateTime().toString() }

    @Test
    fun readsUtcZonedAndAllDayEvents() {
        val events = parse(
            event("DTSTART:20261225T060000Z", "DTEND:20261225T070000Z", "UID:a", "SUMMARY:歯医者\\, 定期\r\n 検診", "LOCATION:駅前"),
            event("DTSTART;TZID=America/New_York:20261225T190000", "DURATION:PT30M", "UID:b", "SUMMARY:Call"),
            event("DTSTART;VALUE=DATE:20261226", "DTEND;VALUE=DATE:20261228", "UID:c", "SUMMARY:旅行"),
            event("DTSTART:20261201T060000Z", "DTEND:20261201T070000Z", "UID:old", "SUMMARY:過去"),
        )
        assertEquals(listOf("2026-12-25T15:00", "2026-12-26T00:00", "2026-12-26T09:00"), starts(events))
        assertEquals("歯医者, 定期検診", events[0].title)
        assertEquals("駅前", events[0].location)
        assertTrue(events[1].allDay)
        assertEquals(at("2026-12-28T00:00").toEpochMilli(), events[1].endMs)
        assertEquals(at("2026-12-26T09:30").toEpochMilli(), events[2].endMs)
    }

    @Test
    fun ignoresAlarmFieldsAndSkipsBrokenEvents() {
        val events = parse(
            event("DTSTART:broken", "UID:x", "SUMMARY:壊れた予定"),
            event(
                "DTSTART:20261225T060000Z", "DTEND:20261225T070000Z", "UID:a",
                "BEGIN:VALARM", "SUMMARY:通知", "END:VALARM", "SUMMARY:本物",
            ),
        )
        assertEquals(listOf("本物"), events.map { it.title })
    }

    @Test
    fun weeklyRuleHonoursExdateMovedAndCancelledInstances() {
        val events = parse(
            event(
                "DTSTART;TZID=Asia/Tokyo:20200101T100000", "DTEND;TZID=Asia/Tokyo:20200101T110000", "UID:w",
                "RRULE:FREQ=WEEKLY;BYDAY=MO,WE,FR,SU", "EXDATE;TZID=Asia/Tokyo:20261225T100000", "SUMMARY:定例",
            ),
            event(
                "DTSTART;TZID=Asia/Tokyo:20261228T140000", "DTEND;TZID=Asia/Tokyo:20261228T150000", "UID:w",
                "RECURRENCE-ID;TZID=Asia/Tokyo:20261228T100000", "SUMMARY:定例（変更）",
            ),
            event(
                "DTSTART;TZID=Asia/Tokyo:20261230T100000", "DTEND;TZID=Asia/Tokyo:20261230T110000", "UID:w",
                "RECURRENCE-ID;TZID=Asia/Tokyo:20261230T100000", "STATUS:CANCELLED", "SUMMARY:定例",
            ),
        )
        assertEquals(listOf("2026-12-27T10:00", "2026-12-28T14:00", "2027-01-01T10:00"), starts(events))
    }

    @Test
    fun honoursIntervalCountAndUntil() {
        fun timed(start: String, rule: String) =
            starts(parse(event("DTSTART:$start", "DURATION:PT1H", "UID:r", "RRULE:$rule", "SUMMARY:x")))
        // Every other week from 12/11: 12/11, 12/25, 1/8.
        assertEquals(listOf("2026-12-25T09:00"), timed("20261211T000000Z", "FREQ=WEEKLY;INTERVAL=2"))
        // Five days from 12/22 end on 12/26.
        val twoDays = listOf("2026-12-25T09:00", "2026-12-26T09:00")
        assertEquals(twoDays, timed("20261222T000000Z", "FREQ=DAILY;COUNT=5"))
        assertEquals(twoDays, timed("20261201T000000Z", "FREQ=DAILY;UNTIL=20261226T000000Z"))
    }

    @Test
    fun monthlyAndYearlyRules() {
        fun allDay(date: String, rule: String, from: String = "2026-12-25") =
            starts(parse(event("DTSTART;VALUE=DATE:$date", "UID:r", "RRULE:$rule", "SUMMARY:x"), from = from))
        assertEquals(listOf("2026-12-25T00:00"), allDay("20260123", "FREQ=MONTHLY;BYDAY=4FR"))
        assertEquals(listOf("2026-12-27T00:00"), allDay("20260125", "FREQ=MONTHLY;BYDAY=-1SU"))
        assertEquals(listOf("2026-12-31T00:00"), allDay("20260131", "FREQ=MONTHLY;BYMONTHDAY=-1"))
        assertEquals(listOf("2026-12-31T00:00"), allDay("20260130", "FREQ=MONTHLY;BYDAY=MO,TU,WE,TH,FR;BYSETPOS=-1"))
        assertEquals(listOf("2026-12-28T00:00"), allDay("19901228", "FREQ=YEARLY"))
        // The 31st doesn't exist in February and must not slide into March.
        assertEquals(emptyList<String>(), allDay("20260131", "FREQ=MONTHLY", from = "2026-02-25"))
    }

    @Test
    fun ongoingMultiDayEventIsKept() {
        val events = parse(event("DTSTART;VALUE=DATE:20261223", "DTEND;VALUE=DATE:20261227", "UID:t", "SUMMARY:帰省"))
        assertEquals(
            listOf("今日　12/25(金)" to listOf("終日　帰省"), "明日　12/26(土)" to listOf("終日　帰省")),
            Agenda.byDay(events, at("2026-12-25T12:00"), tokyo, 7),
        )
    }

    @Test
    fun agendaShowsTheNextEventsAndDropsFinishedOnes() {
        val events = parse(
            event("DTSTART:20261225T000000Z", "DURATION:PT1H", "UID:1", "SUMMARY:終わった"),
            event("DTSTART;VALUE=DATE:20261225", "UID:2", "SUMMARY:クリスマス"),
            event("DTSTART:20261225T090000Z", "DURATION:PT1H", "UID:3", "SUMMARY:夕食"),
            event("DTSTART:20261226T010000Z", "DURATION:PT1H", "UID:4", "SUMMARY:買い物", "LOCATION:駅"),
            event("DTSTART:20261228T010000Z", "DURATION:PT1H", "UID:5", "SUMMARY:病院"),
        )
        val now = at("2026-12-25T12:00")
        assertEquals(
            listOf(
                "今日　12/25(金)" to listOf("終日　クリスマス", "18:00　夕食"),
                "明日　12/26(土)" to listOf("10:00　買い物（駅）"),
                "12/28(月)" to listOf("10:00　病院"),
            ),
            Agenda.byDay(events, now, tokyo, 7),
        )
    }

    @Test
    fun panelKeepsTodayAndCountsWhatDoesNotFit() {
        fun timed(id: Int, start: String) = event("DTSTART:$start", "DURATION:PT1H", "UID:$id", "SUMMARY:予定$id")
        val events = parse(
            timed(1, "20261226T010000Z"), timed(2, "20261226T020000Z"),
            timed(3, "20261227T010000Z"), timed(4, "20261228T010000Z"),
        )
        val now = at("2026-12-25T12:00")
        val all = Agenda.panel(events, now, tokyo, 20)
        assertEquals(0, all.hidden)
        assertEquals(listOf("今日　12/25(金)", "予定はありません", "明日　12/26(土)", "10:00　予定1"), all.rows.take(4).map { it.text })
        // Six rows leave one free line, which isn't enough for another heading and event.
        val small = Agenda.panel(events, now, tokyo, 6)
        assertEquals(5, small.rows.size)
        assertEquals(2, small.hidden)
        // A long day is cut, and later days don't jump ahead of the hidden lines.
        val cut = Agenda.panel(events, now, tokyo, 4)
        assertEquals("10:00　予定1", cut.rows.last().text)
        assertEquals(3, cut.hidden)
    }

    @Test
    fun settingsAcceptOnlyGoogleIcalAddresses() {
        val settings = CalendarSettings(File(temp.root, "calendar/feeds.json"))
        val url = "https://calendar.google.com/calendar/ical/me%40example.com/private-0123abcd/basic.ics"
        assertEquals(1, settings.add(" $url\n"))
        assertEquals(1, settings.add(url))
        assertEquals(listOf(url), settings.load())
        val bad = listOf(
            "http://calendar.google.com/calendar/ical/a/public/basic.ics",
            "https://example.com/calendar/ical/a/public/basic.ics",
            "$url';reboot;'",
        )
        for (value in bad) {
            val e = assertThrows(IllegalArgumentException::class.java) { settings.add(value) }
            assertFalse(e.message!!.contains("http"))
        }
        settings.clear()
        assertEquals(emptyList<String>(), settings.load())
    }

    @Test
    fun feedMergesCalendarsAndReportsFailure() {
        val ics = "BEGIN:VCALENDAR\n" +
            event("DTSTART:20261225T060000Z", "DURATION:PT1H", "UID:a", "SUMMARY:共有") + "\nEND:VCALENDAR"
        val feed = CalendarFeed({ tokyo }) { if (it == "bad") throw IOException("HTTP 404") else ics.reader() }
        val now = at("2026-12-25T12:00")
        assertEquals(1, feed.fetch(listOf("a", "b"), now).size)
        assertThrows(IOException::class.java) { feed.fetch(listOf("a", "bad"), now) }
    }
}
