package jp.nuits.echomuse.service

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import android.media.AudioRecord
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.Surface
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import jp.nuits.echomuse.BuildConfig
import jp.nuits.echomuse.audio.AndroidMic24kCapture
import jp.nuits.echomuse.audio.EarconPlayer
import jp.nuits.echomuse.ui.MainActivity
import jp.nuits.muse.audio.AndroidPcm24kTrack
import jp.nuits.muse.audio.AndroidSoundPlayer
import jp.nuits.muse.audio.SoundPlayer
import jp.nuits.muse.audio.soundPlayCommand
import jp.nuits.muse.ble.AndroidBlePairingServer
import jp.nuits.muse.protocol.AuthRejectionGate
import jp.nuits.muse.protocol.AvatarAssets
import jp.nuits.muse.protocol.AvatarSync
import jp.nuits.muse.protocol.CallSilenceTimer
import jp.nuits.muse.protocol.Command
import jp.nuits.muse.protocol.CommandFailure
import jp.nuits.muse.protocol.DeviceDescription
import jp.nuits.muse.protocol.GadgetIdentity
import jp.nuits.muse.protocol.GadgetStateStore
import jp.nuits.muse.protocol.JsonType
import jp.nuits.muse.protocol.LinkOutcome
import jp.nuits.muse.protocol.LinkSession
import jp.nuits.muse.protocol.MuseApi
import jp.nuits.muse.protocol.MuseVmEntry
import jp.nuits.muse.protocol.NoiseHeader
import jp.nuits.muse.protocol.Parameter
import jp.nuits.muse.protocol.RealtimeVoiceCall
import jp.nuits.muse.protocol.SavedPairing
import jp.nuits.muse.protocol.ServerHosts
import jp.nuits.muse.protocol.VoiceCallEvent
import jp.nuits.muse.protocol.VoicePcmSource
import jp.nuits.muse.rtc.RealtimeVideoCall
import jp.nuits.muse.rtc.VideoCallEvent
import jp.nuits.muse.video.AndroidH264SurfaceDecoder
import jp.nuits.muse.wakeword.PreRollFrameBuffer
import jp.nuits.muse.wakeword.WakeSensitivity
import jp.nuits.muse.wakeword.WakeWordDetector
import org.json.JSONObject
import jp.nuits.echomuse.calendar.CalendarEvent
import jp.nuits.echomuse.calendar.CalendarFeed
import jp.nuits.echomuse.calendar.CalendarSettings
import jp.nuits.echomuse.home.AcStateStore
import jp.nuits.echomuse.schedule.MuseReply
import jp.nuits.echomuse.schedule.RoutineExecutor
import jp.nuits.echomuse.schedule.ScheduleBook
import jp.nuits.muse.protocol.chat
import jp.nuits.muse.protocol.streamTts
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull
import jp.nuits.echomuse.home.HomeControl
import jp.nuits.echomuse.home.HomeSettings
import jp.nuits.echomuse.home.SwitchBotClient
import jp.nuits.echomuse.home.SwitchBotCredentials
import java.io.Closeable
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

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
    val pairedOwnerKey: String = "",
    val pairedUsername: String = "",
    val museName: String = "Muse",
    val linkConnected: Boolean = false,
    val suspendedVmId: String? = null,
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
    val hangupSeconds: Int = 0,
    val pinnedNotice: String = "",
    /** Running timers, e.g. "⏱ パスタ 4:32". Empty when none. */
    val timersText: String = "",
    /** Ringing timer or running routine. Non-empty shows a tap-to-stop overlay on standby. */
    val alertText: String = "",
    /** Google Calendar agenda. Null until a calendar is registered. */
    val calendar: CalendarState? = null,
    val nightDimEnabled: Boolean = false,
    val videoCallEnabled: Boolean = false,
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
    internal fun observeVm(owner: String, vmId: String, suspended: Boolean): EchoMuseUiState {
        if (!isPaired || pairedOwnerKey != owner || linkConnected) return this
        // Keep the notice until the control link registers, even if the VM is already starting.
        if (suspendedVmId == vmId) return this
        if (!suspended) return copy(suspendedVmId = null)
        return copy(suspendedVmId = vmId, errorSeverity = ErrorSeverity.NONE, errorMessage = "")
    }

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

/** Upcoming events plus how fresh they are. Old events stay visible while refreshing fails. */
data class CalendarState(
    val events: List<CalendarEvent> = emptyList(),
    val updatedAtMs: Long = 0L,
    val failed: Boolean = false,
)

@SuppressLint("StaticFieldLeak")
object EchoMuseRuntime {
    private const val TAG = "EchoMuse"
    private const val CALENDAR_REFRESH_MS = 15 * 60_000L
    private const val CALENDAR_RETRY_MS = 2 * 60_000L
    private val runtimeExceptionHandler = CoroutineExceptionHandler { _, throwable ->
        Log.e(TAG, "Unhandled background coroutine exception", throwable)
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + runtimeExceptionHandler)
    private val _state = MutableStateFlow(EchoMuseUiState())
    val state: StateFlow<EchoMuseUiState> = _state.asStateFlow()
    internal val commandPermissions = CommandPermissions()

    private var appContext: Context? = null
    private var store: GadgetStateStore? = null
    private var storeDir: File? = null
    private var homeSettings: HomeSettings? = null
    private var scheduleBook: ScheduleBook? = null
    private var scheduleLoopJob: Job? = null
    private var calendarSettings: CalendarSettings? = null
    private var calendarLoopJob: Job? = null
    private val calendarWake = Channel<Unit>(Channel.CONFLATED)
    private val scheduleWake = Channel<Unit>(Channel.CONFLATED)
    private val routineMutex = Mutex()
    @Volatile
    private var alertJob: Job? = null
    private var homeControl: Pair<SwitchBotCredentials, HomeControl>? = null
    /** Test hook: replaces the SwitchBot-backed controller. */
    internal var homeControlOverride: HomeControl? = null
    private val soundPlayerLock = Any()
    private var soundPlayer: SoundPlayer? = null
    internal var soundPlayerFactory: () -> SoundPlayer = ::AndroidSoundPlayer
    private var bleServer: AndroidBlePairingServer? = null
    private var pairingCountdownJob: Job? = null
    private val nextControlSessionSeq = AtomicLong(0L)
    private data class OwnedControlSession(
        val ownerKey: String,
        val session: LinkSession,
        val seq: Long,
    )

    private fun GadgetStateStore.matchesPairing(pairingId: String): Boolean =
        loadPairing()?.pairingId == pairingId

    private fun obtainSoundPlayer(): SoundPlayer = synchronized(soundPlayerLock) {
        val current = soundPlayer
        if (current != null && current.state != SoundPlayer.State.CLOSED) {
            current
        } else {
            soundPlayerFactory().also { soundPlayer = it }
        }
    }

    internal val runtimeSoundPlayer: SoundPlayer = object : SoundPlayer {
        override val state: SoundPlayer.State
            get() = synchronized(soundPlayerLock) {
                soundPlayer?.state?.takeIf { it != SoundPlayer.State.CLOSED } ?: SoundPlayer.State.IDLE
            }

        override suspend fun play(mp3: ByteArray, limitMs: Int): Int =
            obtainSoundPlayer().play(mp3, limitMs)
    }

    internal fun closeSoundPlayer() {
        val current = synchronized(soundPlayerLock) {
            soundPlayer.also { soundPlayer = null }
        }
        try {
            (current as? Closeable)?.close()
        } catch (_: Exception) {
        }
    }

    private var linkLoopJob: Job? = null
    private var linkStopDeferred: CompletableDeferred<Unit>? = null
    private val activeControlLink = AtomicReference<OwnedControlSession?>(null)
    @Volatile
    private var activeLinkOwnerKey: String = ""
    @Volatile
    private var avatarSyncOwnerKey: String = ""
    private var tokenRotateJob: Job? = null
    private var audioLoopJob: Job? = null

    private val callLock = Any()
    private var nextCallGen: Long = 0L
    @Volatile
    private var activeCallGen: Long = 0L
    @Volatile
    private var activeCallOwnerKey: String = ""
    private var activeCallJob: Job? = null
    private var activeCallTrack: AndroidPcm24kTrack? = null

    private data class PendingEndCall(
        val ownerKey: String,
        val callId: String,
        val bodyBytes: ByteArray,
        val createdAtElapsedMs: Long,
        var attempts: Int = 0,
    )
    private val pendingEndCallsLock = Any()
    private val pendingEndCalls = ArrayDeque<PendingEndCall>()
    private val endCallFlushMutex = Mutex()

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

    private const val VM_CACHE_MAX_AGE_MS = 25 * 60_000L
    private const val PREWARM_MAX_AGE_MS = 25 * 60_000L
    private const val POST_HANGUP_GUARD_MS = 1_000L
    private const val WAKE_CHIME_MUTE_MS = 340L
    private const val READY_CHIME_MUTE_MS = 190L
    private const val PENDING_END_CALL_TTL_MS = 10 * 60_000L
    private const val AVATAR_SYNC_INTERVAL_MS = 10_000L
    private const val CALL_AVATAR_SYNC_INTERVAL_MS = 2_000L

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
    private var avatarSyncLoopJob: Job? = null
    private val h264Decoder = AndroidH264SurfaceDecoder(
        onFirstFrameRendered = { w, h ->
            Log.i(TAG, "First live H.264 character frame rendered (${w}x${h})")
            _state.update { s ->
                if (isCallActive && s.callPhase != CallPhase.IDLE) {
                    s.copy(liveVideoActive = true, liveVideoWidth = w, liveVideoHeight = h)
                } else s
            }
        },
        onVideoSizeChanged = { w, h ->
            _state.update { s ->
                if (isCallActive && s.callPhase != CallPhase.IDLE) {
                    s.copy(liveVideoWidth = w, liveVideoHeight = h)
                } else s
            }
        },
    )
    private val preRollBuffer = PreRollFrameBuffer()
    private val detectorResetRequested = AtomicBoolean(false)

    private val isCallActive: Boolean
        get() = activeCallGen != 0L

    private fun isCallGenActive(gen: Long): Boolean =
        gen != 0L && activeCallGen == gen

    private const val DEVICE_GUIDE_MD = """# Amazon Echo Show 5 (2nd Gen)

A bedside and desk smart display running Echo Muse on LineageOS 18.1 with a 960x480 touchscreen, dual-microphone array, speaker, and local Hey Muse wake-word detection.

- Supports hands-free realtime voice conversations and live captions on screen.
- Supports `echomuse.health` to inspect `sdk_version`, uptime, memory, and wake-word status.
- Supports `display.card` to pin or clear a short reminder or status note on the ambient clock screen.
- Supports `sound.play` to play an MP3 file stored on this VM (up to 512 KiB and 30 seconds).
- Use `audio.set_volume` for media volume and `display.set_brightness` for system brightness. Both take an integer percent (0-100).
- Use `media.play`, `media.pause`, `media.next`, `media.previous`, and `media.now_playing` for the active Android media player. Use pause for stop requests. These commands cannot launch a player.
- Controls home appliances through SwitchBot. Call `home.list` first to learn device names, types, supported actions and scenes, then `home.control` with the exact device name. Use `home.scene` for named scenes such as good night routines.
- Air conditioner `set` takes temperature (16-30), mode (auto/cool/dry/fan/heat) and fan (auto/low/medium/high); omitted values keep the last setting. TVs support volume and channel actions, lights support brightness steps.
- Infrared appliances give no feedback: say the command was sent, not that the appliance is confirmed on or off. On ambiguous, ask which device. On not_configured, tell the user SwitchBot is not set up on this device.
- `timer.set` starts a countdown that rings until tapped. `routine.add` saves a daily routine (e.g. read top news at 06:00 via type ask_muse with a prompt; when it runs you get that prompt as a chat and your reply is read aloud). Before routine.add/update/remove, read back name, time, days and action and get a yes. On conflict suggest another time.
- Calendar changes requested on this shared family device: before you add, edit or delete any event through any calendar connector, read back the calendar, title, date, weekday and time (for edits, old and new values; for repeating events, one or all) and ask the speaker to approve. Act only after a clear yes to that exact content. If anything changes, confirm again. No answer or an unclear answer means do nothing. Never change the calendar from an automated routine request.
- On permission_required, explain the requested access and ask the user to allow it and return to Echo Muse. On permission_pending, wait for the user. Do not repeat the command or claim success. The device retries once on return and displays the result locally."""

    fun initialize(context: Context) {
        val ctx = context.applicationContext
        synchronized(this) {
            if (appContext == null) {
                appContext = ctx
                val dir = File(ctx.filesDir, "musegadget")
                storeDir = dir
                store = GadgetStateStore(dir)
                homeSettings = HomeSettings(File(ctx.filesDir, "home"))
                scheduleBook = ScheduleBook(File(ctx.filesDir, "schedule.json"))
                calendarSettings = CalendarSettings(File(ctx.filesDir, "calendar/feeds.json"))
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
        if (surface != null) {
            currentVideoCall?.requestKeyframe()
        }
    }

    fun toggleVideoCallMode() {
        _state.update { it.copy(videoCallEnabled = !it.videoCallEnabled) }
    }

    internal fun attachStoreForTest(
        testStore: GadgetStateStore?,
        testStoreDir: File? = null,
        initialState: EchoMuseUiState? = null,
    ) {
        closeSoundPlayer()
        linkStopDeferred?.complete(Unit)
        linkLoopJob?.cancel()
        linkLoopJob = null
        avatarSyncJob?.cancel()
        avatarSyncJob = null
        clearPrewarmedVoiceLink(clearVmCache = true)
        clearPendingEndCalls()
        activeControlLink.set(null)
        activeLinkOwnerKey = ""
        avatarSyncOwnerKey = ""
        activeCallOwnerKey = ""
        store = testStore
        storeDir = testStoreDir
        if (initialState != null) {
            _state.value = initialState
        }
    }

    fun refreshStateFromDisk() = refreshStateFromDiskInternal(null)

    internal fun refreshStateFromDiskInternal(
        onDuringDiskLoadForTest: (() -> Unit)? = null,
        onBeforeAvatarReconcileForTest: (() -> Unit)? = null,
    ) {
        val st = store ?: return
        val baseDir = storeDir
        val ident = st.loadOrCreateIdentity()
        val token = try { st.loadSdkToken() } catch (_: Exception) { null }
        val initialPairing = st.loadPairing()
        onBeforeAvatarReconcileForTest?.invoke()
        val (reconciledOwner, cachedAvatar) = if (baseDir != null) {
            AvatarSync.reconcileAndLoadCache(baseDir) {
                st.loadPairing()?.pairingId ?: ""
            }
        } else {
            (st.loadPairing()?.pairingId ?: "") to AvatarAssets()
        }
        val pairing = if ((initialPairing?.pairingId ?: "") == reconciledOwner) {
            initialPairing
        } else {
            st.loadPairing()
        }
        val ownerKey = pairing?.pairingId ?: ""
        val effectiveCachedAvatar = if (cachedAvatar.ownerKey == ownerKey) cachedAvatar else AvatarAssets()
        val hasMic = appContext?.let {
            it.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
        } ?: _state.value.hasMicPermission
        val masked = if (!token.isNullOrBlank() && token.length >= 16) {
            "${token.take(9)}••••${token.takeLast(4)}"
        } else {
            ""
        }
        onDuringDiskLoadForTest?.invoke()

        _state.update { prev ->
            if ((st.loadPairing()?.pairingId ?: "") != ownerKey) {
                return@update prev
            }
            val sameOwner = ownerKey.isNotEmpty() && prev.pairedOwnerKey == ownerKey
            val hasLiveSession = ownerKey.isNotEmpty() && hasLiveControlSession(ownerKey)
            val effectiveConnected = sameOwner && hasLiveSession && prev.linkConnected
            val effectiveName = if (sameOwner) prev.museName else "Muse"
            prev.copy(
                initialized = true,
                hasMicPermission = hasMic,
                bleName = ident.bleName,
                nodeId = ident.nodeId,
                hasSdkToken = !token.isNullOrBlank(),
                sdkTokenFingerprint = GadgetStateStore.sdkTokenFingerprint(token),
                sdkTokenMasked = masked,
                isPaired = pairing != null,
                pairedOwnerKey = ownerKey,
                pairedUsername = pairing?.username ?: "",
                museName = effectiveName,
                linkConnected = effectiveConnected,
                suspendedVmId = if (sameOwner) prev.suspendedVmId else null,
                avatarAssets = if (!sameOwner) {
                    effectiveCachedAvatar
                } else if (prev.avatarAssets.ownerKey == ownerKey && prev.avatarAssets.hasAnyMedia) {
                    prev.avatarAssets
                } else if (effectiveCachedAvatar.hasAnyMedia) {
                    effectiveCachedAvatar
                } else {
                    prev.avatarAssets
                },
                pinnedNotice = if (sameOwner) prev.pinnedNotice else "",
                transcriptText = if (sameOwner) prev.transcriptText else "",
                linkStatusText = if (pairing == null) {
                    "未ペアリング"
                } else if (effectiveConnected) {
                    "$effectiveName 接続済み"
                } else {
                    "$effectiveName 接続待機中"
                },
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

    fun setWakeSensitivity(next: WakeSensitivity) {
        if (_state.value.wakeSensitivity == next) return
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
            onProvisionCommitted = {
                handleProvisionCommitted()
            },
            onPairedSuccess = { saved ->
                handlePairingCompleted(expectedOwnerKey = saved.pairingId)
            },
            onClosed = ::handleBleServerClosed,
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

    internal fun handleBleServerClosed(reason: String) {
        pairingCountdownJob?.cancel()
        _state.update {
            it.copy(
                pairingWindowOpen = false,
                pairingRemainingSec = 0,
                pairingStatusText = if (reason.isNotEmpty()) reason else it.pairingStatusText,
            )
        }
    }

    fun stopBlePairing() {
        pairingCountdownJob?.cancel()
        bleServer?.stop()
        bleServer = null
        _state.update { it.copy(pairingWindowOpen = false, pairingRemainingSec = 0) }
    }

    private fun prunePendingEndCallsLocked(now: Long = SystemClock.elapsedRealtime()): String {
        val st = store
        if (st != null) {
            val liveOwner = st.loadPairing()?.pairingId ?: ""
            if (liveOwner.isEmpty()) {
                pendingEndCalls.clear()
            } else {
                pendingEndCalls.removeIf {
                    now - it.createdAtElapsedMs > PENDING_END_CALL_TTL_MS || it.ownerKey != liveOwner
                }
            }
            return liveOwner
        }
        pendingEndCalls.removeIf { now - it.createdAtElapsedMs > PENDING_END_CALL_TTL_MS }
        return ""
    }

    internal fun pendingEndCallCountForTest(ownerKey: String? = null): Int =
        synchronized(pendingEndCallsLock) {
            if (ownerKey == null) pendingEndCalls.size
            else pendingEndCalls.count { it.ownerKey == ownerKey }
        }

    private fun evictStaleOwnerResources(newOwnerKey: String) {
        if (newOwnerKey.isEmpty() || (activeLinkOwnerKey.isNotEmpty() && activeLinkOwnerKey != newOwnerKey)) {
            closeSoundPlayer()
        }
        if (newOwnerKey.isEmpty() || (avatarSyncOwnerKey.isNotEmpty() && avatarSyncOwnerKey != newOwnerKey)) {
            avatarSyncJob?.cancel()
            avatarSyncJob = null
            avatarSyncOwnerKey = ""
        }
        if (isCallActive && activeCallOwnerKey != newOwnerKey) {
            hangupCall("owner_switched")
        }
        synchronized(pendingEndCallsLock) {
            if (store != null) {
                prunePendingEndCallsLocked()
            } else if (newOwnerKey.isEmpty()) {
                pendingEndCalls.clear()
            } else {
                pendingEndCalls.removeIf { it.ownerKey != newOwnerKey }
            }
        }
        val liveOwner = store?.loadPairing()?.pairingId ?: newOwnerKey
        val cachedOwner = cachedVmTarget?.ownerKey
        val prewarmOwner = synchronized(prewarmLock) { prewarmedVoiceLink?.target?.ownerKey }
        if (liveOwner.isEmpty() ||
            (cachedOwner != null && cachedOwner != liveOwner) ||
            (prewarmOwner != null && prewarmOwner != liveOwner)
        ) {
            clearPrewarmedVoiceLink(clearVmCache = true)
        }
    }

    private fun hasLiveControlSession(ownerKey: String? = null): Boolean {
        val cur = activeControlLink.get() ?: return false
        if (!cur.session.isReadyAndOpen) {
            activeControlLink.compareAndSet(cur, null)
            return false
        }
        return ownerKey == null || cur.ownerKey == ownerKey
    }

    internal fun handleProvisionCommitted() {
        val ownerKey = store?.loadPairing()?.pairingId ?: return
        evictStaleOwnerResources(ownerKey)
        activeControlLink.updateAndGet { cur ->
            val liveOwner = store?.loadPairing()?.pairingId ?: ""
            if (liveOwner.isNotEmpty() && cur?.ownerKey == liveOwner && cur.session.isReadyAndOpen) cur else null
        }
        refreshStateFromDisk()
        if (store?.matchesPairing(ownerKey) != true) return
        val alreadyConnected = hasLiveControlSession(ownerKey)
        if (!alreadyConnected && (activeLinkOwnerKey != ownerKey || linkLoopJob?.isActive != true)) {
            restartLinkLoop(forOwnerKey = ownerKey, clearVmCache = cachedVmTarget?.ownerKey != ownerKey)
        }
    }

    internal fun handlePairingCompleted(
        expectedOwnerKey: String? = null,
        onDuringDiskLoadForTest: (() -> Unit)? = null,
    ) {
        val st = store
        val current = st?.loadPairing() ?: return
        val ownerKey = current.pairingId
        if (ownerKey.isEmpty() || (expectedOwnerKey != null && expectedOwnerKey != ownerKey)) return
        evictStaleOwnerResources(ownerKey)
        activeControlLink.updateAndGet { cur ->
            val liveOwner = st.loadPairing()?.pairingId ?: ""
            if (liveOwner.isNotEmpty() && cur?.ownerKey == liveOwner && cur.session.isReadyAndOpen) cur else null
        }
        refreshStateFromDiskInternal(onDuringDiskLoadForTest)
        if (!st.matchesPairing(ownerKey)) return
        _state.update { prev ->
            if (!prev.isPaired || prev.pairedOwnerKey != ownerKey || !st.matchesPairing(ownerKey)) {
                prev
            } else {
                prev.copy(
                    pairingWindowOpen = false,
                    pairingRemainingSec = 0,
                    setupOverrideStep = 3,
                    errorSeverity = ErrorSeverity.NONE,
                    errorMessage = "",
                )
            }
        }
        if (!st.matchesPairing(ownerKey)) return
        val alreadyConnected = hasLiveControlSession(ownerKey)
        if (!alreadyConnected && (activeLinkOwnerKey != ownerKey || linkLoopJob?.isActive != true)) {
            restartLinkLoop(forOwnerKey = ownerKey, clearVmCache = cachedVmTarget?.ownerKey != ownerKey)
        }
    }

    fun unpairDevice() {
        hangupCall("unpair")
        stopBlePairing()
        closeSoundPlayer()
        activeControlLink.set(null)
        activeLinkOwnerKey = ""
        linkStopDeferred?.complete(Unit)
        linkLoopJob?.cancel()
        linkLoopJob = null
        avatarSyncJob?.cancel()
        avatarSyncJob = null
        avatarSyncOwnerKey = ""
        val st = store
        st?.unpair()
        val baseDir = storeDir ?: appContext?.let { File(it.filesDir, "musegadget") }
        if (st != null) {
            synchronized(pendingEndCallsLock) { prunePendingEndCallsLocked() }
            if (baseDir != null) {
                AvatarSync.reconcileAndLoadCache(baseDir) { st.loadPairing()?.pairingId ?: "" }
            }
        } else {
            clearPendingEndCalls()
            if (baseDir != null) AvatarSync.clearCache(baseDir)
        }
        clearPrewarmedVoiceLink(clearVmCache = true)
        refreshStateFromDisk()
        _state.update { prev ->
            if (st != null && st.loadPairing() != null) prev
            else prev.copy(
                isPaired = false,
                pairedOwnerKey = "",
                pairedUsername = "",
                linkConnected = false,
                suspendedVmId = null,
                linkStatusText = "未ペアリング",
                museName = "Muse",
                avatarAssets = AvatarAssets(),
                pinnedNotice = "",
                transcriptText = "",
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
            "standby" -> {
                hangupCall("ui_preview")
                _state.update {
                    it.copy(
                        hasSdkToken = true,
                        isPaired = true,
                        linkConnected = true,
                        linkStatusText = "Muse 接続済み",
                        wakeWordEnabled = true,
                        callPhase = CallPhase.IDLE,
                        hangupSeconds = 0,
                        setupOverrideStep = null,
                        errorSeverity = ErrorSeverity.NONE,
                    )
                }
            }
            "calendar" -> {
                val hour = 3_600_000L
                val now = System.currentTimeMillis() / hour * hour
                fun sample(title: String, inHours: Long, place: String = "") =
                    CalendarEvent(title, now + inHours * hour, now + (inHours + 1) * hour, false, place)
                val events = listOf(
                    sample("歯医者", 2, "駅前クリニック"),
                    sample("夕食の買い物", 4),
                    sample("とても長い名前の予定が一行に収まるかの確認", 21),
                    sample("家族で映画", 24),
                    sample("大掃除", 45),
                    sample("美容院", 70),
                    sample("忘年会", 76),
                )
                _state.update { it.copy(calendar = CalendarState(events, System.currentTimeMillis())) }
            }
            "suspended" -> _state.update { it.copy(suspendedVmId = "preview") }
            "error" -> _state.update {
                it.copy(
                    errorSeverity = ErrorSeverity.NETWORK_WARNING,
                    errorMessage = "Muse VMへの接続がタイムアウトしました。しばらくして再試行してください。",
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
                hangupCall("ui_preview")
                _state.update {
                    it.copy(
                        callPhase = CallPhase.IDLE,
                        hangupSeconds = 0,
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

    fun startVoiceCall() {
        if (_state.value.alertText.isNotEmpty()) {
            // Tapping or "Hey Muse" while an alarm rings or a routine speaks first silences it.
            stopAlert()
            return
        }
        if (_state.value.suspendedVmId != null) return
        val nowElapsed = SystemClock.elapsedRealtime()
        if (nowElapsed < _state.value.postHangupGuardUntilElapsedMs) {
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

        val callGen: Long
        synchronized(callLock) {
            if (activeCallGen != 0L) {
                return
            }
            if (SystemClock.elapsedRealtime() < _state.value.postHangupGuardUntilElapsedMs) {
                return
            }
            callGen = ++nextCallGen
            activeCallGen = callGen
            activeCallOwnerKey = pairing.pairingId
        }

        closeSoundPlayer()

        // Discard pre-wake audio so the spoken "Hey Muse" wake phrase (and local wake chime)
        // is never transmitted to Muse as a user chat utterance.
        preRollBuffer.startCapture(
            includePreRoll = false,
            muteUntilElapsedMs = SystemClock.elapsedRealtime() + WAKE_CHIME_MUTE_MS,
        )
        detectorResetRequested.set(true)
        wakeDisplayAndBringToFront()
        EarconPlayer.playWakeChime()

        _state.update { s ->
            if (isCallGenActive(callGen)) {
                s.copy(
                    callPhase = CallPhase.CONNECTING,
                    hangupSeconds = 0,
                    transcriptText = "",
                    liveVideoActive = false,
                    videoTransport = "",
                    errorSeverity = ErrorSeverity.NONE,
                    errorMessage = "",
                )
            } else s
        }

        val launchedJob = scope.launch {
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
                val ownerKey = pairing.pairingId
                val apiRoot = ServerHosts.apiRoot(pairing.apiUrlV2)
                flushPendingEndCalls(ownerKey)

                suspend fun openFreshVoiceSession(allowCache: Boolean): Pair<LinkSession, CompletableDeferred<Unit>>? {
                    if (!isCallGenActive(callGen)) return null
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
                        if (!isCallGenActive(callGen)) return null
                        if (status == 401) {
                            val (updated, _) = rotateDeviceTokenWithStatus(pairing)
                            if (!isCallGenActive(callGen) || !st.matchesPairing(ownerKey)) return null
                            if (!updated) {
                                _state.update { s ->
                                    if (isCallGenActive(callGen)) s.copy(
                                        errorSeverity = ErrorSeverity.NETWORK_WARNING,
                                        errorMessage = "トークンを更新できませんでした。しばらくして再試行してください。",
                                    ) else s
                                }
                                return null
                            }
                            val refreshed = st.loadPairing()?.takeIf { it.pairingId == ownerKey } ?: return null
                            val retry = MuseApi.fetchVmsWithStatus(refreshed.accessToken, apiRoot)
                            vms = retry.first
                            status = retry.second
                        }
                        if (!isCallGenActive(callGen)) return null
                        if (vms.isEmpty()) {
                            _state.update { s ->
                                if (isCallGenActive(callGen)) {
                                    s.copy(
                                        errorSeverity = ErrorSeverity.NETWORK_WARNING,
                                        errorMessage = if (isNetworkOnline()) "Muse VM一覧を取得できませんでした (HTTP ${status ?: "接続失敗"})" else "Wi-Fiが切断されています",
                                    )
                                } else s
                            }
                            return null
                        }
                        val targetVm: MuseVmEntry = MuseApi.selectVm(vms, pairing.preferredVmId) ?: vms.first()
                        targetVmId = MuseApi.vmSessionId(targetVm)
                        targetToken = targetVm.vmAuthToken
                        if (targetVmId.isEmpty()) {
                            _state.update { s ->
                                if (isCallGenActive(callGen)) {
                                    s.copy(
                                        errorSeverity = ErrorSeverity.NETWORK_WARNING,
                                        errorMessage = "接続先Muse VM IDが解決できませんでした",
                                    )
                                } else s
                            }
                            return null
                        }
                        cacheVmTarget(ownerKey, targetVmId, targetToken, targetNoiseHost, apiRoot)
                    }

                    val dummyDesc = buildDeviceDescription(pairing.nodeId)
                    for (attempt in 1..2) {
                        if (!isCallGenActive(callGen)) return null
                        val stopDef = CompletableDeferred<Unit>()
                        val candidate = LinkSession(
                            noiseHost = targetNoiseHost,
                            vmId = targetVmId,
                            vmAuthToken = targetToken,
                            device = dummyDesc,
                            registerDevice = false,
                            appId = "hatch-web",
                            ownerGuard = { st.matchesPairing(ownerKey) },
                        )
                        val sessJob = launch {
                            val outcome = candidate.run(stopDef)
                            if (outcome == LinkOutcome.UNREACHABLE && attempt == 1 && isCallGenActive(callGen)) {
                                _state.update { s ->
                                    if (isCallGenActive(callGen) && s.callPhase != CallPhase.IDLE) {
                                        s.copy(callPhase = CallPhase.WAKING_VM)
                                    } else s
                                }
                                st.wake(pairing, targetVmId)
                            }
                        }
                        try {
                            candidate.waitTransportReady(20_000L)
                            if (!isCallGenActive(callGen)) {
                                stopDef.complete(Unit)
                                sessJob.cancel()
                                return null
                            }
                            return candidate to stopDef
                        } catch (e: CancellationException) {
                            stopDef.complete(Unit)
                            sessJob.cancel()
                            throw e
                        } catch (_: Exception) {
                            stopDef.complete(Unit)
                            sessJob.join()
                            if (!isCallGenActive(callGen)) return null
                            if (attempt == 1) {
                                _state.update { s ->
                                    if (isCallGenActive(callGen) && s.callPhase != CallPhase.IDLE) {
                                        s.copy(callPhase = CallPhase.WAKING_VM)
                                    } else s
                                }
                                delay(4000L)
                                if (!isCallGenActive(callGen)) return null
                                val latestAccess = st.loadPairing()?.takeIf { it.pairingId == ownerKey }?.accessToken ?: return null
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
                    _state.update { s ->
                        if (isCallGenActive(callGen)) {
                            s.copy(
                                errorSeverity = ErrorSeverity.NETWORK_WARNING,
                                errorMessage = "Muse VMへの接続がタイムアウトしました。しばらくして再試行してください。",
                            )
                        } else s
                    }
                    return null
                }

                if (!isCallGenActive(callGen)) return@launch
                val createdTrack = AndroidPcm24kTrack()
                synchronized(callLock) {
                    if (!isCallGenActive(callGen)) {
                        createdTrack.close()
                        return@launch
                    }
                    track = createdTrack
                    activeCallTrack = createdTrack
                }

                val pcmSource = object : VoicePcmSource {
                    override suspend fun nextFrame(): ByteArray? {
                        while (isCallGenActive(callGen)) {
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

                val silenceTimer = CallSilenceTimer { seconds ->
                    if (isCallGenActive(callGen)) {
                        _state.update { if (isCallGenActive(callGen)) it.copy(hangupSeconds = seconds) else it }
                        Log.i(TAG, "Silence countdown: $seconds")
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
                        silenceTimer = silenceTimer,
                        overallTimeoutSec = 300.0,
                        onRemoteCleanupFailed = { failedCallId, bodyBytes ->
                            enqueuePendingEndCall(ownerKey, failedCallId, bodyBytes)
                        },
                        onEvent = { ev ->
                            if (!isCallGenActive(callGen)) return@RealtimeVoiceCall
                            when (ev) {
                                is VoiceCallEvent.Ready -> {
                                    readyReceived = true
                                    val elapsed = SystemClock.elapsedRealtime() - callStartMs
                                    Log.i(TAG, "VoiceCall READY in ${elapsed}ms (prewarmed=$usedPrewarmed)")
                                    preRollBuffer.muteUntil(SystemClock.elapsedRealtime() + READY_CHIME_MUTE_MS)
                                    EarconPlayer.playReadyChime()
                                    _state.update { s ->
                                        if (isCallGenActive(callGen) && s.callPhase != CallPhase.IDLE) {
                                            s.copy(callPhase = CallPhase.LISTENING)
                                        } else s
                                    }
                                }
                                is VoiceCallEvent.WorkingChanged -> {
                                    _state.update { s ->
                                        if (!isCallGenActive(callGen) || s.callPhase == CallPhase.IDLE) s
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
                                    silenceTimer.reply(transcriptBuilder.takeLast(32).toString())
                                    val textNow = transcriptBuilder.toString().takeLast(2400)
                                    _state.update { s ->
                                        if (isCallGenActive(callGen) && s.callPhase != CallPhase.IDLE) {
                                            s.copy(callPhase = CallPhase.SPEAKING, transcriptText = textNow)
                                        } else s
                                    }
                                }
                                is VoiceCallEvent.TranscriptDone -> {
                                    val cleaned = sanitizeDisplayText(ev.text)
                                    if (cleaned.isNotEmpty()) {
                                        silenceTimer.reply(cleaned)
                                        if (transcriptBuilder.isEmpty()) {
                                            transcriptBuilder.append(cleaned)
                                        }
                                        _state.update { s ->
                                            if (isCallGenActive(callGen) && s.callPhase != CallPhase.IDLE) {
                                                s.copy(transcriptText = transcriptBuilder.toString().takeLast(2400))
                                            } else s
                                        }
                                    }
                                }
                                is VoiceCallEvent.AudioLevel -> {
                                    _state.update { s ->
                                        if (!isCallGenActive(callGen) || s.callPhase == CallPhase.IDLE) s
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
                                        if (isCallGenActive(callGen) && s.callPhase != CallPhase.IDLE) {
                                            s.copy(callPhase = CallPhase.LISTENING)
                                        } else s
                                    }
                                }
                                is VoiceCallEvent.InputSuppressed -> Unit
                            }
                        },
                    )

                val useVideoCall = _state.value.videoCallEnabled
                h264Decoder.resetSession()

                suspend fun runOnSession(session: LinkSession, usedPrewarmed: Boolean) {
                    if (!isCallGenActive(callGen)) return
                    if (useVideoCall) {
                        val vcall = RealtimeVideoCall(
                            session = session,
                            deviceId = pairing.nodeId,
                            videoSink = h264Decoder,
                            halfDuplex = true,
                            silenceTimer = silenceTimer,
                            overallTimeoutSec = 300.0,
                            onRemoteCleanupFailed = { failedCallId, bodyBytes ->
                                enqueuePendingEndCall(ownerKey, failedCallId, bodyBytes)
                            },
                            onEvent = { ev ->
                                if (!isCallGenActive(callGen)) return@RealtimeVideoCall
                                when (ev) {
                                    is VideoCallEvent.Connected -> {
                                        readyReceived = true
                                        val elapsed = SystemClock.elapsedRealtime() - callStartMs
                                        Log.i(TAG, "VideoCall READY in ${elapsed}ms via ${ev.transport} (prewarmed=$usedPrewarmed)")
                                        preRollBuffer.muteUntil(SystemClock.elapsedRealtime() + READY_CHIME_MUTE_MS)
                                        EarconPlayer.playReadyChime()
                                        _state.update { s ->
                                            if (isCallGenActive(callGen) && s.callPhase != CallPhase.IDLE) {
                                                s.copy(callPhase = CallPhase.LISTENING, videoTransport = ev.transport)
                                            } else s
                                        }
                                    }
                                    is VideoCallEvent.VideoFrame -> {
                                        _state.update { s ->
                                            if (isCallGenActive(callGen) &&
                                                s.callPhase != CallPhase.IDLE &&
                                                (s.liveVideoWidth != ev.width || s.liveVideoHeight != ev.height)
                                            ) {
                                                s.copy(liveVideoWidth = ev.width, liveVideoHeight = ev.height)
                                            } else s
                                        }
                                    }
                                    is VideoCallEvent.AudioLevel -> {
                                        _state.update { s ->
                                            if (!isCallGenActive(callGen) || s.callPhase == CallPhase.IDLE) s
                                            else {
                                                val nextPhase = if (ev.speaking) CallPhase.SPEAKING else CallPhase.LISTENING
                                                s.copy(micRms = ev.micRms, callPhase = nextPhase)
                                            }
                                        }
                                    }
                                }
                            },
                        )
                        synchronized(callLock) {
                            if (!isCallGenActive(callGen)) return
                            currentVideoCall = vcall
                        }
                        val reason = vcall.run(pcmSource, track!!)
                        Log.i(TAG, "Call finished: $reason")
                    } else {
                        val vcall = buildCall(session, usedPrewarmed)
                        synchronized(callLock) {
                            if (!isCallGenActive(callGen)) return
                            currentVoiceCall = vcall
                        }
                        val reason = vcall.run(pcmSource, track!!)
                        Log.i(TAG, "Call finished: $reason")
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
                        if (readyReceived || !isCallGenActive(callGen)) throw e
                        Log.w(TAG, "Prewarmed session failed before Ready (${e.message}); retrying with fresh session")
                        synchronized(callLock) {
                            if (isCallGenActive(callGen)) {
                                currentVoiceCall = null
                                currentVideoCall = null
                            }
                        }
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
                if (isCallGenActive(callGen)) {
                    _state.update {
                        it.copy(
                            errorSeverity = ErrorSeverity.NETWORK_WARNING,
                            errorMessage = "通話エラー: ${e.message ?: "切断されました"}",
                        )
                    }
                }
            } finally {
                var endedAsActiveCall = false
                synchronized(callLock) {
                    if (activeCallGen == callGen) {
                        endedAsActiveCall = true
                        activeCallGen = 0L
                        activeCallOwnerKey = ""
                        activeCallJob = null
                        currentVoiceCall = null
                        currentVideoCall = null
                        activeCallTrack = null
                    }
                }
                voiceLinkStop?.complete(Unit)
                try {
                    track?.close()
                } catch (_: Exception) {
                }
                if (endedAsActiveCall) {
                    h264Decoder.resetSession()
                    preRollBuffer.reset()
                    detectorResetRequested.set(true)
                    EarconPlayer.playEndChime()
                    _state.update {
                        it.copy(
                            callPhase = CallPhase.IDLE,
                            hangupSeconds = 0,
                            micRms = 0,
                            liveVideoActive = false,
                            videoTransport = "",
                            postHangupGuardUntilElapsedMs = SystemClock.elapsedRealtime() + POST_HANGUP_GUARD_MS,
                        )
                    }
                    if (_state.value.isPaired && _state.value.linkConnected) {
                        ensurePrewarmedVoiceLink(delayMs = 500L)
                        triggerAvatarSync(delayMs = 1_500L)
                    }
                }
                try {
                    if (screenWl?.isHeld == true) screenWl.release()
                } catch (_: Exception) {
                }
                try {
                    if (wl?.isHeld == true) wl.release()
                } catch (_: Exception) {
                }
            }
        }
        synchronized(callLock) {
            if (activeCallGen == callGen) {
                activeCallJob = launchedJob
            } else {
                launchedJob.cancel()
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
        val voice = currentVoiceCall
        val video = currentVideoCall
        if (voice == null && video == null) return
        scope.launch {
            try {
                voice?.bargeIn()
                video?.bargeIn()
            } catch (_: Exception) {
            }
        }
    }

    fun hangupCall(reason: String = "user_hangup") {
        var jobToCancel: Job? = null
        var voiceToStop: RealtimeVoiceCall? = null
        var videoToStop: RealtimeVideoCall? = null
        var trackToRelease: AndroidPcm24kTrack? = null
        var wasActive = false
        val guardUntil = SystemClock.elapsedRealtime() + POST_HANGUP_GUARD_MS

        synchronized(callLock) {
            if (activeCallGen != 0L || _state.value.callPhase != CallPhase.IDLE) {
                wasActive = true
                activeCallGen = 0L
                activeCallOwnerKey = ""
                jobToCancel = activeCallJob
                activeCallJob = null
                voiceToStop = currentVoiceCall
                currentVoiceCall = null
                videoToStop = currentVideoCall
                currentVideoCall = null
                trackToRelease = activeCallTrack
                activeCallTrack = null
            }
        }

        preRollBuffer.reset()
        detectorResetRequested.set(true)
        h264Decoder.resetSession()

        _state.update {
            it.copy(
                callPhase = CallPhase.IDLE,
                hangupSeconds = 0,
                micRms = 0,
                liveVideoActive = false,
                videoTransport = "",
                postHangupGuardUntilElapsedMs = guardUntil,
            )
        }

        if (wasActive) {
            EarconPlayer.playEndChime()
        }

        val tr = trackToRelease
        if (tr != null) {
            scope.launch {
                try {
                    tr.close()
                } catch (_: Exception) {
                }
            }
        }
        voiceToStop?.requestHangup(reason)
        videoToStop?.requestHangup(reason)
        jobToCancel?.cancel()

        if (wasActive && _state.value.isPaired && _state.value.linkConnected) {
            ensurePrewarmedVoiceLink(delayMs = 700L)
            triggerAvatarSync(delayMs = 1_500L)
        }
    }

    private fun clearPendingEndCalls() {
        synchronized(pendingEndCallsLock) {
            pendingEndCalls.clear()
        }
    }

    internal fun enqueuePendingEndCall(
        ownerKey: String,
        callId: String,
        bodyBytes: ByteArray,
        autoFlush: Boolean = true,
    ) {
        if (ownerKey.isEmpty()) return
        val st = store
        if (st != null && !st.matchesPairing(ownerKey)) return
        val now = SystemClock.elapsedRealtime()
        val queued = synchronized(pendingEndCallsLock) {
            if (st != null && !st.matchesPairing(ownerKey)) {
                pendingEndCalls.removeIf { it.ownerKey != (st.loadPairing()?.pairingId ?: "") }
                false
            } else {
                pendingEndCalls.removeIf {
                    now - it.createdAtElapsedMs > PENDING_END_CALL_TTL_MS ||
                        it.ownerKey != ownerKey ||
                        it.callId == callId
                }
                while (pendingEndCalls.size >= 4) {
                    pendingEndCalls.removeFirst()
                }
                pendingEndCalls.addLast(
                    PendingEndCall(
                        ownerKey = ownerKey,
                        callId = callId,
                        bodyBytes = bodyBytes,
                        createdAtElapsedMs = now,
                    )
                )
                true
            }
        }
        if (!queued) return
        Log.w(TAG, "Queued fallback /voice/end-call cleanup for call_id=$callId")
        if (autoFlush) {
            scope.launch {
                flushPendingEndCalls(ownerKey)
            }
        }
    }

    internal suspend fun flushPendingEndCalls(
        ownerKey: String,
        onBeforeSnapshotLockForTest: (() -> Unit)? = null,
        requestTimeoutMs: Long = 5_000L,
    ) = endCallFlushMutex.withLock {
        if (ownerKey.isEmpty()) return@withLock
        val st = store
        if (st != null && !st.matchesPairing(ownerKey)) {
            synchronized(pendingEndCallsLock) { prunePendingEndCallsLocked() }
            return@withLock
        }
        val link = activeControlLink.get() ?: return@withLock
        if (link.ownerKey != ownerKey) return@withLock
        val ctrlSession = link.session
        if (!ctrlSession.isReadyAndOpen) return@withLock
        onBeforeSnapshotLockForTest?.invoke()
        val now = SystemClock.elapsedRealtime()
        val snapshot = synchronized(pendingEndCallsLock) {
            val liveOwner = prunePendingEndCallsLocked(now)
            if (st != null && liveOwner != ownerKey) {
                emptyList()
            } else {
                pendingEndCalls.filter { it.ownerKey == ownerKey }
            }
        }
        for (item in snapshot) {
            if (item.ownerKey != link.ownerKey) continue
            if (st != null && !st.matchesPairing(ownerKey)) break
            if (activeControlLink.get() !== link || !ctrlSession.isReadyAndOpen) break
            var done = false
            try {
                val (status, resp) = ctrlSession.request(
                    method = "POST",
                    path = "/voice/end-call",
                    body = item.bodyBytes,
                    headers = listOf(NoiseHeader("Content-Type", "application/json")),
                    timeoutMs = requestTimeoutMs,
                )
                if (status in 200..299) {
                    val json = runCatching { JSONObject(String(resp, Charsets.UTF_8)) }.getOrNull()
                    val res = json?.optJSONObject("result")
                    if (json?.optBoolean("ok", false) == true && res?.optBoolean("ok", false) == true) {
                        done = true
                        Log.i(TAG, "Fallback /voice/end-call acknowledged for call_id=${item.callId}")
                    }
                } else if (status in 400..499) {
                    done = true
                }
            } catch (_: TimeoutCancellationException) {
                currentCoroutineContext().ensureActive()
                Log.w(TAG, "Fallback /voice/end-call timed out for call_id=${item.callId}")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Fallback /voice/end-call retry failed for call_id=${item.callId}: ${e.message}")
            }
            synchronized(pendingEndCallsLock) {
                prunePendingEndCallsLocked()
                val match = pendingEndCalls.firstOrNull { it.callId == item.callId && it.ownerKey == ownerKey }
                if (match != null) {
                    if (done || match.attempts + 1 >= 3) {
                        pendingEndCalls.remove(match)
                    } else {
                        match.attempts += 1
                    }
                }
            }
        }
    }

    private fun sanitizeDisplayText(raw: String): String =
        buildString(raw.length) {
            for (ch in raw) {
                if (ch == '\n' || ch == '\t' || ch.code >= 0x20) append(ch)
            }
        }

    private fun ensureBackgroundLoops() {
        ensureScheduleLoop()
        ensureCalendarLoop()
        ensureLinkLoop()
        ensureTokenRotationLoop()
        ensureAvatarSyncLoop()
        if (_state.value.hasMicPermission) {
            ensureAudioLoop()
        }
    }

    private fun ensureAvatarSyncLoop() {
        if (avatarSyncLoopJob?.isActive == true) return
        avatarSyncLoopJob = scope.launch {
            // Interrupt the standby delay on call entry, not on every mic level or phase change.
            state.map { it.callPhase != CallPhase.IDLE }.distinctUntilChanged().collectLatest { inCall ->
                val interval = if (inCall) CALL_AVATAR_SYNC_INTERVAL_MS else AVATAR_SYNC_INTERVAL_MS
                while (isActive) {
                    delay(interval)
                    val current = state.value
                    if (current.isPaired && current.linkConnected) triggerAvatarSync()
                }
            }
        }
    }

    @Synchronized
    private fun triggerAvatarSync(delayMs: Long = 0L) {
        val st = store ?: return
        val baseDir = storeDir ?: return
        if (appContext == null) return
        if (avatarSyncJob?.isActive == true) return
        avatarSyncJob = scope.launch {
            if (delayMs > 0L) delay(delayMs)
            val pairing = st.loadPairing() ?: return@launch
            val link = activeControlLink.get() ?: return@launch
            val ownerKey = pairing.pairingId
            val session = link.session
            if (link.ownerKey != ownerKey || !session.isReadyAndOpen) return@launch
            avatarSyncOwnerKey = ownerKey
            val synced = AvatarSync.sync(session, baseDir, ownerKey) { updated ->
                if (st.matchesPairing(ownerKey)) {
                    _state.update { s ->
                        if (s.pairedOwnerKey == ownerKey || s.pairedOwnerKey.isEmpty()) s.copy(avatarAssets = updated) else s
                    }
                }
            }
            if (st.matchesPairing(ownerKey) && _state.value.avatarAssets != synced) {
                _state.update { s ->
                    if (s.pairedOwnerKey == ownerKey || s.pairedOwnerKey.isEmpty()) s.copy(avatarAssets = synced) else s
                }
            }
        }
    }

    private fun restartLinkLoop(forOwnerKey: String = store?.loadPairing()?.pairingId ?: "", clearVmCache: Boolean = false) {
        clearPrewarmedVoiceLink(clearVmCache = clearVmCache)
        val oldStop = linkStopDeferred
        linkStopDeferred = null
        oldStop?.complete(Unit)
        linkLoopJob?.cancel()
        linkLoopJob = null
        activeControlLink.set(null)
        _state.update { s ->
            if (s.isPaired && s.linkConnected) {
                s.copy(
                    linkConnected = false,
                    linkStatusText = "${s.museName} 再接続中...",
                )
            } else {
                s
            }
        }
        activeLinkOwnerKey = forOwnerKey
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
        if (isCallActive || !isNetworkOnline()) return
        if (target.ownerKey != pairing.pairingId) return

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
                if (isCallActive || !isNetworkOnline()) return@launch
                val curTarget = cachedVmTarget ?: return@launch
                val curPairing = st.loadPairing() ?: return@launch
                val ownerKey = curPairing.pairingId
                if (curTarget.ownerKey != ownerKey) return@launch

                val stopDef = CompletableDeferred<Unit>()
                val candidate = LinkSession(
                    noiseHost = curTarget.noiseHost,
                    vmId = curTarget.vmId,
                    vmAuthToken = curTarget.vmAuthToken,
                    device = buildDeviceDescription(curPairing.nodeId),
                    registerDevice = false,
                    appId = "hatch-web",
                    ownerGuard = { st.matchesPairing(ownerKey) },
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
                                !isCallActive &&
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
                } catch (e: CancellationException) {
                    synchronized(prewarmLock) {
                        if (prewarmedVoiceLink === holder) {
                            prewarmedVoiceLink = null
                        }
                    }
                    stopDef.complete(Unit)
                    runJob.cancel()
                    throw e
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

    internal fun handleControlRegistered(
        ownerKey: String,
        pairingUsername: String,
        vmId: String,
        vmAuthToken: String,
        noiseHost: String,
        apiRoot: String,
        session: LinkSession,
        resolvedMuseName: String?,
        sessionSeq: Long = nextControlSessionSeq.incrementAndGet(),
    ) {
        val st = store
        if (ownerKey.isEmpty() || !session.isReadyAndOpen) return
        if (st != null && !st.matchesPairing(ownerKey)) return
        val link = activeControlLink.updateAndGet { cur ->
            when {
                cur == null -> OwnedControlSession(ownerKey, session, sessionSeq)
                cur.ownerKey == ownerKey && cur.session === session -> cur
                cur.ownerKey == ownerKey && cur.session.isReadyAndOpen && cur.seq > sessionSeq -> cur
                else -> OwnedControlSession(ownerKey, session, sessionSeq)
            }
        }
        if (link == null || link.session !== session || !session.isReadyAndOpen) {
            if (link?.session === session && !session.isReadyAndOpen) {
                activeControlLink.compareAndSet(link, null)
            }
            return
        }
        if (st != null && !st.matchesPairing(ownerKey)) {
            activeControlLink.compareAndSet(link, null)
            return
        }
        cacheVmTarget(ownerKey, vmId, vmAuthToken, noiseHost, apiRoot)
        val baseDir = storeDir
        val diskAvatar = if (st != null && baseDir != null) {
            val (liveOwner, loaded) = AvatarSync.reconcileAndLoadCache(baseDir) {
                st.loadPairing()?.pairingId ?: ""
            }
            if (liveOwner == ownerKey) loaded else return
        } else {
            AvatarAssets()
        }
        val name = resolvedMuseName?.takeIf { it.isNotBlank() } ?: "Muse"
        _state.update { prev ->
            if (activeControlLink.get() !== link || !session.isReadyAndOpen || (st != null && !st.matchesPairing(ownerKey))) {
                prev
            } else {
                val sameOwner = prev.pairedOwnerKey == ownerKey
                prev.copy(
                    isPaired = true,
                    pairedOwnerKey = ownerKey,
                    pairedUsername = pairingUsername,
                    museName = name,
                    linkConnected = true,
                    linkStatusText = "$name 接続済み",
                    suspendedVmId = null,
                    avatarAssets = if (!sameOwner) {
                        diskAvatar
                    } else if (prev.avatarAssets.ownerKey == ownerKey && prev.avatarAssets.hasAnyMedia) {
                        prev.avatarAssets
                    } else {
                        diskAvatar
                    },
                    pinnedNotice = if (sameOwner) prev.pinnedNotice else "",
                    transcriptText = if (sameOwner) prev.transcriptText else "",
                    errorSeverity = ErrorSeverity.NONE,
                    errorMessage = "",
                )
            }
        }
        val hasPendingEndCalls = synchronized(pendingEndCallsLock) {
            pendingEndCalls.any { it.ownerKey == ownerKey }
        }
        if (hasPendingEndCalls) {
            scope.launch {
                flushPendingEndCalls(ownerKey)
            }
        }
        if (!isCallActive) ensurePrewarmedVoiceLink()
        triggerAvatarSync()
    }

    private fun ensureLinkLoop() {
        if (appContext == null) return
        if (linkLoopJob?.isActive == true) return
        linkLoopJob = scope.launch {
            var backoffMs = 2000L
            val authGate = AuthRejectionGate()
            while (isActive) {
                val st = store
                val pairing = st?.loadPairing()
                if (st == null || pairing == null) {
                    activeLinkOwnerKey = ""
                    _state.update { it.copy(linkConnected = false, linkStatusText = "未ペアリング") }
                    delay(3000L)
                    continue
                }
                val ownerKey = pairing.pairingId
                activeLinkOwnerKey = ownerKey
                if (!isNetworkOnline()) {
                    if (st.matchesPairing(ownerKey)) {
                        _state.update {
                            it.copy(
                                linkConnected = false,
                                linkStatusText = "Wi-Fi未接続",
                                errorSeverity = ErrorSeverity.NETWORK_WARNING,
                                errorMessage = "Wi-Fiが切断されています",
                            )
                        }
                    }
                    delay(4000L)
                    continue
                }

                val apiRoot = ServerHosts.apiRoot(pairing.apiUrlV2)
                val (vms, status) = MuseApi.fetchVmsWithStatus(pairing.accessToken, apiRoot)
                if (!isActive || !st.matchesPairing(ownerKey)) continue
                if (authGate.onFetchStatus(ownerKey, status)) {
                    val rotResult = rotateDeviceTokenWithStatus(pairing)
                    val waitMs = authGate.delayAfterRefreshMs(ownerKey, rotResult.first, rotResult.second)
                    if (isActive && waitMs > 0L && st.matchesPairing(ownerKey)) {
                        _state.update {
                            it.copy(
                                linkConnected = false,
                                linkStatusText = "認証更新待機中",
                                errorSeverity = ErrorSeverity.NETWORK_WARNING,
                                errorMessage = if (rotResult.first) {
                                    "サーバーでトークンが拒否されました。しばらくして再試行します。"
                                } else {
                                    "トークン更新に一時失敗しました。再試行します。"
                                },
                            )
                        }
                        delay(waitMs)
                    }
                    continue
                }
                val chosen = MuseApi.selectVm(vms, pairing.preferredVmId)
                val vmId = chosen?.let { MuseApi.vmSessionId(it) } ?: ""
                if (chosen == null || vmId.isEmpty()) {
                    if (st.matchesPairing(ownerKey)) {
                        _state.update { it.copy(linkConnected = false, linkStatusText = "VM取得待機中") }
                    }
                    delay(backoffMs)
                    backoffMs = (backoffMs * 2).coerceAtMost(60_000L)
                    continue
                }

                _state.update { it.observeVm(ownerKey, vmId, chosen.suspended) }
                val stopDef = CompletableDeferred<Unit>()
                linkStopDeferred = stopDef
                val noiseHost = ServerHosts.noiseHost(pairing.noiseHost)
                val sessionStartMs = SystemClock.elapsedRealtime()
                val sessionSeq = nextControlSessionSeq.incrementAndGet()
                lateinit var session: LinkSession
                session = LinkSession(
                    noiseHost = noiseHost,
                    vmId = vmId,
                    vmAuthToken = chosen.vmAuthToken,
                    device = buildDeviceDescription(pairing.nodeId),
                    registerDevice = true,
                    ownerGuard = { st.matchesPairing(ownerKey) },
                    onRegistered = { resolvedMuseName ->
                        handleControlRegistered(
                            ownerKey = ownerKey,
                            pairingUsername = pairing.username,
                            vmId = vmId,
                            vmAuthToken = chosen.vmAuthToken,
                            noiseHost = noiseHost,
                            apiRoot = apiRoot,
                            session = session,
                            resolvedMuseName = resolvedMuseName,
                            sessionSeq = sessionSeq,
                        )
                    },
                    commands = { buildDeviceCommands(this, ownerKey, runtimeSoundPlayer) },
                    crashReports = st.crashReports,
                )

                val outcome = runControlSession(ownerKey, session, stopDef)
                if (!isActive) break
                if (!st.matchesPairing(ownerKey)) continue

                when (outcome) {
                    LinkOutcome.UNPAIRED -> {
                        if (st.unpairIfOwner(ownerKey)) {
                            handleAuthUnpaired("remote_unpair", "Muse側からペアリングが解除されました")
                        }
                    }
                    LinkOutcome.UNREACHABLE -> {
                        st.wake(pairing, vmId)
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
                    rotateDeviceTokenWithStatus(pairing)
                }
            }
        }
    }

    internal suspend fun runControlSession(
        ownerKey: String,
        session: LinkSession,
        stopDef: CompletableDeferred<Unit>,
    ): LinkOutcome {
        val st = store
        val outcome = try {
            session.run(stopDef)
        } finally {
            closeSoundPlayer()
            activeControlLink.updateAndGet { cur ->
                if (cur != null && (cur.session === session || !cur.session.isReadyAndOpen)) null else cur
            }
        }
        if (!currentCoroutineContext().isActive) return outcome
        if (st != null && !st.matchesPairing(ownerKey)) return outcome
        _state.update { s ->
            if (hasLiveControlSession(ownerKey)) s
            else s.copy(
                linkConnected = false,
                linkStatusText = if (s.isPaired) "${s.museName} 再接続中..." else "未ペアリング",
            )
        }
        return outcome
    }

    internal fun handleAuthUnpaired(hangupReason: String, message: String) {
        val st = store
        val stillPaired = st?.loadPairing() != null
        if (!stillPaired) {
            stopBlePairing()
            closeSoundPlayer()
            linkStopDeferred?.complete(Unit)
            activeControlLink.set(null)
            val baseDir = storeDir ?: appContext?.let { File(it.filesDir, "musegadget") }
            if (st != null) {
                synchronized(pendingEndCallsLock) { prunePendingEndCallsLocked() }
                if (baseDir != null) {
                    AvatarSync.reconcileAndLoadCache(baseDir) { st.loadPairing()?.pairingId ?: "" }
                }
            } else {
                clearPendingEndCalls()
                if (baseDir != null) AvatarSync.clearCache(baseDir)
            }
            clearPrewarmedVoiceLink(clearVmCache = true)
            avatarSyncJob?.cancel()
            avatarSyncJob = null
            avatarSyncOwnerKey = ""
            hangupCall(hangupReason)
        }
        refreshStateFromDisk()
        _state.update { s ->
            if (s.isPaired || st?.loadPairing() != null) s else s.copy(
                pairedOwnerKey = "",
                pairedUsername = "",
                linkConnected = false,
                linkStatusText = "未ペアリング",
                avatarAssets = AvatarAssets(),
                museName = "Muse",
                pinnedNotice = "",
                transcriptText = "",
                setupOverrideStep = if (s.hasSdkToken) 2 else 1,
                errorSeverity = ErrorSeverity.AUTH_REQUIRED,
                pairingStatusText = message,
                errorMessage = message,
            )
        }
    }

    private suspend fun rotateDeviceTokenWithStatus(pairing: SavedPairing): Pair<Boolean, Int?> {
        val st = store ?: return false to null
        val result = st.refresh(pairing)
        if (result.first || result.second == 401) clearPrewarmedVoiceLink(clearVmCache = true)
        if (result.second == 401 && st.loadPairing() == null) {
            handleAuthUnpaired("refresh_rejected", "デバイストークンが拒否されました。再ペアリングしてください。")
        }
        return result
    }

    internal fun levelForPercent(percent: Int, max: Int): Int = (percent * max / 100.0).roundToInt()

    internal fun buildDeviceDescription(nodeId: String): DeviceDescription =
        DeviceDescription(
            nodeId = nodeId,
            displayName = "Echo Show 5",
            version = MuseApi.APP_VERSION,
            modelId = "echo-show-5-cronos",
            modelName = "Amazon Echo Show 5 2nd Gen",
            guide = DEVICE_GUIDE_MD,
        )

    internal fun buildDeviceCommands(
        session: LinkSession,
        ownerKey: String,
        player: SoundPlayer,
    ): List<Command> {
        suspend fun invokeGuarded(cmdName: String, params: JSONObject): JSONObject {
            if (store?.matchesPairing(ownerKey) != true) {
                throw CommandFailure("unpaired", "unpaired")
            }
            return dispatchDeviceCommand(cmdName, params, ownerKey)
        }
        val percentParam = mapOf(
            "percent" to Parameter(JsonType.INTEGER, "Absolute percentage from 0 to 100 inclusive."),
        )
        return listOf(
            session.soundPlayCommand(player),
            Command(
                name = "echomuse.health",
                description = "Report muse-gadget-android sdk_version, uptime, JVM memory usage, and Hey Muse wake-word status on Echo Show 5.",
            ) { params -> invokeGuarded("echomuse.health", params) },
            Command(
                name = "display.card",
                description = "Show or clear a short text note on the Echo Show 5 ambient standby display.",
                required = mapOf(
                    "text" to Parameter(JsonType.STRING, "Note text to pin on screen, or empty string to clear."),
                ),
            ) { params -> invokeGuarded("display.card", params) },
            Command(
                name = "audio.set_volume",
                description = "Set media volume to the nearest supported step. Zero mutes playback.",
                required = percentParam,
            ) { params -> invokeGuarded("audio.set_volume", params) },
            Command(
                name = "display.set_brightness",
                description = "Set manual system brightness. Zero means minimum, not screen off. Night dim still overrides brightness outside calls.",
                required = percentParam,
            ) { params -> invokeGuarded("display.set_brightness", params) },
        ) + MediaControls.descriptions.map { (name, description) ->
            Command(name = name, description = description) { params -> invokeGuarded(name, params) }
        } + homeCommands(::invokeGuarded) + scheduleCommands(::invokeGuarded)
    }

    private fun scheduleCommands(invoke: suspend (String, JSONObject) -> JSONObject): List<Command> {
        val routineFields = mapOf(
            "time" to Parameter(JsonType.STRING, "Local time HH:MM, 24-hour."),
            "days" to Parameter(JsonType.STRING, "daily, weekdays, weekends, or a list like mon,wed,fri. Default daily."),
            "type" to Parameter(JsonType.STRING, "ask_muse (you answer prompt, read aloud), home_scene, home_control, or chime."),
            "prompt" to Parameter(JsonType.STRING, "ask_muse: what to tell, e.g. top 3 news today in brief."),
            "scene" to Parameter(JsonType.STRING, "home_scene: SwitchBot scene name."),
            "control" to Parameter(JsonType.OBJECT, "home_control: home.control params, e.g. {device, action}."),
            "volume" to Parameter(JsonType.INTEGER, "Media volume percent 0-100 while it runs."),
        )
        return listOf(
            Command(
                name = "timer.set",
                description = "Start a countdown timer on Echo Show 5. It rings until someone taps the screen.",
                required = mapOf("duration_seconds" to Parameter(JsonType.INTEGER, "1 to 86400 seconds.")),
                optional = mapOf("label" to Parameter(JsonType.STRING, "Short name such as パスタ.")),
            ) { params -> invoke("timer.set", params) },
            Command(name = "timer.list", description = "List running timers with remaining seconds.") { params -> invoke("timer.list", params) },
            Command(
                name = "timer.cancel",
                description = "Cancel a timer by label or id, or all timers with all=true.",
                optional = mapOf(
                    "label" to Parameter(JsonType.STRING, "Timer label."),
                    "id" to Parameter(JsonType.STRING, "Timer id."),
                    "all" to Parameter(JsonType.BOOLEAN, "Cancel every timer."),
                ),
            ) { params -> invoke("timer.cancel", params) },
            Command(
                name = "routine.add",
                description = "Save a daily routine that runs at a set time, e.g. read the news at 06:00.",
                required = mapOf(
                    "name" to Parameter(JsonType.STRING, "Unique short name such as 朝のニュース."),
                    "time" to routineFields.getValue("time"),
                    "type" to routineFields.getValue("type"),
                ),
                optional = routineFields - "time" - "type",
            ) { params -> invoke("routine.add", params) },
            Command(name = "routine.list", description = "List saved routines with next run time.") { params -> invoke("routine.list", params) },
            Command(
                name = "routine.update",
                description = "Change a routine. Only given fields change. enabled=false pauses it.",
                required = mapOf("name" to Parameter(JsonType.STRING, "Current routine name.")),
                optional = routineFields + mapOf(
                    "new_name" to Parameter(JsonType.STRING, "Rename the routine."),
                    "enabled" to Parameter(JsonType.BOOLEAN, "false pauses, true resumes."),
                ),
            ) { params -> invoke("routine.update", params) },
            Command(
                name = "routine.remove",
                description = "Delete a routine by name.",
                required = mapOf("name" to Parameter(JsonType.STRING, "Routine name.")),
            ) { params -> invoke("routine.remove", params) },
        )
    }

    private fun executeScheduleCommand(name: String, params: JSONObject): JSONObject {
        val book = scheduleBook ?: throw CommandFailure("unavailable", "device unavailable")
        val result = when (name) {
            "timer.set" -> book.setTimer(params)
            "timer.list" -> book.listTimers()
            "timer.cancel" -> book.cancelTimer(params)
            "routine.add" -> book.addRoutine(params)
            "routine.list" -> book.listRoutines()
            "routine.update" -> book.updateRoutine(params)
            "routine.remove" -> book.removeRoutine(params)
            else -> throw CommandFailure("unsupported", "unknown command: $name")
        }
        refreshTimersText()
        scheduleWake.trySend(Unit)
        return result
    }

    // ------------------------------------------------------------------ calendar

    private fun ensureCalendarLoop() {
        if (calendarLoopJob?.isActive == true) return
        val settings = calendarSettings ?: return
        calendarLoopJob = scope.launch {
            launch { refreshCalendarAfterCalls() }
            val feed = CalendarFeed()
            var failures = 0
            while (isActive) {
                val urls = settings.load()
                var waitMs = CALENDAR_REFRESH_MS
                if (urls.isEmpty()) {
                    _state.update { it.copy(calendar = null) }
                } else {
                    try {
                        val events = feed.fetch(urls)
                        failures = 0
                        // Dropped if the calendars changed while downloading; the wake signal reloads them.
                        if (settings.load() == urls) {
                            _state.update { it.copy(calendar = CalendarState(events, System.currentTimeMillis())) }
                            Log.i(TAG, "calendar refreshed: ${events.size} events")
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        // The address is a secret and may be in the message, so log only the kind of error.
                        Log.w(TAG, "calendar refresh failed: ${e.javaClass.simpleName}")
                        _state.update { it.copy(calendar = (it.calendar ?: CalendarState()).copy(failed = true)) }
                        // After a power cut the app starts before Wi-Fi, so wait for it instead of a fixed time.
                        while (!isNetworkOnline()) delay(3_000L)
                        waitMs = if (failures++ < 3) 5_000L else CALENDAR_RETRY_MS
                    }
                }
                withTimeoutOrNull(waitMs) { calendarWake.receive() }
            }
        }
    }

    /** Shows events added by talking to Muse without waiting for the regular refresh. */
    private suspend fun refreshCalendarAfterCalls() {
        state.map { it.callPhase != CallPhase.IDLE }.distinctUntilChanged().drop(1).collectLatest { inCall ->
            if (inCall) return@collectLatest
            // Muse may still be saving when the call ends, and Google's export can lag, so look twice.
            for (waitMs in longArrayOf(5_000L, 40_000L)) {
                delay(waitMs)
                calendarWake.trySend(Unit)
            }
        }
    }

    /** Fetches now unless the agenda is already fresh. */
    fun refreshCalendar() {
        val updated = _state.value.calendar?.updatedAtMs ?: return
        if (System.currentTimeMillis() - updated > 60_000L) calendarWake.trySend(Unit)
    }

    /** Registers one Google Calendar iCal address. Returns the number of calendars. */
    fun addCalendar(url: String): Result<Int> = runCatching {
        val settings = calendarSettings ?: throw IllegalStateException("not initialized")
        settings.add(url).also { calendarWake.trySend(Unit) }
    }

    fun clearCalendars() {
        calendarSettings?.clear()
        _state.update { it.copy(calendar = null) }
        calendarWake.trySend(Unit)
    }

    // ------------------------------------------------------------------ timers & routines

    private fun ensureScheduleLoop() {
        if (scheduleLoopJob?.isActive == true) return
        scheduleLoopJob = scope.launch {
            while (isActive) {
                val book = scheduleBook
                if (book != null) {
                    try {
                        val expired = book.takeExpiredTimers()
                        if (expired.isNotEmpty()) startTimerAlarm(expired.map { it.label })
                        for (routine in book.takeDueRoutines()) {
                            scope.launch { runRoutine(routine) }
                        }
                        refreshTimersText()
                    } catch (e: Exception) {
                        Log.w(TAG, "schedule tick failed", e)
                    }
                }
                val tickMs = if (book?.activeTimers()?.isNotEmpty() == true) 1_000L else 15_000L
                withTimeoutOrNull(tickMs) { scheduleWake.receive() }
            }
        }
    }

    private fun refreshTimersText() {
        val timers = scheduleBook?.activeTimers().orEmpty()
        val now = System.currentTimeMillis()
        val text = timers.take(3).joinToString("   ") { t ->
            val sec = ((t.endsAtMs - now).coerceAtLeast(0) + 999) / 1000
            val clock = if (sec >= 3600) "%d:%02d:%02d".format(sec / 3600, sec / 60 % 60, sec % 60)
            else "%d:%02d".format(sec / 60, sec % 60)
            "⏱ ${t.label} $clock"
        } + if (timers.size > 3) "  他${timers.size - 3}件" else ""
        if (_state.value.timersText != text) _state.update { it.copy(timersText = text) }
    }

    private fun startTimerAlarm(labels: List<String>) {
        val title = "⏰ ${labels.joinToString("・")} のタイマーが終わりました"
        launchAlert(title) {
            // Ring for up to one minute unless someone taps the screen or says "Hey Muse".
            repeat(40) {
                EarconPlayer.playAlarmChime()
                delay(EarconPlayer.ALARM_CHIME_MS + 700L)
            }
        }
    }

    private fun launchAlert(text: String, block: suspend () -> Unit) {
        val previous = alertJob
        alertJob = scope.launch {
            previous?.cancelAndJoin()
            _state.update { it.copy(alertText = text) }
            try {
                block()
            } finally {
                if (alertJob === currentCoroutineContext()[Job]) {
                    _state.update { it.copy(alertText = "") }
                }
            }
        }
    }

    /** Silences a ringing timer or a routine that is speaking. */
    fun stopAlert() {
        alertJob?.cancel()
        alertJob = null
        closeSoundPlayer()
        _state.update { it.copy(alertText = "") }
    }

    private suspend fun runRoutine(routine: jp.nuits.echomuse.schedule.Routine) = routineMutex.withLock {
        // Wait (up to the late window) for an ongoing conversation to finish.
        val waitUntil = SystemClock.elapsedRealtime() + 5 * 60_000L
        while (_state.value.callPhase != CallPhase.IDLE && SystemClock.elapsedRealtime() < waitUntil) delay(2_000)
        if (_state.value.callPhase != CallPhase.IDLE) {
            Log.i(TAG, "routine ${routine.name} skipped: call in progress")
            return@withLock
        }
        val done = CompletableDeferred<Unit>()
        launchAlert("⏰ ${routine.name}") {
            try {
                routineExecutor().run(routine)
                // Leave a failure notice up long enough to be read.
                if (_state.value.alertText.startsWith("⚠")) delay(20_000)
            } finally {
                done.complete(Unit)
            }
        }
        done.await()
    }

    private fun routineExecutor() = RoutineExecutor(
        askMuse = { prompt ->
            val link = activeControlLink.get() ?: throw java.io.IOException("Muse is not connected")
            link.session.chat(prompt, voice = true, timeoutMs = 180_000L)
                .map { MuseReply(it.text, it.messageId) }
        },
        fetchVoice = { messageId ->
            val link = activeControlLink.get() ?: throw java.io.IOException("Muse is not connected")
            val out = java.io.ByteArrayOutputStream()
            link.session.streamTts(messageId) { chunk ->
                if (out.size() + chunk.size > 8 * 1024 * 1024) throw java.io.IOException("voice reply too large")
                out.write(chunk)
            }
            out.toByteArray()
        },
        playMp3 = { mp3 ->
            val durationMs = runtimeSoundPlayer.play(mp3, 10 * 60_000)
            val deadline = SystemClock.elapsedRealtime() + durationMs + 2_000L
            delay(200)
            while (runtimeSoundPlayer.state == SoundPlayer.State.BUSY && SystemClock.elapsedRealtime() < deadline) delay(200)
        },
        chime = {
            EarconPlayer.playAlarmChime()
            delay(EarconPlayer.ALARM_CHIME_MS + 300L)
        },
        home = { command, params -> currentHomeControl().let { hc ->
            if (command == "home.scene") hc.scene(params) else hc.control(params)
        } },
        withVolume = { percent, block -> withMediaVolume(percent, block) },
        show = { text -> _state.update { it.copy(alertText = text) } },
        log = { Log.w(TAG, it) },
    )

    private suspend fun withMediaVolume(percent: Int?, block: suspend () -> Unit) {
        val audio = appContext?.getSystemService(AudioManager::class.java)
        if (percent == null || audio == null || audio.isVolumeFixed) return block()
        val stream = AudioManager.STREAM_MUSIC
        val before = audio.getStreamVolume(stream)
        audio.setStreamVolume(stream, levelForPercent(percent, audio.getStreamMaxVolume(stream)), 0)
        try {
            block()
        } finally {
            audio.setStreamVolume(stream, before, 0)
        }
    }

    private fun homeCommands(invoke: suspend (String, JSONObject) -> JSONObject): List<Command> = listOf(
        Command(
            name = "home.list",
            description = "List SwitchBot home appliances (name, type, supported actions) and scene names.",
        ) { params -> invoke("home.list", params) },
        Command(
            name = "home.control",
            description = "Control a SwitchBot appliance such as the living room light, air conditioner or TV.",
            required = mapOf(
                "device" to Parameter(JsonType.STRING, "Device name exactly as returned by home.list."),
                "action" to Parameter(JsonType.STRING, "One of: ${HomeControl.ACTIONS.joinToString()}."),
            ),
            optional = mapOf(
                "temperature" to Parameter(JsonType.INTEGER, "Air conditioner set: Celsius 16-30."),
                "mode" to Parameter(JsonType.STRING, "Air conditioner set: auto, cool, dry, fan or heat."),
                "fan" to Parameter(JsonType.STRING, "Air conditioner set: auto, low, medium or high."),
                "channel" to Parameter(JsonType.INTEGER, "TV channel number for action channel."),
                "steps" to Parameter(JsonType.INTEGER, "Repeat count 1-${HomeControl.MAX_STEPS} for volume, channel or brightness steps."),
                "button" to Parameter(JsonType.STRING, "Custom remote button name for action button."),
            ),
            timeoutMs = 30_000L,
        ) { params -> invoke("home.control", params) },
        Command(
            name = "home.scene",
            description = "Run a SwitchBot manual scene by name.",
            required = mapOf("name" to Parameter(JsonType.STRING, "Scene name as returned by home.list.")),
            timeoutMs = 30_000L,
        ) { params -> invoke("home.scene", params) },
    )

    /** Saves SwitchBot credentials. Returns a non-secret fingerprint. */
    fun setSwitchBotCredentials(token: String, secret: String): Result<String> = runCatching {
        val settings = homeSettings ?: throw IllegalStateException("not initialized")
        val creds = settings.saveCredentials(token, secret)
        synchronized(this) { homeControl = null }
        creds.fingerprint
    }

    fun clearSwitchBotCredentials() {
        homeSettings?.clearCredentials()
        synchronized(this) { homeControl = null }
    }

    private fun currentHomeControl(): HomeControl {
        homeControlOverride?.let { return it }
        val settings = homeSettings ?: throw CommandFailure("unavailable", "device unavailable")
        val creds = settings.loadCredentials()
            ?: throw CommandFailure("not_configured", "SwitchBot is not configured on this device")
        synchronized(this) {
            homeControl?.let { (c, hc) -> if (c == creds) return hc }
            return HomeControl(SwitchBotClient(creds), AcStateStore(settings.acStateFile))
                .also { homeControl = creds to it }
        }
    }

    internal suspend fun executeHomeCommand(name: String, params: JSONObject): JSONObject =
        withContext(Dispatchers.IO) {
            val hc = currentHomeControl()
            when (name) {
                "home.list" -> hc.list()
                "home.control" -> hc.control(params)
                "home.scene" -> hc.scene(params)
                else -> throw CommandFailure("unsupported", "unknown command: $name")
            }
        }

    internal suspend fun dispatchDeviceCommand(name: String, params: JSONObject, ownerKey: String): JSONObject {
        if (commandPermissions.isPending(name, ownerKey, SystemClock.elapsedRealtime())) {
            throw CommandPermissions.pendingError()
        }
        if (name.startsWith("home.")) return executeHomeCommand(name, params)
        if (name.startsWith("timer.") || name.startsWith("routine.")) return executeScheduleCommand(name, params)
        return try {
            executeDeviceCommand(name, params, ownerKey)
        } catch (e: CommandFailure) {
            if (e.code != CommandPermissions.REQUIRED) throw e
            val requested = withContext(Dispatchers.Main.immediate) {
                if (store?.matchesPairing(ownerKey) != true) {
                    CommandFailure("unpaired", "unpaired")
                } else {
                    commandPermissions.request(name, params, ownerKey, SystemClock.elapsedRealtime())
                }
            }
            throw requested
        }
    }

    internal fun executeDeviceCommand(
        name: String,
        params: JSONObject,
        ownerKey: String? = null,
        onBeforeStateUpdateForTest: (() -> Unit)? = null,
    ): JSONObject {
        return when (name) {
            in MediaControls.descriptions -> {
                if (ownerKey == null || store?.matchesPairing(ownerKey) != true) {
                    throw CommandFailure("unpaired", "unpaired")
                }
                val ctx = appContext ?: throw CommandFailure("unavailable", "device unavailable")
                if (!MediaControls.hasAccess(ctx)) throw CommandPermissions.missingAccess()
                MediaControls.execute(ctx, name)
            }
            "audio.set_volume", "display.set_brightness" -> {
                val value = (params.opt("percent") as? Number)?.toDouble()
                if (value == null || value !in 0.0..100.0 || value % 1.0 != 0.0) {
                    throw CommandFailure("invalid_params", "percent must be an integer from 0 to 100")
                }
                if (ownerKey == null || store?.matchesPairing(ownerKey) != true) {
                    throw CommandFailure("unpaired", "unpaired")
                }
                val ctx = appContext ?: throw CommandFailure("unavailable", "device unavailable")
                val payload = JSONObject()
                if (name == "audio.set_volume") {
                    val audio = ctx.getSystemService(AudioManager::class.java)
                        ?: throw CommandFailure("unavailable", "audio unavailable")
                    if (audio.isVolumeFixed) throw CommandFailure("unsupported", "volume is fixed")
                    val stream = AudioManager.STREAM_MUSIC
                    val max = audio.getStreamMaxVolume(stream)
                    audio.setStreamVolume(stream, levelForPercent(value.toInt(), max), 0)
                    val actual = audio.getStreamVolume(stream)
                    payload.put("percent", (actual * 100.0 / max).roundToInt())
                        .put("level", actual).put("max_level", max)
                } else {
                    if (!Settings.System.canWrite(ctx)) {
                        throw CommandPermissions.missingAccess()
                    }
                    val resolver = ctx.contentResolver
                    val level = levelForPercent(value.toInt(), 255).coerceAtLeast(1)
                    if (!Settings.System.putInt(resolver, Settings.System.SCREEN_BRIGHTNESS, level) ||
                        !Settings.System.putInt(resolver, Settings.System.SCREEN_BRIGHTNESS_MODE, Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL)
                    ) throw CommandFailure("failed", "could not set manual brightness")
                    payload.put("percent", value.toInt()).put("level", level)
                        .put("night_dim_enabled", _state.value.nightDimEnabled)
                }
                payload
            }
            "echomuse.health" -> {
                val rt = Runtime.getRuntime()
                val s = _state.value
                JSONObject()
                    .put("sdk_version", BuildConfig.MUSE_GADGET_SDK_VERSION)
                    .put("uptime_seconds", SystemClock.elapsedRealtime() / 1000L)
                    .put("jvm_used_mb", (rt.totalMemory() - rt.freeMemory()) / (1024 * 1024))
                    .put("wake_word_enabled", s.wakeWordEnabled)
                    .put("wake_listening_active", s.wakeListeningActive)
                    .put("hardware_mic_muted", s.hardwareMicMuted)
            }
            "display.card" -> {
                val st = store
                if (ownerKey != null && st != null && !st.matchesPairing(ownerKey)) {
                    throw CommandFailure("unpaired", "unpaired")
                }
                val text = sanitizeDisplayText(params.optString("text", "")).trim().take(200)
                onBeforeStateUpdateForTest?.invoke()
                var accepted = true
                _state.update { prev ->
                    val ownerValid = ownerKey == null ||
                        ((st == null || st.matchesPairing(ownerKey)) &&
                            (prev.pairedOwnerKey == ownerKey || (st == null && prev.pairedOwnerKey.isEmpty())))
                    if (!ownerValid) {
                        accepted = false
                        prev
                    } else {
                        prev.copy(pinnedNotice = text)
                    }
                }
                if (!accepted) {
                    throw CommandFailure("unpaired", "unpaired")
                } else {
                    JSONObject().put("pinned", text)
                }
            }
            else -> throw CommandFailure("unsupported", "unknown command: $name")
        }
    }

    private fun restartAudioLoop() {
        val prev = audioLoopJob
        audioLoopJob = null
        ensureAudioLoop(waitForPrevious = prev)
    }

    private fun ensureAudioLoop(waitForPrevious: Job? = null) {
        if (audioLoopJob?.isActive == true) return
        audioLoopJob = scope.launch {
            if (waitForPrevious != null) {
                try {
                    waitForPrevious.cancelAndJoin()
                } catch (_: Exception) {
                }
            }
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
                    var consecutiveReadErrors = 0

                    while (isActive && _state.value.hasMicPermission) {
                        var readTotal = 0
                        var readErr = 0
                        while (readTotal < frameShorts.size && isActive) {
                            val n = record.read(frameShorts, readTotal, frameShorts.size - readTotal)
                            if (n < 0) {
                                readErr = n
                                break
                            }
                            if (n == 0) {
                                delay(10L)
                                break
                            }
                            readTotal += n
                        }
                        if (readErr < 0) {
                            consecutiveReadErrors += 1
                            if (consecutiveReadErrors >= 5 || readErr == AudioRecord.ERROR_DEAD_OBJECT) {
                                throw IllegalStateException("AudioRecord read failed ($readErr)")
                            }
                            delay(20L)
                            continue
                        }
                        consecutiveReadErrors = 0
                        if (readTotal <= 0) continue

                        val nowElapsed = SystemClock.elapsedRealtime()
                        if (AndroidMic24kCapture.isPureDigitalSilence(frameShorts, readTotal)) {
                            zeroFrames = (zeroFrames + 1).coerceAtMost(1000)
                        } else {
                            zeroFrames = 0
                        }
                        val hwMuted = zeroFrames >= 15 // >= 0.6s pure zero samples from privacy FPGA gate

                        val callActive = isCallActive
                        if (callActive) {
                            val pcmBytes = AndroidMic24kCapture.shortsToLittleEndianBytes(frameShorts, readTotal)
                            preRollBuffer.pushFrame(pcmBytes, nowElapsed)
                        }

                        if (detectorResetRequested.compareAndSet(true, false)) {
                            detector.reset()
                        }

                        val inCooldown = nowElapsed < _state.value.postHangupGuardUntilElapsedMs
                        val curState = _state.value
                        val shouldDetect = !callActive &&
                            !inCooldown &&
                            curState.wakeWordEnabled &&
                            curState.suspendedVmId == null &&
                            curState.isPaired &&
                            curState.effectiveStage == ScreenStage.STANDBY &&
                            !hwMuted

                        var woke = false
                        if (shouldDetect) {
                            woke = detector.feed24k(frameShorts, readTotal)
                        }

                        val cur = _state.value
                        if (woke || cur.wakeListeningActive != shouldDetect || cur.hardwareMicMuted != hwMuted) {
                            val score = if (woke) detector.takePeakScore() else 0f
                            _state.update { s ->
                                s.copy(
                                    wakeListeningActive = shouldDetect,
                                    hardwareMicMuted = hwMuted,
                                    lastWakeScore = if (score > 0f) score else s.lastWakeScore,
                                )
                            }
                        }

                        if (woke && !isCallActive) {
                            detector.reset()
                            startVoiceCall()
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "Audio capture loop restarting after error: ${e.message}")
                    _state.update { it.copy(wakeListeningActive = false) }
                    delay(1500L)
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
            context.startForegroundService(intent)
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

    override fun onDestroy() {
        EchoMuseRuntime.closeSoundPlayer()
        super.onDestroy()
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
        const val ACTION_SET_SWITCHBOT = "jp.nuits.echomuse.ACTION_SET_SWITCHBOT"
        const val ACTION_CLEAR_SWITCHBOT = "jp.nuits.echomuse.ACTION_CLEAR_SWITCHBOT"
        const val ACTION_ADD_CALENDAR = "jp.nuits.echomuse.ACTION_ADD_CALENDAR"
        const val ACTION_CLEAR_CALENDAR = "jp.nuits.echomuse.ACTION_CLEAR_CALENDAR"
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
                EchoMuseRuntime.startVoiceCall()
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
            ACTION_SET_SWITCHBOT -> {
                val res = EchoMuseRuntime.setSwitchBotCredentials(
                    intent.getStringExtra("token") ?: "",
                    intent.getStringExtra("secret") ?: "",
                )
                resultCode = if (res.isSuccess) 0 else 1
                resultData = res.fold({ "OK: $it" }, { "ERROR: ${it.message}" })
            }
            ACTION_CLEAR_SWITCHBOT -> {
                EchoMuseRuntime.clearSwitchBotCredentials()
                resultCode = 0
                resultData = "OK: cleared"
            }
            ACTION_ADD_CALENDAR -> {
                val res = EchoMuseRuntime.addCalendar(intent.getStringExtra("url") ?: "")
                resultCode = if (res.isSuccess) 0 else 1
                resultData = res.fold({ "OK: $it calendar(s)" }, { "ERROR: ${it.message}" })
            }
            ACTION_CLEAR_CALENDAR -> {
                EchoMuseRuntime.clearCalendars()
                resultCode = 0
                resultData = "OK: cleared"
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
