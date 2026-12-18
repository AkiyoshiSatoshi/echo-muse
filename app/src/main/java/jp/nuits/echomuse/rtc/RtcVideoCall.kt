package jp.nuits.echomuse.rtc

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import jp.nuits.echomuse.protocol.LinkSession
import jp.nuits.echomuse.protocol.NoiseHeader
import jp.nuits.echomuse.protocol.RealtimeVoiceCall
import jp.nuits.echomuse.protocol.VoicePcmSink
import jp.nuits.echomuse.protocol.VoicePcmSource
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.SecureRandom
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.ArrayDeque
import java.util.Base64
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.sqrt

interface VideoH264Sink {
    /** Receives one complete H.264 Annex-B access unit and optional SPS-parsed (width, height). */
    fun writeUnit(accessUnit: ByteArray, size: Pair<Int, Int>?)
    /** True if the decoder needs an IDR keyframe immediately. */
    val needsKeyframe: Boolean
}

sealed class VideoCallEvent {
    data class Connected(val transport: String) : VideoCallEvent()
    data class VideoFrame(val width: Int, val height: Int) : VideoCallEvent()
    data class AudioLevel(val micRms: Int, val speaking: Boolean) : VideoCallEvent()
}

class RtcMediaSession(
    private val offer: JoinOffer,
    private val answer: JoinAnswer,
    private val host: String,
    private val port: Int,
    private val onAudio48k: (ByteArray) -> Unit,
    private val onVideoUnit: (ByteArray, Pair<Int, Int>?) -> Unit,
) {
    companion object {
        private const val TAG = "EchoMuseRtc"
        const val OPUS_PT = 111
        const val H264_PT = 127
        const val CLIENT_AUDIO_SSRC = 100L
        const val CLIENT_VIDEO_SSRC = 101L
        const val SERVER_AUDIO_SSRC = 200L
        const val SERVER_VIDEO_SSRC = 201L
        private const val CHECK_INTERVAL_MS = 200L
        private const val CONSENT_INTERVAL_MS = 4_000L
        private const val CONSENT_TIMEOUT_MS = 30_000L
        private const val CHECK_RESPONSE_WINDOW_MS = 5_000L
    }

    private class MediaPath(
        val kind: String,
        private val sendFn: (ByteArray) -> Unit,
        private val closeFn: () -> Unit,
    ) {
        private val sendLock = Any()
        fun send(data: ByteArray) = synchronized(sendLock) {
            try {
                sendFn(data)
            } catch (_: Exception) {
            }
        }
        fun close() {
            try {
                closeFn()
            } catch (_: Exception) {
            }
        }
    }

    private val rng = SecureRandom()
    private val srtp = SrtpSession(offer.srtpKey)
    private val username = "${answer.serverUfrag}:${offer.clientUfrag}"
    private val tieBreaker = rng.nextLong()
    private val paths = CopyOnWriteArrayList<MediaPath>()
    private val pendingLock = Any()
    private val pendingChecks = LinkedHashMap<String, Pair<MediaPath, Long>>()

    @Volatile
    private var selected: MediaPath? = null
    private val connected = CompletableDeferred<String>()
    private val closed = AtomicBoolean(false)
    val lost = CompletableDeferred<Unit>()
    val remoteBye = CompletableDeferred<Unit>()

    private val h264 = H264Depacketizer()
    private val rxLock = Any()
    private val txLock = Any()
    private var decoder: MuseOpusDecoder? = null
    private var encoder: MuseOpusEncoder? = null
    private var txSeq = rng.nextInt(1 shl 16)
    private var txTs = rng.nextLong() and 0xFFFFFFFFL
    private var audioSeq: Int? = null
    private var lastPliMs = 0L
    private var videoDims: Pair<Int, Int>? = null
    private val workerJobs = CopyOnWriteArrayList<Job>()

    val lastMediaMs = AtomicLong(System.currentTimeMillis())
    val lastConsentMs = AtomicLong(System.currentTimeMillis())
    @Volatile
    var transportName: String = ""
        private set

    suspend fun connect(scope: CoroutineScope, timeoutMs: Long = 15_000L): String {
        val candidates = LinkedHashSet<InetAddress>()
        if (answer.ipv4.isNotEmpty()) {
            runCatching { InetAddress.getByName(answer.ipv4) }.getOrNull()?.let { candidates.add(it) }
        }
        if (answer.ipv6.isNotEmpty()) {
            runCatching { InetAddress.getByName(answer.ipv6) }.getOrNull()?.let { candidates.add(it) }
        }
        runCatching { InetAddress.getAllByName(host) }.getOrNull()?.forEach { candidates.add(it) }

        for (addr in candidates) {
            workerJobs.add(scope.launch(Dispatchers.IO) { openUdp(addr) })
            workerJobs.add(scope.launch(Dispatchers.IO) { openTcp(addr) })
        }

        val checkJob = scope.launch(Dispatchers.IO) {
            while (isActive && !closed.get() && selected == null) {
                for (p in paths) {
                    sendCheck(p, nominate = false)
                }
                delay(CHECK_INTERVAL_MS)
            }
        }

        val winnerKind = try {
            withTimeout(timeoutMs) { connected.await() }
        } catch (e: CancellationException) {
            checkJob.cancel()
            close()
            throw e
        } catch (e: Exception) {
            checkJob.cancel()
            close()
            throw IOException("ICE connectivity to media edge failed: ${e.message}")
        } finally {
            checkJob.cancel()
        }

        val winner = selected
        for (p in paths) {
            if (p !== winner) p.close()
        }
        paths.clear()
        if (winner != null) {
            paths.add(winner)
            transportName = winner.kind
            val now = System.currentTimeMillis()
            lastMediaMs.set(now)
            lastConsentMs.set(now)
            sendCheck(winner, nominate = true)
            workerJobs.add(scope.launch(Dispatchers.IO) { consentLoop() })
            requestKeyframe()
        }
        Log.i(TAG, "ICE connected via $winnerKind")
        return winnerKind
    }

    private fun openUdp(addr: InetAddress) {
        val kind = if (addr is Inet6Address) "udp6" else "udp4"
        var sock: DatagramSocket? = null
        var path: MediaPath? = null
        try {
            sock = DatagramSocket()
            sock.soTimeout = 1000
            sock.connect(InetSocketAddress(addr, port))
            val s = sock
            val candidatePath = MediaPath(
                kind = kind,
                sendFn = { data ->
                    if (!s.isClosed) {
                        s.send(DatagramPacket(data, data.size))
                    }
                },
                closeFn = { s.close() },
            )
            path = candidatePath
            if (selected != null || closed.get()) {
                candidatePath.close()
                return
            }
            paths.add(candidatePath)
            sendCheck(candidatePath, nominate = false)
            val buf = ByteArray(4096)
            val pkt = DatagramPacket(buf, buf.size)
            while (!closed.get() && !s.isClosed) {
                try {
                    s.receive(pkt)
                    val len = pkt.length
                    if (len > 0) {
                        onPacket(candidatePath, buf.copyOfRange(0, len))
                    }
                } catch (_: java.net.SocketTimeoutException) {
                    if (selected != null && selected !== candidatePath) break
                }
            }
        } catch (_: Exception) {
            if (path != null && selected === path && !closed.get()) {
                lost.complete(Unit)
            }
        } finally {
            try {
                sock?.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun openTcp(addr: InetAddress) {
        val kind = if (addr is Inet6Address) "tcp6" else "tcp4"
        var sock: Socket? = null
        var path: MediaPath? = null
        try {
            sock = Socket()
            sock.tcpNoDelay = true
            sock.connect(InetSocketAddress(addr, port), 5000)
            sock.soTimeout = 5000
            val s = sock
            val outStream = DataOutputStream(s.getOutputStream())
            val inStream = DataInputStream(s.getInputStream())
            val candidatePath = MediaPath(
                kind = kind,
                sendFn = { data ->
                    if (!s.isClosed) {
                        outStream.writeShort(data.size)
                        outStream.write(data)
                        outStream.flush()
                    }
                },
                closeFn = { s.close() },
            )
            path = candidatePath
            if (selected != null || closed.get()) {
                candidatePath.close()
                return
            }
            paths.add(candidatePath)
            sendCheck(candidatePath, nominate = false)
            while (!closed.get() && !s.isClosed) {
                try {
                    val size = inStream.readUnsignedShort()
                    val frame = ByteArray(size)
                    inStream.readFully(frame)
                    onPacket(candidatePath, frame)
                } catch (_: java.net.SocketTimeoutException) {
                    if (selected != null && selected !== candidatePath) break
                }
            }
            if (selected === candidatePath && !closed.get()) {
                lost.complete(Unit)
            }
        } catch (_: Exception) {
            if (path != null && selected === path && !closed.get()) {
                lost.complete(Unit)
            }
        } finally {
            try {
                sock?.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun sendCheck(path: MediaPath, nominate: Boolean) {
        val prio = ((if (path.kind.startsWith("udp")) 110 else 90) shl 24) or (0xFFFF shl 8) or 255
        val (pkt, txid) = RtcStun.bindingRequest(username, offer.serverPwd, prio, tieBreaker, nominate)
        val key = txid.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
        synchronized(pendingLock) {
            pendingChecks[key] = path to System.currentTimeMillis()
            if (pendingChecks.size > 64) {
                val oldest = pendingChecks.keys.firstOrNull()
                if (oldest != null) pendingChecks.remove(oldest)
            }
        }
        path.send(pkt)
    }

    private suspend fun consentLoop() {
        while (!closed.get()) {
            delay(CONSENT_INTERVAL_MS)
            val sel = selected
            if (sel == null || System.currentTimeMillis() - lastConsentMs.get() > CONSENT_TIMEOUT_MS) {
                lost.complete(Unit)
                return
            }
            sendCheck(sel, nominate = true)
        }
    }

    private fun onPacket(path: MediaPath, data: ByteArray) {
        if (closed.get()) return
        if (RtcStun.isStun(data)) {
            val txid = data.copyOfRange(8, 20)
            val key = txid.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
            val entry = synchronized(pendingLock) { pendingChecks[key] }
            if (entry != null &&
                entry.first === path &&
                (System.currentTimeMillis() - entry.second) <= CHECK_RESPONSE_WINDOW_MS &&
                RtcStun.parseResponse(data, txid, offer.serverPwd)
            ) {
                synchronized(pendingLock) { pendingChecks.remove(key) }
                if (path === selected) {
                    lastConsentMs.set(System.currentTimeMillis())
                }
                if (selected == null) {
                    synchronized(this) {
                        if (selected == null) {
                            selected = path
                            connected.complete(path.kind)
                        }
                    }
                }
            }
            return
        }
        if (path !== selected || data.size < 12) return
        if (RtpCodec.isRtcp(data)) {
            val plainRtcp = try {
                srtp.unprotectRtcp(data)
            } catch (_: Exception) {
                return
            }
            lastMediaMs.set(System.currentTimeMillis())
            if (RtpCodec.containsRtcpBye(plainRtcp)) {
                remoteBye.complete(Unit)
            }
            return
        }

        val ssrc = ByteBuffer.wrap(data, 8, 4).order(ByteOrder.BIG_ENDIAN).int.toLong() and 0xFFFFFFFFL
        if (ssrc != SERVER_AUDIO_SSRC && ssrc != SERVER_VIDEO_SSRC) return

        val packet = try {
            RtpCodec.parseRtp(srtp.unprotectRtp(data))
        } catch (_: Exception) {
            return
        }
        lastMediaMs.set(System.currentTimeMillis())

        synchronized(rxLock) {
            if (closed.get()) return
            when (packet.payloadType) {
                OPUS_PT -> {
                    val prev = audioSeq
                    if (prev != null && ((packet.seq - prev) and 0xFFFF) >= 0x8000) {
                        return
                    }
                    audioSeq = packet.seq
                    val dec = decoder ?: MuseOpusDecoder().also { decoder = it }
                    val pcm48 = try {
                        dec.decode(packet.payload)
                    } catch (_: Exception) {
                        return
                    }
                    onAudio48k(pcm48)
                }
                H264_PT -> {
                    val unit = h264.push(packet)
                    if (h264.needsKeyframe) {
                        requestKeyframe()
                    }
                    if (unit != null) {
                        videoDims = RtpCodec.spsDimensions(unit) ?: videoDims
                        onVideoUnit(unit, videoDims)
                    }
                }
            }
        }
    }

    fun requestKeyframe() {
        if (closed.get()) return
        val now = System.currentTimeMillis()
        synchronized(txLock) {
            if (now - lastPliMs < 1000L) return
            lastPliMs = now
            val pli = RtpCodec.buildPli(CLIENT_VIDEO_SSRC, SERVER_VIDEO_SSRC)
            val protectedPli = srtp.protectRtcp(pli)
            selected?.send(protectedPli)
        }
    }

    fun sendAudio48k(pcm48k20ms: ByteArray) {
        if (closed.get()) return
        synchronized(txLock) {
            if (closed.get()) return
            val enc = encoder ?: MuseOpusEncoder(32000).also { encoder = it }
            val opusPayload = enc.encode(pcm48k20ms)
            val pkt = RtpCodec.buildRtp(OPUS_PT, txSeq, txTs, CLIENT_AUDIO_SSRC, opusPayload)
            txSeq = (txSeq + 1) and 0xFFFF
            txTs = (txTs + MuseOpusEncoder.FRAME_SAMPLES) and 0xFFFFFFFFL
            val protectedPkt = srtp.protectRtp(pkt)
            selected?.send(protectedPkt)
        }
    }

    fun close() {
        if (!closed.compareAndSet(false, true)) return
        for (j in workerJobs) j.cancel()
        workerJobs.clear()
        for (p in paths) p.close()
        paths.clear()
        selected = null
        synchronized(txLock) {
            try {
                encoder?.close()
            } catch (_: Exception) {
            }
            encoder = null
        }
        synchronized(rxLock) {
            try {
                decoder?.close()
            } catch (_: Exception) {
            }
            decoder = null
        }
    }
}

class RealtimeVideoCall(
    private val session: LinkSession,
    private val deviceId: String,
    private val videoSink: VideoH264Sink,
    private val threadId: String? = null,
    private val halfDuplex: Boolean = true,
    private val micThreshold: Int = 250,
    private val idleTimeoutSec: Double = 45.0,
    private val overallTimeoutSec: Double = 300.0,
    private val mediaTimeoutSec: Double = 12.0,
    private val speechTimeoutSec: Double? = null,
    private val onRemoteCleanupFailed: ((callId: String, bodyBytes: ByteArray) -> Unit)? = null,
    private val onEvent: (VideoCallEvent) -> Unit = {},
) {
    companion object {
        private const val TAG = "EchoMuseVideoCall"
        private const val FRAME_48K_BYTES = MuseOpusEncoder.FRAME_BYTES // 1920 bytes = 20ms @ 48kHz
        private const val FRAME_24K_BYTES = RealtimeVoiceCall.FRAME_BYTES // 1920 bytes = 40ms @ 24kHz
        private const val MAX_PLAYBACK_BYTES = RealtimeVoiceCall.SAMPLE_RATE * 2 * 5
        private const val SETTLE_MS = 200L
        private const val ECHO_TAIL_MS = 300L
        private const val REPLY_ACTIVITY_RMS = 300
        private const val SPEECH_RMS = 300
        private const val ACTIVITY_SPEECH_RMS = 450
        private const val ACTIVITY_CONSECUTIVE_FRAMES = 4 // >= 80ms sustained speech to reset idle timer
        private const val CATCH_UP_RATE = 3.0
        private val ISO_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC)
    }

    val callId: String = UUID.randomUUID().toString()
    private val startedAt = Instant.now()
    private var admissionSent = false
    private val hangupRequested = CompletableDeferred<String>()
    @Volatile
    private var media: RtcMediaSession? = null
    @Volatile
    private var sinkRef: VoicePcmSink? = null

    private val upsampler = Pcm24To48Upsampler()
    private val downsampler = Pcm48To24Downsampler()
    private val playbackLock = Any()
    private val playbackQueue = ArrayDeque<Pair<ByteArray, Boolean>>()
    private var playbackBytes = 0

    @Volatile
    private var playingUntilMs = 0L
    @Volatile
    private var lastActivityMs = System.currentTimeMillis()
    @Volatile
    private var callerOrMuseActive = false
    @Volatile
    private var videoStarted = false

    fun requestHangup(reason: String = "user_hangup") {
        hangupRequested.complete(reason)
    }

    fun requestKeyframe() {
        media?.requestKeyframe()
    }

    fun bargeIn() {
        synchronized(playbackLock) {
            playbackQueue.clear()
            playbackBytes = 0
        }
        playingUntilMs = 0L
        try {
            sinkRef?.flushPcm()
        } catch (_: Exception) {
        }
        onEvent(VideoCallEvent.AudioLevel(0, false))
    }

    private fun pcmRms(pcm: ByteArray): Int {
        val count = pcm.size / 2
        if (count <= 0) return 0
        val bb = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN)
        var sumSq = 0.0
        for (i in 0 until count) {
            val s = bb.short.toDouble()
            sumSq += s * s
        }
        return sqrt(sumSq / count).toInt()
    }

    private fun parseOkResult(status: Int, body: ByteArray, what: String, requireAck: Boolean = false): JSONObject {
        if (status !in 200..299) {
            throw IOException("$what failed (HTTP $status)")
        }
        val json = try {
            JSONObject(String(body, Charsets.UTF_8))
        } catch (_: Exception) {
            throw IOException("$what returned invalid JSON")
        }
        val res = json.optJSONObject("result")
        if (!json.optBoolean("ok", false) || res == null) {
            throw IOException("$what rejected (HTTP $status)")
        }
        if (requireAck && !res.optBoolean("ok", false)) {
            throw IOException("$what was not acknowledged")
        }
        return res
    }

    suspend fun run(source: VoicePcmSource, sink: VoicePcmSink): String {
        sinkRef = sink
        val startedMono = System.currentTimeMillis()
        try {
            return coroutineScope {
                val (epStatus, epBody) = session.request("GET", "/voice/calls/media-endpoint")
                val endpoint = parseOkResult(epStatus, epBody, "media endpoint")
                val host = endpoint.optString("host", "")
                val port = endpoint.optInt("port", 0)
                val vip = endpoint.optString("vip_type", "")
                val vipCode = RtcJoin.ENDPOINT_TYPES[vip]
                if (host.isEmpty() || port !in 1..65535 || vipCode == null) {
                    throw IOException("Invalid media endpoint ($host:$port $vip)")
                }

                val offer = RtcJoin.buildJoin(
                    threadId = threadId,
                    edgeHost = host,
                    edgePort = port,
                    vipType = vipCode,
                    video = true,
                )
                val joinBody = JSONObject()
                    .put("payload_b64", Base64.getEncoder().encodeToString(offer.payload))
                    .put("call_id", callId)
                    .put("call_media_type", "video")
                    .put("device_id", deviceId)
                    .put("proactive_greeting_enabled", false)
                    .put("enable_media_to_cosmos", endpoint.optBoolean("enable_media_to_cosmos", false))
                if (!threadId.isNullOrEmpty()) {
                    joinBody.put("thread_id", threadId)
                }

                admissionSent = true
                val (jStatus, jBody) = session.request(
                    method = "POST",
                    path = "/voice/calls/join",
                    body = joinBody.toString().toByteArray(Charsets.UTF_8),
                    headers = listOf(NoiseHeader("Content-Type", "application/json")),
                )
                val joined = parseOkResult(jStatus, jBody, "call join")
                val ansB64 = joined.optString("payload_b64", "")
                if (ansB64.isEmpty()) throw IOException("VM admitted no media for video call")
                val answer = RtcJoin.parseJoinResponse(Base64.getDecoder().decode(ansB64))

                val rtc = RtcMediaSession(
                    offer = offer,
                    answer = answer,
                    host = host,
                    port = port,
                    onAudio48k = { pcm48 -> onInboundAudio48k(pcm48) },
                    onVideoUnit = { unit, dims ->
                        videoSink.writeUnit(unit, dims)
                        if (dims != null) {
                            onEvent(VideoCallEvent.VideoFrame(dims.first, dims.second))
                        }
                        if (videoSink.needsKeyframe) {
                            media?.requestKeyframe()
                        } else if (!videoStarted) {
                            videoStarted = true
                            launch {
                                delay(1000L)
                                media?.requestKeyframe()
                            }
                        }
                    },
                )
                media = rtc
                val transport = rtc.connect(this, timeoutMs = 15_000L)
                val readyAtMs = System.currentTimeMillis()
                lastActivityMs = readyAtMs
                onEvent(VideoCallEvent.Connected(transport))

                val done = CompletableDeferred<String>()
                val inputJob = launch(Dispatchers.IO) {
                    try {
                        runInputLoop(source, rtc)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        done.complete("input_error")
                    }
                }
                val playJob = launch(Dispatchers.IO) {
                    try {
                        runPlayLoop(sink)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        done.complete("playback_error")
                    }
                }
                val watchJob = launch(Dispatchers.IO) {
                    val speechLimitMs = speechTimeoutSec?.let { (it * 1000).toLong() }
                    val mediaLimitMs = (mediaTimeoutSec * 1000).toLong()
                    val overallLimitMs = (overallTimeoutSec * 1000).toLong()
                    val idleLimitMs = (idleTimeoutSec * 1000).toLong()
                    while (isActive) {
                        if (!session.isOwned()) {
                            done.complete("unpaired")
                            return@launch
                        }
                        if (rtc.remoteBye.isCompleted) {
                            done.complete("remote_end")
                            return@launch
                        }
                        val now = System.currentTimeMillis()
                        if (rtc.lost.isCompleted || now - rtc.lastMediaMs.get() > mediaLimitMs) {
                            done.complete("media_lost")
                            return@launch
                        }
                        if (now - startedMono >= overallLimitMs) {
                            done.complete("overall_timeout")
                            return@launch
                        }
                        if (speechLimitMs != null && !callerOrMuseActive && now - readyAtMs >= speechLimitMs) {
                            done.complete("no_speech")
                            return@launch
                        }
                        if (now >= playingUntilMs && sink.queuedBytes == 0 && now - lastActivityMs >= idleLimitMs) {
                            done.complete("idle_timeout")
                            return@launch
                        }
                        delay(100L)
                    }
                }
                val hangupJob = launch {
                    done.complete(hangupRequested.await())
                }

                val reason = done.await()
                inputJob.cancel()
                playJob.cancel()
                watchJob.cancel()
                hangupJob.cancel()
                withTimeoutOrNull(400L) {
                    inputJob.join()
                    playJob.join()
                    watchJob.join()
                    hangupJob.join()
                }
                reason
            }
        } finally {
            withContext(NonCancellable) {
                try {
                    media?.close()
                } catch (_: Exception) {
                }
                media = null
                synchronized(playbackLock) {
                    playbackQueue.clear()
                    playbackBytes = 0
                }
                try {
                    sink.flushPcm()
                } catch (_: Exception) {
                }
                if (admissionSent) {
                    val endInstant = Instant.now().let {
                        if (it.isAfter(startedAt)) it else startedAt.plusMillis(1)
                    }
                    val bodyBytes = JSONObject()
                        .put("call_id", callId)
                        .put("call_started_at", ISO_FMT.format(startedAt))
                        .put("call_ended_at", ISO_FMT.format(endInstant))
                        .apply {
                            if (!threadId.isNullOrEmpty()) put("thread_id", threadId)
                        }
                        .toString()
                        .toByteArray(Charsets.UTF_8)
                    var acknowledged = false
                    try {
                        if (session.isReadyAndOpen) {
                            val (endStatus, endResp) = session.request(
                                method = "POST",
                                path = "/voice/end-call",
                                body = bodyBytes,
                                headers = listOf(NoiseHeader("Content-Type", "application/json")),
                                timeoutMs = 5_000L,
                            )
                            parseOkResult(endStatus, endResp, "end-call", requireAck = true)
                            acknowledged = true
                        }
                    } catch (e: Exception) {
                        Log.w(TAG, "end-call cleanup failed on call session: ${e.message}")
                    }
                    if (!acknowledged) {
                        onRemoteCleanupFailed?.invoke(callId, bodyBytes)
                    }
                }
            }
        }
    }

    private fun onInboundAudio48k(pcm48: ByteArray) {
        val pcm24 = downsampler.feed(pcm48)
        var offset = 0
        while (offset < pcm24.size) {
            val end = (offset + FRAME_24K_BYTES).coerceAtMost(pcm24.size)
            val part = pcm24.copyOfRange(offset, end)
            val audible = pcmRms(part) > REPLY_ACTIVITY_RMS
            if (audible) {
                callerOrMuseActive = true
            }
            synchronized(playbackLock) {
                while (playbackQueue.isNotEmpty() && playbackBytes + part.size > MAX_PLAYBACK_BYTES) {
                    val dropped = playbackQueue.removeFirst()
                    playbackBytes -= dropped.first.size
                }
                playbackQueue.addLast(part to audible)
                playbackBytes += part.size
            }
            offset = end
        }
    }

    private suspend fun runPlayLoop(sink: VoicePcmSink) {
        var reportedSpeaking = false
        while (true) {
            val peeked = synchronized(playbackLock) {
                playbackQueue.peekFirst()
            }
            if (peeked == null) {
                val now = System.currentTimeMillis()
                val stillSpeaking = now < playingUntilMs || sink.queuedBytes > 0
                if (reportedSpeaking && !stillSpeaking) {
                    reportedSpeaking = false
                    onEvent(VideoCallEvent.AudioLevel(0, false))
                }
                delay(10L)
                continue
            }
            if (sink.queuedBytes + peeked.first.size > sink.queueCapacityBytes) {
                delay(10L)
                continue
            }
            val item = synchronized(playbackLock) {
                val first = playbackQueue.pollFirst() ?: return@synchronized null
                playbackBytes -= first.first.size
                first
            } ?: continue

            val (pcm, audible) = item
            val pendingBytes = try {
                sink.writePcm(pcm)
            } catch (_: Exception) {
                0
            }
            val now = System.currentTimeMillis()
            val heldMs = (pendingBytes * 1000L) / (RealtimeVoiceCall.SAMPLE_RATE * 2L)
            if (audible) {
                playingUntilMs = maxOf(playingUntilMs, now + heldMs + SETTLE_MS)
                lastActivityMs = now
                callerOrMuseActive = true
            }
            val speakingNow = audible || now < playingUntilMs
            if (speakingNow != reportedSpeaking || speakingNow) {
                reportedSpeaking = speakingNow
                onEvent(VideoCallEvent.AudioLevel(0, speakingNow))
            }
        }
    }

    private suspend fun runInputLoop(source: VoicePcmSource, rtc: RtcMediaSession) {
        val pending = ByteArrayOutputStream()
        val silence = ByteArray(FRAME_48K_BYTES)
        var deadline = System.currentTimeMillis()
        var lastSpeechMs = 0L
        var consecutiveActivityFrames = 0

        while (true) {
            val pcm24 = source.nextFrame() ?: break
            val pcm48 = upsampler.feed(pcm24)
            pending.write(pcm48)
            val all = pending.toByteArray()
            var offset = 0
            while (all.size - offset >= FRAME_48K_BYTES) {
                var frame = all.copyOfRange(offset, offset + FRAME_48K_BYTES)
                offset += FRAME_48K_BYTES
                val now = System.currentTimeMillis()
                val gated = halfDuplex && (now < (playingUntilMs + ECHO_TAIL_MS) || (sinkRef?.queuedBytes ?: 0) > 0 && now < playingUntilMs)
                val rms = if (gated) 0 else pcmRms(frame)
                if (gated) {
                    consecutiveActivityFrames = 0
                    frame = silence
                } else {
                    if (rms >= maxOf(SPEECH_RMS, micThreshold)) {
                        lastSpeechMs = now
                    } else if (micThreshold > 0 && rms < micThreshold && now - lastSpeechMs > 400L) {
                        frame = silence
                    }
                    if (rms >= maxOf(ACTIVITY_SPEECH_RMS, micThreshold)) {
                        consecutiveActivityFrames += 1
                        if (consecutiveActivityFrames >= ACTIVITY_CONSECUTIVE_FRAMES) {
                            lastActivityMs = now
                            callerOrMuseActive = true
                        }
                    } else {
                        consecutiveActivityFrames = 0
                    }
                    onEvent(VideoCallEvent.AudioLevel(rms, false))
                }
                if (!session.isOwned()) throw IOException("pairing gone")
                rtc.sendAudio48k(frame)

                val backlog = source.backlogBytes()
                val stepMs = if (backlog != null && backlog > FRAME_24K_BYTES) {
                    (20.0 / CATCH_UP_RATE).toLong().coerceAtLeast(5L)
                } else {
                    20L
                }
                deadline = maxOf(deadline + stepMs, System.currentTimeMillis() - 20L)
                val waitMs = deadline - System.currentTimeMillis()
                if (waitMs > 0L) delay(waitMs)
            }
            pending.reset()
            if (offset < all.size) {
                pending.write(all, offset, all.size - offset)
            }
        }
    }
}
