package jp.nuits.echomuse.schedule

import jp.nuits.muse.protocol.CommandFailure
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.DayOfWeek
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.UUID

/** What a routine does when its time comes. */
internal sealed class RoutineAction {
    abstract val type: String

    /** Ask Muse with [prompt] and read the reply aloud. */
    data class AskMuse(val prompt: String) : RoutineAction() { override val type = "ask_muse" }

    /** Run a SwitchBot scene by name. */
    data class HomeScene(val scene: String) : RoutineAction() { override val type = "home_scene" }

    /** Run home.control with the stored parameters (device, action, ...). */
    data class HomeControl(val control: JSONObject) : RoutineAction() {
        override val type = "home_control"
        override fun equals(other: Any?) = other is HomeControl && other.control.toString() == control.toString()
        override fun hashCode() = control.toString().hashCode()
    }

    /** Only play a chime (e.g. medicine or garbage-day reminder) and show the routine name. */
    object Chime : RoutineAction() { override val type = "chime" }
}

internal data class Routine(
    val id: String,
    val name: String,
    val time: LocalTime,
    val days: Set<DayOfWeek>,
    val action: RoutineAction,
    /** Media volume percent while the routine plays, or null to keep the current volume. */
    val volume: Int?,
    val enabled: Boolean,
    /** Last local date the routine fired or was deliberately skipped. Prevents double runs. */
    val lastRunDate: LocalDate?,
)

internal data class CountdownTimer(val id: String, val label: String, val endsAtMs: Long, val durationSec: Int)

/**
 * Timers and daily routines, persisted to one JSON file. All mutating calls validate their input
 * and throw [CommandFailure] with codes Muse can act on (invalid_params, not_found, conflict, limit).
 */
internal class ScheduleBook(
    private val file: File?,
    private val clock: () -> Long = System::currentTimeMillis,
    private val zone: () -> ZoneId = ZoneId::systemDefault,
) {
    companion object {
        const val MAX_ROUTINES = 20
        const val MAX_TIMERS = 10
        const val MAX_TIMER_SECONDS = 24 * 60 * 60
        const val MAX_PROMPT = 500
        /** A routine more than this late (device off, busy) is skipped for the day. */
        val LATE_WINDOW: Duration = Duration.ofMinutes(15)
        private val TIME_RE = Regex("^([01]?\\d|2[0-3]):([0-5]\\d)$")
        private val HHMM = DateTimeFormatter.ofPattern("HH:mm")
        private val DAY_NAMES = mapOf(
            "mon" to DayOfWeek.MONDAY, "tue" to DayOfWeek.TUESDAY, "wed" to DayOfWeek.WEDNESDAY,
            "thu" to DayOfWeek.THURSDAY, "fri" to DayOfWeek.FRIDAY, "sat" to DayOfWeek.SATURDAY,
            "sun" to DayOfWeek.SUNDAY,
        )
        private val WEEKDAYS = setOf(DayOfWeek.MONDAY, DayOfWeek.TUESDAY, DayOfWeek.WEDNESDAY, DayOfWeek.THURSDAY, DayOfWeek.FRIDAY)
        val ROUTINE_TYPES = listOf("ask_muse", "home_scene", "home_control", "chime")

        fun parseDays(raw: String): Set<DayOfWeek> {
            val s = raw.trim().lowercase()
            return when (s) {
                "daily", "everyday", "every day" -> DayOfWeek.entries.toSet()
                "weekdays" -> WEEKDAYS
                "weekends" -> setOf(DayOfWeek.SATURDAY, DayOfWeek.SUNDAY)
                else -> s.split(',', ' ').filter { it.isNotBlank() }.map {
                    DAY_NAMES[it.take(3)] ?: throw CommandFailure("invalid_params", "days must be daily, weekdays, weekends or e.g. mon,wed,fri")
                }.toSet().ifEmpty { throw CommandFailure("invalid_params", "days is empty") }
            }
        }

        fun formatDays(days: Set<DayOfWeek>): String = when (days) {
            DayOfWeek.entries.toSet() -> "daily"
            WEEKDAYS -> "weekdays"
            setOf(DayOfWeek.SATURDAY, DayOfWeek.SUNDAY) -> "weekends"
            else -> DayOfWeek.entries.filter { it in days }.joinToString(",") { d -> DAY_NAMES.entries.first { it.value == d }.key }
        }
    }

    private val routines = mutableListOf<Routine>()
    private val timers = mutableListOf<CountdownTimer>()

    init {
        load()
    }

    private fun now(): ZonedDateTime = Instant.ofEpochMilli(clock()).atZone(zone())

    // ---------------------------------------------------------------- timers

    @Synchronized
    fun setTimer(params: JSONObject): JSONObject {
        val sec = intParam(params, "duration_seconds", 1, MAX_TIMER_SECONDS)
            ?: throw CommandFailure("invalid_params", "duration_seconds is required")
        val label = params.optString("label", "").trim().take(30).ifEmpty { "タイマー" }
        if (timers.size >= MAX_TIMERS) throw CommandFailure("limit", "Up to $MAX_TIMERS timers can run at once")
        val t = CountdownTimer(newId(), label, clock() + sec * 1000L, sec)
        timers += t
        save()
        return timerJson(t)
    }

    @Synchronized
    fun listTimers(): JSONObject = JSONObject().put("timers", JSONArray(timers.sortedBy { it.endsAtMs }.map(::timerJson)))

    @Synchronized
    fun cancelTimer(params: JSONObject): JSONObject {
        val removed = when {
            params.optBoolean("all", false) -> timers.toList()
            params.has("id") || params.has("label") -> {
                val key = params.optString("id", params.optString("label", "")).trim()
                val hit = timers.filter { it.id == key || it.label == key }
                if (hit.isEmpty()) throw CommandFailure("not_found", "No timer \"$key\"", listTimers())
                hit
            }
            timers.size == 1 -> timers.toList()
            timers.isEmpty() -> throw CommandFailure("not_found", "No timers are running")
            else -> throw CommandFailure("ambiguous", "Several timers are running. Give label or all=true.", listTimers())
        }
        timers.removeAll(removed.toSet())
        save()
        return JSONObject().put("cancelled", JSONArray(removed.map { it.label }))
    }

    /** Removes and returns timers that have reached zero. */
    @Synchronized
    fun takeExpiredTimers(): List<CountdownTimer> {
        val now = clock()
        val done = timers.filter { it.endsAtMs <= now }
        if (done.isNotEmpty()) {
            timers.removeAll(done.toSet())
            save()
        }
        return done
    }

    @Synchronized
    fun activeTimers(): List<CountdownTimer> = timers.sortedBy { it.endsAtMs }

    private fun timerJson(t: CountdownTimer) = JSONObject()
        .put("id", t.id).put("label", t.label)
        .put("remaining_seconds", ((t.endsAtMs - clock()).coerceAtLeast(0) + 999) / 1000)
        .put("ends_at", Instant.ofEpochMilli(t.endsAtMs).atZone(zone()).toLocalTime().format(HHMM))

    // ---------------------------------------------------------------- routines

    @Synchronized
    fun addRoutine(params: JSONObject): JSONObject {
        if (routines.size >= MAX_ROUTINES) throw CommandFailure("limit", "Up to $MAX_ROUTINES routines can be saved")
        val name = nameParam(params) ?: throw CommandFailure("invalid_params", "name is required")
        if (routines.any { it.name == name }) throw CommandFailure("conflict", "A routine named \"$name\" already exists")
        val time = timeParam(params) ?: throw CommandFailure("invalid_params", "time is required (HH:MM)")
        val days = params.optString("days", "").let { if (it.isBlank()) DayOfWeek.entries.toSet() else parseDays(it) }
        val action = actionParam(params, null) ?: throw CommandFailure("invalid_params", "type is required: ${ROUTINE_TYPES.joinToString()}")
        val r = Routine(newId(), name, time, days, action, intParam(params, "volume", 0, 100), true, skipIfPassedToday(time, days))
        checkConflict(r, null)
        routines += r
        save()
        return routineJson(r)
    }

    @Synchronized
    fun listRoutines(): JSONObject {
        val now = now()
        return JSONObject().put("routines", JSONArray(routines.sortedBy { it.time }.map { routineJson(it, now) }))
    }

    @Synchronized
    fun updateRoutine(params: JSONObject): JSONObject {
        val old = findRoutine(params)
        val newName = params.optString("new_name", "").trim().take(40).ifEmpty { old.name }
        if (newName != old.name && routines.any { it.name == newName }) throw CommandFailure("conflict", "A routine named \"$newName\" already exists")
        val time = timeParam(params) ?: old.time
        val days = params.optString("days", "").let { if (it.isBlank()) old.days else parseDays(it) }
        val schedChanged = time != old.time || days != old.days
        val enabled = if (params.has("enabled")) params.optBoolean("enabled", old.enabled) else old.enabled
        val volume = if (params.has("volume")) {
            if (params.isNull("volume")) null else intParam(params, "volume", 0, 100)
        } else old.volume
        val updated = old.copy(
            name = newName, time = time, days = days, enabled = enabled, volume = volume,
            action = actionParam(params, old.action) ?: old.action,
            lastRunDate = if (schedChanged || (enabled && !old.enabled)) skipIfPassedToday(time, days) else old.lastRunDate,
        )
        checkConflict(updated, old.id)
        routines[routines.indexOf(old)] = updated
        save()
        return routineJson(updated)
    }

    @Synchronized
    fun removeRoutine(params: JSONObject): JSONObject {
        val r = findRoutine(params)
        routines.remove(r)
        save()
        return JSONObject().put("removed", r.name)
    }

    /** Routines whose time has come today and that have not run yet. Marks them as run. */
    @Synchronized
    fun takeDueRoutines(): List<Routine> {
        val now = now()
        val today = now.toLocalDate()
        val due = mutableListOf<Routine>()
        var changed = false
        for ((i, r) in routines.withIndex()) {
            if (!r.enabled || r.lastRunDate == today || now.dayOfWeek !in r.days) continue
            val at = today.atTime(r.time).atZone(now.zone)
            if (now.isBefore(at)) continue
            routines[i] = r.copy(lastRunDate = today)
            changed = true
            // Late beyond the window (device was off): mark the day as handled but do not run.
            if (Duration.between(at, now) <= LATE_WINDOW) due += routines[i]
        }
        if (changed) save()
        return due
    }

    @Synchronized
    fun routineCount(): Int = routines.size

    private fun findRoutine(params: JSONObject): Routine {
        val key = params.optString("id", "").trim().ifEmpty { params.optString("name", "").trim() }
        if (key.isEmpty()) throw CommandFailure("invalid_params", "id or name is required")
        return routines.firstOrNull { it.id == key || it.name == key }
            ?: throw CommandFailure("not_found", "No routine \"$key\"", listRoutines())
    }

    private fun checkConflict(r: Routine, ignoreId: String?) {
        val clash = routines.firstOrNull { it.id != ignoreId && it.time == r.time && it.days.any(r.days::contains) }
        if (clash != null) {
            throw CommandFailure("conflict", "\"${clash.name}\" already runs at ${r.time.format(HHMM)} on overlapping days. Pick another time.")
        }
    }

    /** A routine created after its time today waits until the next scheduled day. */
    private fun skipIfPassedToday(time: LocalTime, days: Set<DayOfWeek>): LocalDate? {
        val now = now()
        return if (now.dayOfWeek in days && !now.toLocalTime().isBefore(time)) now.toLocalDate() else null
    }

    private fun nextRun(r: Routine, now: ZonedDateTime): ZonedDateTime? {
        if (!r.enabled) return null
        for (d in 0..7) {
            val date = now.toLocalDate().plusDays(d.toLong())
            if (date.dayOfWeek !in r.days || date == r.lastRunDate) continue
            val at = date.atTime(r.time).atZone(now.zone)
            if (!at.isBefore(now) || (d == 0 && Duration.between(at, now) <= LATE_WINDOW)) return at
        }
        return null
    }

    private fun routineJson(r: Routine, now: ZonedDateTime = now()): JSONObject {
        val o = JSONObject()
            .put("id", r.id).put("name", r.name).put("time", r.time.format(HHMM))
            .put("days", formatDays(r.days)).put("type", r.action.type).put("enabled", r.enabled)
        r.volume?.let { o.put("volume", it) }
        when (val a = r.action) {
            is RoutineAction.AskMuse -> o.put("prompt", a.prompt)
            is RoutineAction.HomeScene -> o.put("scene", a.scene)
            is RoutineAction.HomeControl -> o.put("control", JSONObject(a.control.toString()))
            RoutineAction.Chime -> Unit
        }
        nextRun(r, now)?.let { o.put("next_run", it.toLocalDateTime().toString().take(16)) }
        return o
    }

    private fun actionParam(params: JSONObject, current: RoutineAction?): RoutineAction? {
        val type = params.optString("type", "").trim().lowercase().ifEmpty { current?.type ?: return null }
        if (type !in ROUTINE_TYPES) throw CommandFailure("invalid_params", "type must be one of ${ROUTINE_TYPES.joinToString()}")
        val keep = current?.takeIf { it.type == type }
        return when (type) {
            "ask_muse" -> {
                val p = params.optString("prompt", "").trim()
                if (p.isEmpty() && keep is RoutineAction.AskMuse) keep
                else {
                    if (p.isEmpty() || p.length > MAX_PROMPT) throw CommandFailure("invalid_params", "prompt is required (max $MAX_PROMPT chars)")
                    RoutineAction.AskMuse(p)
                }
            }
            "home_scene" -> {
                val s = params.optString("scene", "").trim()
                if (s.isEmpty() && keep is RoutineAction.HomeScene) keep
                else {
                    if (s.isEmpty() || s.length > 60) throw CommandFailure("invalid_params", "scene is required")
                    RoutineAction.HomeScene(s)
                }
            }
            "home_control" -> {
                val c = params.optJSONObject("control")
                if (c == null && keep is RoutineAction.HomeControl) keep
                else {
                    if (c == null || c.optString("device").isBlank() || c.optString("action").isBlank()) {
                        throw CommandFailure("invalid_params", "control must be an object with device and action, like home.control")
                    }
                    RoutineAction.HomeControl(JSONObject(c.toString()))
                }
            }
            else -> RoutineAction.Chime
        }
    }

    private fun nameParam(params: JSONObject): String? =
        params.optString("name", "").trim().take(40).ifEmpty { null }

    private fun timeParam(params: JSONObject): LocalTime? {
        val raw = params.optString("time", "").trim()
        if (raw.isEmpty()) return null
        val m = TIME_RE.matchEntire(raw) ?: throw CommandFailure("invalid_params", "time must be HH:MM in 24-hour format")
        return LocalTime.of(m.groupValues[1].toInt(), m.groupValues[2].toInt())
    }

    private fun intParam(params: JSONObject, key: String, min: Int, max: Int): Int? {
        if (!params.has(key) || params.isNull(key)) return null
        val v = (params.opt(key) as? Number)?.toDouble()
        if (v == null || v % 1.0 != 0.0 || v < min || v > max) throw CommandFailure("invalid_params", "$key must be an integer from $min to $max")
        return v.toInt()
    }

    private fun newId() = UUID.randomUUID().toString().take(8)

    // ---------------------------------------------------------------- persistence

    private fun load() {
        try {
            if (file == null || !file.exists()) return
            val o = JSONObject(file.readText())
            o.optJSONArray("routines")?.let { arr ->
                for (i in 0 until arr.length()) decodeRoutine(arr.getJSONObject(i))?.let(routines::add)
            }
            o.optJSONArray("timers")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val t = arr.getJSONObject(i)
                    timers += CountdownTimer(t.getString("id"), t.getString("label"), t.getLong("ends_at_ms"), t.getInt("duration_sec"))
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun decodeRoutine(o: JSONObject): Routine? = try {
        val action = when (o.getString("type")) {
            "ask_muse" -> RoutineAction.AskMuse(o.getString("prompt"))
            "home_scene" -> RoutineAction.HomeScene(o.getString("scene"))
            "home_control" -> RoutineAction.HomeControl(o.getJSONObject("control"))
            else -> RoutineAction.Chime
        }
        Routine(
            o.getString("id"), o.getString("name"), LocalTime.parse(o.getString("time")), parseDays(o.getString("days")),
            action, if (o.has("volume")) o.getInt("volume") else null, o.optBoolean("enabled", true),
            o.optString("last_run", "").ifEmpty { null }?.let(LocalDate::parse),
        )
    } catch (_: Exception) {
        null
    }

    private fun save() {
        if (file == null) return
        try {
            val rs = JSONArray(routines.map { r ->
                val o = JSONObject().put("id", r.id).put("name", r.name).put("time", r.time.format(HHMM))
                    .put("days", formatDays(r.days)).put("type", r.action.type).put("enabled", r.enabled)
                r.volume?.let { o.put("volume", it) }
                r.lastRunDate?.let { o.put("last_run", it.toString()) }
                when (val a = r.action) {
                    is RoutineAction.AskMuse -> o.put("prompt", a.prompt)
                    is RoutineAction.HomeScene -> o.put("scene", a.scene)
                    is RoutineAction.HomeControl -> o.put("control", a.control)
                    RoutineAction.Chime -> Unit
                }
                o
            })
            val ts = JSONArray(timers.map {
                JSONObject().put("id", it.id).put("label", it.label).put("ends_at_ms", it.endsAtMs).put("duration_sec", it.durationSec)
            })
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeText(JSONObject().put("routines", rs).put("timers", ts).toString())
            tmp.renameTo(file)
        } catch (_: Exception) {
        }
    }
}
