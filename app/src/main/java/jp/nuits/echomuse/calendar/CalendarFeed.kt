package jp.nuits.echomuse.calendar

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FilterInputStream
import java.io.FilterReader
import java.io.IOException
import java.io.InputStream
import java.io.Reader
import java.net.HttpURLConnection
import java.net.URL
import java.time.Instant
import java.time.ZoneId
import java.time.temporal.ChronoUnit

/**
 * Google Calendar iCal addresses, kept in the app's private files directory.
 * A secret address works like a password: never log it or put it in an error message.
 */
internal class CalendarSettings(private val file: File) {
    @Synchronized
    fun load(): List<String> = try {
        val urls = JSONObject(file.readText()).getJSONArray("urls")
        (0 until urls.length()).map { urls.getString(it) }
    } catch (_: Exception) {
        emptyList()
    }

    /** Adds one calendar and returns how many are registered. */
    @Synchronized
    fun add(url: String): Int {
        val value = url.trim()
        require(value.matches(URL_RE)) { "not a Google Calendar iCal address" }
        val urls = (load() + value).distinct()
        require(urls.size <= MAX_CALENDARS) { "at most $MAX_CALENDARS calendars" }
        file.parentFile?.mkdirs()
        val tmp = File(file.path + ".tmp")
        tmp.writeText(JSONObject().put("urls", JSONArray(urls)).toString())
        check(tmp.renameTo(file)) { "could not save calendars" }
        return urls.size
    }

    @Synchronized
    fun clear() {
        file.delete()
    }

    companion object {
        const val MAX_CALENDARS = 5
        private val URL_RE = Regex(
            "^https://calendar\\.google\\.com/calendar/ical/[A-Za-z0-9._%@+-]+/(public|private-[A-Za-z0-9]+)/basic\\.ics$",
        )
    }
}

internal class CalendarFeed(
    private val zone: () -> ZoneId = { ZoneId.systemDefault() },
    private val open: (String) -> Reader = { openHttps(it) },
) {
    /** Events from the start of today through [DAYS] days. Throws if any calendar can't be read. */
    fun fetch(urls: List<String>, now: Instant = Instant.now()): List<CalendarEvent> {
        val z = zone()
        val from = now.atZone(z).truncatedTo(ChronoUnit.DAYS)
        val parser = IcsParser(z)
        return urls
            .flatMap { url -> open(url).use { parser.parse(it, from.toInstant(), from.plusDays(DAYS).toInstant()) } }
            .distinct() // The same event shared across two family calendars.
            .sortedWith(compareBy({ it.startMs }, { !it.allDay }))
    }

    companion object {
        const val DAYS = 8L
        private const val TIMEOUT_MS = 20_000
        private const val MAX_BYTES = 30L * 1024 * 1024

        private fun openHttps(url: String): Reader {
            val conn = URL(url).openConnection() as HttpURLConnection
            try {
                conn.connectTimeout = TIMEOUT_MS
                conn.readTimeout = TIMEOUT_MS
                conn.instanceFollowRedirects = false
                val code = conn.responseCode
                if (code != 200) throw IOException("HTTP $code")
                return object : FilterReader(limited(conn.inputStream).bufferedReader()) {
                    override fun close() = try {
                        super.close()
                    } finally {
                        conn.disconnect()
                    }
                }
            } catch (e: Exception) {
                conn.disconnect()
                throw e
            }
        }

        private fun limited(input: InputStream) = object : FilterInputStream(input) {
            private var total = 0L

            override fun read(): Int = super.read().also { if (it >= 0) count(1) }

            override fun read(b: ByteArray, off: Int, len: Int): Int =
                super.read(b, off, len).also { if (it > 0) count(it) }

            private fun count(n: Int) {
                total += n
                if (total > MAX_BYTES) throw IOException("calendar too large")
            }
        }
    }
}
