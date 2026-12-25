package jp.nuits.echomuse.calendar

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Turns events into the short Japanese text shown on the standby screen. */
internal object Agenda {
    private val TIME = DateTimeFormatter.ofPattern("H:mm")
    private val DAY = DateTimeFormatter.ofPattern("M/d(E)", Locale.JAPANESE)

    data class Row(val text: String, val heading: Boolean)

    /** What fits on the standby panel, plus how many of the week's lines are left out. */
    data class Panel(val rows: List<Row>, val hidden: Int)

    /** Today is always listed, even when empty. Later days appear while at least one event fits. */
    fun panel(events: List<CalendarEvent>, now: Instant, zone: ZoneId, maxRows: Int): Panel {
        val today = now.atZone(zone).toLocalDate()
        val days = byDay(events, now, zone, 7)
        val rows = mutableListOf<Row>()
        if (days.firstOrNull()?.first != heading(today, today)) {
            rows += Row(heading(today, today), true)
            rows += Row("予定はありません", false)
        }
        var hidden = 0
        for ((heading, lines) in days) {
            val room = if (hidden > 0) 0 else (maxRows - rows.size - 1).coerceAtLeast(0)
            val fit = lines.take(room)
            if (fit.isNotEmpty()) rows += Row(heading, true)
            fit.forEach { rows += Row(it, false) }
            hidden += lines.size - fit.size
        }
        return Panel(rows, hidden)
    }

    /** Heading and lines for each day that still has events. */
    fun byDay(events: List<CalendarEvent>, now: Instant, zone: ZoneId, days: Int): List<Pair<String, List<String>>> {
        val today = now.atZone(zone).toLocalDate()
        return (0L until days).map { today.plusDays(it) }.mapNotNull { day ->
            val from = day.atStartOfDay(zone).toInstant().toEpochMilli()
            val to = day.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
            val lines = events
                .filter { it.endsAfter(now) && it.startMs < to && (it.endMs > from || it.startMs >= from) }
                .sortedWith(compareBy({ !it.allDay }, { it.startMs }))
                .map { e ->
                    val place = if (e.location.isEmpty()) "" else "（${e.location}）"
                    "${time(e, zone, day)}　${e.title}$place"
                }
            if (lines.isEmpty()) null else heading(day, today) to lines
        }
    }

    private fun heading(day: LocalDate, today: LocalDate) = when (day) {
        today -> "今日　"
        today.plusDays(1) -> "明日　"
        else -> ""
    } + DAY.format(day)

    private fun CalendarEvent.endsAfter(now: Instant) = maxOf(endMs, startMs + 1) > now.toEpochMilli()

    private fun CalendarEvent.day(zone: ZoneId): LocalDate =
        Instant.ofEpochMilli(startMs).atZone(zone).toLocalDate()

    private fun time(e: CalendarEvent, zone: ZoneId, day: LocalDate): String = when {
        e.allDay -> "終日"
        e.day(zone) < day -> "継続中"
        else -> TIME.format(Instant.ofEpochMilli(e.startMs).atZone(zone))
    }
}
