package jp.nuits.echomuse.service

import jp.nuits.muse.protocol.CommandFailure
import org.json.JSONObject

// Only the resumed activity can open Settings. Only the main thread changes the pending command.
internal class CommandPermissions {
    companion object {
        const val REQUIRED = "permission_required"
        const val PENDING = "permission_pending"
        private const val MAX_WAIT_MS = 120_000L

        fun missingAccess() = CommandFailure(REQUIRED, "Permission required")
        fun pendingError() = CommandFailure(PENDING, "Return to Echo Muse after granting access. Do not retry.")
    }

    class Pending(val name: String, val percent: Int?, val ownerKey: String, val started: Long) {
        val brightness get() = name == "display.set_brightness"
        fun expired(now: Long) = now - started >= MAX_WAIT_MS

        fun retry(now: Long, execute: (String, JSONObject, String) -> JSONObject): String {
            if (expired(now)) return "時間が経過したため、操作を取り消しました"
            val params = JSONObject()
            if (brightness) params.put("percent", percent)
            val payload = try {
                execute(name, params, ownerKey)
            } catch (e: CommandFailure) {
                return when (e.code) {
                    REQUIRED -> "許可されなかったため、操作を取り消しました"
                    "unpaired" -> "ペアリングが変わったため、操作を取り消しました"
                    "no_active_media_session" -> "操作できる音楽アプリがありません"
                    else -> "操作できませんでした。もう一度お試しください"
                }
            } catch (_: RuntimeException) {
                return "操作できませんでした。もう一度お試しください"
            }
            if (payload.optString("result") == "already in requested state") {
                return if (name == "media.play") "すでに再生中です" else "すでに一時停止中です"
            }
            return when (name) {
                "display.set_brightness" -> "画面の明るさを ${percent}% に設定しました"
                "media.now_playing" -> listOf(payload.optString("title"), payload.optString("artist"))
                    .filter { it.isNotBlank() }.joinToString("  /  ").ifEmpty { "曲名とアーティストの情報がありません" }
                "media.play" -> "再生をリクエストしました"
                "media.pause" -> "一時停止をリクエストしました"
                "media.next" -> "次の曲をリクエストしました"
                "media.previous" -> "前の曲をリクエストしました"
                else -> error("Unexpected command: $name")
            }
        }
    }

    var openSettings: ((Pending) -> Boolean)? = null
    @Volatile private var pending: Pending? = null

    fun isPending(name: String, ownerKey: String, now: Long): Boolean =
        pending?.let { it.ownerKey == ownerKey && it.name == name && !it.expired(now) } == true

    fun request(name: String, params: JSONObject, ownerKey: String, now: Long): CommandFailure {
        if (pending?.let { it.ownerKey == ownerKey && !it.expired(now) } == true) return pendingError()
        val percent = if (name == "display.set_brightness") params.getInt("percent") else null
        val command = Pending(name, percent, ownerKey, now)
        val access = if (command.brightness) "Modify system settings" else "Notification access"
        val open = openSettings ?: return CommandFailure("unavailable", "Open Echo Muse on the device and ask again. $access is required.")
        if (!open(command)) return CommandFailure("unavailable", "Could not open Android Settings. $access is required for Echo Muse.")
        pending = command
        return CommandFailure(
            REQUIRED,
            "$access settings opened. Ask the user to allow Echo Muse and return within two minutes. The device will retry once. Do not repeat the command.",
        )
    }

    fun takeOnReturn(): Pending? = pending.also { pending = null }
}
