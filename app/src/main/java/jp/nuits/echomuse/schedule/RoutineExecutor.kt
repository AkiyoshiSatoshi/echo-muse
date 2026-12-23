package jp.nuits.echomuse.schedule

import jp.nuits.muse.protocol.CommandFailure
import kotlinx.coroutines.CancellationException
import org.json.JSONObject

/** One spoken reply from Muse: caption text and the message id used to fetch its voice. */
internal data class MuseReply(val text: String, val messageId: String)

/**
 * Runs a [Routine]. Device side effects are injected so the flow can be unit-tested.
 * Never throws except for cancellation; failures are shown on screen with a chime.
 */
internal class RoutineExecutor(
    private val askMuse: suspend (prompt: String) -> List<MuseReply>,
    private val fetchVoice: suspend (messageId: String) -> ByteArray,
    /** Plays an MP3 and suspends until it ends (or is stopped). */
    private val playMp3: suspend (ByteArray) -> Unit,
    private val chime: suspend () -> Unit,
    private val home: (command: String, params: JSONObject) -> JSONObject,
    /** Runs [block] with media volume at [percent] (null = unchanged), restoring it afterwards. */
    private val withVolume: suspend (percent: Int?, block: suspend () -> Unit) -> Unit,
    /** Shows a short status line on the standby screen; empty clears it. */
    private val show: (String) -> Unit,
    private val log: (String) -> Unit = {},
) {
    companion object {
        /** Prepended to ask_muse prompts so the answer suits being read aloud by a speaker. */
        const val PROMPT_PREFIX =
            "[Echo Show 5 の定時ルーチンからの自動依頼です。返答はそのまま音声で読み上げます。" +
                "URL・記号・表・絵文字は使わず、聞き取りやすい自然な日本語で簡潔に答えてください。" +
                "確認や質問は返さず、依頼の内容だけを答えてください。]\n"
        const val CAPTION_MAX = 160
    }

    suspend fun run(routine: Routine) {
        try {
            withVolume(routine.volume) {
                when (val a = routine.action) {
                    is RoutineAction.AskMuse -> askAndSpeak(routine, a.prompt)
                    is RoutineAction.HomeScene -> {
                        show("⏰ ${routine.name}")
                        home("home.scene", JSONObject().put("name", a.scene))
                        chime()
                    }
                    is RoutineAction.HomeControl -> {
                        show("⏰ ${routine.name}")
                        home("home.control", JSONObject(a.control.toString()))
                        chime()
                    }
                    RoutineAction.Chime -> {
                        show("⏰ ${routine.name}")
                        repeat(3) { chime() }
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val reason = (e as? CommandFailure)?.message ?: e.javaClass.simpleName
            log("routine ${routine.name} failed: $reason")
            show("⚠ ${routine.name} を実行できませんでした")
            try { chime() } catch (_: Exception) {}
            return
        }
        show("")
    }

    private suspend fun askAndSpeak(routine: Routine, prompt: String) {
        show("⏰ ${routine.name}（Muse に問い合わせ中…）")
        val replies = askMuse(PROMPT_PREFIX + prompt).filter { it.text.isNotBlank() }
        if (replies.isEmpty()) throw IllegalStateException("Muse returned no reply")
        chime()
        for (r in replies) {
            show("⏰ ${routine.name}\n" + r.text.replace(Regex("\\s+"), " ").take(CAPTION_MAX))
            playMp3(fetchVoice(r.messageId))
        }
    }
}
