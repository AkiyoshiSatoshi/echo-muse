package jp.nuits.echomuse.calendar

import java.io.BufferedReader
import java.io.Reader
import java.time.DayOfWeek
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.YearMonth
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.time.temporal.TemporalAdjusters

/** One occurrence. All-day events run from midnight to midnight (exclusive) in the device's zone. */
data class CalendarEvent(
    val title: String,
    val startMs: Long,
    val endMs: Long,
    val allDay: Boolean,
    val location: String = "",
)

/** Reads Google Calendar's iCal export and returns the occurrences that overlap a time window. */
internal class IcsParser(private val zone: ZoneId) {
    private data class Property(val name: String, val params: Map<String, String>, val value: String)

    /** A DTSTART/EXDATE/RECURRENCE-ID value: a date, or a local time in [zone]. */
    private data class Moment(val local: LocalDateTime, val zone: ZoneId, val allDay: Boolean) {
        val instant: Instant get() = local.atZone(zone).toInstant()
        val key: String get() = if (allDay) local.toLocalDate().toString() else instant.toEpochMilli().toString()
    }

    private class Entry(
        val uid: String,
        val title: String,
        val location: String,
        val start: Moment,
        val days: Long,
        val duration: Duration,
        val rule: String?,
        val exdates: Set<String>,
        val rdates: List<Moment>,
        val recurrenceId: Moment?,
        val cancelled: Boolean,
    )

    fun parse(input: Reader, from: Instant, to: Instant): List<CalendarEvent> {
        val entries = mutableListOf<Entry>()
        var calendarZone = zone
        var current: MutableList<Property>? = null
        var nested = 0
        unfold(input) { line ->
            val event = current
            when {
                line.equals("BEGIN:VEVENT", ignoreCase = true) -> {
                    current = mutableListOf()
                    nested = 0
                }
                event == null -> if (line.startsWith("X-WR-TIMEZONE:")) {
                    calendarZone = zoneOrNull(line.substringAfter(':')) ?: zone
                }
                line.equals("END:VEVENT", ignoreCase = true) -> {
                    // One malformed event must not hide the rest of the calendar.
                    val entry = runCatching { toEntry(event, calendarZone) }.getOrNull()
                    // Keep only what can matter, so long histories stay cheap on a 1 GB device.
                    if (entry != null && (entry.rule != null || entry.rdates.isNotEmpty() ||
                            entry.recurrenceId != null || overlaps(entry, entry.start, from, to))
                    ) {
                        entries += entry
                    }
                    current = null
                }
                line.startsWith("BEGIN:", ignoreCase = true) -> nested++ // VALARM
                line.startsWith("END:", ignoreCase = true) -> nested--
                nested == 0 -> property(line)?.let { event += it }
            }
        }
        val overridden = entries.filter { it.recurrenceId != null }
            .groupBy({ it.uid }, { it.recurrenceId!!.key })
        return entries.filter { !it.cancelled }.flatMap { entry ->
            val skip = if (entry.recurrenceId != null) emptySet() else entry.exdates + overridden[entry.uid].orEmpty()
            runCatching { occurrences(entry, from, to) }.getOrElse { listOf(entry.start) }
                .distinctBy { it.key }
                .filter { it.key !in skip && overlaps(entry, it, from, to) }
                .map { m ->
                    val (start, end) = bounds(entry, m)
                    CalendarEvent(entry.title, start.toEpochMilli(), end.toEpochMilli(), m.allDay, entry.location)
                }
        }.sortedWith(compareBy({ it.startMs }, { !it.allDay }, { it.title }))
    }

    private fun unfold(input: Reader, emit: (String) -> Unit) {
        val reader = input as? BufferedReader ?: BufferedReader(input)
        val pending = StringBuilder()
        while (true) {
            val line = reader.readLine() ?: break
            if (line.startsWith(" ") || line.startsWith("\t")) {
                pending.append(line, 1, line.length)
            } else {
                if (pending.isNotEmpty()) emit(pending.toString())
                pending.setLength(0)
                pending.append(line)
            }
        }
        if (pending.isNotEmpty()) emit(pending.toString())
    }

    private fun property(line: String): Property? {
        var quoted = false
        val colon = line.indices.firstOrNull { i ->
            if (line[i] == '"') quoted = !quoted
            line[i] == ':' && !quoted
        } ?: return null
        val head = line.substring(0, colon).split(';')
        val params = head.drop(1).associate {
            it.substringBefore('=').uppercase() to it.substringAfter('=', "").trim('"')
        }
        return Property(head[0].uppercase(), params, line.substring(colon + 1))
    }

    private fun toEntry(props: List<Property>, calendarZone: ZoneId): Entry {
        fun first(name: String) = props.firstOrNull { it.name == name }
        fun moments(name: String) = props.filter { it.name == name }
            .flatMap { p -> p.value.split(',').map { moment(p.copy(value = it), calendarZone) } }
        val start = moment(first("DTSTART")!!, calendarZone)
        val end = first("DTEND")?.let { moment(it, calendarZone) }
        val duration = when {
            end != null -> Duration.between(start.instant, end.instant)
            else -> first("DURATION")?.let { parseDuration(it.value) } ?: Duration.ZERO
        }
        val days = when {
            end != null -> ChronoUnit.DAYS.between(start.local.toLocalDate(), end.local.toLocalDate())
            else -> duration.toDays()
        }
        return Entry(
            uid = first("UID")?.value.orEmpty(),
            title = first("SUMMARY")?.let { text(it.value) }.orEmpty().ifEmpty { "（タイトルなし）" },
            location = first("LOCATION")?.let { text(it.value) }.orEmpty(),
            start = start,
            days = days.coerceAtLeast(1),
            duration = duration.coerceAtLeast(Duration.ZERO),
            rule = first("RRULE")?.value,
            exdates = moments("EXDATE").map { it.key }.toSet(),
            rdates = moments("RDATE"),
            recurrenceId = first("RECURRENCE-ID")?.let { moment(it, calendarZone) },
            cancelled = first("STATUS")?.value.equals("CANCELLED", ignoreCase = true),
        )
    }

    private fun moment(p: Property, calendarZone: ZoneId): Moment {
        val v = p.value.trim()
        if (v.length == 8) return Moment(LocalDate.parse(v, DATE).atStartOfDay(), zone, true)
        val local = LocalDateTime.parse(v.removeSuffix("Z"), DATE_TIME)
        val z = if (v.endsWith("Z")) ZoneOffset.UTC else p.params["TZID"]?.let(::zoneOrNull) ?: calendarZone
        return Moment(local, z, false)
    }

    private fun bounds(e: Entry, m: Moment): Pair<Instant, Instant> =
        if (m.allDay) m.instant to m.local.plusDays(e.days).atZone(zone).toInstant()
        else m.instant to m.instant.plus(e.duration)

    private fun overlaps(e: Entry, m: Moment, from: Instant, to: Instant): Boolean {
        val (start, end) = bounds(e, m)
        return start < to && (end > from || (start == end && start >= from))
    }

    // ------------------------------------------------------------------ recurrence (RFC 5545)

    private fun occurrences(e: Entry, from: Instant, to: Instant): List<Moment> {
        val once = listOf(e.start) + e.rdates
        val rule = e.rule ?: return once
        val parts = rule.split(';').filter { '=' in it }
            .associate { it.substringBefore('=').uppercase() to it.substringAfter('=').uppercase() }
        // Google Calendar's own editor doesn't write these. The first occurrence beats guessed dates.
        if (parts.keys.any { it in UNSUPPORTED }) return once
        val unit = when (parts["FREQ"]) {
            "DAILY" -> ChronoUnit.DAYS
            "WEEKLY" -> ChronoUnit.WEEKS
            "MONTHLY" -> ChronoUnit.MONTHS
            "YEARLY" -> ChronoUnit.YEARS
            else -> return once
        }
        val first = e.start.local.toLocalDate()
        // One spare day on each side covers events stored in another time zone.
        val earliest = from.atZone(zone).toLocalDate().minusDays(e.days + e.duration.toDays() + 1)
        val latest = to.atZone(zone).toLocalDate().plusDays(1)
        val interval = parts["INTERVAL"]?.toLong()?.coerceAtLeast(1) ?: 1L
        val count = parts["COUNT"]?.toInt()
        val until = parts["UNTIL"]?.let { moment(Property("UNTIL", emptyMap(), it), e.start.zone) }
        val byDay = parts["BYDAY"]?.split(',')?.map(::weekday).orEmpty()
        val byMonthDay = parts["BYMONTHDAY"]?.split(',')?.map { it.toInt() }.orEmpty()
        val byMonth = parts["BYMONTH"]?.split(',')?.map { it.toInt() }.orEmpty()
        val bySetPos = parts["BYSETPOS"]?.split(',')?.map { it.toInt() }.orEmpty()
        val weekStart = parts["WKST"]?.let { weekday(it).second } ?: DayOfWeek.MONDAY

        val base = when (unit) {
            ChronoUnit.WEEKS -> first.with(TemporalAdjusters.previousOrSame(weekStart))
            ChronoUnit.MONTHS -> first.withDayOfMonth(1)
            ChronoUnit.YEARS -> first.withDayOfYear(1)
            else -> first
        }
        fun daysIn(period: LocalDate): List<LocalDate> = when (unit) {
            ChronoUnit.DAYS -> listOf(period).filter { d ->
                (byDay.isEmpty() || byDay.any { it.second == d.dayOfWeek }) &&
                    (byMonth.isEmpty() || d.monthValue in byMonth) &&
                    (byMonthDay.isEmpty() ||
                        byMonthDay.any { it == d.dayOfMonth || it == d.dayOfMonth - d.lengthOfMonth() - 1 })
            }
            ChronoUnit.WEEKS -> (0L..6L).map { period.plusDays(it) }.filter { d ->
                (if (byDay.isEmpty()) d.dayOfWeek == first.dayOfWeek else byDay.any { it.second == d.dayOfWeek }) &&
                    (byMonth.isEmpty() || d.monthValue in byMonth)
            }
            ChronoUnit.MONTHS ->
                if (byMonth.isNotEmpty() && period.monthValue !in byMonth) emptyList()
                else daysInMonth(YearMonth.from(period), byDay, byMonthDay, first.dayOfMonth)
            else -> byMonth.ifEmpty { listOf(first.monthValue) }.sorted()
                .flatMap { daysInMonth(YearMonth.of(period.year, it), byDay, byMonthDay, first.dayOfMonth) }
        }

        // Without COUNT, earlier periods don't matter: jump close to the window.
        var n = if (count != null) 0L else (unit.between(base, earliest) / interval - 1).coerceAtLeast(0)
        var seen = 0
        val out = mutableListOf<Moment>()
        while (true) {
            val period = base.plus(n * interval, unit)
            if (period > latest) break
            n++
            var days = daysIn(period)
            if (bySetPos.isNotEmpty()) {
                val all = days
                days = bySetPos.mapNotNull { all.getOrNull(if (it > 0) it - 1 else all.size + it) }.distinct().sorted()
            }
            for (day in days) {
                if (day < first) continue
                val m = e.start.copy(local = day.atTime(e.start.local.toLocalTime()))
                val ended = until != null &&
                    if (until.allDay || m.allDay) day > until.local.toLocalDate() else m.instant > until.instant
                if (ended || (count != null && seen >= count)) return out + e.rdates
                seen++
                if (day in earliest..latest) out += m
            }
        }
        return out + e.rdates
    }

    private fun daysInMonth(
        month: YearMonth,
        byDay: List<Pair<Int, DayOfWeek>>,
        byMonthDay: List<Int>,
        defaultDay: Int,
    ): List<LocalDate> {
        val last = month.lengthOfMonth()
        val monthDays = byMonthDay.map { if (it > 0) it else last + it + 1 }
        return (1..last).filter { day ->
            val weekday = month.atDay(day).dayOfWeek
            when {
                byDay.isEmpty() && byMonthDay.isEmpty() -> day == defaultDay
                byMonthDay.isNotEmpty() && day !in monthDays -> false
                byDay.isEmpty() -> true
                else -> byDay.any { (nth, w) ->
                    w == weekday && (nth == 0 || nth == (day - 1) / 7 + 1 || nth == -((last - day) / 7 + 1))
                }
            }
        }.map(month::atDay)
    }

    /** "MO" -> (0, MONDAY), "-1SU" -> (-1, SUNDAY). */
    private fun weekday(value: String): Pair<Int, DayOfWeek> {
        val day = DayOfWeek.of(WEEKDAYS.indexOf(value.takeLast(2)) + 1)
        return (value.dropLast(2).removePrefix("+").toIntOrNull() ?: 0) to day
    }

    private fun zoneOrNull(id: String): ZoneId? = runCatching { ZoneId.of(id.trim()) }.getOrNull()

    private fun parseDuration(value: String): Duration {
        val weeks = WEEKS.find(value)?.groupValues?.get(1)
        return if (weeks != null) Duration.ofDays(weeks.toLong() * 7) else Duration.parse(value)
    }

    private fun text(value: String): String = ESCAPE.replace(value) {
        val c = it.groupValues[1]
        if (c == "n" || c == "N") " " else c
    }.trim()

    private companion object {
        val DATE: DateTimeFormatter = DateTimeFormatter.BASIC_ISO_DATE
        val DATE_TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss")
        val WEEKDAYS = listOf("MO", "TU", "WE", "TH", "FR", "SA", "SU")
        val UNSUPPORTED = setOf("BYYEARDAY", "BYWEEKNO", "BYHOUR", "BYMINUTE", "BYSECOND")
        val WEEKS = Regex("^P(\\d+)W$")
        val ESCAPE = Regex("\\\\(.)")
    }
}
