package jp.nuits.echomuse.schedule

import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.DayOfWeek
import java.time.LocalTime

class RoutineExecutorTest {
    private val events = mutableListOf<String>()

    private fun executor(
        replies: List<MuseReply> = listOf(MuseReply("一つ目のニュースです。", "m1"), MuseReply("二つ目。", "m2")),
        askFails: Boolean = false,
    ) = RoutineExecutor(
        askMuse = { prompt ->
            events += "ask:${prompt.removePrefix(RoutineExecutor.PROMPT_PREFIX)}"
            if (askFails) throw java.io.IOException("offline")
            replies
        },
        fetchVoice = { id -> events += "tts:$id"; byteArrayOf(1) },
        playMp3 = { events += "play" },
        chime = { events += "chime" },
        home = { cmd, params -> events += "$cmd:${params.optString("device", params.optString("name"))}"; JSONObject() },
        withVolume = { v, block -> events += "volume:$v"; block(); events += "volume:restore" },
        show = { events += "show:${it.lineSequence().firstOrNull() ?: ""}" },
    )

    private fun routine(action: RoutineAction, volume: Int? = 30) =
        Routine("id", "朝のニュース", LocalTime.of(6, 0), DayOfWeek.entries.toSet(), action, volume, true, null)

    @Test
    fun askMuseSpeaksEveryReplyAtRoutineVolume() = runBlocking {
        executor().run(routine(RoutineAction.AskMuse("ニュース3件")))
        assertEquals(
            listOf(
                "volume:30", "show:⏰ 朝のニュース（Muse に問い合わせ中…）", "ask:ニュース3件", "chime",
                "show:⏰ 朝のニュース", "tts:m1", "play", "show:⏰ 朝のニュース", "tts:m2", "play",
                "volume:restore", "show:",
            ),
            events,
        )
    }

    @Test
    fun failureShowsWarningInsteadOfThrowing() = runBlocking {
        executor(askFails = true).run(routine(RoutineAction.AskMuse("ニュース")))
        assertTrue(events.contains("show:⚠ 朝のニュース を実行できませんでした"))
        assertEquals("chime", events.last())
    }

    @Test
    fun emptyReplyIsAFailure() = runBlocking {
        executor(replies = listOf(MuseReply("  ", "m1"))).run(routine(RoutineAction.AskMuse("ニュース")))
        assertTrue(events.contains("show:⚠ 朝のニュース を実行できませんでした"))
        assertTrue(events.none { it.startsWith("tts:") })
    }

    @Test
    fun homeRoutinesCallHomeCommands() = runBlocking {
        val ex = executor()
        ex.run(routine(RoutineAction.HomeScene("おやすみ"), volume = null))
        ex.run(routine(RoutineAction.HomeControl(JSONObject().put("device", "照明").put("action", "off"))))
        assertTrue(events.contains("home.scene:おやすみ"))
        assertTrue(events.contains("home.control:照明"))
    }

    @Test
    fun chimeRoutineRingsThreeTimes() = runBlocking {
        executor().run(routine(RoutineAction.Chime))
        assertEquals(3, events.count { it == "chime" })
    }
}
