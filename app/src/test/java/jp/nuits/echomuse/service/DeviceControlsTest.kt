package jp.nuits.echomuse.service

import jp.nuits.muse.audio.AndroidSoundPlayer
import jp.nuits.muse.audio.SoundPlayer
import jp.nuits.muse.protocol.CommandFailure
import jp.nuits.muse.protocol.LinkSession
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.Closeable

class DeviceControlsTest {
    private val commands = listOf("audio.set_volume", "display.set_brightness")

    private fun dummyCommands() = EchoMuseRuntime.buildDeviceCommands(
        session = LinkSession(
            noiseHost = "localhost",
            vmId = "vm",
            vmAuthToken = "token",
            device = EchoMuseRuntime.buildDeviceDescription("test"),
        ),
        ownerKey = "owner",
        player = object : SoundPlayer {
            override val state = SoundPlayer.State.IDLE
            override suspend fun play(mp3: ByteArray, limitMs: Int): Int = 0
        },
    )

    private fun expectFailure(block: () -> Unit): CommandFailure {
        try {
            block()
        } catch (e: CommandFailure) {
            return e
        }
        fail("expected CommandFailure")
        throw AssertionError()
    }

    @Test fun registersExpectedCommandsAndGuide() {
        val description = EchoMuseRuntime.buildDeviceDescription("test")
        assertTrue(description.guide.toByteArray(Charsets.UTF_8).size in 1..4096)
        assertTrue(description.guide.contains("echomuse.health"))
        assertTrue(description.guide.contains("sdk_version"))
        assertTrue(description.guide.contains("sound.play"))
        assertTrue(description.guide.contains("home.list"))
        assertTrue(description.guide.contains("before you add, edit or delete any event"))

        val names = dummyCommands().map { it.name }.toSet()
        assertEquals(
            setOf(
                "sound.play",
                "echomuse.health",
                "display.card",
                "audio.set_volume",
                "display.set_brightness",
                "media.play",
                "media.pause",
                "media.next",
                "media.previous",
                "media.now_playing",
                "home.list",
                "home.control",
                "home.scene",
                "timer.set",
                "timer.list",
                "timer.cancel",
                "routine.add",
                "routine.list",
                "routine.update",
                "routine.remove",
            ),
            names,
        )
        assertFalse("device.health" in names)
    }

    @Test fun rejectsUnpairedMediaAccess() {
        for (name in listOf("media.play", "media.pause", "media.next", "media.previous", "media.now_playing")) {
            val failure = expectFailure { EchoMuseRuntime.executeDeviceCommand(name, JSONObject()) }
            assertEquals("unpaired", failure.code)
        }
    }

    @Test fun rejectsInvalidInputsAndUnpairedChanges() {
        for (name in commands) {
            for (value in listOf(null, JSONObject.NULL, "50", true, -1, 0.5, 101)) {
                val failure = expectFailure {
                    EchoMuseRuntime.executeDeviceCommand(name, JSONObject().put("percent", value))
                }
                assertEquals("invalid_params", failure.code)
                assertEquals("percent must be an integer from 0 to 100", failure.message)
            }
            for (value in listOf(0, 50, 100)) {
                val failure = expectFailure {
                    EchoMuseRuntime.executeDeviceCommand(name, JSONObject().put("percent", value))
                }
                assertEquals("unpaired", failure.code)
            }
        }
    }

    @Test fun rejectsLegacyDeviceHealthCommandName() {
        val failure = expectFailure { EchoMuseRuntime.executeDeviceCommand("device.health", JSONObject()) }
        assertEquals("unsupported", failure.code)
    }

    @Test fun healthReportsValidSdkVersionTag() {
        val health = EchoMuseRuntime.executeDeviceCommand("echomuse.health", JSONObject())
        val sdkVersion = health.getString("sdk_version")
        assertTrue("Expected v-prefixed SemVer tag, got $sdkVersion", Regex("^v\\d+\\.\\d+\\.\\d+$").matches(sdkVersion))
        assertTrue(health.has("uptime_seconds"))
        assertTrue(health.has("jvm_used_mb"))
        assertTrue(health.has("wake_word_enabled"))
        assertTrue(health.has("wake_listening_active"))
        assertTrue(health.has("hardware_mic_muted"))
    }

    @Test fun roundsToNearestDeviceStep() {
        assertEquals(0, EchoMuseRuntime.levelForPercent(0, 15))
        assertEquals(5, EchoMuseRuntime.levelForPercent(30, 15))
        assertEquals(15, EchoMuseRuntime.levelForPercent(100, 15))
        assertEquals(128, EchoMuseRuntime.levelForPercent(50, 255))
        assertEquals(255, EchoMuseRuntime.levelForPercent(100, 255))
    }

    @Test fun runtimeSoundPlayerRecoversAfterClose() {
        class FakeSoundPlayer : SoundPlayer, Closeable {
            override var state: SoundPlayer.State = SoundPlayer.State.IDLE
            var playCalls: Int = 0
            var closeCalls: Int = 0

            override suspend fun play(mp3: ByteArray, limitMs: Int): Int {
                check(state != SoundPlayer.State.CLOSED) { "closed player should not be reused" }
                playCalls += 1
                return mp3.size
            }

            override fun close() {
                closeCalls += 1
                state = SoundPlayer.State.CLOSED
            }
        }

        val created = mutableListOf<FakeSoundPlayer>()
        EchoMuseRuntime.closeSoundPlayer()
        EchoMuseRuntime.soundPlayerFactory = { FakeSoundPlayer().also { created += it } }
        try {
            assertEquals(SoundPlayer.State.IDLE, EchoMuseRuntime.runtimeSoundPlayer.state)

            assertEquals(3, runBlocking { EchoMuseRuntime.runtimeSoundPlayer.play(byteArrayOf(1, 2, 3), 5_000) })
            assertEquals(1, created.size)
            assertEquals(1, created[0].playCalls)

            created[0].state = SoundPlayer.State.BUSY
            assertEquals(SoundPlayer.State.BUSY, EchoMuseRuntime.runtimeSoundPlayer.state)

            EchoMuseRuntime.closeSoundPlayer()
            assertEquals(1, created[0].closeCalls)
            assertEquals(SoundPlayer.State.CLOSED, created[0].state)
            assertEquals(SoundPlayer.State.IDLE, EchoMuseRuntime.runtimeSoundPlayer.state)

            assertEquals(2, runBlocking { EchoMuseRuntime.runtimeSoundPlayer.play(byteArrayOf(4, 5), 3_000) })
            assertEquals(2, created.size)
            assertEquals(1, created[1].playCalls)

            created[1].state = SoundPlayer.State.CLOSED
            assertEquals(SoundPlayer.State.IDLE, EchoMuseRuntime.runtimeSoundPlayer.state)

            assertEquals(1, runBlocking { EchoMuseRuntime.runtimeSoundPlayer.play(byteArrayOf(6), 1_000) })
            assertEquals(3, created.size)
            assertEquals(1, created[2].playCalls)
        } finally {
            EchoMuseRuntime.closeSoundPlayer()
            EchoMuseRuntime.soundPlayerFactory = ::AndroidSoundPlayer
        }
    }
}
