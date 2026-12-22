package jp.nuits.echomuse.home

import jp.nuits.muse.protocol.CommandFailure
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

class SwitchBotClientTest {
    private val creds = SwitchBotCredentials("TOKEN1234567890abcd", "SECRET1234567890abc")

    @Test
    fun signMatchesReferenceAlgorithm() {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec("sec".toByteArray(), "HmacSHA256"))
        val expected = Base64.getEncoder().encodeToString(mac.doFinal("tok1661927531000n-1".toByteArray()))
        assertEquals(expected, SwitchBotClient.sign("tok", "sec", 1661927531000L, "n-1"))
    }

    @Test
    fun sendsSignedHeadersAndParsesDevices() {
        var seenHeaders: Map<String, String> = emptyMap()
        var seenUrl = ""
        val client = SwitchBotClient(creds, transport = { method, url, headers, _ ->
            assertEquals("GET", method)
            seenUrl = url
            seenHeaders = headers
            200 to """{"statusCode":100,"message":"success","body":{
                "deviceList":[{"deviceId":"HUB1","deviceName":"ハブミニ","deviceType":"Hub Mini"}],
                "infraredRemoteList":[{"deviceId":"02-1","deviceName":"リビングのエアコン","remoteType":"Air Conditioner","hubDeviceId":"HUB1"}]}}"""
        }, clock = { 1000L }, nonce = { "abc" })

        val devices = client.listDevices()

        assertEquals("https://api.switch-bot.com/v1.1/devices", seenUrl)
        assertEquals(creds.token, seenHeaders["Authorization"])
        assertEquals("1000", seenHeaders["t"])
        assertEquals("abc", seenHeaders["nonce"])
        assertEquals(SwitchBotClient.sign(creds.token, creds.secret, 1000L, "abc"), seenHeaders["sign"])
        assertEquals(2, devices.size)
        assertTrue(devices[1].infrared)
        assertEquals("Air Conditioner", devices[1].type)
    }

    @Test
    fun postsCustomizeCommand() {
        var body = ""
        val client = SwitchBotClient(creds, transport = { _, url, _, b ->
            assertEquals("https://api.switch-bot.com/v1.1/devices/02-1/commands", url)
            body = b ?: ""
            200 to """{"statusCode":100,"body":{},"message":"success"}"""
        })
        client.sendCommand("02-1", "常夜灯", "default", customize = true)
        val o = JSONObject(body)
        assertEquals("常夜灯", o.getString("command"))
        assertEquals("customize", o.getString("commandType"))
    }

    @Test
    fun mapsErrors() {
        fun codeFor(t: HttpTransport): String = try {
            SwitchBotClient(creds, transport = t).listScenes()
            fail("expected error"); ""
        } catch (e: SwitchBotException) {
            e.code
        }
        assertEquals("unauthorized", codeFor { _, _, _, _ -> 401 to """{"message":"Unauthorized"}""" })
        assertEquals("switchbot_190", codeFor { _, _, _, _ -> 200 to """{"statusCode":190,"message":"x"}""" })
        assertEquals("network", codeFor { _, _, _, _ -> throw IOException("down") })
        assertEquals("bad_response", codeFor { _, _, _, _ -> 200 to "<html>" })
    }

    @Test
    fun rejectsPathInjection() {
        val client = SwitchBotClient(creds, transport = { _, _, _, _ -> fail("should not call"); 0 to "" })
        try {
            client.executeScene("../devices")
            fail("expected error")
        } catch (e: SwitchBotException) {
            assertEquals("invalid_params", e.code)
        }
    }

    @Test
    fun credentialsToStringHidesSecret() {
        assertFalse(creds.toString().contains(creds.secret))
        assertFalse(creds.toString().contains(creds.token))
    }
}

class HomeControlTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private class FakeBackend : HomeBackend {
        val sent = mutableListOf<String>()
        var listCalls = 0
        var devices = listOf(
            SwitchBotDevice("HUB1", "ハブミニ", "Hub Mini", false),
            SwitchBotDevice("AC1", "リビングのエアコン", "Air Conditioner", true),
            SwitchBotDevice("TV1", "リビングのテレビ", "TV", true),
            SwitchBotDevice("L1", "リビングの照明", "Light", true),
            SwitchBotDevice("L2", "寝室の照明", "Light", true),
        )

        override fun listDevices(): List<SwitchBotDevice> { listCalls++; return devices }
        override fun listScenes() = listOf(SwitchBotScene("S1", "おやすみ"))
        override fun sendCommand(deviceId: String, command: String, parameter: String, customize: Boolean) {
            sent += "$deviceId:$command:$parameter${if (customize) ":custom" else ""}"
        }
        override fun executeScene(sceneId: String) { sent += "scene:$sceneId" }
    }

    private val backend = FakeBackend()
    private fun control(file: java.io.File? = null) = HomeControl(backend, AcStateStore(file))
    private fun params(vararg kv: Pair<String, Any>) = JSONObject().apply { kv.forEach { (k, v) -> put(k, v) } }

    private fun failure(block: () -> Unit): CommandFailure {
        try { block() } catch (e: CommandFailure) { return e }
        fail("expected CommandFailure"); throw AssertionError()
    }

    @Test
    fun listHidesHubsAndReportsActions() {
        val out = control().list()
        val devices = out.getJSONArray("devices")
        assertEquals(4, devices.length())
        val ac = devices.getJSONObject(0)
        assertEquals("リビングのエアコン", ac.getString("name"))
        assertTrue(ac.getJSONArray("actions").toString().contains("set"))
        assertEquals("おやすみ", out.getJSONArray("scenes").getString(0))
    }

    @Test
    fun lightOnAndBrightnessSteps() {
        val hc = control()
        hc.control(params("device" to "リビングの照明", "action" to "on"))
        hc.control(params("device" to "リビングの照明", "action" to "brightness_down", "steps" to 2))
        assertEquals(listOf("L1:turnOn:default", "L1:brightnessDown:default", "L1:brightnessDown:default"), backend.sent)
    }

    @Test
    fun airConditionerRemembersState() {
        val file = tmp.newFile("ac.json").also { it.delete() }
        val hc = control(file)
        val r = hc.control(params("device" to "エアコン", "action" to "set", "temperature" to 27, "mode" to "heat"))
        assertEquals("on", r.getJSONObject("state").getString("power"))
        hc.control(params("device" to "エアコン", "action" to "off"))
        // A fresh controller reloads the remembered state from disk.
        control(file).control(params("device" to "エアコン", "action" to "on"))
        assertEquals(listOf("AC1:setAll:27,5,1,on", "AC1:setAll:27,5,1,off", "AC1:setAll:27,5,1,on"), backend.sent)
    }

    @Test
    fun acDefaultsToCool26() {
        control().control(params("device" to "リビングのエアコン", "action" to "on"))
        assertEquals("AC1:setAll:26,2,1,on", backend.sent.single())
    }

    @Test
    fun tvChannelAndVolume() {
        val hc = control()
        hc.control(params("device" to "テレビ", "action" to "channel", "channel" to 4))
        hc.control(params("device" to "テレビ", "action" to "volume_up"))
        assertEquals(listOf("TV1:SetChannel:4", "TV1:volumeAdd:default"), backend.sent)
    }

    @Test
    fun normalizesNamesWithSpacesAndWidth() {
        control().control(params("device" to "リビングの　テレビ", "action" to "off"))
        assertEquals("TV1:turnOff:default", backend.sent.single())
    }

    @Test
    fun ambiguousNameAsksWhichOne() {
        val e = failure { control().control(params("device" to "照明", "action" to "on")) }
        assertEquals("ambiguous", e.code)
        assertTrue(backend.sent.isEmpty())
    }

    @Test
    fun unknownDeviceRefreshesOnceThenFails() {
        val e = failure { control().control(params("device" to "扇風機", "action" to "on")) }
        assertEquals("not_found", e.code)
        assertEquals(2, backend.listCalls)
    }

    @Test
    fun rejectsUnsupportedAndInvalidParams() {
        val hc = control()
        assertEquals("unsupported", failure { hc.control(params("device" to "テレビ", "action" to "set", "temperature" to 25)) }.code)
        // Hubs are infrastructure, not appliances, so they are not addressable.
        assertEquals("not_found", failure { hc.control(params("device" to "ハブミニ", "action" to "on")) }.code)
        assertEquals("invalid_params", failure { hc.control(params("device" to "エアコン", "action" to "set", "temperature" to 40)) }.code)
        assertEquals("invalid_params", failure { hc.control(params("device" to "エアコン", "action" to "set")) }.code)
        assertEquals("invalid_params", failure { hc.control(params("device" to "テレビ", "action" to "volume_up", "steps" to 50)) }.code)
        assertEquals("invalid_params", failure { hc.control(params("device" to "テレビ", "action" to "explode")) }.code)
        assertTrue(backend.sent.isEmpty())
    }

    @Test
    fun customButtonAndScene() {
        val hc = control()
        hc.control(params("device" to "リビングの照明", "action" to "button", "button" to "常夜灯"))
        hc.scene(params("name" to "おやすみ"))
        assertEquals(listOf("L1:常夜灯:default:custom", "scene:S1"), backend.sent)
    }

    @Test
    fun cachesDeviceListBetweenCommands() {
        val hc = control()
        hc.control(params("device" to "テレビ", "action" to "on"))
        hc.control(params("device" to "テレビ", "action" to "off"))
        assertEquals(1, backend.listCalls)
    }
}

class HomeSettingsTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun savesAndLoadsCredentials() {
        val s = HomeSettings(tmp.newFolder("home"))
        s.saveCredentials(" abcdef0123456789abcd ", "SECRETsecret0123")
        assertEquals("abcdef0123456789abcd", s.loadCredentials()?.token)
        s.clearCredentials()
        assertEquals(null, s.loadCredentials())
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsMalformedToken() {
        HomeSettings(tmp.newFolder("home")).saveCredentials("bad token; rm -rf", "SECRETsecret0123")
    }
}
