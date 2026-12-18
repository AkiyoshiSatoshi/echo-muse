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
 * Retains up to 1 second of 24 kHz mono PCM16LE pre-roll (25 x 40 ms frames = 48,000 bytes)
 * while waiting locally for "Hey Muse", then switches to queuing live frames into the active
 * voice call backlog (up to 91 seconds during VM wake + Noise handshake + call admission).
 */
class PreRollFrameBuffer(
    private val maxPreRollFrames: Int = 25,
    private val maxStartupFrames: Int = 2275, // 91 seconds at 25 fps (40 ms frames)
) {
    private val lock = Any()
    private val preRoll = ArrayDeque<ByteArray>(maxPreRollFrames + 1)
    private val activeQueue = ArrayDeque<ByteArray>(256)
    private var triggered = false
    var preRollBytesAtTrigger: Int = 0
        private set

    fun pushPreRoll(frameBytes: ByteArray) {
        synchronized(lock) {
            if (!triggered) {
                if (preRoll.size >= maxPreRollFrames) {
                    preRoll.removeFirst()
                }
                preRoll.addLast(frameBytes)
            } else {
                if (activeQueue.size >= maxStartupFrames) {
                    throw IllegalStateException("Voice call startup capture backlog exceeded 91s")
                }
                activeQueue.addLast(frameBytes)
            }
        }
    }

    fun trigger() {
        synchronized(lock) {
            if (triggered) return
            triggered = true
            var bytes = 0
            while (preRoll.isNotEmpty()) {
                val frame = preRoll.removeFirst()
                bytes += frame.size
                activeQueue.addLast(frame)
            }
            preRollBytesAtTrigger = bytes
        }
    }

    fun pollTriggeredFrame(): ByteArray? {
        synchronized(lock) {
            return if (activeQueue.isEmpty()) null else activeQueue.removeFirst()
        }
    }

    fun backlogBytes(): Int {
        synchronized(lock) {
            return activeQueue.size * 1920
        }
    }

    fun reset() {
        synchronized(lock) {
            triggered = false
            preRollBytesAtTrigger = 0
            preRoll.clear()
            activeQueue.clear()
        }
    }
}
