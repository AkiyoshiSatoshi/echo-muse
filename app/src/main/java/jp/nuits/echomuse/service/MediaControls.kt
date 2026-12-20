package jp.nuits.echomuse.service

import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.media.MediaMetadata
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.service.notification.NotificationListenerService
import org.json.JSONObject

// Android grants session access to enabled notification listeners. No notification callbacks are needed.
class MediaAccessService : NotificationListenerService()

internal object MediaControls {
    val descriptions = mapOf(
        "media.play" to "Play or resume the active Android media player.",
        "media.pause" to "Pause the active Android media player.",
        "media.next" to "Skip to the next track in the active player.",
        "media.previous" to "Skip to the previous track in the active player.",
        "media.now_playing" to "Get playback state, track title and artist from the active player when available.",
    )

    fun hasAccess(context: Context): Boolean =
        context.getSystemService(NotificationManager::class.java)
            ?.isNotificationListenerAccessGranted(ComponentName(context, MediaAccessService::class.java)) == true

    fun execute(context: Context, name: String): JSONObject {
        fun failure(message: String) = JSONObject().put("ok", false).put("error", message)
        fun success(payload: JSONObject) = JSONObject().put("ok", true).put("payload", payload)
        val manager = context.getSystemService(MediaSessionManager::class.java)
            ?: return failure("media service unavailable")
        val controller = try {
            manager.getActiveSessions(ComponentName(context, MediaAccessService::class.java)).firstOrNull()
        } catch (_: SecurityException) {
            return failure("Allow notification access for Echo Muse in Android Settings")
        } ?: return failure("no active media session")
        val state = controller.playbackState
        val payload = JSONObject().put("package", controller.packageName)
        if (name == "media.now_playing") {
            val metadata = controller.metadata
            val status = when (state?.state) {
                PlaybackState.STATE_PLAYING -> "playing"
                PlaybackState.STATE_PAUSED -> "paused"
                PlaybackState.STATE_STOPPED -> "stopped"
                PlaybackState.STATE_BUFFERING -> "buffering"
                PlaybackState.STATE_ERROR -> "error"
                else -> "unknown"
            }
            return success(payload.put("state", status)
                .put("title", metadata?.getString(MediaMetadata.METADATA_KEY_TITLE))
                .put("artist", metadata?.getString(MediaMetadata.METADATA_KEY_ARTIST)))
        }
        if (state == null) return failure("playback state unavailable")
        if ((name == "media.play" && state.state == PlaybackState.STATE_PLAYING) ||
            (name == "media.pause" && state.state == PlaybackState.STATE_PAUSED)
        ) return success(payload.put("result", "already in requested state"))
        val action = when (name) {
            "media.play" -> PlaybackState.ACTION_PLAY
            "media.pause" -> PlaybackState.ACTION_PAUSE
            "media.next" -> PlaybackState.ACTION_SKIP_TO_NEXT
            "media.previous" -> PlaybackState.ACTION_SKIP_TO_PREVIOUS
            else -> return failure("unknown media command")
        }
        if (state.actions and action == 0L) return failure("player does not support $name")
        val controls = controller.transportControls
        when (action) {
            PlaybackState.ACTION_PLAY -> controls.play()
            PlaybackState.ACTION_PAUSE -> controls.pause()
            PlaybackState.ACTION_SKIP_TO_NEXT -> controls.skipToNext()
            PlaybackState.ACTION_SKIP_TO_PREVIOUS -> controls.skipToPrevious()
        }
        return success(payload.put("result", "sent"))
    }
}
