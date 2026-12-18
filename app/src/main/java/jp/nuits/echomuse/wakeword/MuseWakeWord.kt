package jp.nuits.echomuse.wakeword

import java.io.Closeable
import java.util.ArrayDeque

enum class WakeSensitivity(val nativeCode: Int) {
    LOW(0),
    DEFAULT(1),
    HIGH(2),
}

object MuseWakeWordNative {
    init {
        System.loadLibrary("muse_wakeword")
    }

    @JvmStatic
    external fun nativeCreate(sensitivity: Int): Long

    @JvmStatic
    external fun nativeDestroy(handle: Long)

    @JvmStatic
    external fun nativeReset(handle: Long): Boolean

    @JvmStatic
    external fun nativeFeed24k(handle: Long, pcm24k: ShortArray, frames: Int): Int

    @JvmStatic
    external fun nativeTakePeakScore(handle: Long): Float
}

class WakeWordDetector(
    sensitivity: WakeSensitivity = WakeSensitivity.DEFAULT,
) : Closeable {
    private val lock = Any()
    private var handle: Long = MuseWakeWordNative.nativeCreate(sensitivity.nativeCode)

    init {
        if (handle == 0L) {
            throw IllegalStateException("Hey Muse native runner failed to initialize")
        }
    }

    fun feed24k(pcm24k: ShortArray, frames: Int = pcm24k.size): Boolean {
        synchronized(lock) {
            check(handle != 0L) { "WakeWordDetector is closed" }
            val rc = MuseWakeWordNative.nativeFeed24k(handle, pcm24k, frames)
            if (rc < 0) {
                throw IllegalStateException("Hey Muse native inference failed; reset required")
            }
            return rc == 1
        }
    }

    fun takePeakScore(): Float {
        synchronized(lock) {
            if (handle == 0L) return 0f
            return MuseWakeWordNative.nativeTakePeakScore(handle)
        }
    }

    fun reset() {
        synchronized(lock) {
            check(handle != 0L) { "WakeWordDetector is closed" }
            if (!MuseWakeWordNative.nativeReset(handle)) {
                throw IllegalStateException("Hey Muse native runner reset failed")
            }
        }
    }

    override fun close() {
        synchronized(lock) {
            if (handle != 0L) {
                val h = handle
                handle = 0L
                MuseWakeWordNative.nativeDestroy(h)
            }
        }
    }
}

/**
 * Queues live 24 kHz mono PCM16LE frames for an active voice/video call while keeping
 * pre-wake audio ("Hey Muse" itself) and wake-chime bleed out of the transmitted stream.
 */
class PreRollFrameBuffer(
    private val maxPreRollFrames: Int = 25,
    private val maxStartupFrames: Int = 2275, // 91 seconds at 25 fps (40 ms frames)
) {
    private val lock = Any()
    private val preRoll = ArrayDeque<ByteArray>(maxPreRollFrames + 1)
    private val activeQueue = ArrayDeque<ByteArray>(256)
    private var capturing = false
    private var muteUntilElapsedMs = 0L
    var preRollBytesAtTrigger: Int = 0
        private set

    fun pushFrame(frameBytes: ByteArray, nowElapsedMs: Long = android.os.SystemClock.elapsedRealtime()) {
        synchronized(lock) {
            if (!capturing) {
                if (maxPreRollFrames > 0) {
                    while (preRoll.size >= maxPreRollFrames) {
                        preRoll.removeFirst()
                    }
                    preRoll.addLast(frameBytes)
                }
            } else {
                if (nowElapsedMs < muteUntilElapsedMs) {
                    return
                }
                while (activeQueue.size >= maxStartupFrames) {
                    activeQueue.removeFirst()
                }
                activeQueue.addLast(frameBytes)
            }
        }
    }

    /**
     * Begins queuing microphone frames for a call.
     * When [includePreRoll] is false (default for wake-word activation), previously buffered
     * audio containing the spoken "Hey Muse" wake phrase is discarded so it is never sent as
     * a user utterance to Muse. Frames arriving before [muteUntilElapsedMs] (e.g. while the
     * local wake chime plays) are also suppressed.
     */
    fun startCapture(
        includePreRoll: Boolean = false,
        muteUntilElapsedMs: Long = 0L,
    ) {
        synchronized(lock) {
            activeQueue.clear()
            var bytes = 0
            if (includePreRoll) {
                while (preRoll.isNotEmpty()) {
                    val frame = preRoll.removeFirst()
                    bytes += frame.size
                    activeQueue.addLast(frame)
                }
            } else {
                preRoll.clear()
            }
            preRollBytesAtTrigger = bytes
            this.muteUntilElapsedMs = muteUntilElapsedMs
            capturing = true
        }
    }

    fun muteUntil(untilElapsedMs: Long) {
        synchronized(lock) {
            if (untilElapsedMs > muteUntilElapsedMs) {
                muteUntilElapsedMs = untilElapsedMs
            }
        }
    }

    fun pollTriggeredFrame(): ByteArray? {
        synchronized(lock) {
            return if (!capturing || activeQueue.isEmpty()) null else activeQueue.removeFirst()
        }
    }

    fun backlogBytes(): Int {
        synchronized(lock) {
            return activeQueue.size * 1920
        }
    }

    fun reset() {
        synchronized(lock) {
            capturing = false
            muteUntilElapsedMs = 0L
            preRollBytesAtTrigger = 0
            preRoll.clear()
            activeQueue.clear()
        }
    }
}
