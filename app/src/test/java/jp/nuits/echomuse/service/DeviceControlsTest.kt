package jp.nuits.echomuse.service

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

class DeviceControlsTest {
    private val commands = listOf("audio.set_volume", "display.set_brightness")

    @Test fun registersMediaCommandsAndRejectsUnpairedAccess() {
        val registered = EchoMuseRuntime.buildDeviceDescription("test").registerMessage("1")
            .getJSONObject("params").getJSONObject("commands_v2")
        for (name in listOf("media.play", "media.pause", "media.next", "media.previous", "media.now_playing")) {
            assertEquals(0, registered.getJSONObject(name).getJSONObject("required").length())
            assertEquals("unpaired", EchoMuseRuntime.executeDeviceCommand(name, JSONObject()).getString("error"))
        }
    }

    @Test fun registersRequiredIntegerPercent() {
        val registered = EchoMuseRuntime.buildDeviceDescription("test").registerMessage("1")
            .getJSONObject("params").getJSONObject("commands_v2")
        for (name in commands) {
            val percent = registered.getJSONObject(name).getJSONObject("required").getJSONObject("percent")
            assertEquals("integer", percent.getString("type"))
        }
    }

    @Test fun rejectsInvalidInputsAndUnpairedChanges() {
        for (name in commands) {
            for (value in listOf(null, JSONObject.NULL, "50", true, -1, 0.5, 101)) {
                val result = EchoMuseRuntime.executeDeviceCommand(name, JSONObject().put("percent", value))
                assertEquals("percent must be an integer from 0 to 100", result.getString("error"))
            }
            for (value in listOf(0, 50, 100)) {
                val result = EchoMuseRuntime.executeDeviceCommand(name, JSONObject().put("percent", value))
                assertEquals("unpaired", result.getString("error"))
            }
        }
    }

    @Test fun roundsToNearestDeviceStep() {
        assertEquals(0, EchoMuseRuntime.levelForPercent(0, 15))
        assertEquals(5, EchoMuseRuntime.levelForPercent(30, 15))
        assertEquals(15, EchoMuseRuntime.levelForPercent(100, 15))
        assertEquals(128, EchoMuseRuntime.levelForPercent(50, 255))
        assertEquals(255, EchoMuseRuntime.levelForPercent(100, 255))
    }
}
