package jp.nuits.echomuse.home

import jp.nuits.muse.protocol.CommandFailure
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.Normalizer

/**
 * Translates Muse `home.*` commands into SwitchBot API calls.
 *
 * Devices are discovered from the SwitchBot account, so the names the family gives devices in the
 * SwitchBot app (e.g. "リビングのエアコン") are what Muse matches against. No local mapping file is needed.
 */
internal class HomeControl(
    private val backend: HomeBackend,
    private val acStateStore: AcStateStore,
    private val clock: () -> Long = System::currentTimeMillis,
    private val cacheTtlMs: Long = 10 * 60_000L,
) {
    companion object {
        const val MAX_STEPS = 10
        val ACTIONS = listOf(
            "on", "off", "set", "volume_up", "volume_down", "channel_up", "channel_down",
            "channel", "brightness_up", "brightness_down", "button",
        )
        private val AC_MODES = mapOf("auto" to 1, "cool" to 2, "dry" to 3, "fan" to 4, "heat" to 5)
        private val AC_FANS = mapOf("auto" to 1, "low" to 2, "medium" to 3, "high" to 4)
        private val TV_TYPES = setOf("tv", "iptv/streamer", "set top box", "iptv", "streamer")
        private val VOLUME_TYPES = TV_TYPES + "speaker"
        const val IR_NOTE = "Infrared command sent. The appliance's actual state cannot be confirmed."
    }

    private var deviceCache: Pair<Long, List<SwitchBotDevice>>? = null
    private var sceneCache: Pair<Long, List<SwitchBotScene>>? = null

    @Synchronized
    fun list(): JSONObject {
        val devices = devices(forceRefresh = true)
        val scenes = scenes(forceRefresh = true)
        return JSONObject()
            .put("devices", JSONArray().apply {
                devices.filterNot { isHub(it) }.forEach { d ->
                    put(JSONObject()
                        .put("name", d.name)
                        .put("type", d.type)
                        .put("infrared", d.infrared)
                        .put("actions", JSONArray(actionsFor(d))))
                }
            })
            .put("scenes", JSONArray().apply { scenes.forEach { put(it.name) } })
    }

    @Synchronized
    fun control(params: JSONObject): JSONObject {
        val query = params.optString("device", "").trim()
        val action = params.optString("action", "").trim().lowercase()
        if (query.isEmpty()) throw CommandFailure("invalid_params", "device is required")
        if (action !in ACTIONS) throw CommandFailure("invalid_params", "action must be one of ${ACTIONS.joinToString()}")
        val device = resolveDevice(query)
        val type = device.type.lowercase()
        val steps = optSteps(params)
        val result = JSONObject().put("device", device.name).put("action", action)

        fun requireType(ok: Boolean) {
            if (!ok) throw CommandFailure("unsupported", "${device.name} (${device.type}) does not support $action")
        }
        fun send(command: String, parameter: String = "default", customize: Boolean = false) =
            call { backend.sendCommand(device.id, command, parameter, customize) }

        when (action) {
            "on", "off" -> {
                requireType(type != "others")
                if (type == "air conditioner") {
                    // setAll keeps the remembered temperature/mode/fan so "turn on" restores the last setting.
                    val st = acStateStore.get(device.id).copy(power = action == "on")
                    send("setAll", st.toParameter())
                    acStateStore.put(device.id, st)
                    result.put("state", st.toJson())
                } else {
                    send(if (action == "on") "turnOn" else "turnOff")
                }
            }
            "set" -> {
                requireType(type == "air conditioner")
                val prev = acStateStore.get(device.id)
                val temp = if (params.has("temperature")) {
                    val v = (params.opt("temperature") as? Number)?.toDouble()
                    if (v == null || v % 1.0 != 0.0 || v !in 16.0..30.0) {
                        throw CommandFailure("invalid_params", "temperature must be an integer from 16 to 30")
                    }
                    v.toInt()
                } else prev.temperature
                val mode = optEnum(params, "mode", AC_MODES.keys) ?: prev.mode
                val fan = optEnum(params, "fan", AC_FANS.keys) ?: prev.fan
                if (!params.has("temperature") && !params.has("mode") && !params.has("fan")) {
                    throw CommandFailure("invalid_params", "set needs temperature, mode or fan")
                }
                val st = AcState(temp, mode, fan, power = true)
                send("setAll", st.toParameter())
                acStateStore.put(device.id, st)
                result.put("state", st.toJson())
            }
            "volume_up", "volume_down" -> {
                requireType(device.infrared && type in VOLUME_TYPES)
                repeat(steps) { send(if (action == "volume_up") "volumeAdd" else "volumeSub") }
                result.put("steps", steps)
            }
            "channel_up", "channel_down" -> {
                requireType(device.infrared && type in TV_TYPES)
                repeat(steps) { send(if (action == "channel_up") "channelAdd" else "channelSub") }
                result.put("steps", steps)
            }
            "channel" -> {
                requireType(device.infrared && type in TV_TYPES)
                val ch = (params.opt("channel") as? Number)?.toDouble()
                if (ch == null || ch % 1.0 != 0.0 || ch !in 1.0..999.0) {
                    throw CommandFailure("invalid_params", "channel must be an integer from 1 to 999")
                }
                send("SetChannel", ch.toInt().toString())
                result.put("channel", ch.toInt())
            }
            "brightness_up", "brightness_down" -> {
                requireType(device.infrared && type == "light")
                repeat(steps) { send(if (action == "brightness_up") "brightnessUp" else "brightnessDown") }
                result.put("steps", steps)
            }
            "button" -> {
                requireType(device.infrared)
                val button = params.optString("button", "").trim()
                if (button.isEmpty() || button.length > 40) {
                    throw CommandFailure("invalid_params", "button must be the custom button name set in the SwitchBot app")
                }
                send(button, customize = true)
                result.put("button", button)
            }
        }
        if (device.infrared) result.put("note", IR_NOTE)
        return result
    }

    @Synchronized
    fun scene(params: JSONObject): JSONObject {
        val query = params.optString("name", "").trim()
        if (query.isEmpty()) throw CommandFailure("invalid_params", "name is required")
        val scene = resolveByName(query, { scenes(it) }, { it.name }, "scene")
        call { backend.executeScene(scene.id) }
        return JSONObject().put("scene", scene.name).put("executed", true)
    }

    internal fun actionsFor(d: SwitchBotDevice): List<String> {
        val t = d.type.lowercase()
        if (!d.infrared) return listOf("on", "off")
        val base = if (t == "others") mutableListOf() else mutableListOf("on", "off")
        when {
            t == "air conditioner" -> base += "set"
            t in TV_TYPES -> base += listOf("volume_up", "volume_down", "channel_up", "channel_down", "channel")
            t == "speaker" -> base += listOf("volume_up", "volume_down")
            t == "light" -> base += listOf("brightness_up", "brightness_down")
        }
        base += "button"
        return base
    }

    private fun isHub(d: SwitchBotDevice) = !d.infrared && d.type.lowercase().startsWith("hub")

    private fun resolveDevice(query: String): SwitchBotDevice {
        val candidates = { refresh: Boolean -> devices(refresh).filterNot { isHub(it) } }
        candidates(false).firstOrNull { it.id == query }?.let { return it }
        return resolveByName(query, candidates, { it.name }, "device")
    }

    /** Exact (normalized) name match first, then a unique partial match. Refreshes the cache once on a miss. */
    private fun <T> resolveByName(query: String, source: (Boolean) -> List<T>, name: (T) -> String, kind: String): T {
        val q = normalize(query)
        for (refresh in listOf(false, true)) {
            val items = source(refresh)
            items.firstOrNull { normalize(name(it)) == q }?.let { return it }
            val partial = items.filter { normalize(name(it)).contains(q) || q.contains(normalize(name(it))) }
            if (partial.size == 1) return partial[0]
            if (partial.size > 1) {
                throw CommandFailure(
                    "ambiguous", "Multiple ${kind}s match \"$query\". Ask which one.",
                    JSONObject().put("candidates", JSONArray(partial.map(name))),
                )
            }
        }
        throw CommandFailure(
            "not_found", "No $kind named \"$query\". Use home.list to see names.",
            JSONObject().put("available", JSONArray(source(false).map(name))),
        )
    }

    private fun devices(forceRefresh: Boolean): List<SwitchBotDevice> {
        val now = clock()
        deviceCache?.let { (at, list) -> if (!forceRefresh && now - at < cacheTtlMs) return list }
        return call { backend.listDevices() }.also { deviceCache = now to it }
    }

    private fun scenes(forceRefresh: Boolean): List<SwitchBotScene> {
        val now = clock()
        sceneCache?.let { (at, list) -> if (!forceRefresh && now - at < cacheTtlMs) return list }
        return call { backend.listScenes() }.also { sceneCache = now to it }
    }

    private fun optSteps(params: JSONObject): Int {
        if (!params.has("steps")) return 1
        val v = (params.opt("steps") as? Number)?.toDouble()
        if (v == null || v % 1.0 != 0.0 || v !in 1.0..MAX_STEPS.toDouble()) {
            throw CommandFailure("invalid_params", "steps must be an integer from 1 to $MAX_STEPS")
        }
        return v.toInt()
    }

    private fun optEnum(params: JSONObject, key: String, allowed: Set<String>): String? {
        if (!params.has(key)) return null
        val v = params.optString(key, "").trim().lowercase()
        if (v !in allowed) throw CommandFailure("invalid_params", "$key must be one of ${allowed.joinToString()}")
        return v
    }

    private inline fun <T> call(block: () -> T): T = try {
        block()
    } catch (e: SwitchBotException) {
        throw CommandFailure(if (e.code == "unauthorized") "unauthorized" else "failed", e.message ?: e.code)
    }

    private fun normalize(s: String): String =
        Normalizer.normalize(s, Normalizer.Form.NFKC).lowercase().replace(Regex("[\\s・_\\-]"), "")
}

internal data class AcState(
    val temperature: Int = 26,
    val mode: String = "cool",
    val fan: String = "auto",
    val power: Boolean = false,
) {
    fun toParameter(): String {
        val m = mapOf("auto" to 1, "cool" to 2, "dry" to 3, "fan" to 4, "heat" to 5).getValue(mode)
        val f = mapOf("auto" to 1, "low" to 2, "medium" to 3, "high" to 4).getValue(fan)
        return "$temperature,$m,$f,${if (power) "on" else "off"}"
    }

    fun toJson(): JSONObject = JSONObject()
        .put("temperature", temperature).put("mode", mode).put("fan", fan).put("power", if (power) "on" else "off")

    companion object {
        fun fromJson(o: JSONObject): AcState? = try {
            AcState(o.getInt("temperature"), o.getString("mode"), o.getString("fan"), o.getString("power") == "on")
                .also { it.toParameter() }
        } catch (e: Exception) {
            null
        }
    }
}

/** Remembers the last air-conditioner settings sent, because IR remotes cannot read state back. */
internal class AcStateStore(private val file: File?) {
    private val states = mutableMapOf<String, AcState>()

    init {
        try {
            if (file != null && file.exists()) {
                val o = JSONObject(file.readText())
                o.keys().forEach { k -> o.optJSONObject(k)?.let(AcState::fromJson)?.let { states[k] = it } }
            }
        } catch (_: Exception) {
        }
    }

    @Synchronized
    fun get(deviceId: String): AcState = states[deviceId] ?: AcState()

    @Synchronized
    fun put(deviceId: String, state: AcState) {
        states[deviceId] = state
        if (file == null) return
        try {
            val o = JSONObject()
            states.forEach { (k, v) -> o.put(k, v.toJson()) }
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeText(o.toString())
            tmp.renameTo(file)
        } catch (_: Exception) {
        }
    }
}
