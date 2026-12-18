package jp.nuits.echomuse.rtc

import java.io.Closeable
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

object MuseOpusNative {
    init {
        System.loadLibrary("muse_opus")
    }

    @JvmStatic
    external fun nativeCreateEncoder(bitrate: Int): Long

    @JvmStatic
    external fun nativeDestroyEncoder(handle: Long)

    @JvmStatic
    external fun nativeEncode(handle: Long, pcm48kLe: ByteArray, frameSamples: Int): ByteArray?

    @JvmStatic
    external fun nativeCreateDecoder(): Long

    @JvmStatic
    external fun nativeDestroyDecoder(handle: Long)

    @JvmStatic
    external fun nativeDecode(handle: Long, packet: ByteArray?): ByteArray?
}

class MuseOpusEncoder(bitrate: Int = 32000) : Closeable {
    companion object {
        const val SAMPLE_RATE = 48000
        const val FRAME_SAMPLES = 960 // 20 ms @ 48 kHz
        const val FRAME_BYTES = FRAME_SAMPLES * 2
    }

    private val lock = Any()
    private var handle: Long = MuseOpusNative.nativeCreateEncoder(bitrate)

    init {
        if (handle == 0L) {
            throw IllegalStateException("Failed to create native Opus encoder")
        }
    }

    fun encode(pcm48k20ms: ByteArray): ByteArray = synchronized(lock) {
        check(handle != 0L) { "OpusEncoder is closed" }
        MuseOpusNative.nativeEncode(handle, pcm48k20ms, FRAME_SAMPLES)
            ?: throw IllegalStateException("opus_encode failed")
    }

    override fun close() = synchronized(lock) {
        if (handle != 0L) {
            val h = handle
            handle = 0L
            MuseOpusNative.nativeDestroyEncoder(h)
        }
    }
}

class MuseOpusDecoder : Closeable {
    private val lock = Any()
    private var handle: Long = MuseOpusNative.nativeCreateDecoder()

    init {
        if (handle == 0L) {
            throw IllegalStateException("Failed to create native Opus decoder")
        }
    }

    fun decode(packet: ByteArray?): ByteArray = synchronized(lock) {
        check(handle != 0L) { "OpusDecoder is closed" }
        MuseOpusNative.nativeDecode(handle, packet)
            ?: throw IllegalStateException("opus_decode failed")
    }

    override fun close() = synchronized(lock) {
        if (handle != 0L) {
            val h = handle
            handle = 0L
            MuseOpusNative.nativeDestroyDecoder(h)
        }
    }
}

/** 24 kHz -> 48 kHz linear interpolation upsampler matching muse-gadget-sdk voice_audio.py. */
class Pcm24To48Upsampler {
    private var prevSample: Int = 0

    fun feed(pcm24kLe: ByteArray): ByteArray {
        val count = pcm24kLe.size / 2
        if (count <= 0) return ByteArray(0)
        val inBuf = ByteBuffer.wrap(pcm24kLe).order(ByteOrder.LITTLE_ENDIAN)
        val out = ByteArray(count * 4)
        val outBuf = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
        var prev = prevSample
        for (i in 0 until count) {
            val cur = inBuf.short.toInt()
            val mid = (prev + cur) / 2
            outBuf.putShort(mid.toShort())
            outBuf.putShort(cur.toShort())
            prev = cur
        }
        prevSample = prev
        return out
    }
}

/** 48 kHz -> 24 kHz Hann-windowed low-pass FIR decimator matching muse-gadget-sdk voice_audio.py. */
class Pcm48To24Downsampler {
    companion object {
        private val TAPS: DoubleArray = run {
            val count = 15
            val cutoff = 0.45
            val mid = (count - 1) / 2.0
            val raw = DoubleArray(count) { k ->
                val offset = k - mid
                val sinc = if (offset == 0.0) 2.0 * cutoff else sin(2.0 * PI * cutoff * offset) / (PI * offset)
                val win = 0.5 * (1.0 - cos(2.0 * PI * k / (count - 1)))
                sinc * win
            }
            val sum = raw.sum()
            DoubleArray(count) { i -> raw[i] / sum }
        }
    }

    private val history = DoubleArray(TAPS.size - 1)
    private var parity = 0

    fun feed(pcm48kLe: ByteArray): ByteArray {
        val count = pcm48kLe.size / 2
        if (count <= 0) return ByteArray(0)
        val inBuf = ByteBuffer.wrap(pcm48kLe).order(ByteOrder.LITTLE_ENDIAN)
        val combined = DoubleArray(history.size + count)
        System.arraycopy(history, 0, combined, 0, history.size)
        for (i in 0 until count) {
            combined[history.size + i] = inBuf.short.toDouble()
        }
        val outList = ShortArray((count + 1) / 2)
        var outCount = 0
        var i = parity
        while (i < count) {
            var acc = 0.0
            for (t in TAPS.indices) {
                acc += combined[i + t] * TAPS[t]
            }
            outList[outCount++] = acc.roundToInt().coerceIn(-32768, 32767).toShort()
            i += 2
        }
        parity = i - count
        System.arraycopy(combined, count, history, 0, history.size)

        val outBytes = ByteArray(outCount * 2)
        val outBuf = ByteBuffer.wrap(outBytes).order(ByteOrder.LITTLE_ENDIAN)
        for (j in 0 until outCount) {
            outBuf.putShort(outList[j])
        }
        return outBytes
    }
}
