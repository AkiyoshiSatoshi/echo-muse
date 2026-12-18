package jp.nuits.echomuse.ui

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.KeyguardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.MediaPlayer
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.ViewOutlineProvider
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import jp.nuits.echomuse.protocol.AvatarAssets
import jp.nuits.echomuse.protocol.GadgetStateStore
import jp.nuits.echomuse.service.CallPhase
import jp.nuits.echomuse.service.EchoMuseRuntime
import jp.nuits.echomuse.service.EchoMuseService
import jp.nuits.echomuse.service.EchoMuseUiState
import jp.nuits.echomuse.service.ErrorSeverity
import jp.nuits.echomuse.service.ScreenStage
import jp.nuits.echomuse.wakeword.WakeSensitivity
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.PI
import kotlin.math.sin

class PerimeterFrameView(context: android.content.Context) : View(context) {
    enum class SignalMode {
        OFF,
        CONNECTING,
        LISTENING,
        THINKING,
        SPEAKING,
        WARNING,
        ERROR,
    }

    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }
    private val sweepPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val rect = RectF()
    private val strokeWidthPx = dp(9f)
    private var mode: SignalMode = SignalMode.OFF
    private var dimFactor: Float = 1f
    private var phaseStartMs = System.currentTimeMillis()

    fun setSignal(newMode: SignalMode, nightDim: Boolean) {
        val changed = mode != newMode || dimFactor != (if (nightDim) 0.55f else 1f)
        mode = newMode
        dimFactor = if (nightDim) 0.55f else 1f
        if (changed) {
            phaseStartMs = System.currentTimeMillis()
            invalidate()
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (mode == SignalMode.OFF) return

        val now = System.currentTimeMillis()
        val t = (now - phaseStartMs) / 1000.0
        val half = strokeWidthPx / 2f
        rect.set(half, half, width - half, height - half)

        val baseColor = when (mode) {
            SignalMode.OFF -> return
            SignalMode.CONNECTING -> 0xFF38BDF8.toInt() // Sky Blue
            SignalMode.LISTENING -> 0xFF00D4FF.toInt() // Bright Cyan
            SignalMode.THINKING -> 0xFFA78BFA.toInt() // Violet
            SignalMode.SPEAKING -> 0xFF34D399.toInt() // Emerald
            SignalMode.WARNING -> 0xFFF59E0B.toInt() // Amber
            SignalMode.ERROR -> 0xFFEF4444.toInt() // Coral Red
        }

        val pulse = when (mode) {
            SignalMode.CONNECTING -> (0.45 + 0.55 * (0.5 + 0.5 * sin(t * 2 * PI / 1.4))).toFloat()
            SignalMode.SPEAKING -> (0.65 + 0.35 * (0.5 + 0.5 * sin(t * 2 * PI / 0.9))).toFloat()
            SignalMode.THINKING -> 0.55f
            else -> 0.95f
        }
        val alpha = (255 * pulse * dimFactor).toInt().coerceIn(40, 255)
        strokePaint.strokeWidth = strokeWidthPx
        strokePaint.color = (baseColor and 0x00FFFFFF) or (alpha shl 24)
        canvas.drawRoundRect(rect, dp(10f), dp(10f), strokePaint)

        if (mode == SignalMode.THINKING) {
            val cycle = ((t % 1.2) / 1.2).toFloat()
            val pos = if (cycle < 0.5f) cycle * 2f else (1f - cycle) * 2f
            val bandW = width * 0.28f
            val left = pos * (width - bandW)
            sweepPaint.color = (0xFFC4B5FD.toInt() and 0x00FFFFFF) or ((240 * dimFactor).toInt() shl 24)
            canvas.drawRoundRect(left, 0f, left + bandW, strokeWidthPx * 1.15f, dp(4f), dp(4f), sweepPaint)
        }

        if (mode == SignalMode.CONNECTING || mode == SignalMode.THINKING || mode == SignalMode.SPEAKING) {
            postInvalidateDelayed(33L)
        }
    }

    private fun dp(v: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics)
}

class StageVisualizerView(context: android.content.Context) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private var phase: CallPhase = CallPhase.LISTENING
    private var smoothedLevel = 0.15f

    fun updateState(callPhase: CallPhase, micRms: Int) {
        phase = callPhase
        val norm = (micRms / 1800f).coerceIn(0.08f, 1.0f)
        smoothedLevel = smoothedLevel * 0.55f + norm * 0.45f
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width / 2f
        val cy = height / 2f
        val t = System.currentTimeMillis() / 1000.0

        when (phase) {
            CallPhase.LISTENING -> {
                paint.color = 0xFF00D4FF.toInt()
                val barW = dp(18f)
                val gap = dp(14f)
                val maxH = dp(112f).coerceAtMost(height * 0.78f)
                val minH = dp(22f)
                val weights = floatArrayOf(0.55f, 0.85f, 1.0f, 0.82f, 0.52f)
                val totalW = weights.size * barW + (weights.size - 1) * gap
                var x = cx - totalW / 2f
                for (i in weights.indices) {
                    val wave = (0.85 + 0.15 * sin(t * 7.0 + i * 0.9)).toFloat()
                    val h = (minH + (maxH - minH) * smoothedLevel * weights[i] * wave).coerceIn(minH, maxH)
                    canvas.drawRoundRect(x, cy - h / 2f, x + barW, cy + h / 2f, barW / 2f, barW / 2f, paint)
                    x += barW + gap
                }
                postInvalidateDelayed(40L)
            }
            CallPhase.THINKING -> {
                val r = dp(12f)
                val gap = dp(34f)
                for (i in -1..1) {
                    val pulse = (0.35 + 0.65 * (0.5 + 0.5 * sin(t * 5.0 - i * 0.85))).toFloat()
                    val alpha = (255 * pulse).toInt().coerceIn(60, 255)
                    paint.color = (0xFFA78BFA.toInt() and 0x00FFFFFF) or (alpha shl 24)
                    val radius = r * (0.8f + 0.3f * pulse)
                    canvas.drawCircle(cx + i * gap, cy, radius, paint)
                }
                postInvalidateDelayed(40L)
            }
            else -> {
                val r = dp(24f)
                val pulse = (0.45 + 0.55 * (0.5 + 0.5 * sin(t * 4.0))).toFloat()
                paint.color = (0xFF38BDF8.toInt() and 0x00FFFFFF) or ((220 * pulse).toInt() shl 24)
                canvas.drawCircle(cx, cy, r * (0.85f + 0.2f * pulse), paint)
                postInvalidateDelayed(40L)
            }
        }
    }

    private fun dp(v: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics)
}

class MainActivity : Activity() {
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var clockJob: Job? = null

    private lateinit var rootFrame: FrameLayout
    private lateinit var perimeterView: PerimeterFrameView
    private lateinit var dimScrimView: View

    // Mode containers
    private lateinit var standbyContainer: LinearLayout
    private lateinit var callContainer: LinearLayout
    private lateinit var setupContainer: LinearLayout
    private lateinit var settingsOverlay: FrameLayout

    // Standby views
    private lateinit var statusPillView: TextView
    private lateinit var clockTextView: TextView
    private lateinit var dateTextView: TextView
    private lateinit var pinnedNoticeView: TextView
    private lateinit var standbyNightBtn: TextView
    private lateinit var standbyPrimaryCard: FrameLayout
    private lateinit var standbyAvatarImage: ImageView
    private lateinit var standbyAvatarVideo: TextureView
    private lateinit var standbyCenterPrompt: LinearLayout
    private lateinit var standbyPrimaryTitle: TextView
    private lateinit var standbyPrimarySub: TextView
    private lateinit var standbyHeroPill: TextView
    private lateinit var standbyWakeToggleBtn: TextView

    // Call views
    private lateinit var callHeaderText: TextView
    private lateinit var callBodyFrame: FrameLayout
    private lateinit var callLiveVideoView: TextureView
    private lateinit var callAvatarImage: ImageView
    private lateinit var stageVisualizer: StageVisualizerView
    private lateinit var captionScrollView: ScrollView
    private lateinit var captionTextView: TextView
    private lateinit var jumpLatestBtn: TextView
    private lateinit var bargeInBtn: LinearLayout
    private lateinit var bargeInTitle: TextView
    private lateinit var bargeInSub: TextView
    private lateinit var hangupBtn: LinearLayout

    // Avatar & live H.264 media state
    private var loadedStillKey: String? = null
    private var loadedStillBitmap: Bitmap? = null
    private var standbySurface: Surface? = null
    private var standbyPlayer: MediaPlayer? = null
    private var standbyPlayingClipKey: String? = null
    private var standbyClipVideoW: Int = 0
    private var standbyClipVideoH: Int = 0
    private var callLiveSurface: Surface? = null
    private var lastLiveVideoW: Int = 0
    private var lastLiveVideoH: Int = 0

    // Setup views
    private lateinit var setupStepHeader: TextView
    private lateinit var setupCloseBtn: TextView
    private lateinit var setupLeftCard: LinearLayout
    private lateinit var setupLeftTitle: TextView
    private lateinit var setupLeftBody: TextView
    private lateinit var setupPrimaryBtn: TextView
    private lateinit var setupSecondaryBtn: TextView
    private lateinit var setupRightCard: LinearLayout
    private lateinit var setupRightTitle: TextView
    private lateinit var setupRightBody: TextView

    // Settings views
    private lateinit var setCardTokenBody: TextView
    private lateinit var setCardPairBody: TextView
    private lateinit var setCardWakeBody: TextView
    private lateinit var setCardDisplayBody: TextView

    private var userScrolledUp = false
    private var lastAutoScrollResetJob: Job? = null
    private var lastRenderedTranscript = ""

    companion object {
        private val TIME_FMT = DateTimeFormatter.ofPattern("HH:mm")
        private val DATE_FMT = DateTimeFormatter.ofPattern("M月d日 (E)", Locale.JAPANESE)
        private const val REQ_PERMISSIONS = 2001
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ensureScreenUnlockedAndAwake()

        EchoMuseRuntime.initialize(this)
        EchoMuseService.start(this)

        buildLayout()
        applyImmersiveFullscreen()
        window.decorView.post { applyImmersiveFullscreen() }
        requestRuntimePermissionsIfNeeded()

        uiScope.launch {
            EchoMuseRuntime.state.collect { st ->
                renderState(st)
            }
        }
        clockJob = uiScope.launch {
            while (isActive) {
                updateClockText()
                delay(1000L)
            }
        }
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        ensureScreenUnlockedAndAwake()
        applyImmersiveFullscreen()
    }

    private fun ensureScreenUnlockedAndAwake() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
            val km = getSystemService(KeyguardManager::class.java)
            km?.requestDismissKeyguard(this, null)
        }
        @Suppress("DEPRECATION")
        window.addFlags(
            WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON or
                WindowManager.LayoutParams.FLAG_DISMISS_KEYGUARD
        )
    }

    override fun onResume() {
        super.onResume()
        applyImmersiveFullscreen()
        EchoMuseRuntime.refreshPermissions()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        applyImmersiveFullscreen()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) applyImmersiveFullscreen()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (::settingsOverlay.isInitialized && settingsOverlay.visibility == View.VISIBLE) {
            settingsOverlay.visibility = View.GONE
            return
        }
        val st = EchoMuseRuntime.state.value
        when (st.effectiveStage) {
            ScreenStage.CALL -> {
                EchoMuseRuntime.hangupCall("back_button")
                return
            }
            ScreenStage.SETUP -> {
                if (st.setupOverrideStep != null && st.hasSdkToken && st.isPaired) {
                    EchoMuseRuntime.openSetupStep(null)
                    return
                }
            }
            ScreenStage.STANDBY -> {
                // Resident smart-display screen: ignore stray Back gestures so the UI stays visible.
                return
            }
        }
        @Suppress("DEPRECATION")
        super.onBackPressed()
    }

    override fun onPause() {
        super.onPause()
        releaseStandbyPlayer()
    }

    override fun onDestroy() {
        releaseStandbyPlayer()
        EchoMuseRuntime.attachVideoSurface(null)
        callLiveSurface?.release()
        callLiveSurface = null
        standbySurface?.release()
        standbySurface = null
        clockJob?.cancel()
        uiScope.cancel()
        super.onDestroy()
    }

    private fun applyImmersiveFullscreen() {
        window.insetsController?.let { ctrl ->
            ctrl.hide(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
            ctrl.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    private fun requestRuntimePermissionsIfNeeded() {
        val needed = listOf(
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.ACCESS_FINE_LOCATION,
        ).filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }

        if (needed.isNotEmpty()) {
            requestPermissions(needed.toTypedArray(), REQ_PERMISSIONS)
        } else {
            EchoMuseRuntime.refreshPermissions()
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        EchoMuseRuntime.refreshPermissions()
    }

    private fun buildLayout() {
        rootFrame = FrameLayout(this).apply {
            setBackgroundColor(0xFF0B0E14.toInt())
        }

        standbyContainer = buildStandbyLayout()
        callContainer = buildCallLayout()
        setupContainer = buildSetupLayout()
        settingsOverlay = buildSettingsOverlay()

        perimeterView = PerimeterFrameView(this)
        dimScrimView = View(this).apply {
            setBackgroundColor(0x66000000)
            visibility = View.GONE
            isClickable = false
        }

        rootFrame.addView(standbyContainer, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        rootFrame.addView(callContainer, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        rootFrame.addView(setupContainer, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        rootFrame.addView(settingsOverlay, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        rootFrame.addView(perimeterView, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        rootFrame.addView(dimScrimView, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))

        setContentView(rootFrame)
        updateClockText()
    }

    private fun buildStandbyLayout(): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(16), dp(14), dp(16), dp(14))

            // Left pane (46%): status pill + 66sp clock + date + settings/night buttons
            val left = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, MATCH_PARENT, 0.46f).apply {
                    marginEnd = dp(14)
                }

                statusPillView = TextView(context).apply {
                    textSize = 15f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(0xFFE2E8F0.toInt())
                    setPadding(dp(14), dp(8), dp(14), dp(8))
                    background = roundedBg(0xFF161D2A.toInt(), dp(20).toFloat(), 0xFF283548.toInt(), dp(1))
                    minHeight = dp(44)
                    gravity = Gravity.CENTER_VERTICAL
                }
                addView(statusPillView, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))

                val clockBox = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER_VERTICAL
                    layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f)

                    clockTextView = TextView(context).apply {
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 66f)
                        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                        fontFeatureSettings = "tnum"
                        setTextColor(0xFFF8FAFC.toInt())
                        includeFontPadding = false
                    }
                    addView(clockTextView)

                    dateTextView = TextView(context).apply {
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
                        setTextColor(0xFF94A3B8.toInt())
                    }
                    addView(dateTextView)

                    pinnedNoticeView = TextView(context).apply {
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
                        setTextColor(0xFF38BDF8.toInt())
                        maxLines = 2
                        visibility = View.GONE
                        setPadding(0, dp(4), 0, 0)
                    }
                    addView(pinnedNoticeView)
                }
                addView(clockBox)

                val bottomRow = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL

                    val settingsBtn = TextView(context).apply {
                        text = "⚙  設定"
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
                        typeface = Typeface.DEFAULT_BOLD
                        setTextColor(0xFFCBD5E1.toInt())
                        gravity = Gravity.CENTER
                        background = roundedBg(0xFF161D2A.toInt(), dp(14).toFloat(), 0xFF334155.toInt(), dp(1))
                        setOnClickListener {
                            settingsOverlay.visibility = View.VISIBLE
                        }
                    }
                    addView(settingsBtn, LinearLayout.LayoutParams(0, dp(48), 1f).apply {
                        marginEnd = dp(8)
                    })

                    standbyNightBtn = TextView(context).apply {
                        text = "🌙  減光"
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
                        typeface = Typeface.DEFAULT_BOLD
                        setTextColor(0xFFCBD5E1.toInt())
                        gravity = Gravity.CENTER
                        background = roundedBg(0xFF161D2A.toInt(), dp(14).toFloat(), 0xFF334155.toInt(), dp(1))
                        setOnClickListener {
                            EchoMuseRuntime.toggleNightDim()
                        }
                    }
                    addView(standbyNightBtn, LinearLayout.LayoutParams(0, dp(48), 1f))
                }
                addView(bottomRow)
            }
            addView(left)

            // Right hero stage (54%): Live Muse Character (idle MP4 / still portrait) + Wake-word toggle
            val right = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, MATCH_PARENT, 0.54f)

                standbyPrimaryCard = FrameLayout(context).apply {
                    background = roundedBg(0xFF000000.toInt(), dp(18).toFloat(), 0xFF00D4FF.toInt(), dp(2))
                    clipToOutline = true
                    outlineProvider = roundedOutline(dp(18).toFloat())
                    layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f).apply {
                        bottomMargin = dp(10)
                    }

                    standbyAvatarImage = ImageView(context).apply {
                        scaleType = ImageView.ScaleType.FIT_CENTER
                        setBackgroundColor(Color.BLACK)
                        visibility = View.GONE
                    }
                    addView(standbyAvatarImage, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))

                    standbyAvatarVideo = TextureView(context).apply {
                        visibility = View.GONE
                        surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                            override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                                standbySurface?.release()
                                standbySurface = Surface(st)
                                val state = EchoMuseRuntime.state.value
                                if (state.effectiveStage == ScreenStage.STANDBY && state.errorSeverity == ErrorSeverity.NONE) {
                                    state.avatarAssets.idleClip?.let { clip ->
                                        idleCacheKey(state.avatarAssets)?.let { key -> startStandbyClip(clip, key) }
                                    }
                                }
                            }

                            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {
                                if (standbyClipVideoW > 0 && standbyClipVideoH > 0) {
                                    applyAspectFitMatrix(standbyAvatarVideo, standbyClipVideoW, standbyClipVideoH)
                                }
                            }

                            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                                releaseStandbyPlayer()
                                standbySurface?.release()
                                standbySurface = null
                                return true
                            }

                            override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
                        }
                    }
                    addView(standbyAvatarVideo, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))

                    standbyCenterPrompt = LinearLayout(context).apply {
                        orientation = LinearLayout.VERTICAL
                        gravity = Gravity.CENTER
                        setPadding(dp(14), dp(12), dp(14), dp(12))

                        standbyPrimaryTitle = TextView(context).apply {
                            text = "🎤  タップして話す"
                            setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
                            typeface = Typeface.DEFAULT_BOLD
                            setTextColor(0xFFF8FAFC.toInt())
                            gravity = Gravity.CENTER
                        }
                        addView(standbyPrimaryTitle)

                        standbyPrimarySub = TextView(context).apply {
                            text = "\"Hey Muse\" でもハンズフリー開始"
                            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                            setTextColor(0xFF7DD3FC.toInt())
                            gravity = Gravity.CENTER
                            setPadding(0, dp(6), 0, 0)
                        }
                        addView(standbyPrimarySub)
                    }
                    addView(standbyCenterPrompt, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))

                    standbyHeroPill = TextView(context).apply {
                        text = "🎤  タップして話す"
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                        typeface = Typeface.DEFAULT_BOLD
                        setTextColor(0xFFE0F2FE.toInt())
                        setPadding(dp(12), dp(5), dp(12), dp(5))
                        background = roundedBg(0xAA0B1320.toInt(), dp(14).toFloat(), 0x8800D4FF.toInt(), dp(1))
                        visibility = View.GONE
                    }
                    addView(
                        standbyHeroPill,
                        FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
                            bottomMargin = dp(8)
                        },
                    )
                }
                addView(standbyPrimaryCard)

                standbyWakeToggleBtn = TextView(context).apply {
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
                    typeface = Typeface.DEFAULT_BOLD
                    gravity = Gravity.CENTER
                    setSingleLine(true)
                    setPadding(dp(10), dp(6), dp(10), dp(6))
                    setOnClickListener {
                        val st = EchoMuseRuntime.state.value
                        if (android.os.SystemClock.elapsedRealtime() >= st.postHangupGuardUntilElapsedMs) {
                            EchoMuseRuntime.setWakeWordEnabled(!st.wakeWordEnabled)
                        }
                    }
                }
                addView(standbyWakeToggleBtn, LinearLayout.LayoutParams(MATCH_PARENT, dp(56)))
            }
            addView(right)
        }
    }

    private fun buildCallLayout(): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
            visibility = View.GONE

            // Left stage (~76%): state header + full-height visualizer / 24sp live captions
            val stage = FrameLayout(context).apply {
                layoutParams = LinearLayout.LayoutParams(0, MATCH_PARENT, 0.76f).apply {
                    marginEnd = dp(12)
                }

                val stageCol = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT)

                    callHeaderText = TextView(context).apply {
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
                        typeface = Typeface.DEFAULT_BOLD
                        setTextColor(0xFF38BDF8.toInt())
                        setPadding(dp(4), 0, dp(4), dp(6))
                    }
                    addView(callHeaderText, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

                    callBodyFrame = FrameLayout(context).apply {
                        layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f)
                        background = roundedBg(0xFF000000.toInt(), dp(16).toFloat(), 0xFF1E293B.toInt(), dp(1))
                        clipToOutline = true
                        outlineProvider = roundedOutline(dp(16).toFloat())

                        callLiveVideoView = TextureView(context).apply {
                            visibility = View.GONE
                            surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                                override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                                    callLiveSurface?.release()
                                    val surf = Surface(st)
                                    callLiveSurface = surf
                                    EchoMuseRuntime.attachVideoSurface(surf)
                                    if (lastLiveVideoW > 0 && lastLiveVideoH > 0) {
                                        applyAspectFitMatrix(callLiveVideoView, lastLiveVideoW, lastLiveVideoH)
                                    }
                                }

                                override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {
                                    if (lastLiveVideoW > 0 && lastLiveVideoH > 0) {
                                        applyAspectFitMatrix(callLiveVideoView, lastLiveVideoW, lastLiveVideoH)
                                    }
                                }

                                override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                                    EchoMuseRuntime.attachVideoSurface(null)
                                    callLiveSurface?.release()
                                    callLiveSurface = null
                                    return true
                                }

                                override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
                            }
                        }
                        addView(callLiveVideoView, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))

                        callAvatarImage = ImageView(context).apply {
                            scaleType = ImageView.ScaleType.FIT_CENTER
                            setBackgroundColor(Color.BLACK)
                            visibility = View.GONE
                        }
                        addView(callAvatarImage, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))

                        stageVisualizer = StageVisualizerView(context)
                        addView(stageVisualizer, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))

                        captionScrollView = ScrollView(context).apply {
                            setPadding(dp(16), dp(12), dp(16), dp(12))
                            isVerticalScrollBarEnabled = true
                            setOnTouchListener { _, ev ->
                                if (ev.action == MotionEvent.ACTION_MOVE || ev.action == MotionEvent.ACTION_DOWN) {
                                    userScrolledUp = true
                                    jumpLatestBtn.visibility = View.VISIBLE
                                    scheduleAutoScrollResume()
                                }
                                false
                            }
                            captionTextView = TextView(context).apply {
                                setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f)
                                setLineSpacing(dp(6).toFloat(), 1.15f)
                                setTextColor(0xFFFFFFFF.toInt())
                            }
                            addView(captionTextView, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
                        }
                        addView(captionScrollView, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))

                        jumpLatestBtn = TextView(context).apply {
                            text = "↓ 最新へ"
                            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                            typeface = Typeface.DEFAULT_BOLD
                            setTextColor(0xFF0B0E14.toInt())
                            gravity = Gravity.CENTER
                            setPadding(dp(14), dp(8), dp(14), dp(8))
                            background = roundedBg(0xFF38BDF8.toInt(), dp(20).toFloat())
                            visibility = View.GONE
                            setOnClickListener {
                                userScrolledUp = false
                                visibility = View.GONE
                                captionScrollView.post { captionScrollView.fullScroll(View.FOCUS_DOWN) }
                            }
                        }
                        addView(
                            jumpLatestBtn,
                            FrameLayout.LayoutParams(WRAP_CONTENT, dp(44), Gravity.BOTTOM or Gravity.END).apply {
                                bottomMargin = dp(10)
                                marginEnd = dp(12)
                            },
                        )
                    }
                    addView(callBodyFrame)
                }
                addView(stageCol)
            }
            addView(stage)

            // Right Action Rail (~24% = ~132dp): Top = Barge-in (only active while speaking), Bottom = Fixed Hang-up
            val rail = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, MATCH_PARENT, 0.24f)

                bargeInBtn = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER
                    setPadding(dp(8), dp(8), dp(8), dp(8))
                    layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, 0, 1.1f).apply {
                        bottomMargin = dp(10)
                    }

                    bargeInTitle = TextView(context).apply {
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f)
                        typeface = Typeface.DEFAULT_BOLD
                        gravity = Gravity.CENTER
                    }
                    addView(bargeInTitle)

                    bargeInSub = TextView(context).apply {
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                        gravity = Gravity.CENTER
                        setPadding(0, dp(4), 0, 0)
                    }
                    addView(bargeInSub)

                    setOnClickListener {
                        if (EchoMuseRuntime.state.value.callPhase == CallPhase.SPEAKING) {
                            EchoMuseRuntime.bargeInCall()
                        }
                    }
                }
                addView(bargeInBtn)

                hangupBtn = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER
                    background = roundedBg(0xFF3A1219.toInt(), dp(18).toFloat(), 0xFFF87171.toInt(), dp(2))
                    layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, 0, 0.95f)

                    val title = TextView(context).apply {
                        text = "✕  終了"
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 21f)
                        typeface = Typeface.DEFAULT_BOLD
                        setTextColor(0xFFFCA5A5.toInt())
                        gravity = Gravity.CENTER
                    }
                    addView(title)

                    setOnClickListener {
                        EchoMuseRuntime.hangupCall()
                    }
                }
                addView(hangupBtn)
            }
            addView(rail)
        }
    }

    private fun buildSetupLayout(): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(14))
            visibility = View.GONE

            // Top progress header (38dp)
            val headerRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, dp(42)).apply {
                    bottomMargin = dp(8)
                }

                setupStepHeader = TextView(context).apply {
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(0xFF38BDF8.toInt())
                    layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
                }
                addView(setupStepHeader)

                setupCloseBtn = TextView(context).apply {
                    text = "✕ 待機へ戻る"
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(0xFFE2E8F0.toInt())
                    gravity = Gravity.CENTER
                    setPadding(dp(14), dp(6), dp(14), dp(6))
                    background = roundedBg(0xFF1E293B.toInt(), dp(12).toFloat(), 0xFF475569.toInt(), dp(1))
                    setOnClickListener { EchoMuseRuntime.openSetupStep(null) }
                }
                addView(setupCloseBtn, LinearLayout.LayoutParams(WRAP_CONTENT, dp(42)))
            }
            addView(headerRow)

            // 2-column body (no scroll)
            val cols = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f)

                setupLeftCard = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(16), dp(14), dp(16), dp(14))
                    background = roundedBg(0xFF131B28.toInt(), dp(16).toFloat(), 0xFF283548.toInt(), dp(1))
                    layoutParams = LinearLayout.LayoutParams(0, MATCH_PARENT, 1f).apply {
                        marginEnd = dp(10)
                    }

                    setupLeftTitle = TextView(context).apply {
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
                        typeface = Typeface.DEFAULT_BOLD
                        setTextColor(0xFFF8FAFC.toInt())
                    }
                    addView(setupLeftTitle)

                    setupLeftBody = TextView(context).apply {
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                        setTextColor(0xFFCBD5E1.toInt())
                        setPadding(0, dp(6), 0, dp(8))
                        layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f)
                    }
                    addView(setupLeftBody)

                    val btnRow = LinearLayout(context).apply {
                        orientation = LinearLayout.HORIZONTAL

                        setupPrimaryBtn = TextView(context).apply {
                            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                            typeface = Typeface.DEFAULT_BOLD
                            setTextColor(0xFF0B0E14.toInt())
                            gravity = Gravity.CENTER
                            background = roundedBg(0xFF00D4FF.toInt(), dp(14).toFloat())
                            layoutParams = LinearLayout.LayoutParams(0, dp(54), 1f)
                        }
                        addView(setupPrimaryBtn)

                        setupSecondaryBtn = TextView(context).apply {
                            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                            typeface = Typeface.DEFAULT_BOLD
                            setTextColor(0xFFE2E8F0.toInt())
                            gravity = Gravity.CENTER
                            background = roundedBg(0xFF1E293B.toInt(), dp(14).toFloat(), 0xFF475569.toInt(), dp(1))
                            visibility = View.GONE
                            layoutParams = LinearLayout.LayoutParams(WRAP_CONTENT, dp(54)).apply {
                                marginStart = dp(8)
                            }
                            setPadding(dp(14), 0, dp(14), 0)
                        }
                        addView(setupSecondaryBtn)
                    }
                    addView(btnRow)
                }
                addView(setupLeftCard)

                setupRightCard = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(16), dp(14), dp(16), dp(14))
                    background = roundedBg(0xFF131B28.toInt(), dp(16).toFloat(), 0xFF283548.toInt(), dp(1))
                    layoutParams = LinearLayout.LayoutParams(0, MATCH_PARENT, 1f)

                    setupRightTitle = TextView(context).apply {
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
                        typeface = Typeface.DEFAULT_BOLD
                        setTextColor(0xFF7DD3FC.toInt())
                    }
                    addView(setupRightTitle)

                    setupRightBody = TextView(context).apply {
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
                        setLineSpacing(dp(3).toFloat(), 1.12f)
                        setTextColor(0xFFCBD5E1.toInt())
                        setPadding(0, dp(8), 0, 0)
                    }
                    addView(setupRightBody)
                }
                addView(setupRightCard)
            }
            addView(cols)
        }
    }

    private fun buildSettingsOverlay(): FrameLayout {
        val overlay = FrameLayout(this)
        return overlay.apply {
            setBackgroundColor(0xF20B0E14.toInt())
            visibility = View.GONE
            isClickable = true

            val root = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(16), dp(12), dp(16), dp(14))
                layoutParams = FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT)

                val topRow = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, dp(48)).apply {
                        bottomMargin = dp(8)
                    }

                    val title = TextView(context).apply {
                        text = "Echo Muse 設定・診断"
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
                        typeface = Typeface.DEFAULT_BOLD
                        setTextColor(0xFFF8FAFC.toInt())
                        layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
                    }
                    addView(title)

                    val closeBtn = TextView(context).apply {
                        text = "✕ 閉じる"
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                        typeface = Typeface.DEFAULT_BOLD
                        setTextColor(0xFFF8FAFC.toInt())
                        gravity = Gravity.CENTER
                        background = roundedBg(0xFF1E293B.toInt(), dp(12).toFloat(), 0xFF475569.toInt(), dp(1))
                        setOnClickListener { overlay.visibility = View.GONE }
                    }
                    addView(closeBtn, LinearLayout.LayoutParams(dp(112), dp(48)))
                }
                addView(topRow)

                // 2x2 Grid without scrolling
                val row1 = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f).apply {
                        bottomMargin = dp(10)
                    }

                    val (card1, body1) = createSettingsCard(
                        title = "① SDKトークン (gadgets.muse.ai)",
                        actionLabel = "変更・確認",
                        onClick = {
                            overlay.visibility = View.GONE
                            showTokenInputDialog()
                        },
                    )
                    setCardTokenBody = body1
                    card1.layoutParams = LinearLayout.LayoutParams(0, MATCH_PARENT, 1f).apply { marginEnd = dp(10) }
                    addView(card1)

                    val (card2, body2) = createSettingsCard(
                        title = "② BLEペアリング管理",
                        actionLabel = "ペアリング画面へ",
                        onClick = {
                            overlay.visibility = View.GONE
                            EchoMuseRuntime.openSetupStep(2)
                        },
                    )
                    setCardPairBody = body2
                    card2.layoutParams = LinearLayout.LayoutParams(0, MATCH_PARENT, 1f)
                    addView(card2)
                }
                addView(row1)

                val row2 = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f)

                    val (card3, body3) = createSettingsCard(
                        title = "③ Hey Muse 感度・マイク状態",
                        actionLabel = "感度を切替",
                        onClick = { EchoMuseRuntime.cycleWakeSensitivity() },
                    )
                    setCardWakeBody = body3
                    card3.layoutParams = LinearLayout.LayoutParams(0, MATCH_PARENT, 1f).apply { marginEnd = dp(10) }
                    addView(card3)

                    val (card4, body4) = createSettingsCard(
                        title = "④ 通話モード（動画 / 字幕）",
                        actionLabel = "動画 ⇄ 音声字幕 切替",
                        onClick = {
                            EchoMuseRuntime.toggleVideoCallMode()
                        },
                    )
                    setCardDisplayBody = body4
                    card4.layoutParams = LinearLayout.LayoutParams(0, MATCH_PARENT, 1f)
                    addView(card4)
                }
                addView(row2)
            }
            addView(root)
        }
    }

    private fun createSettingsCard(
        title: String,
        actionLabel: String,
        onClick: () -> Unit,
    ): Pair<LinearLayout, TextView> {
        var bodyRef: TextView? = null
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(10), dp(14), dp(10))
            background = roundedBg(0xFF131B28.toInt(), dp(14).toFloat(), 0xFF283548.toInt(), dp(1))

            addView(TextView(context).apply {
                text = title
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(0xFF7DD3FC.toInt())
            })

            val body = TextView(context).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                setTextColor(0xFFCBD5E1.toInt())
                layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f)
                gravity = Gravity.CENTER_VERTICAL
            }
            bodyRef = body
            addView(body)

            addView(TextView(context).apply {
                text = actionLabel
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(0xFFF8FAFC.toInt())
                gravity = Gravity.CENTER
                background = roundedBg(0xFF1E3A5F.toInt(), dp(10).toFloat(), 0xFF38BDF8.toInt(), dp(1))
                setOnClickListener { onClick() }
            }, LinearLayout.LayoutParams(MATCH_PARENT, dp(42)))
        }
        return card to bodyRef!!
    }

    private fun showTokenInputDialog() {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(10), dp(18), dp(6))
        }
        val counterText = TextView(this).apply {
            text = "0 / 48 文字（先頭 mgst_）"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(0xFF94A3B8.toInt())
        }
        val input = EditText(this).apply {
            hint = "mgst_..."
            setText("mgst_")
            setSelection(text.length)
            typeface = Typeface.MONOSPACE
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_ACTION_DONE
            setSingleLine(true)
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    val str = s?.toString()?.trim() ?: ""
                    val ok = GadgetStateStore.isValidSdkToken(str)
                    counterText.text = if (ok) "${str.length} / 48 文字 ✓ 有効な形式" else "${str.length} / 48 文字"
                    counterText.setTextColor(if (ok) 0xFF34D399.toInt() else 0xFF94A3B8.toInt())
                }
            })
        }
        container.addView(counterText)
        container.addView(input)

        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Muse Gadget SDKトークンを入力")
            .setView(container)
            .setPositiveButton("保存") { _, _ ->
                val res = EchoMuseRuntime.setSdkToken(input.text.toString())
                if (res.isFailure) {
                    AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                        .setTitle("トークン形式エラー")
                        .setMessage(res.exceptionOrNull()?.message ?: "無効なトークンです")
                        .setPositiveButton("再入力") { _, _ -> showTokenInputDialog() }
                        .setNegativeButton("キャンセル", null)
                        .show()
                }
            }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    private fun updateClockText() {
        if (!::clockTextView.isInitialized) return
        val now = LocalDateTime.now()
        clockTextView.text = TIME_FMT.format(now)
        dateTextView.text = DATE_FMT.format(now)
    }

    private fun scheduleAutoScrollResume() {
        lastAutoScrollResetJob?.cancel()
        lastAutoScrollResetJob = uiScope.launch {
            delay(4000L)
            userScrolledUp = false
            jumpLatestBtn.visibility = View.GONE
            captionScrollView.post { captionScrollView.fullScroll(View.FOCUS_DOWN) }
        }
    }

    private var lastAppliedDimBrightness: Boolean? = null
    private var lastRenderedStage: ScreenStage? = null

    private fun renderState(st: EchoMuseUiState) {
        val stage = st.effectiveStage
        if (stage != lastRenderedStage) {
            lastRenderedStage = stage
            applyImmersiveFullscreen()
            if (stage == ScreenStage.CALL) {
                // Always dismiss settings overlay when a call starts so the Hang-up button is never covered.
                settingsOverlay.visibility = View.GONE
                lastLiveVideoW = 0
                lastLiveVideoH = 0
            }
        }
        val applyLowBrightness = st.nightDimEnabled && stage != ScreenStage.CALL
        dimScrimView.visibility = if (applyLowBrightness) View.VISIBLE else View.GONE
        if (lastAppliedDimBrightness != applyLowBrightness) {
            lastAppliedDimBrightness = applyLowBrightness
            val lp = window.attributes
            lp.screenBrightness = if (applyLowBrightness) 0.02f else WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
            window.attributes = lp
        }

        // Perimeter frame signal
        val sig = when {
            st.callPhase == CallPhase.CONNECTING || st.callPhase == CallPhase.WAKING_VM ->
                PerimeterFrameView.SignalMode.CONNECTING
            st.callPhase == CallPhase.LISTENING -> PerimeterFrameView.SignalMode.LISTENING
            st.callPhase == CallPhase.THINKING -> PerimeterFrameView.SignalMode.THINKING
            st.callPhase == CallPhase.SPEAKING -> PerimeterFrameView.SignalMode.SPEAKING
            st.errorSeverity == ErrorSeverity.AUTH_REQUIRED -> PerimeterFrameView.SignalMode.ERROR
            st.errorSeverity == ErrorSeverity.NETWORK_WARNING -> PerimeterFrameView.SignalMode.WARNING
            else -> PerimeterFrameView.SignalMode.OFF
        }
        perimeterView.setSignal(sig, applyLowBrightness)

        standbyContainer.visibility = if (stage == ScreenStage.STANDBY) View.VISIBLE else View.GONE
        callContainer.visibility = if (stage == ScreenStage.CALL) View.VISIBLE else View.GONE
        setupContainer.visibility = if (stage == ScreenStage.SETUP) View.VISIBLE else View.GONE

        // Release MT8163 hardware decoder from standby idle loop BEFORE live VideoCall MediaCodec runs!
        if (stage != ScreenStage.STANDBY) {
            releaseStandbyPlayer()
        }
        ensureStillBitmapLoaded(st.avatarAssets)

        when (stage) {
            ScreenStage.STANDBY -> renderStandby(st)
            ScreenStage.CALL -> renderCall(st)
            ScreenStage.SETUP -> renderSetup(st)
        }
        renderSettingsCards(st)
    }

    private fun renderStandby(st: EchoMuseUiState) {
        standbyNightBtn.text = if (st.nightDimEnabled) "☀  通常輝度" else "🌙  減光"
        standbyNightBtn.setTextColor(if (st.nightDimEnabled) 0xFFFDE68A.toInt() else 0xFFCBD5E1.toInt())
        val dot = if (st.linkConnected) "🟢" else "🟡"
        statusPillView.text = "$dot  ${st.linkStatusText}"

        if (st.pinnedNotice.isNotEmpty()) {
            pinnedNoticeView.visibility = View.VISIBLE
            pinnedNoticeView.text = "📌 ${st.pinnedNotice}"
        } else {
            pinnedNoticeView.visibility = View.GONE
        }

        val hasAvatar = st.errorSeverity == ErrorSeverity.NONE && st.avatarAssets.hasAnyMedia
        if (hasAvatar) {
            standbyPrimaryCard.background = roundedBg(Color.BLACK, dp(18).toFloat(), 0xFF00D4FF.toInt(), dp(2))
            standbyCenterPrompt.visibility = View.GONE
            standbyHeroPill.visibility = View.VISIBLE
            standbyHeroPill.text = if (st.videoCallEnabled) {
                "🎬 タップして ${st.museName} と話す"
            } else {
                "🎤 タップして話す"
            }
            if (loadedStillBitmap != null) {
                standbyAvatarImage.setImageBitmap(loadedStillBitmap)
                standbyAvatarImage.visibility = View.VISIBLE
            } else {
                standbyAvatarImage.visibility = View.GONE
            }
            val idleClip = st.avatarAssets.idleClip
            val idleKey = idleCacheKey(st.avatarAssets)
            if (idleClip != null && idleKey != null) {
                standbyAvatarVideo.visibility = View.VISIBLE
                if (standbySurface != null) {
                    startStandbyClip(idleClip, idleKey)
                }
            } else {
                standbyAvatarVideo.visibility = View.GONE
                releaseStandbyPlayer()
            }
            standbyPrimaryCard.setOnClickListener {
                EchoMuseRuntime.startVoiceCall(fromWakeWord = false)
            }
            standbyPrimaryCard.setOnLongClickListener(null)
        } else {
            releaseStandbyPlayer()
            standbyAvatarVideo.visibility = View.GONE
            standbyAvatarImage.visibility = View.GONE
            standbyHeroPill.visibility = View.GONE
            standbyCenterPrompt.visibility = View.VISIBLE
            when (st.errorSeverity) {
                ErrorSeverity.AUTH_REQUIRED -> {
                    standbyPrimaryCard.background = roundedBg(0xFF3A1219.toInt(), dp(18).toFloat(), 0xFFEF4444.toInt(), dp(2))
                    standbyPrimaryTitle.text = "再ペアリングを開始"
                    standbyPrimarySub.text = st.errorMessage
                    standbyPrimaryCard.setOnClickListener { EchoMuseRuntime.openSetupStep(2) }
                    standbyPrimaryCard.setOnLongClickListener(null)
                }
                ErrorSeverity.NETWORK_WARNING -> {
                    standbyPrimaryCard.background = roundedBg(0xFF2D1F0B.toInt(), dp(18).toFloat(), 0xFFF59E0B.toInt(), dp(2))
                    standbyPrimaryTitle.text = "今すぐ再接続"
                    standbyPrimarySub.text = "${st.errorMessage}（長押しでWi-Fi設定）"
                    standbyPrimaryCard.setOnClickListener { EchoMuseRuntime.reconnectNow() }
                    standbyPrimaryCard.setOnLongClickListener {
                        startActivity(Intent(Settings.ACTION_WIFI_SETTINGS))
                        true
                    }
                }
                ErrorSeverity.NONE -> {
                    standbyPrimaryCard.background = roundedBg(0xFF10263B.toInt(), dp(18).toFloat(), 0xFF00D4FF.toInt(), dp(2))
                    standbyPrimaryTitle.text = "🎤  タップして話す"
                    standbyPrimarySub.text = if (st.wakeWordEnabled && !st.hardwareMicMuted) {
                        "\"Hey Muse\" でもハンズフリー開始"
                    } else {
                        "タップで ${st.museName} と通話を開始"
                    }
                    standbyPrimaryCard.setOnClickListener {
                        EchoMuseRuntime.startVoiceCall(fromWakeWord = false)
                    }
                    standbyPrimaryCard.setOnLongClickListener(null)
                }
            }
        }

        when {
            st.hardwareMicMuted -> {
                standbyWakeToggleBtn.text = "🔇 本体マイクOFF（上部ボタンで解除）"
                standbyWakeToggleBtn.setTextColor(0xFFFCA5A5.toInt())
                standbyWakeToggleBtn.background = roundedBg(0xFF3A1219.toInt(), dp(16).toFloat(), 0xFFEF4444.toInt(), dp(2))
            }
            st.wakeWordEnabled -> {
                standbyWakeToggleBtn.text = "● \"Hey Muse\" 待受 ON"
                standbyWakeToggleBtn.setTextColor(0xFF6EE7B7.toInt())
                standbyWakeToggleBtn.background = roundedBg(0xFF0F2922.toInt(), dp(16).toFloat(), 0xFF10B981.toInt(), dp(1))
            }
            else -> {
                standbyWakeToggleBtn.text = "⏸ 待受 OFF（一時停止中）"
                standbyWakeToggleBtn.setTextColor(0xFFFCD34D.toInt())
                standbyWakeToggleBtn.background = roundedBg(0xFF2D1F0B.toInt(), dp(16).toFloat(), 0xFFF59E0B.toInt(), dp(2))
            }
        }
    }

    private fun renderCall(st: EchoMuseUiState) {
        when (st.callPhase) {
            CallPhase.CONNECTING -> {
                callHeaderText.text = "◌  ${st.museName} に接続しています..."
                callHeaderText.setTextColor(0xFF38BDF8.toInt())
            }
            CallPhase.WAKING_VM -> {
                callHeaderText.text = "◌  ${st.museName} をスリープから起動中（通常5〜15秒）..."
                callHeaderText.setTextColor(0xFF38BDF8.toInt())
            }
            CallPhase.LISTENING -> {
                val badge = if (st.videoCallEnabled && st.videoTransport.isNotEmpty()) "  [LIVE]" else ""
                callHeaderText.text = "●  聞いています... お話しください$badge"
                callHeaderText.setTextColor(0xFF00D4FF.toInt())
            }
            CallPhase.THINKING -> {
                callHeaderText.text = "✦  ${st.museName} が考えています..."
                callHeaderText.setTextColor(0xFFC4B5FD.toInt())
            }
            CallPhase.SPEAKING -> {
                callHeaderText.text = "♪  ${st.museName}"
                callHeaderText.setTextColor(0xFF34D399.toInt())
            }
            CallPhase.IDLE -> Unit
        }

        if (st.videoCallEnabled) {
            captionScrollView.visibility = View.GONE
            jumpLatestBtn.visibility = View.GONE
            // INVISIBLE keeps TextureView's Surface alive for MediaCodec attach while hiding stale frames from an earlier call.
            callLiveVideoView.visibility = if (st.liveVideoActive) View.VISIBLE else View.INVISIBLE
            callBodyFrame.background = if (st.liveVideoActive) {
                roundedBg(Color.WHITE, dp(16).toFloat(), 0xFF334155.toInt(), dp(1))
            } else {
                roundedBg(Color.BLACK, dp(16).toFloat(), 0xFF1E293B.toInt(), dp(1))
            }
            if (st.liveVideoWidth > 0 && st.liveVideoHeight > 0 &&
                (st.liveVideoWidth != lastLiveVideoW || st.liveVideoHeight != lastLiveVideoH)
            ) {
                lastLiveVideoW = st.liveVideoWidth
                lastLiveVideoH = st.liveVideoHeight
                applyAspectFitMatrix(callLiveVideoView, st.liveVideoWidth, st.liveVideoHeight)
            }
            if (st.liveVideoActive) {
                callAvatarImage.visibility = View.GONE
                stageVisualizer.visibility = View.GONE
            } else if (loadedStillBitmap != null) {
                callAvatarImage.setImageBitmap(loadedStillBitmap)
                callAvatarImage.visibility = View.VISIBLE
                stageVisualizer.visibility = View.GONE
            } else {
                callAvatarImage.visibility = View.GONE
                stageVisualizer.visibility = View.VISIBLE
                stageVisualizer.updateState(st.callPhase, st.micRms)
            }
        } else {
            callBodyFrame.background = roundedBg(0xFF111722.toInt(), dp(16).toFloat(), 0xFF1E293B.toInt(), dp(1))
            callLiveVideoView.visibility = View.GONE
            callAvatarImage.visibility = View.GONE
            val showCaptions = st.transcriptText.isNotBlank() &&
                (st.callPhase == CallPhase.SPEAKING || st.callPhase == CallPhase.LISTENING || st.callPhase == CallPhase.THINKING)
            if (showCaptions) {
                stageVisualizer.visibility = View.GONE
                captionScrollView.visibility = View.VISIBLE
                if (st.transcriptText != lastRenderedTranscript) {
                    lastRenderedTranscript = st.transcriptText
                    captionTextView.text = st.transcriptText
                    if (!userScrolledUp) {
                        captionScrollView.post { captionScrollView.fullScroll(View.FOCUS_DOWN) }
                    }
                }
            } else {
                lastRenderedTranscript = ""
                userScrolledUp = false
                jumpLatestBtn.visibility = View.GONE
                captionScrollView.visibility = View.GONE
                stageVisualizer.visibility = View.VISIBLE
                stageVisualizer.updateState(st.callPhase, st.micRms)
            }
        }

        // Upper rail slot: Barge-in active while Muse is SPEAKING in both Video and Voice+Captions modes
        if (st.callPhase == CallPhase.SPEAKING) {
            bargeInBtn.isClickable = true
            bargeInBtn.background = roundedBg(0xFF102A3F.toInt(), dp(18).toFloat(), 0xFF00D4FF.toInt(), dp(2))
            bargeInTitle.text = "🎤 割り込む"
            bargeInTitle.setTextColor(0xFFF8FAFC.toInt())
            bargeInSub.text = "タップで即発言"
            bargeInSub.setTextColor(0xFF7DD3FC.toInt())
        } else {
            bargeInBtn.isClickable = false
            bargeInBtn.background = roundedBg(0xFF131A24.toInt(), dp(18).toFloat(), 0xFF1E293B.toInt(), dp(1))
            bargeInTitle.text = when (st.callPhase) {
                CallPhase.SPEAKING -> "♪ 応答中"
                CallPhase.LISTENING -> "聞き取り中"
                CallPhase.THINKING -> "応答準備中"
                else -> "接続中"
            }
            bargeInTitle.setTextColor(if (st.callPhase == CallPhase.SPEAKING) 0xFF34D399.toInt() else 0xFF64748B.toInt())
            bargeInSub.text = if (st.videoCallEnabled && st.liveVideoActive) "ライブ映像表示中" else "そのまま話せます"
            bargeInSub.setTextColor(0xFF475569.toInt())
        }
    }

    private fun renderSetup(st: EchoMuseUiState) {
        val step = st.effectiveSetupStep
        setupCloseBtn.visibility = if (st.hasSdkToken && st.isPaired) View.VISIBLE else View.GONE

        when (step) {
            1 -> {
                setupStepHeader.text = "セットアップ  [① SDKトークン] ── ② BLEペアリング ── ③ 完了"
                setupLeftTitle.text = "① SDKトークンの登録"
                setupLeftBody.text = if (st.hasSdkToken) {
                    "登録済み: ${st.sdkTokenMasked}\n(${st.sdkTokenFingerprint})"
                } else {
                    "gadgets.muse.ai の Settings > SDK tokens で発行した 48文字のトークン（mgst_...）を登録してください。"
                }
                if (st.hasSdkToken) {
                    setupPrimaryBtn.text = "次へ：ペアリング ▶"
                    setupPrimaryBtn.setOnClickListener { EchoMuseRuntime.openSetupStep(2) }
                    setupSecondaryBtn.visibility = View.VISIBLE
                    setupSecondaryBtn.text = "変更"
                    setupSecondaryBtn.setOnClickListener { showTokenInputDialog() }
                } else {
                    setupPrimaryBtn.text = "画面でトークンを入力"
                    setupPrimaryBtn.setOnClickListener { showTokenInputDialog() }
                    setupSecondaryBtn.visibility = View.GONE
                }

                setupRightTitle.text = "PCから1コマンドで登録（推奨）"
                setupRightBody.text = "● ADB受信待受中\n\nリポジトリー直下で以下を実行すると即座に反映されます:\n\npwsh scripts/set-sdk-token.ps1 mgst_..."
            }
            2 -> {
                setupStepHeader.text = "セットアップ  ① SDKトークン ✓ ── [② BLEペアリング] ── ③ 完了"
                setupLeftTitle.text = "② デバイス名: ${st.bleName}"
                if (st.pairingWindowOpen) {
                    val mm = st.pairingRemainingSec / 60
                    val ss = st.pairingRemainingSec % 60
                    setupLeftBody.text = "📡 受付中（残り %02d:%02d）\n%s".format(mm, ss, st.pairingStatusText)
                    setupPrimaryBtn.text = "受付を停止"
                    setupPrimaryBtn.background = roundedBg(0xFFF59E0B.toInt(), dp(14).toFloat())
                    setupPrimaryBtn.setOnClickListener { EchoMuseRuntime.stopBlePairing() }
                } else {
                    val sub = st.pairingStatusText.ifEmpty { "ボタンを押すと10分間Bluetoothペアリングを受け付けます。" }
                    setupLeftBody.text = "$sub\n\nSDKトークン: ${st.sdkTokenFingerprint}"
                    setupPrimaryBtn.text = "ペアリング受付を開始（10分）"
                    setupPrimaryBtn.background = roundedBg(0xFF00D4FF.toInt(), dp(14).toFloat())
                    setupPrimaryBtn.setOnClickListener { EchoMuseRuntime.startBlePairing() }
                }
                setupSecondaryBtn.visibility = View.VISIBLE
                setupSecondaryBtn.text = "◀ トークン"
                setupSecondaryBtn.setOnClickListener {
                    EchoMuseRuntime.stopBlePairing()
                    EchoMuseRuntime.openSetupStep(1)
                }

                setupRightTitle.text = "スマホの Muse アプリ操作手順"
                setupRightBody.text = "1. スマホで Muse アプリを開く\n" +
                    "2. Settings > Devices > Developer mode で\n   「Allow community devices」をON\n" +
                    "3. 右上の「＋ (Add Device)」をタップ\n" +
                    "4. 「${st.bleName}」を選択し、表示される現在のWi-Fiを選ぶ"
            }
            else -> {
                setupStepHeader.text = "セットアップ  ① SDKトークン ✓ ── ② BLEペアリング ✓ ── [③ 完了]"
                setupLeftTitle.text = "✓ ${st.museName} とペアリング完了"
                setupLeftBody.text = "ノードID: ${st.nodeId}\n状態: ${st.linkStatusText}"
                setupPrimaryBtn.text = "スマートディスプレイを開始 ▶"
                setupPrimaryBtn.background = roundedBg(0xFF34D399.toInt(), dp(14).toFloat())
                setupPrimaryBtn.setOnClickListener { EchoMuseRuntime.openSetupStep(null) }
                setupSecondaryBtn.visibility = View.GONE

                setupRightTitle.text = "使い方"
                setupRightBody.text = "・「Hey Muse」と話しかけるか、待機画面の「タップして話す」を押すとリアルタイム音声対話が始まります。\n" +
                    "・「さようなら」と言うか右下の「終了」を押すと待機時計に戻ります。"
            }
        }
    }

    private fun renderSettingsCards(st: EchoMuseUiState) {
        setCardTokenBody.text = if (st.hasSdkToken) {
            "状態: 登録済み ${st.sdkTokenMasked}\n${st.sdkTokenFingerprint}"
        } else {
            "状態: 未設定"
        }
        setCardPairBody.text = if (st.isPaired) {
            "ペアリング済み (${st.nodeId})\nBLE名: ${st.bleName} / ${st.linkStatusText}"
        } else {
            "未ペアリング / BLE名: ${st.bleName}"
        }
        val sensLabel = when (st.wakeSensitivity) {
            WakeSensitivity.LOW -> "低 (誤反応最小)"
            WakeSensitivity.DEFAULT -> "標準"
            WakeSensitivity.HIGH -> "高 (高感度)"
        }
        setCardWakeBody.text = "感度: $sensLabel / 待受: ${if (st.wakeListeningActive) "動作中" else "停止"}\n" +
            "マイクRMS: ${st.micRms} / 直近スコア: ${"%.2f".format(st.lastWakeScore)}"
        val modeLabel = if (st.videoCallEnabled) "🎬 ライブ動画（動くMuse）" else "🎙 音声＋日本語字幕"
        val avatarLabel = when {
            st.avatarAssets.idleClip != null -> "動画＋静止画 同期済み"
            st.avatarAssets.stillFile != null -> "静止画 同期済み"
            else -> "同期中..."
        }
        setCardDisplayBody.text = "通話: $modeLabel\nアバター: $avatarLabel / 減光: ${if (st.nightDimEnabled) "ON" else "OFF"}"
    }

    private fun stillCacheKey(assets: AvatarAssets): String? {
        val file = assets.stillFile?.takeIf { it.isFile } ?: return null
        return "${file.absolutePath}|${assets.revision}|${assets.stillVersion}|${file.lastModified()}|${file.length()}"
    }

    private fun idleCacheKey(assets: AvatarAssets): String? {
        val file = assets.idleClip?.takeIf { it.isFile } ?: return null
        return "${file.absolutePath}|${assets.revision}|${assets.idleVersion}|${file.lastModified()}|${file.length()}"
    }

    private fun ensureStillBitmapLoaded(assets: AvatarAssets) {
        val key = stillCacheKey(assets)
        if (key == loadedStillKey) return
        loadedStillKey = key
        val path = assets.stillFile?.takeIf { it.isFile }?.absolutePath
        loadedStillBitmap = if (path != null) {
            try {
                BitmapFactory.decodeFile(path)
            } catch (_: Exception) {
                null
            }
        } else {
            null
        }
    }

    private fun startStandbyClip(clipFile: File, clipKey: String) {
        val surf = standbySurface ?: return
        if (standbyPlayingClipKey == clipKey && standbyPlayer != null) return
        releaseStandbyPlayer()
        val path = clipFile.absolutePath
        try {
            val mp = MediaPlayer().apply {
                setDataSource(path)
                setSurface(surf)
                setVolume(0f, 0f)
                isLooping = true
                setOnVideoSizeChangedListener { _, w, h ->
                    if (w > 0 && h > 0) {
                        standbyClipVideoW = w
                        standbyClipVideoH = h
                        applyAspectFitMatrix(standbyAvatarVideo, w, h)
                    }
                }
                setOnPreparedListener { player ->
                    if (player === standbyPlayer) {
                        player.start()
                    }
                }
                setOnErrorListener { _, _, _ ->
                    releaseStandbyPlayer()
                    true
                }
                prepareAsync()
            }
            standbyPlayer = mp
            standbyPlayingClipKey = clipKey
        } catch (_: Exception) {
            releaseStandbyPlayer()
        }
    }

    private fun releaseStandbyPlayer() {
        val mp = standbyPlayer
        standbyPlayer = null
        standbyPlayingClipKey = null
        if (mp != null) {
            try {
                mp.stop()
            } catch (_: Exception) {
            }
            try {
                mp.release()
            } catch (_: Exception) {
            }
        }
    }

    private fun applyAspectFitMatrix(view: TextureView, videoW: Int, videoH: Int) {
        val vw = view.width.toFloat()
        val vh = view.height.toFloat()
        if (vw <= 0f || vh <= 0f || videoW <= 0 || videoH <= 0) return
        val videoAspect = videoW.toFloat() / videoH.toFloat()
        val viewAspect = vw / vh
        val scaleX: Float
        val scaleY: Float
        if (videoAspect > viewAspect) {
            scaleX = 1f
            scaleY = viewAspect / videoAspect
        } else {
            scaleX = videoAspect / viewAspect
            scaleY = 1f
        }
        val m = Matrix()
        m.setScale(scaleX, scaleY, vw / 2f, vh / 2f)
        view.setTransform(m)
    }

    private fun roundedOutline(radiusPx: Float): ViewOutlineProvider = object : ViewOutlineProvider() {
        override fun getOutline(view: View, outline: Outline) {
            outline.setRoundRect(0, 0, view.width, view.height, radiusPx)
        }
    }

    private fun roundedBg(
        fillColor: Int,
        radiusPx: Float,
        strokeColor: Int = 0,
        strokeWidthPx: Int = 0,
    ): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = radiusPx
        setColor(fillColor)
        if (strokeWidthPx > 0) setStroke(strokeWidthPx, strokeColor)
    }

    private fun dp(v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()
}
