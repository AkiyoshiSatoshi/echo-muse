package jp.nuits.echomuse.audio

import android.media.AudioAttributes
import android.media.MediaDataSource
import android.media.MediaPlayer
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal suspend fun playRecoverySpeech(mp3: ByteArray) = withContext(Dispatchers.Main.immediate) {
    val finished = CompletableDeferred<Unit>()
    val player = MediaPlayer()
    try {
        player.setAudioAttributes(AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ASSISTANT).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
        player.setDataSource(object : MediaDataSource() {
            override fun getSize() = mp3.size.toLong()
            override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
                if (position >= mp3.size) return -1
                val start = position.toInt()
                val length = minOf(size, mp3.size - start)
                mp3.copyInto(buffer, offset, start, start + length)
                return length
            }
            override fun close() = Unit
        })
        player.setOnPreparedListener { it.start() }
        player.setOnCompletionListener { finished.complete(Unit) }
        player.setOnErrorListener { _, what, extra ->
            finished.completeExceptionally(IOException("Recovery speech playback failed: $what/$extra"))
            true
        }
        player.prepareAsync()
        finished.await()
    } finally {
        player.release()
    }
}
