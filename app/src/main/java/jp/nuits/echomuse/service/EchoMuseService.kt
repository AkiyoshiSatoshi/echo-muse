package jp.nuits.echomuse.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioRecord
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import jp.nuits.echomuse.audio.AndroidMic24kCapture
import jp.nuits.echomuse.audio.AndroidPcm24kTrack
import jp.nuits.echomuse.audio.EarconPlayer
import jp.nuits.echomuse.ble.AndroidBlePairingServer
import jp.nuits.echomuse.protocol.AvatarAssets
import jp.nuits.echomuse.protocol.AvatarSync
import jp.nuits.echomuse.protocol.DeviceDescription
import jp.nuits.echomuse.protocol.GadgetIdentity
import jp.nuits.echomuse.protocol.GadgetStateStore
import jp.nuits.echomuse.protocol.LinkOutcome
import jp.nuits.echomuse.protocol.LinkSession
import jp.nuits.echomuse.protocol.MuseApi
import jp.nuits.echomuse.protocol.MuseVmEntry
import jp.nuits.echomuse.protocol.RealtimeVoiceCall
import jp.nuits.echomuse.protocol.SavedPairing
import jp.nuits.echomuse.protocol.ServerHosts
import jp.nuits.echomuse.protocol.VoiceCallEvent
import jp.nuits.echomuse.protocol.VoicePcmSource
import jp.nuits.echomuse.rtc.RealtimeVideoCall
import jp.nuits.echomuse.rtc.VideoCallEvent
import jp.nuits.echomuse.video.AndroidH264SurfaceDecoder
import jp.nuits.echomuse.ui.MainActivity
import jp.nuits.echomuse.wakeword.PreRollFrameBuffer
import jp.nuits.echomuse.wakeword.WakeSensitivity
import jp.nuits.echomuse.wakeword.WakeWordDetector
import org.json.JSONObject
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

enum class ScreenStage {
    SETUP,
    STANDBY,
    CALL,
}

enum class CallPhase {
    IDLE,
    CONNECTING,
    WAKING_VM,
    LISTENING,
    THINKING,
    SPEAKING,
}

enum class ErrorSeverity {
    NONE,
    NETWORK_WARNING,
    AUTH_REQUIRED,
}

data class EchoMuseUiState(
    val initialized: Boolean = false,
    val hasMicPermission: Boolean = false,
    val bleName: String = "MuseGadget------",
    val nodeId: String = "gadget-------",
    val hasSdkToken: Boolean = false,
    val sdkTokenFingerprint: String = "未設定",
    val sdkTokenMasked: String = "",
    val isPaired: Boolean = false,
    val pairedUsername: String = "",
    val museName: String = "Muse",
    val linkConnected: Boolean = false,
    val linkStatusText: String = "未ペアリング",
    val pairingWindowOpen: Boolean = false,
    val pairingRemainingSec: Int = 0,
    val pairingStatusText: String = "",
    val wakeWordEnabled: Boolean = true,
    val wakeSensitivity: WakeSensitivity = WakeSensitivity.DEFAULT,
    val wakeListeningActive: Boolean = false,
    val hardwareMicMuted: Boolean = false,
    val micRms: Int = 0,
    val lastWakeScore: Float = 0f,
    val callPhase: CallPhase = CallPhase.IDLE,
    val transcriptText: String = "",
    val pinnedNotice: String = "",
    val nightDimEnabled: Boolean = false,
    val videoCallEnabled: Boolean = true,
    val avatarAssets: AvatarAssets = AvatarAssets(),
    val liveVideoActive: Boolean = false,
    val liveVideoWidth: Int = 0,
    val liveVideoHeight: Int = 0,
    val videoTransport: String = "",
    val errorSeverity: ErrorSeverity = ErrorSeverity.NONE,
    val errorMessage: String = "",
    val setupOverrideStep: Int? = null, // null = automatic, 1 = Token step, 2 = BLE Pairing step
    val postHangupGuardUntilElapsedMs: Long = 0L,
) {
    val effectiveStage: ScreenStage
        get() = when {
            callPhase != CallPhase.IDLE -> ScreenStage.CALL
            setupOverrideStep != null -> ScreenStage.SETUP
            !hasSdkToken || !isPaired -> ScreenStage.SETUP
            else -> ScreenStage.STANDBY
        }

    val effectiveSetupStep: Int
        get() = setupOverrideStep ?: if (!hasSdkToken) 1 else if (!isPaired) 2 else 3
}

object EchoMuseRuntime {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableStateFlow(EchoMuseUiState())
    val state: StateFlow<EchoMuseUiState> = _state.asStateFlow()

    private var appContext: Context? = null
    private var store: GadgetStateStore? = null
    private var bleServer: AndroidBlePairingServer? = null
    private var pairingCountdownJob: Job? = null
    private var linkLoopJob: Job? = null
    private var linkStopDeferred: CompletableDeferred<Unit>? = null
    private var tokenRotateJob: Job? = null
    private var audioLoopJob: Job? = null
    private var activeCallJob: Job? = null

    private data class CachedVmTarget(
        val ownerKey: String,
        val vmId: String,
        val vmAuthToken: String,
        val noiseHost: String,
        val apiRoot: String,
        val cachedAtElapsedMs: Long,
    )

    private class PrewarmedVoiceLink(
        val target: CachedVmTarget,
        val session: LinkSession,
        val stopSignal: CompletableDeferred<Unit>,
        val job: Job,
        val createdAtElapsedMs: Long,
    )

    private const val TAG = "EchoMuse"
    private const val VM_CACHE_MAX_AGE_MS = 25 * 60_000L
    private const val PREWARM_MAX_AGE_MS = 25 * 60_000L

    private val prewarmLock = Any()
    @Volatile
    private var cachedVmTarget: CachedVmTarget? = null
    private var prewarmedVoiceLink: PrewarmedVoiceLink? = null
    private var prewarmLauncherJob: Job? = null

    @Volatile
    private var currentVoiceCall: RealtimeVoiceCall? = null
    @Volatile
    private var currentVideoCall: RealtimeVideoCall? = null
    private var avatarSyncJob: Job? = null
    private val h264Decoder = AndroidH264SurfaceDecoder(
        onFirstFrameRendered = { w, h ->
            Log.i(TAG, "First live H.264 character frame rendered (${w}x${h})")
            _state.update { s ->
                if (s.callPhase != CallPhase.IDLE) {
                    s.copy(liveVideoActive = true, liveVideoWidth = w, liveVideoHeight = h)
                } else s
            }
        },
        onVideoSizeChanged = { w, h ->
            _state.update { s ->
                if (s.callPhase != CallPhase.IDLE) {
                    s.copy(liveVideoWidth = w, liveVideoHeight = h)
                } else s
            }
        },
    )
    private val preRollBuffer = PreRollFrameBuffer()
    private val inVoiceCall = AtomicBoolean(false)
    private val detectorResetRequested = AtomicBoolean(false)

    private const val DEVICE_GUIDE_MD = """# Amazon Echo Show 5 (2nd Gen)

A bedside and desk smart display running Echo Muse on LineageOS 18.1 with a 960x480 touchscreen, dual-microphone array, speaker, and local Hey Muse wake-word detection.

- Supports hands-free realtime voice conversations and live captions on screen.
- Supports `device.health` to inspect uptime, memory, Wi-Fi and wake-word status.
- Supports `display.card` to pin or clear a short reminder or status note on the ambient clock screen."""

    fun initialize(context: Context) {
        val ctx = context.applicationContext
        synchronized(this) {
            if (appContext == null) {
                appContext = ctx
                store = GadgetStateStore(File(ctx.filesDir, "musegadget"))
            }
        }
        refreshStateFromDisk()
        ensureBackgroundLoops()
    }

    fun refreshPermissions() {
        val ctx = appContext ?: return
        val hasMic = ctx.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        _state.update { it.copy(hasMicPermission = hasMic) }
        if (hasMic) {
            ensureAudioLoop()
        }
    }

    fun attachVideoSurface(surface: Surface?) {
        h264Decoder.attachSurface(surface)
    }

    fun toggleVideoCallMode() {
        _state.update { it.copy(videoCallEnabled = !it.videoCallEnabled) }
    }

    fun refreshStateFromDisk() {
        val ctx = appContext ?: return
        val st = store ?: return
        val baseDir = File(ctx.filesDir, "musegadget")
        val ident = st.loadOrCreateIdentity()
        val token = try { st.loadSdkToken() } catch (_: Exception) { null }
        val pairing = st.loadPairing()
        val cachedAvatar = if (pairing != null) {
            AvatarSync.loadCached(baseDir, pairing.ownerKey())
        } else {
            AvatarAssets()
        }
        val hasMic = ctx.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        val masked = if (!token.isNullOrBlank() && token.length >= 16) {
            "${token.take(9)}••••${token.takeLast(4)}"
        } else {
            ""
        }

        _state.update { prev ->
            prev.copy(
                initialized = true,
                hasMicPermission = hasMic,
                bleName = ident.bleName,
                nodeId = ident.nodeId,
                hasSdkToken = !token.isNullOrBlank(),
                sdkTokenFingerprint = GadgetStateStore.sdkTokenFingerprint(token),
                sdkTokenMasked = masked,
                isPaired = pairing != null,
                pairedUsername = pairing?.username ?: "",
                avatarAssets = if (cachedAvatar.hasAnyMedia) cachedAvatar else prev.avatarAssets,
                linkStatusText = if (pairing == null) "未ペアリング" else if (prev.linkConnected) "${prev.museName} 接続済み" else "${prev.museName} 接続待機中",
                errorSeverity = if (pairing != null && prev.errorSeverity == ErrorSeverity.AUTH_REQUIRED) ErrorSeverity.NONE else prev.errorSeverity,
                errorMessage = if (pairing != null && prev.errorSeverity == ErrorSeverity.AUTH_REQUIRED) "" else prev.errorMessage,
            )
        }
    }

    fun setSdkToken(rawToken: String): Result<Unit> {
        val st = store ?: return Result.failure(IllegalStateException("Not initialized"))
        return try {
            st.saveSdkToken(rawToken)
            refreshStateFromDisk()
            _state.update {
                it.copy(
                    setupOverrideStep = if (!it.isPaired) 2 else it.setupOverrideStep,
                    errorSeverity = ErrorSeverity.NONE,
                    errorMessage = "",
                )
            }
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    fun openSetupStep(step: Int?) {
        _state.update { it.copy(setupOverrideStep = step) }
        if (step == null && _state.value.pairingWindowOpen) {
            stopBlePairing()
        }
    }

    fun setWakeWordEnabled(enabled: Boolean) {
        _state.update { it.copy(wakeWordEnabled = enabled) }
        detectorResetRequested.set(true)
    }

    fun cycleWakeSensitivity() {
        val next = when (_state.value.wakeSensitivity) {
            WakeSensitivity.LOW -> WakeSensitivity.DEFAULT
            WakeSensitivity.DEFAULT -> WakeSensitivity.HIGH
            WakeSensitivity.HIGH -> WakeSensitivity.LOW
        }
        _state.update { it.copy(wakeSensitivity = next) }
        restartAudioLoop()
    }

    fun toggleNightDim() {
        _state.update { it.copy(nightDimEnabled = !it.nightDimEnabled) }
    }

    fun startBlePairing(timeoutSec: Int = 600) {
        val ctx = appContext ?: return
        val st = store ?: return
        stopBlePairing()

        val server = AndroidBlePairingServer(
            context = ctx,
            store = st,
            onStatusUpdate = { msg ->
                _state.update { it.copy(pairingStatusText = msg) }
            },
            onPairedSuccess = { _ ->
                refreshStateFromDisk()
                _state.update {
                    it.copy(
                        pairingWindowOpen = false,
                        pairingRemainingSec = 0,
                        setupOverrideStep = 3,
                        errorSeverity = ErrorSeverity.NONE,
                        errorMessage = "",
                    )
                }
                restartLinkLoop()
            },
            onClosed = { reason ->
                pairingCountdownJob?.cancel()
                _state.update {
                    it.copy(
                        pairingWindowOpen = false,
                        pairingRemainingSec = 0,
                        pairingStatusText = reason,
                    )
                }
            },
        )
        try {
            val ident: GadgetIdentity = server.start(timeoutSec)
            bleServer = server
            _state.update {
                it.copy(
                    bleName = ident.bleName,
                    pairingWindowOpen = true,
                    pairingRemainingSec = timeoutSec,
                    pairingStatusText = "BLEアドバタイズ開始中...",
                )
            }
            pairingCountdownJob?.cancel()
            pairingCountdownJob = scope.launch {
                var rem = timeoutSec
                while (rem > 0 && isActive && _state.value.pairingWindowOpen) {
                    delay(1000L)
                    rem -= 1
                    _state.update { s -> if (s.pairingWindowOpen) s.copy(pairingRemainingSec = rem) else s }
                }
            }
        } catch (e: Exception) {
            _state.update {
                it.copy(
                    pairingWindowOpen = false,
                    pairingStatusText = "BLE開始エラー: ${e.message}",
                )
            }
        }
    }

    fun stopBlePairing() {
        pairingCountdownJob?.cancel()
        bleServer?.stop()
        bleServer = null
        _state.update { it.copy(pairingWindowOpen = false, pairingRemainingSec = 0) }
    }

    fun unpairDevice() {
        hangupCall()
        stopBlePairing()
        avatarSyncJob?.cancel()
        appContext?.let { AvatarSync.clearCache(File(it.filesDir, "musegadget")) }
        clearPrewarmedVoiceLink(clearVmCache = true)
        linkStopDeferred?.complete(Unit)
        linkLoopJob?.cancel()
        store?.unpair()
        refreshStateFromDisk()
        _state.update {
            it.copy(
                linkConnected = false,
                museName = "Muse",
                avatarAssets = AvatarAssets(),
                setupOverrideStep = 2,
            )
        }
    }

    fun reconnectNow() {
        _state.update { it.copy(errorSeverity = ErrorSeverity.NONE, errorMessage = "") }
        restartLinkLoop()
    }

    fun applyUiPreview(mode: String) {
        when (mode) {
            "standby" -> _state.update {
                it.copy(
                    hasSdkToken = true,
                    isPaired = true,
                    linkConnected = true,
                    linkStatusText = "Muse 接続済み",
                    wakeWordEnabled = true,
                    callPhase = CallPhase.IDLE,
                    setupOverrideStep = null,
                    errorSeverity = ErrorSeverity.NONE,
                )
            }
            "speaking" -> _state.update {
                it.copy(
                    callPhase = CallPhase.SPEAKING,
                    transcriptText = "おはようございます。今日の東京は晴れで最高気温は14度です。午前10時から設計レビューの予定が入っています。準備しておきたい資料や確認事項はありますか？",
                )
            }
            "listening" -> _state.update {
                it.copy(
                    callPhase = CallPhase.LISTENING,
                    transcriptText = "",
                    micRms = 1100,
                )
            }
            "reset" -> {
                _state.update {
                    it.copy(
                        callPhase = CallPhase.IDLE,
                        transcriptText = "",
                        setupOverrideStep = null,
                        errorSeverity = ErrorSeverity.NONE,
                        errorMessage = "",
                    )
                }
                refreshStateFromDisk()
            }
        }
    }

    fun startVoiceCall(fromWakeWord: Boolean = false) {
        val nowElapsed = SystemClock.elapsedRealtime()
        if (!fromWakeWord && nowElapsed < _state.value.postHangupGuardUntilElapsedMs) {
            return
        }
        val st = store ?: return
        val pairing = st.loadPairing()
        if (pairing == null) {
            _state.update { it.copy(setupOverrideStep = if (it.hasSdkToken) 2 else 1) }
            return
        }
        if (!_state.value.hasMicPermission) {
            _state.update {
                it.copy(
                    errorSeverity = ErrorSeverity.NETWORK_WARNING,
                    errorMessage = "マイク権限が許可されていません",
                )
            }
            return
        }
        if (!inVoiceCall.compareAndSet(false, true)) {
            return
        }
        if (!fromWakeWord) {
            preRollBuffer.reset()
            preRollBuffer.trigger()
        }
        wakeDisplayAndBringToFront()
        EarconPlayer.playWakeChime()

        _state.update {
            it.copy(
                callPhase = CallPhase.CONNECTING,
                transcriptText = "",
                errorSeverity = ErrorSeverity.NONE,
                errorMessage = "",
            )
        }

        activeCallJob = scope.launch {
            val pm = appContext?.getSystemService(Context.POWER_SERVICE) as? PowerManager
            val wl = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "echomuse:voicecall")?.apply {
                acquire(310_000L)
            }
            @Suppress("DEPRECATION")
            val screenWl = pm?.newWakeLock(
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK or
                    PowerManager.ACQUIRE_CAUSES_WAKEUP or
                    PowerManager.ON_AFTER_RELEASE,
                "echomuse:callscreen",
            )?.apply {
                acquire(310_000L)
            }
            var track: AndroidPcm24kTrack? = null
            var voiceLinkStop: CompletableDeferred<Unit>? = null
            val callStartMs = SystemClock.elapsedRealtime()
            try {
                val ownerKey = pairing.ownerKey()
                val apiRoot = ServerHosts.apiRoot(pairing.apiUrlV2)

                suspend fun openFreshVoiceSession(allowCache: Boolean): Pair<LinkSession, CompletableDeferred<Unit>>? {
                    var targetVmId = ""
                    var targetToken = ""
                    var targetNoiseHost = ServerHosts.noiseHost(pairing.noiseHost)

                    val cached = cachedVmTarget
                    if (allowCache &&
                        cached != null &&
                        cached.ownerKey == ownerKey &&
                        (SystemClock.elapsedRealtime() - cached.cachedAtElapsedMs) < VM_CACHE_MAX_AGE_MS
                    ) {
                        targetVmId = cached.vmId
                        targetToken = cached.vmAuthToken
                        targetNoiseHost = cached.noiseHost
                        Log.i(TAG, "startVoiceCall: using cached VM target $targetVmId (skip GET /vms)")
                    } else {
                        var (vms, status) = MuseApi.fetchVmsWithStatus(pairing.accessToken, apiRoot)
                        if (status == 401) {
                            rotateDeviceTokenOnce(pairing)
                            val refreshed = st.loadPairing()
                            if (refreshed != null) {
                                val retry = MuseApi.fetchVmsWithStatus(refreshed.accessToken, apiRoot)
                                vms = retry.first
                                status = retry.second
                            }
                        }
                        if (status == 401) {
                            _state.update {
                                it.copy(
                                    errorSeverity = ErrorSeverity.AUTH_REQUIRED,
                                    errorMessage = "デバイストークンが失効しました。再ペアリングしてください。",
                                )
                            }
                            return null
                        }
                        if (vms.isEmpty()) {
                            _state.update {
                                it.copy(
                                    errorSeverity = ErrorSeverity.NETWORK_WARNING,
                                    errorMessage = if (isNetworkOnline()) "Muse VM一覧を取得できませんでした (HTTP ${status ?: "接続失敗"})" else "Wi-Fiが切断されています",
                                )
                            }
                            return null
                        }
                        val targetVm: MuseVmEntry = MuseApi.selectVm(vms, pairing.preferredVmId) ?: vms.first()
                        targetVmId = MuseApi.vmSessionId(targetVm)
                        targetToken = targetVm.vmAuthToken
                        if (targetVmId.isEmpty()) {
                            _state.update {
                                it.copy(
                                    errorSeverity = ErrorSeverity.NETWORK_WARNING,
                                    errorMessage = "接続先Muse VM IDが解決できませんでした",
                                )
                            }
                            return null
                        }
                        cacheVmTarget(ownerKey, targetVmId, targetToken, targetNoiseHost, apiRoot)
                    }

                    val dummyDesc = buildDeviceDescription(pairing.nodeId)
                    for (attempt in 1..2) {
                        val stopDef = CompletableDeferred<Unit>()
                        val candidate = LinkSession(
                            noiseHost = targetNoiseHost,
                            vmId = targetVmId,
                            vmAuthToken = targetToken,
                            device = dummyDesc,
                            registerDevice = false,
                            appId = "hatch-web",
                            ownerGuard = { st.pairingMatchesOwner(ownerKey) },
                        )
                        val sessJob = launch {
                            val outcome = candidate.run(stopDef)
                            if (outcome == LinkOutcome.UNREACHABLE && attempt == 1) {
                                _state.update { s ->
                                    if (s.callPhase != CallPhase.IDLE) s.copy(callPhase = CallPhase.WAKING_VM) else s
                                }
                                val latestAccess = st.loadPairing()?.accessToken ?: pairing.accessToken
                                MuseApi.wakeVm(latestAccess, targetVmId, apiRoot)
                            }
                        }
                        try {
                            candidate.waitTransportReady(20_000L)
                            return candidate to stopDef
                        } catch (_: Exception) {
                            stopDef.complete(Unit)
                            sessJob.join()
                            if (attempt == 1) {
                                _state.update { s ->
                                    if (s.callPhase != CallPhase.IDLE) s.copy(callPhase = CallPhase.WAKING_VM) else s
                                }
                                delay(4000L)
                                val latestAccess = st.loadPairing()?.accessToken ?: pairing.accessToken
                                val refreshedVms = MuseApi.fetchVmsWithStatus(latestAccess, apiRoot).first
                                val updated = MuseApi.selectVm(refreshedVms, targetVmId)
                                if (updated != null) {
                                    targetVmId = MuseApi.vmSessionId(updated).ifEmpty { targetVmId }
                                    targetToken = updated.vmAuthToken
                                    cacheVmTarget(ownerKey, targetVmId, targetToken, targetNoiseHost, apiRoot)
                                }
                            }
                        }
                    }
                    _state.update {
                        it.copy(
                            errorSeverity = ErrorSeverity.NETWORK_WARNING,
                            errorMessage = "Muse VMへの接続がタイムアウトしました。しばらくして再試行してください。",
                        )
                    }
                    return null
                }

                track = AndroidPcm24kTrack()
                val preRollBytes = preRollBuffer.preRollBytesAtTrigger
                val pcmSource = object : VoicePcmSource {
                    override suspend fun nextFrame(): ByteArray? {
                        while (inVoiceCall.get()) {
                            val frame = preRollBuffer.pollTriggeredFrame()
                            if (frame != null) return frame
                            delay(10L)
                        }
                        return null
                    }

                    override fun backlogBytes(): Int? {
                        val b = preRollBuffer.backlogBytes()
                        return if (b > RealtimeVoiceCall.FRAME_BYTES) b else null
                    }
                }

                var activeRespId: String? = null
                val transcriptBuilder = StringBuilder()
                var readyReceived = false

                fun buildCall(session: LinkSession, usedPrewarmed: Boolean): RealtimeVoiceCall =
                    RealtimeVoiceCall(
                        session = session,
                        deviceId = pairing.nodeId,
                        screen = true,
                        halfDuplex = true,
                        micThreshold = 250,
                        idleTimeoutSec = 45.0,
                        overallTimeoutSec = 300.0,
                        speechTimeoutSec = if (fromWakeWord) 5.0 else null,
                        speechAfterBytes = if (fromWakeWord) preRollBytes else 0,
                        onEvent = { ev ->
                            when (ev) {
                                is VoiceCallEvent.Ready -> {
                                    readyReceived = true
                                    val elapsed = SystemClock.elapsedRealtime() - callStartMs
                                    Log.i(TAG, "VoiceCall READY in ${elapsed}ms (prewarmed=$usedPrewarmed)")
                                    EarconPlayer.playReadyChime()
                                    _state.update { s ->
                                        if (s.callPhase != CallPhase.IDLE) s.copy(callPhase = CallPhase.LISTENING) else s
                                    }
                                }
                                is VoiceCallEvent.WorkingChanged -> {
                                    _state.update { s ->
                                        if (s.callPhase == CallPhase.IDLE) s
                                        else if (ev.working && s.callPhase != CallPhase.SPEAKING) s.copy(callPhase = CallPhase.THINKING)
                                        else if (!ev.working && s.callPhase == CallPhase.THINKING) s.copy(callPhase = CallPhase.LISTENING)
                                        else s
                                    }
                                }
                                is VoiceCallEvent.TranscriptDelta -> {
                                    val cleaned = sanitizeDisplayText(ev.text)
                                    if (ev.responseId != activeRespId) {
                                        activeRespId = ev.responseId
                                        if (transcriptBuilder.isNotEmpty()) transcriptBuilder.append("\n\n")
                                    }
                                    transcriptBuilder.append(cleaned)
                                    val textNow = transcriptBuilder.toString().takeLast(2400)
                                    _state.update { s ->
                                        if (s.callPhase != CallPhase.IDLE) {
                                            s.copy(callPhase = CallPhase.SPEAKING, transcriptText = textNow)
                                        } else s
                                    }
                                }
                                is VoiceCallEvent.TranscriptDone -> {
                                    val cleaned = sanitizeDisplayText(ev.text)
                                    if (cleaned.isNotEmpty()) {
                                        if (transcriptBuilder.isEmpty()) {
                                            transcriptBuilder.append(cleaned)
                                        }
                                        _state.update { s ->
                                            if (s.callPhase != CallPhase.IDLE) s.copy(transcriptText = transcriptBuilder.toString().takeLast(2400)) else s
                                        }
                                    }
                                }
                                is VoiceCallEvent.AudioLevel -> {
                                    _state.update { s ->
                                        if (s.callPhase == CallPhase.IDLE) s
                                        else {
                                            val nextPhase = when {
                                                ev.speaking -> CallPhase.SPEAKING
                                                s.callPhase == CallPhase.SPEAKING -> CallPhase.LISTENING
                                                else -> s.callPhase
                                            }
                                            s.copy(micRms = ev.micRms, callPhase = nextPhase)
                                        }
                                    }
                                }
                                is VoiceCallEvent.PlaybackFlushed -> {
                                    _state.update { s ->
                                        if (s.callPhase != CallPhase.IDLE) s.copy(callPhase = CallPhase.LISTENING) else s
                                    }
                                }
                                is VoiceCallEvent.InputSuppressed -> Unit
                            }
                        },
                    )

                val useVideoCall = _state.value.videoCallEnabled
                h264Decoder.resetSession()
                _state.update { it.copy(liveVideoActive = false, videoTransport = "") }

                suspend fun runOnSession(session: LinkSession, usedPrewarmed: Boolean) {
                    if (useVideoCall) {
                        val vcall = RealtimeVideoCall(
                            session = session,
                            deviceId = pairing.nodeId,
                            videoSink = h264Decoder,
                            halfDuplex = true,
                            micThreshold = 250,
                            idleTimeoutSec = 45.0,
                            overallTimeoutSec = 300.0,
                            onEvent = { ev ->
                                when (ev) {
                                    is VideoCallEvent.Connected -> {
                                        readyReceived = true
                                        val elapsed = SystemClock.elapsedRealtime() - callStartMs
                                        Log.i(TAG, "VideoCall READY in ${elapsed}ms via ${ev.transport} (prewarmed=$usedPrewarmed)")
                                        EarconPlayer.playReadyChime()
                                        _state.update { s ->
                                            if (s.callPhase != CallPhase.IDLE) {
                                                s.copy(callPhase = CallPhase.LISTENING, videoTransport = ev.transport)
                                            } else s
                                        }
                                    }
                                    is VideoCallEvent.VideoFrame -> {
                                        _state.update { s ->
                                            if (s.callPhase != CallPhase.IDLE &&
                                                (s.liveVideoWidth != ev.width || s.liveVideoHeight != ev.height)
                                            ) {
                                                s.copy(liveVideoWidth = ev.width, liveVideoHeight = ev.height)
                                            } else s
                                        }
                                    }
                                    is VideoCallEvent.AudioLevel -> {
                                        _state.update { s ->
                                            if (s.callPhase == CallPhase.IDLE) s
                                            else {
                                                val nextPhase = if (ev.speaking) CallPhase.SPEAKING else CallPhase.LISTENING
                                                s.copy(micRms = ev.micRms, callPhase = nextPhase)
                                            }
                                        }
                                    }
                                }
                            },
                        )
                        currentVideoCall = vcall
                        vcall.run(pcmSource, track!!)
                    } else {
                        val vcall = buildCall(session, usedPrewarmed)
                        currentVoiceCall = vcall
                        vcall.run(pcmSource, track!!)
                    }
                }

                val prewarmed = takePrewarmedVoiceLink(ownerKey)
                if (prewarmed != null) {
                    voiceLinkStop = prewarmed.stopSignal
                    Log.i(TAG, "startVoiceCall: fast-path prewarmed Noise session (${SystemClock.elapsedRealtime() - callStartMs}ms, video=$useVideoCall)")
                    try {
                        runOnSession(prewarmed.session, usedPrewarmed = true)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        if (readyReceived || !inVoiceCall.get()) throw e
                        Log.w(TAG, "Prewarmed session failed before Ready (${e.message}); retrying with fresh session")
                        voiceLinkStop?.complete(Unit)
                        voiceLinkStop = null
                        cachedVmTarget = null
                        val fresh = openFreshVoiceSession(allowCache = false) ?: return@launch
                        voiceLinkStop = fresh.second
                        runOnSession(fresh.first, usedPrewarmed = false)
                    }
                } else {
                    val fresh = openFreshVoiceSession(allowCache = true) ?: return@launch
                    voiceLinkStop = fresh.second
                    Log.i(TAG, "startVoiceCall: fresh Noise transport ready in ${SystemClock.elapsedRealtime() - callStartMs}ms (video=$useVideoCall)")
                    runOnSession(fresh.first, usedPrewarmed = false)
                }
            } catch (_: CancellationException) {
            } catch (e: Exception) {
                _state.update {
                    it.copy(
                        errorSeverity = ErrorSeverity.NETWORK_WARNING,
                        errorMessage = "通話エラー: ${e.message ?: "切断されました"}",
                    )
                }
            } finally {
                currentVoiceCall = null
                currentVideoCall = null
                h264Decoder.resetSession()
                voiceLinkStop?.complete(Unit)
                track?.release()
                preRollBuffer.reset()
                detectorResetRequested.set(true)
                inVoiceCall.set(false)
                EarconPlayer.playEndChime()
                _state.update {
                    it.copy(
                        callPhase = CallPhase.IDLE,
                        micRms = 0,
                        liveVideoActive = false,
                        videoTransport = "",
                        postHangupGuardUntilElapsedMs = SystemClock.elapsedRealtime() + 600L,
                    )
                }
                try {
                    if (screenWl?.isHeld == true) screenWl.release()
                } catch (_: Exception) {
                }
                try {
                    if (wl?.isHeld == true) wl.release()
                } catch (_: Exception) {
                }
                if (_state.value.isPaired && _state.value.linkConnected) {
                    ensurePrewarmedVoiceLink(delayMs = 500L)
                }
            }
        }
    }

    private fun wakeDisplayAndBringToFront() {
        val ctx = appContext ?: return
        try {
            val pm = ctx.getSystemService(Context.POWER_SERVICE) as? PowerManager
            @Suppress("DEPRECATION")
            val pulse = pm?.newWakeLock(
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK or
                    PowerManager.ACQUIRE_CAUSES_WAKEUP or
                    PowerManager.ON_AFTER_RELEASE,
                "echomuse:wakeword_wakeup",
            )
            pulse?.acquire(10_000L)
        } catch (_: Exception) {
        }
        try {
            val launch = Intent(ctx, MainActivity::class.java).apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
                )
            }
            ctx.startActivity(launch)
        } catch (_: Exception) {
        }
    }

    fun bargeInCall() {
        val call = currentVoiceCall ?: return
        scope.launch {
            try {
                call.bargeIn()
            } catch (_: Exception) {
            }
        }
    }

    fun hangupCall() {
        val guardUntil = SystemClock.elapsedRealtime() + 600L
        _state.update { it.copy(postHangupGuardUntilElapsedMs = guardUntil) }
        currentVoiceCall?.requestHangup("user_hangup")
        currentVideoCall?.requestHangup("user_hangup")
        activeCallJob?.cancel()
    }

    private fun sanitizeDisplayText(raw: String): String =
        buildString(raw.length) {
            for (ch in raw) {
                if (ch == '\n' || ch == '\t' || ch.code >= 0x20) append(ch)
            }
        }

    private fun ensureBackgroundLoops() {
        ensureLinkLoop()
        ensureTokenRotationLoop()
        if (_state.value.hasMicPermission) {
            ensureAudioLoop()
        }
    }

    private fun restartLinkLoop() {
        clearPrewarmedVoiceLink(clearVmCache = false)
        linkStopDeferred?.complete(Unit)
        linkLoopJob?.cancel()
        linkLoopJob = null
        ensureLinkLoop()
    }

    private fun cacheVmTarget(
        ownerKey: String,
        vmId: String,
        vmAuthToken: String,
        noiseHost: String,
        apiRoot: String,
    ) {
        cachedVmTarget = CachedVmTarget(
            ownerKey = ownerKey,
            vmId = vmId,
            vmAuthToken = vmAuthToken,
            noiseHost = noiseHost,
            apiRoot = apiRoot,
            cachedAtElapsedMs = SystemClock.elapsedRealtime(),
        )
    }

    private fun clearPrewarmedVoiceLink(clearVmCache: Boolean) {
        synchronized(prewarmLock) {
            prewarmLauncherJob?.cancel()
            prewarmLauncherJob = null
            prewarmedVoiceLink?.let { link ->
                link.stopSignal.complete(Unit)
                link.job.cancel()
            }
            prewarmedVoiceLink = null
            if (clearVmCache) {
                cachedVmTarget = null
            }
        }
    }

    private fun takePrewarmedVoiceLink(ownerKey: String): PrewarmedVoiceLink? {
        synchronized(prewarmLock) {
            prewarmLauncherJob?.cancel()
            prewarmLauncherJob = null
            val existing = prewarmedVoiceLink ?: return null
            prewarmedVoiceLink = null
            val ageMs = SystemClock.elapsedRealtime() - existing.createdAtElapsedMs
            if (existing.target.ownerKey == ownerKey &&
                ageMs < PREWARM_MAX_AGE_MS &&
                existing.session.isReadyAndOpen
            ) {
                return existing
            }
            existing.stopSignal.complete(Unit)
            existing.job.cancel()
            return null
        }
    }

    private fun ensurePrewarmedVoiceLink(delayMs: Long = 0L) {
        val st = store ?: return
        val pairing = st.loadPairing() ?: return
        val target = cachedVmTarget ?: return
        if (inVoiceCall.get() || !isNetworkOnline()) return
        if (target.ownerKey != pairing.ownerKey()) return

        synchronized(prewarmLock) {
            val existing = prewarmedVoiceLink
            if (existing != null &&
                existing.target.ownerKey == target.ownerKey &&
                existing.target.vmId == target.vmId &&
                existing.job.isActive &&
                (SystemClock.elapsedRealtime() - existing.createdAtElapsedMs) < PREWARM_MAX_AGE_MS
            ) {
                return
            }
            prewarmLauncherJob?.cancel()
            prewarmLauncherJob = scope.launch {
                if (delayMs > 0L) delay(delayMs)
                if (inVoiceCall.get() || !isNetworkOnline()) return@launch
                val curTarget = cachedVmTarget ?: return@launch
                val curPairing = st.loadPairing() ?: return@launch
                val ownerKey = curPairing.ownerKey()
                if (curTarget.ownerKey != ownerKey) return@launch

                val stopDef = CompletableDeferred<Unit>()
                val candidate = LinkSession(
                    noiseHost = curTarget.noiseHost,
                    vmId = curTarget.vmId,
                    vmAuthToken = curTarget.vmAuthToken,
                    device = buildDeviceDescription(curPairing.nodeId),
                    registerDevice = false,
                    appId = "hatch-web",
                    ownerGuard = { st.pairingMatchesOwner(ownerKey) },
                )
                val startedAt = SystemClock.elapsedRealtime()
                lateinit var holder: PrewarmedVoiceLink
                val runJob = scope.launch(start = CoroutineStart.LAZY) {
                    val outcome = candidate.run(stopDef)
                    var shouldRewarm = false
                    synchronized(prewarmLock) {
                        if (prewarmedVoiceLink === holder) {
                            prewarmedVoiceLink = null
                            shouldRewarm = outcome == LinkOutcome.CLOSED &&
                                _state.value.linkConnected &&
                                !inVoiceCall.get() &&
                                (SystemClock.elapsedRealtime() - startedAt) >= 15_000L
                        }
                    }
                    if (shouldRewarm) {
                        ensurePrewarmedVoiceLink(delayMs = 5_000L)
                    }
                }
                holder = PrewarmedVoiceLink(
                    target = curTarget,
                    session = candidate,
                    stopSignal = stopDef,
                    job = runJob,
                    createdAtElapsedMs = startedAt,
                )
                synchronized(prewarmLock) {
                    prewarmedVoiceLink?.let { prev ->
                        prev.stopSignal.complete(Unit)
                        prev.job.cancel()
                    }
                    prewarmedVoiceLink = holder
                }
                runJob.start()
                try {
                    candidate.waitTransportReady(20_000L)
                    Log.i(TAG, "Voice Noise session prewarmed in ${SystemClock.elapsedRealtime() - startedAt}ms (vm=${curTarget.vmId})")
                } catch (_: Exception) {
                    synchronized(prewarmLock) {
                        if (prewarmedVoiceLink === holder) {
                            prewarmedVoiceLink = null
                        }
                    }
                    stopDef.complete(Unit)
                    runJob.cancel()
                }
            }
        }
    }

    private fun ensureLinkLoop() {
        if (linkLoopJob?.isActive == true) return
        linkLoopJob = scope.launch {
            var backoffMs = 2000L
            var lastWakeMs = 0L
            while (isActive) {
                val st = store
                val pairing = st?.loadPairing()
                if (st == null || pairing == null) {
                    _state.update { it.copy(linkConnected = false, linkStatusText = "未ペアリング") }
                    delay(3000L)
                    continue
                }
                if (!isNetworkOnline()) {
                    _state.update {
                        it.copy(
                            linkConnected = false,
                            linkStatusText = "Wi-Fi未接続",
                            errorSeverity = ErrorSeverity.NETWORK_WARNING,
                            errorMessage = "Wi-Fiが切断されています",
                        )
                    }
                    delay(4000L)
                    continue
                }

                val apiRoot = ServerHosts.apiRoot(pairing.apiUrlV2)
                val (vms, status) = MuseApi.fetchVmsWithStatus(pairing.accessToken, apiRoot)
                if (status == 401) {
                    val rotated = rotateDeviceTokenOnce(pairing)
                    if (!rotated) {
                        _state.update {
                            it.copy(
                                linkConnected = false,
                                linkStatusText = "認証期限切れ",
                                errorSeverity = ErrorSeverity.AUTH_REQUIRED,
                                errorMessage = "デバイストークンが拒否されました。再ペアリングしてください。",
                            )
                        }
                        delay(15_000L)
                    }
                    continue
                }
                val chosen = MuseApi.selectVm(vms, pairing.preferredVmId)
                val vmId = chosen?.let { MuseApi.vmSessionId(it) } ?: ""
                if (chosen == null || vmId.isEmpty()) {
                    _state.update { it.copy(linkConnected = false, linkStatusText = "VM取得待機中") }
                    delay(backoffMs)
                    backoffMs = (backoffMs * 2).coerceAtMost(60_000L)
                    continue
                }

                val stopDef = CompletableDeferred<Unit>()
                linkStopDeferred = stopDef
                val ownerKey = pairing.ownerKey()
                val noiseHost = ServerHosts.noiseHost(pairing.noiseHost)
                val sessionStartMs = SystemClock.elapsedRealtime()
                lateinit var session: LinkSession
                session = LinkSession(
                    noiseHost = noiseHost,
                    vmId = vmId,
                    vmAuthToken = chosen.vmAuthToken,
                    device = buildDeviceDescription(pairing.nodeId),
                    registerDevice = true,
                    ownerGuard = { st.pairingMatchesOwner(ownerKey) },
                    onRegistered = { resolvedMuseName ->
                        cacheVmTarget(ownerKey, vmId, chosen.vmAuthToken, noiseHost, apiRoot)
                        val name = resolvedMuseName?.takeIf { it.isNotBlank() } ?: "Muse"
                        _state.update {
                            it.copy(
                                museName = name,
                                linkConnected = true,
                                linkStatusText = "$name 接続済み",
                                errorSeverity = ErrorSeverity.NONE,
                                errorMessage = "",
                            )
                        }
                        if (!inVoiceCall.get()) {
                            ensurePrewarmedVoiceLink()
                        }
                        val ctx = appContext
                        if (ctx != null && avatarSyncJob?.isActive != true) {
                            avatarSyncJob = scope.launch {
                                AvatarSync.sync(session, File(ctx.filesDir, "musegadget"), ownerKey) { updated ->
                                    _state.update { it.copy(avatarAssets = updated) }
                                }
                            }
                        }
                    },
                    onCommand = { cmdName, params -> executeDeviceCommand(cmdName, params) },
                )

                val outcome = session.run(stopDef)
                _state.update { s ->
                    s.copy(
                        linkConnected = false,
                        linkStatusText = if (s.isPaired) "${s.museName} 再接続中..." else "未ペアリング",
                    )
                }

                when (outcome) {
                    LinkOutcome.UNPAIRED -> {
                        clearPrewarmedVoiceLink(clearVmCache = true)
                        st.unpair()
                        refreshStateFromDisk()
                        _state.update {
                            it.copy(
                                errorSeverity = ErrorSeverity.AUTH_REQUIRED,
                                errorMessage = "Muse側からペアリングが解除されました",
                            )
                        }
                    }
                    LinkOutcome.UNREACHABLE -> {
                        val now = SystemClock.elapsedRealtime()
                        if (now - lastWakeMs >= 30_000L) {
                            lastWakeMs = now
                            MuseApi.wakeVm(pairing.accessToken, vmId, apiRoot)
                        }
                        delay(5000L)
                    }
                    LinkOutcome.STOPPED -> delay(500L)
                    else -> {
                        val livedMs = SystemClock.elapsedRealtime() - sessionStartMs
                        backoffMs = if (livedMs >= 30_000L) 1500L else (backoffMs * 2).coerceAtMost(60_000L)
                        delay(backoffMs)
                    }
                }
            }
        }
    }

    private fun ensureTokenRotationLoop() {
        if (tokenRotateJob?.isActive == true) return
        tokenRotateJob = scope.launch {
            while (isActive) {
                delay(60_000L)
                val pairing = store?.loadPairing() ?: continue
                val ageSec = (System.currentTimeMillis() / 1000L) - pairing.accessTokenSavedAt
                if (ageSec >= 3 * 3600L && isNetworkOnline()) {
                    rotateDeviceTokenOnce(pairing)
                }
            }
        }
    }

    private fun rotateDeviceTokenOnce(pairing: SavedPairing): Boolean {
        val st = store ?: return false
        val sdkToken = try { st.loadSdkToken() } catch (_: Exception) { null }
        val cutBefore = st.beginRotation(pairing)
        val ans = MuseApi.refreshDeviceToken(
            refreshToken = pairing.refreshToken,
            deviceId = pairing.nodeId,
            apiRoot = ServerHosts.apiRoot(pairing.apiUrlV2),
            sdkToken = sdkToken,
        )
        if (ans.accessToken != null && ans.refreshToken != null) {
            val saved = st.saveRotatedPairing(pairing, ans.accessToken, ans.refreshToken) != null
            if (saved) {
                clearPrewarmedVoiceLink(clearVmCache = true)
            }
            return saved
        }
        if (ans.status == 401 && !cutBefore) {
            return false
        }
        return false
    }

    private fun buildDeviceDescription(nodeId: String): DeviceDescription {
        val healthCmd = JSONObject()
            .put("description", "Report uptime, free memory, Wi-Fi state, and Hey Muse wake-word status on Echo Show 5.")
            .put("required", JSONObject())
            .put("optional", JSONObject())
        val cardCmd = JSONObject()
            .put("description", "Show or clear a short text note on the Echo Show 5 ambient standby display.")
            .put("required", JSONObject().put("text", JSONObject().put("type", "string").put("description", "Note text to pin on screen, or empty string to clear.")))
            .put("optional", JSONObject())
        return DeviceDescription(
            nodeId = nodeId,
            displayName = "Echo Show 5",
            version = "0.1.0",
            modelId = "echo-show-5-cronos",
            modelName = "Amazon Echo Show 5 2nd Gen",
            guide = DEVICE_GUIDE_MD,
            commands = mapOf(
                "device.health" to healthCmd,
                "display.card" to cardCmd,
            ),
        )
    }

    private fun executeDeviceCommand(name: String, params: JSONObject): JSONObject {
        return when (name) {
            "device.health" -> {
                val rt = Runtime.getRuntime()
                val s = _state.value
                val payload = JSONObject()
                    .put("uptime_seconds", SystemClock.elapsedRealtime() / 1000L)
                    .put("jvm_used_mb", (rt.totalMemory() - rt.freeMemory()) / (1024 * 1024))
                    .put("wake_word_enabled", s.wakeWordEnabled)
                    .put("wake_listening_active", s.wakeListeningActive)
                    .put("hardware_mic_muted", s.hardwareMicMuted)
                JSONObject().put("ok", true).put("payload", payload)
            }
            "display.card" -> {
                val text = sanitizeDisplayText(params.optString("text", "")).trim().take(200)
                _state.update { it.copy(pinnedNotice = text) }
                JSONObject().put("ok", true).put("payload", JSONObject().put("pinned", text))
            }
            else -> JSONObject().put("ok", false).put("error", "unknown command: $name")
        }
    }

    private fun restartAudioLoop() {
        audioLoopJob?.cancel()
        audioLoopJob = null
        ensureAudioLoop()
    }

    private fun ensureAudioLoop() {
        if (audioLoopJob?.isActive == true) return
        audioLoopJob = scope.launch {
            while (isActive) {
                if (!_state.value.hasMicPermission) {
                    _state.update { it.copy(wakeListeningActive = false) }
                    delay(2000L)
                    continue
                }
                var record: AudioRecord? = null
                var detector: WakeWordDetector? = null
                try {
                    val sensitivity = _state.value.wakeSensitivity
                    detector = WakeWordDetector(sensitivity)
                    record = AndroidMic24kCapture().openRecord()
                    record.startRecording()

                    val frameShorts = ShortArray(RealtimeVoiceCall.FRAME_SAMPLES) // 960 samples @ 24 kHz = 40 ms
                    var zeroFrames = 0
                    var tick = 0

                    while (isActive && _state.value.hasMicPermission) {
                        var readTotal = 0
                        while (readTotal < frameShorts.size && isActive) {
                            val n = record.read(frameShorts, readTotal, frameShorts.size - readTotal)
                            if (n <= 0) {
                                delay(10L)
                                break
                            }
                            readTotal += n
                        }
                        if (readTotal <= 0) continue

                        val rms = AndroidMic24kCapture.shortRms(frameShorts, readTotal)
                        if (AndroidMic24kCapture.isPureDigitalSilence(frameShorts, readTotal)) {
                            zeroFrames = (zeroFrames + 1).coerceAtMost(1000)
                        } else {
                            zeroFrames = 0
                        }
                        val hwMuted = zeroFrames >= 15 // >= 0.6s pure zero samples from privacy FPGA gate
                        val muteChanged = hwMuted != _state.value.hardwareMicMuted

                        val pcmBytes = AndroidMic24kCapture.shortsToLittleEndianBytes(frameShorts, readTotal)
                        preRollBuffer.pushPreRoll(pcmBytes)

                        val callActive = inVoiceCall.get()
                        val shouldDetect = !callActive &&
                            _state.value.wakeWordEnabled &&
                            _state.value.isPaired &&
                            !hwMuted

                        if (detectorResetRequested.compareAndSet(true, false)) {
                            detector.reset()
                        }

                        var woke = false
                        if (shouldDetect) {
                            woke = detector.feed24k(frameShorts, readTotal)
                        }

                        tick += 1
                        if (tick % 5 == 0 || woke || muteChanged) {
                            val score = if (shouldDetect) detector.takePeakScore() else 0f
                            _state.update { s ->
                                s.copy(
                                    wakeListeningActive = shouldDetect,
                                    hardwareMicMuted = hwMuted,
                                    micRms = if (callActive) s.micRms else rms,
                                    lastWakeScore = if (score > 0f) score else s.lastWakeScore,
                                )
                            }
                        }

                        if (woke && !inVoiceCall.get()) {
                            preRollBuffer.trigger()
                            detector.reset()
                            startVoiceCall(fromWakeWord = true)
                        }
                    }
                } catch (_: CancellationException) {
                    throw CancellationException()
                } catch (_: Exception) {
                    _state.update { it.copy(wakeListeningActive = false) }
                    delay(3000L)
                } finally {
                    try {
                        record?.stop()
                    } catch (_: Exception) {
                    }
                    try {
                        record?.release()
                    } catch (_: Exception) {
                    }
                    try {
                        detector?.close()
                    } catch (_: Exception) {
                    }
                }
            }
        }
    }

    private fun isNetworkOnline(): Boolean {
        val ctx = appContext ?: return false
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
        val net = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(net) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }
}

class EchoMuseService : Service() {
    companion object {
        const val CHANNEL_ID = "echomuse_resident"
        const val NOTIFICATION_ID = 1001

        fun start(context: Context) {
            val intent = Intent(context, EchoMuseService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        startForeground(NOTIFICATION_ID, buildNotification())
        EchoMuseRuntime.initialize(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        EchoMuseRuntime.initialize(this)
        EchoMuseRuntime.refreshPermissions()
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun createNotificationChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val ch = NotificationChannel(
            CHANNEL_ID,
            "Echo Muse 常駐サービス",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "Hey Muse ウェイクワード待受と Muse 接続を維持します"
            setShowBadge(false)
        }
        nm.createNotificationChannel(ch)
    }

    private fun buildNotification(): Notification {
        val pi = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("Echo Muse")
            .setContentText("Muse スマートディスプレイ待受中")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentIntent(pi)
            .setOngoing(true)
            .build()
    }
}

class AdminCommandReceiver : BroadcastReceiver() {
    companion object {
        const val ACTION_SET_TOKEN = "jp.nuits.echomuse.ACTION_SET_TOKEN"
        const val ACTION_START_PAIRING = "jp.nuits.echomuse.ACTION_START_PAIRING"
        const val ACTION_STOP_PAIRING = "jp.nuits.echomuse.ACTION_STOP_PAIRING"
        const val ACTION_START_CALL = "jp.nuits.echomuse.ACTION_START_CALL"
        const val ACTION_HANGUP = "jp.nuits.echomuse.ACTION_HANGUP"
        const val ACTION_TOGGLE_WAKEWORD = "jp.nuits.echomuse.ACTION_TOGGLE_WAKEWORD"
        const val ACTION_OPEN_SETTINGS = "jp.nuits.echomuse.ACTION_OPEN_SETTINGS"
    }

    override fun onReceive(context: Context, intent: Intent?) {
        val act = intent?.action ?: return
        EchoMuseRuntime.initialize(context)
        when (act) {
            ACTION_SET_TOKEN -> {
                val tok = intent.getStringExtra("token") ?: ""
                val res = EchoMuseRuntime.setSdkToken(tok)
                resultCode = if (res.isSuccess) 0 else 1
                resultData = if (res.isSuccess) {
                    "OK: ${EchoMuseRuntime.state.value.sdkTokenFingerprint}"
                } else {
                    "ERROR: ${res.exceptionOrNull()?.message}"
                }
            }
            ACTION_START_PAIRING -> {
                EchoMuseRuntime.openSetupStep(2)
                EchoMuseRuntime.startBlePairing()
                resultCode = 0
                resultData = "OK: BLE advertising as ${EchoMuseRuntime.state.value.bleName}"
            }
            ACTION_STOP_PAIRING -> {
                EchoMuseRuntime.stopBlePairing()
                resultCode = 0
                resultData = "OK: stopped"
            }
            ACTION_START_CALL -> {
                EchoMuseRuntime.startVoiceCall(fromWakeWord = false)
                resultCode = 0
                resultData = "OK: starting call"
            }
            ACTION_HANGUP -> {
                EchoMuseRuntime.hangupCall()
                resultCode = 0
                resultData = "OK: hangup"
            }
            ACTION_TOGGLE_WAKEWORD -> {
                val next = !EchoMuseRuntime.state.value.wakeWordEnabled
                EchoMuseRuntime.setWakeWordEnabled(next)
                resultCode = 0
                resultData = "OK: wakeWordEnabled=$next"
            }
            "jp.nuits.echomuse.ACTION_PREVIEW_UI" -> {
                val mode = intent.getStringExtra("mode") ?: "reset"
                EchoMuseRuntime.applyUiPreview(mode)
                resultCode = 0
                resultData = "OK: preview=$mode"
            }
        }
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action == Intent.ACTION_BOOT_COMPLETED) {
            EchoMuseService.start(context)
            try {
                context.startActivity(
                    Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            } catch (_: Exception) {
            }
        }
    }
}
