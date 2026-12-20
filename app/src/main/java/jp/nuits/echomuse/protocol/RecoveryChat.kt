package jp.nuits.echomuse.protocol

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.URLEncoder
import java.util.UUID
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.json.JSONObject

// Each recovery starts a new side chat. Only the explicit opt-in posts a second message.
internal object RecoveryChat {
    const val EXPLAIN = """Echo Muse からの自動連絡です。VM の休止から接続が復旧しました。
利用者に日本語で、復旧したことと、通知なしで5分ごとに Echo Muse の接続を確認する定期タスクが休止予防に役立つ可能性を説明してください。
1日288回で利用枠や計算資源を消費する可能性、効果は保証されないこと、解除まで続くことを必ず伝え、希望する場合は画面の「定期確認を依頼」を押すよう案内してください。
短い音声メッセージ1件で答えてください。これは説明だけの依頼です。タスクの作成・変更や操作は一切しないでください。"""
    const val REQUEST = """利用者が Echo Muse の画面で「定期確認を依頼」を選びました。
同等の定期タスクがあれば重複作成しないでください。なければ5分ごとに Echo Muse の接続状態だけを確認する定期タスクを通知なしで設定してください。
追加料金が発生する場合や、この条件で設定できない場合は作成しないでください。結果と解除方法をこのチャットに返信してください。"""

    private fun headers(vararg extra: NoiseHeader) = listOf(
        NoiseHeader("x-request-id", UUID.randomUUID().toString()),
        NoiseHeader("x-app-id", "musegadget"), *extra,
    )

    suspend fun post(session: LinkSession, chatId: String, approved: Boolean): Set<String> {
        val body = JSONObject().put("session_id", chatId).put("device_id", session.nodeId)
            .put("message", if (approved) REQUEST else EXPLAIN)
            .put("output_modality", if (approved) "text" else "voice")
        val (status, data) = session.request("POST", "/chat/stream", body.toString().toByteArray(),
            headers(NoiseHeader("Content-Type", "application/json")))
        if (status !in 200..299) throw IOException("Recovery chat HTTP $status")
        val ack = JSONObject(String(data, Charsets.UTF_8))
        val result = ack.optJSONObject("result") ?: ack
        return listOf("message_id", "reply_to_message_id").mapNotNull { result.opt(it) as? String }
            .filter { it.isNotBlank() }.toSet().also { if (it.isEmpty()) throw IOException("Missing message ID") }
    }

    suspend fun explanation(session: LinkSession, chatId: String): ByteArray {
        // The first POST creates the side chat. Subscribe to that chat only, never the main chat.
        val sent = post(session, chatId, approved = false)
        val stream = session.openStreamRequest("POST", "/chat/subscribe",
            headers(NoiseHeader("Content-Type", "application/json"), NoiseHeader("Accept", "application/x-ndjson")),
            completeBody = JSONObject().put("session_id", chatId).toString().toByteArray())
        val messageId = try {
            stream.waitResponse()
            val reader = RecoveryReply(chatId, sent)
            var reply: String? = null
            while (reply == null) {
                val bytes = stream.readChunk() ?: throw IOException("Recovery chat ended without reply")
                reply = reader.feed(bytes)
            }
            reply
        } finally {
            withContext(NonCancellable) { stream.close() }
        }
        val id = URLEncoder.encode(messageId, "UTF-8").replace("+", "%20")
        val audio = session.openStreamRequest("GET", "/api/voice/tts-stream?message_id=$id",
            headers(NoiseHeader("Accept", "audio/mpeg")), completeBody = ByteArray(0))
        try {
            audio.waitResponse()
            val bytes = ByteArrayOutputStream()
            while (true) {
                val chunk = audio.readChunk() ?: break
                if (bytes.size() + chunk.size > 8 * 1024 * 1024) throw IOException("Recovery audio too large")
                bytes.write(chunk)
            }
            return bytes.toByteArray()
        } finally {
            withContext(NonCancellable) { audio.close() }
        }
    }
}

internal class RecoveryReply(private val chatId: String, private val sent: Set<String>) {
    private val line = ByteArrayOutputStream()

    fun feed(chunk: ByteArray): String? {
        for (byte in chunk) {
            if (byte != '\n'.code.toByte()) {
                if (line.size() >= 256 * 1024) throw IOException("Recovery chat event too large")
                line.write(byte.toInt())
                continue
            }
            val text = line.toString("UTF-8")
            line.reset()
            if (text.isBlank()) continue
            val event = JSONObject(text)
            if (event.optString("type") != "event") continue
            val payload = event.optJSONObject("payload") ?: continue
            val session = payload.optString("session_id", event.optString("session_id"))
            if (session.isNotEmpty() && session != chatId) continue
            when (event.optString("event")) {
                "delta.message_done" -> Unit
                "message.assistant" -> if (!payload.optBoolean("display_text_ready", true)) continue
                else -> continue
            }
            if (payload.optString("role") == "user") continue
            val id = (payload.opt("message_id") as? String ?: event.opt("message_id") as? String
                ?: payload.opt("id") as? String) ?: continue
            val parent = payload.opt("reply_to_message_id") as? String ?: payload.opt("parent_message_id") as? String
            if (!parent.isNullOrBlank() && parent !in sent && parent != id) continue
            if (id.isNotBlank() && id !in sent) return id
        }
        return null
    }
}
