package jp.nuits.echomuse.home

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.Base64
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** Minimal HTTP abstraction so the SwitchBot client can be unit-tested without network access. */
internal fun interface HttpTransport {
    /** Returns HTTP status code and response body. Throws [IOException] on network failure. */
    fun execute(method: String, url: String, headers: Map<String, String>, body: String?): Pair<Int, String>
}

internal object UrlConnectionTransport : HttpTransport {
    private const val TIMEOUT_MS = 10_000

    override fun execute(method: String, url: String, headers: Map<String, String>, body: String?): Pair<Int, String> {
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            conn.requestMethod = method
            conn.connectTimeout = TIMEOUT_MS
            conn.readTimeout = TIMEOUT_MS
            conn.instanceFollowRedirects = false
            headers.forEach { (k, v) -> conn.setRequestProperty(k, v) }
            if (body != null) {
                conn.doOutput = true
                conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            return code to text
        } finally {
            conn.disconnect()
        }
    }
}

internal data class SwitchBotCredentials(val token: String, val secret: String) {
    init {
        require(token.isNotBlank() && secret.isNotBlank()) { "token and secret are required" }
    }

    /** Short non-secret identifier for logs and UI. */
    val fingerprint: String get() = "…" + token.takeLast(4)

    override fun toString(): String = "SwitchBotCredentials($fingerprint)"
}

internal data class SwitchBotDevice(
    val id: String,
    val name: String,
    /** Physical device type ("Hub 2", "Plug Mini (JP)") or IR remote type ("Air Conditioner", "TV", "Light"). */
    val type: String,
    val infrared: Boolean,
)

internal data class SwitchBotScene(val id: String, val name: String)

/** Error from SwitchBot (HTTP failure or non-100 statusCode). Never contains credentials. */
internal class SwitchBotException(val code: String, message: String) : Exception(message)

/**
 * SwitchBot Open API v1.1 client.
 * https://github.com/OpenWonderLabs/SwitchBotAPI
 */
/** Backend used by [HomeControl]. Implemented by [SwitchBotClient]; replaceable for tests or other vendors. */
internal interface HomeBackend {
    fun listDevices(): List<SwitchBotDevice>
    fun listScenes(): List<SwitchBotScene>
    fun sendCommand(deviceId: String, command: String, parameter: String = "default", customize: Boolean = false)
    fun executeScene(sceneId: String)
}

internal class SwitchBotClient(
    private val credentials: SwitchBotCredentials,
    private val transport: HttpTransport = UrlConnectionTransport,
    private val clock: () -> Long = System::currentTimeMillis,
    private val nonce: () -> String = { UUID.randomUUID().toString() },
    private val baseUrl: String = "https://api.switch-bot.com/v1.1",
) : HomeBackend {
    companion object {
        /** sign = Base64(HMAC-SHA256(secret, token + t + nonce)) */
        fun sign(token: String, secret: String, t: Long, nonce: String): String {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(secret.toByteArray(Charsets.UTF_8), "HmacSHA256"))
            val digest = mac.doFinal("$token$t$nonce".toByteArray(Charsets.UTF_8))
            return Base64.getEncoder().encodeToString(digest)
        }
    }

    override fun listDevices(): List<SwitchBotDevice> {
        val body = request("GET", "/devices", null) as? JSONObject ?: JSONObject()
        val out = mutableListOf<SwitchBotDevice>()
        body.optJSONArray("deviceList")?.forEachObject { o ->
            out += SwitchBotDevice(o.optString("deviceId"), o.optString("deviceName"), o.optString("deviceType"), infrared = false)
        }
        body.optJSONArray("infraredRemoteList")?.forEachObject { o ->
            out += SwitchBotDevice(o.optString("deviceId"), o.optString("deviceName"), o.optString("remoteType"), infrared = true)
        }
        return out.filter { it.id.isNotEmpty() }
    }

    override fun listScenes(): List<SwitchBotScene> {
        val body = request("GET", "/scenes", null) as? JSONArray ?: JSONArray()
        val out = mutableListOf<SwitchBotScene>()
        body.forEachObject { o -> out += SwitchBotScene(o.optString("sceneId"), o.optString("sceneName")) }
        return out.filter { it.id.isNotEmpty() }
    }

    override fun sendCommand(deviceId: String, command: String, parameter: String, customize: Boolean) {
        val payload = JSONObject()
            .put("command", command)
            .put("parameter", parameter)
            .put("commandType", if (customize) "customize" else "command")
        request("POST", "/devices/${pathSegment(deviceId)}/commands", payload.toString())
    }

    override fun executeScene(sceneId: String) {
        request("POST", "/scenes/${pathSegment(sceneId)}/execute", null)
    }

    private fun pathSegment(id: String): String {
        if (!id.matches(Regex("^[A-Za-z0-9_-]{1,64}$"))) throw SwitchBotException("invalid_params", "invalid id")
        return id
    }

    private fun request(method: String, path: String, body: String?): Any? {
        val t = clock()
        val n = nonce()
        val headers = mapOf(
            "Authorization" to credentials.token,
            "sign" to sign(credentials.token, credentials.secret, t, n),
            "t" to t.toString(),
            "nonce" to n,
            "Content-Type" to "application/json; charset=utf8",
        )
        val (status, text) = try {
            transport.execute(method, baseUrl + path, headers, body ?: if (method == "POST") "{}" else null)
        } catch (e: IOException) {
            throw SwitchBotException("network", "SwitchBot unreachable: ${e.javaClass.simpleName}")
        }
        when (status) {
            401 -> throw SwitchBotException("unauthorized", "SwitchBot rejected the token (invalid credentials or daily limit reached)")
            429 -> throw SwitchBotException("rate_limited", "SwitchBot rate limit reached")
            !in 200..299 -> throw SwitchBotException("http_$status", "SwitchBot HTTP $status")
        }
        val json = try {
            JSONObject(text)
        } catch (e: Exception) {
            throw SwitchBotException("bad_response", "SwitchBot returned an unreadable response")
        }
        val code = json.optInt("statusCode", -1)
        if (code != 100) {
            val msg = json.optString("message", "").take(120)
            throw SwitchBotException("switchbot_$code", "SwitchBot statusCode $code: $msg")
        }
        return json.opt("body")
    }
}

private inline fun JSONArray.forEachObject(block: (JSONObject) -> Unit) {
    for (i in 0 until length()) optJSONObject(i)?.let(block)
}
