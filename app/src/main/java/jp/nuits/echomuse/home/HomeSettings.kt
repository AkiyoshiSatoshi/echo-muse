package jp.nuits.echomuse.home

import org.json.JSONObject
import java.io.File

/**
 * Stores SwitchBot credentials in the app's private files directory (`files/home/`).
 * The token and secret are never logged; only [SwitchBotCredentials.fingerprint] is exposed.
 */
internal class HomeSettings(private val dir: File) {
    private val credentialsFile get() = File(dir, "switchbot.json")
    val acStateFile: File get() = File(dir, "ac_state.json")

    @Synchronized
    fun loadCredentials(): SwitchBotCredentials? = try {
        val o = JSONObject(credentialsFile.readText())
        SwitchBotCredentials(o.getString("token"), o.getString("secret"))
    } catch (_: Exception) {
        null
    }

    @Synchronized
    fun saveCredentials(token: String, secret: String): SwitchBotCredentials {
        val creds = SwitchBotCredentials(token.trim(), secret.trim())
        require(creds.token.matches(TOKEN_RE)) { "token format is invalid" }
        require(creds.secret.matches(TOKEN_RE)) { "secret format is invalid" }
        dir.mkdirs()
        val tmp = File(dir, "switchbot.json.tmp")
        tmp.writeText(JSONObject().put("token", creds.token).put("secret", creds.secret).toString())
        if (!tmp.renameTo(credentialsFile)) throw IllegalStateException("could not save credentials")
        return creds
    }

    @Synchronized
    fun clearCredentials() {
        credentialsFile.delete()
    }

    private companion object {
        val TOKEN_RE = Regex("^[A-Za-z0-9]{16,256}$")
    }
}
