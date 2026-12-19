package com.mastermxd.dualframe

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ContentValues
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Outline
import android.graphics.Typeface
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.graphics.drawable.GradientDrawable
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.MeteringRectangle
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import android.net.Uri
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.os.StatFs
import android.provider.MediaStore
import android.util.Log
import android.util.Range
import android.util.Rational
import android.util.Size
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewOutlineProvider
import android.view.WindowManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.VideoView
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.min

private const val TAG = "DualFrame"
private const val REQ_PERMS = 42
/** Preview sits slightly high, between top bar and control deck. */
private const val PREVIEW_SHIFT = 0.055f
private val GOLD = Df.GOLD

/**
 * DualFrame 2.0: one 4:3 camera stream -> OpenGL ES -> preview + two live
 * H.264 encoders (9:16 vertical, 16:9 horizontal), AAC audio duplicated
 * into both MP4 muxers. Original implementation; no third-party code.
 * v2 adds quality/fps selection, zoom, tap-to-focus, exposure, torch,
 * countdown, grid, dual-format photo capture, teleprompter, pause/resume
 * and a review screen, on the unchanged v1 recording core.
 * 2.1 is a flagship UI overhaul (glass surfaces, custom controls,
 * micro-interactions) with no recording-core changes.
 */
class MainActivity : Activity() {

    private lateinit var prefs: SharedPreferences
    private lateinit var surfaceView: SurfaceView
    private lateinit var guideView: GuideView
    private lateinit var topBar: FrameLayout
    private lateinit var bottomDeck: LinearLayout
    private lateinit var statusText: TextView
    private lateinit var timerPill: LinearLayout
    private lateinit var recDot: View
    private lateinit var timerText: TextView
    private lateinit var badgeText: TextView
    private lateinit var zoomText: TextView
    private lateinit var countdownText: TextView
    private lateinit var toastPill: TextView
    private lateinit var recordButton: RecordButton
    private lateinit var flipButton: GlassIconButton
    private lateinit var pauseButton: GlassIconButton
    private lateinit var torchButton: GlassIconButton
    private lateinit var gridButton: GlassIconButton
    private lateinit var promptButton: GlassIconButton
    private lateinit var settingsButton: GlassIconButton
    private lateinit var thumbView: ImageView
    private lateinit var settingsPanel: LinearLayout
    private lateinit var sheetScrim: View
    private lateinit var prompterBox: FrameLayout
    private lateinit var prompterText: TextView
    private lateinit var prompterHint: TextView
    private lateinit var reviewBox: FrameLayout
    private lateinit var reviewVideo: VideoView
    private lateinit var reviewTitle: TextView
    private lateinit var reviewPlayIcon: ImageView
    private lateinit var permissionBox: FrameLayout
    private lateinit var flashView: View
    private lateinit var modeSeg: SegmentedControl
    private lateinit var qualitySeg: SegmentedControl
    private lateinit var fpsSeg: SegmentedControl
    private lateinit var countdownSeg: SegmentedControl
    private lateinit var reviewSeg: SegmentedControl
    private lateinit var gridToggle: GlassToggle
    private lateinit var promptToggle: GlassToggle
    private lateinit var exposureSlider: GlassSlider
    private lateinit var exposureValue: TextView

    private val glThread = HandlerThread("DualFrameGL").apply { start() }
    private val glHandler = Handler(glThread.looper)
    private val camThread = HandlerThread("DualFrameCam").apply { start() }
    private val camHandler = Handler(camThread.looper)
    private val uiHandler = Handler(android.os.Looper.getMainLooper())

    // Settings (persisted)
    private var quality720 = false
    private var fps60 = false
    private var countdownSec = 0
    private var showGrid = false
    private var promptSpeed = 3
    private var promptSize = 22
    private var photoMode = false

    // GL state (only touched on glHandler)
    private var egl: EglCore? = null
    private var previewEglSurface: EGLSurface? = null
    private var program: GlProgram? = null
    private var oesTextureId = 0
    private var surfaceTexture: SurfaceTexture? = null
    private var previewWidth = 0
    private var previewHeight = 0
    private val texMatrix = FloatArray(16)
    @Volatile private var pendingPhoto = false

    // Camera state
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var cameraSurface: Surface? = null
    private var facingFront = false
    private var captureSize = Size(1920, 1440)
    @Volatile private var cameraOpen = false
    private var activeArray: Rect? = null
    private var maxZoom = 1f
    private var sensorOrientation = 90
    private var flashAvailable = false
    private var aeCompRange: Range<Int>? = null
    private var aeCompStep: Rational? = null
    private var actualFps = 30
    private var fpsRange: Range<Int>? = null

    // Live capture controls
    @Volatile private var zoomLevel = 1f
    @Volatile private var exposureSteps = 0
    @Volatile private var torchOn = false
    @Volatile private var focusRegions: Array<MeteringRectangle>? = null
    @Volatile private var tapFocusActive = false
    private val focusRevert = Runnable {
        tapFocusActive = false
        focusRegions = null
        updateRepeatingRequest()
    }

    // Recording state
    @Volatile private var recording = false
    @Volatile private var stopping = false
    @Volatile private var paused = false
    private var countingDown = false
    private var session: RecordingSession? = null
    private var recordStartMs = 0L
    private var pausedAccumMs = 0L
    private var pauseStartMs = 0L
    private var lastOutputs: List<OutputFile> = emptyList()
    private var reviewShowingVertical = true
    private val timerRunnable = object : Runnable {
        override fun run() {
            if (recording) {
                var elapsed = System.currentTimeMillis() - recordStartMs - pausedAccumMs
                if (paused) elapsed -= System.currentTimeMillis() - pauseStartMs
                val s = (elapsed / 1000).coerceAtLeast(0)
                timerText.text = String.format(Locale.US, "%02d:%02d", s / 60, s % 60)
                recDot.alpha = if (paused) 0.35f else 1f
                uiHandler.postDelayed(this, 250)
            }
        }
    }

    // Teleprompter state
    private var prompterVisible = false
    private var prompterScrolling = false
    private var prompterOffset = 0f
    private val prompterRunnable = object : Runnable {
        override fun run() {
            if (prompterVisible && prompterScrolling) {
                prompterOffset -= promptSpeed * 0.45f
                val h = prompterText.height.toFloat()
                if (h > 0 && prompterOffset < -h) prompterOffset = prompterBox.height.toFloat()
                prompterText.translationY = prompterOffset
                uiHandler.postDelayed(this, 16)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        prefs = getSharedPreferences("dualframe", MODE_PRIVATE)
        quality720 = prefs.getBoolean("quality720", false)
        fps60 = prefs.getBoolean("fps60", false)
        countdownSec = prefs.getInt("countdown", 0)
        showGrid = prefs.getBoolean("grid", false)
        promptSpeed = prefs.getInt("promptSpeed", 3)
        promptSize = prefs.getInt("promptSize", 22)
        buildUi()
        surfaceView.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                glHandler.post { initGl(holder.surface) }
            }
            override fun surfaceChanged(holder: SurfaceHolder, format: Int, w: Int, h: Int) {
                glHandler.post {
                    previewWidth = w; previewHeight = h
                    val e = egl ?: return@post
                    previewEglSurface?.let { e.destroySurface(it) }
                    previewEglSurface = e.createWindowSurface(holder.surface)
                }
            }
            override fun surfaceDestroyed(holder: SurfaceHolder) {
                glHandler.post {
                    previewEglSurface?.let { egl?.destroySurface(it) }
                    previewEglSurface = null
                }
            }
        })
        // First run shows the designed permission screen; its Continue
        // button issues the system request.
        checkStorage()
    }

    override fun onResume() {
        super.onResume()
        if (hasPermissions()) {
            glHandler.post {
                if (egl != null && surfaceTexture != null && !cameraOpen) openCamera()
            }
        }
    }

    override fun onPause() {
        if (recording) stopRecording()
        closeCamera()
        super.onPause()
    }

    override fun onDestroy() {
        glHandler.post {
            surfaceTexture?.release(); surfaceTexture = null
            program?.release(); program = null
            previewEglSurface?.let { egl?.destroySurface(it) }
            egl?.release(); egl = null
        }
        glThread.quitSafely(); camThread.quitSafely()
        super.onDestroy()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_PERMS) {
            if (hasPermissions()) {
                permissionBox.animate().alpha(0f).setDuration(320)
                    .withEndAction { permissionBox.visibility = View.GONE }.start()
                glHandler.post { if (egl != null && surfaceTexture != null && !cameraOpen) openCamera() }
                setStatus("Ready. One take, two frames.")
            } else {
                setStatus("Camera and microphone permission are required.")
                toast("Both permissions are needed to record.")
            }
        }
    }

    private fun hasPermissions(): Boolean =
        checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED &&
        checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    // ------------------------------------------------------------------ UI

    // ------------------------------------------------------------- UI helpers

    private fun text(
        s: String, sizeSp: Float, color: Int, medium: Boolean = false,
        spacing: Float = 0f, gravity: Int = Gravity.CENTER
    ): TextView = TextView(this).apply {
        text = s; textSize = sizeSp; setTextColor(color)
        typeface = if (medium) Df.MEDIUM else Typeface.SANS_SERIF
        letterSpacing = spacing
        this.gravity = gravity
        includeFontPadding = false
    }

    /** Primary (gold) or glass pill action button with optional icon. */
    private fun actionButton(
        label: String, iconRes: Int?, primary: Boolean, danger: Boolean = false,
        onClick: () -> Unit
    ): FrameLayout {
        val box = FrameLayout(this).apply {
            background = if (primary) GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(Df.GOLD_BRIGHT, Df.GOLD)
            ).apply { cornerRadius = dp(999).toFloat() }
            else GlassDrawable(999f)
            isClickable = true
            pressable()
            setOnClickListener { onClick() }
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER
        }
        if (iconRes != null) {
            row.addView(ImageView(this).apply {
                setImageResource(iconRes)
                setColorFilter(
                    when {
                        primary -> Df.INK
                        danger -> Color.rgb(255, 105, 97)
                        else -> Color.WHITE
                    }
                )
            }, LinearLayout.LayoutParams(dp(18), dp(18)).apply { rightMargin = dp(7) })
        }
        row.addView(text(
            label, 13.5f,
            when {
                primary -> Df.INK
                danger -> Color.rgb(255, 105, 97)
                else -> Color.WHITE
            },
            medium = true, spacing = 0.02f
        ))
        box.addView(row, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
        return box
    }

    private fun buildUi() {
        // Edge-to-edge: preview runs under status/navigation bars.
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility =
            View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
            View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
            View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT

        val root = FrameLayout(this).apply { setBackgroundColor(Df.INK) }
        surfaceView = SurfaceView(this)
        root.addView(surfaceView, FrameLayout.LayoutParams(-1, -1))
        guideView = GuideView(this).apply { this.showGrid = this@MainActivity.showGrid }
        root.addView(guideView, FrameLayout.LayoutParams(-1, -1))
        attachTouchHandlers()

        flashView = View(this).apply {
            setBackgroundColor(Color.WHITE); alpha = 0f; visibility = View.GONE
        }
        root.addView(flashView, FrameLayout.LayoutParams(-1, -1))

        // Top scrim so glass controls stay legible over bright scenes.
        val topScrim = View(this).apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(Color.argb(120, 0, 0, 0), Color.argb(0, 0, 0, 0))
            )
            isClickable = false
        }
        root.addView(topScrim, FrameLayout.LayoutParams(-1, dp(150), Gravity.TOP))

        // ---- Top bar: format badge left, glass icon cluster right
        topBar = FrameLayout(this)
        badgeText = text("", 11.5f, Color.WHITE, medium = true, spacing = 0.06f).apply {
            background = GlassDrawable(999f)
            setPadding(dp(13), dp(7), dp(13), dp(7))
            fontFeatureSettings = "tnum"
        }
        topBar.addView(badgeText, FrameLayout.LayoutParams(-2, -2, Gravity.START or Gravity.CENTER_VERTICAL))

        val iconRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
        }
        torchButton = GlassIconButton(this, R.drawable.ic_torch).apply {
            setOnClickListener { toggleTorch() }
        }
        gridButton = GlassIconButton(this, R.drawable.ic_grid).apply {
            active = showGrid
            setOnClickListener { setGrid(!showGrid) }
        }
        promptButton = GlassIconButton(this, R.drawable.ic_prompt).apply {
            setOnClickListener { togglePrompter() }
        }
        settingsButton = GlassIconButton(this, R.drawable.ic_sliders).apply {
            setOnClickListener { showSettings(true) }
        }
        for (b in listOf(torchButton, gridButton, promptButton, settingsButton)) {
            iconRow.addView(b, LinearLayout.LayoutParams(dp(44), dp(44)).apply { leftMargin = dp(9) })
        }
        topBar.addView(iconRow, FrameLayout.LayoutParams(-2, -2, Gravity.END or Gravity.CENTER_VERTICAL))
        root.addView(topBar, FrameLayout.LayoutParams(-1, dp(56), Gravity.TOP)
            .apply { topMargin = dp(14); leftMargin = dp(16); rightMargin = dp(16) })

        // ---- REC timer pill, centred under the top bar
        timerPill = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER
            background = GlassDrawable(999f)
            setPadding(dp(13), dp(7), dp(15), dp(7))
            alpha = 0f; visibility = View.INVISIBLE
        }
        recDot = View(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL; setColor(Df.RED)
            }
        }
        timerPill.addView(recDot, LinearLayout.LayoutParams(dp(8), dp(8)).apply { rightMargin = dp(8) })
        timerText = text("00:00", 14f, Color.WHITE, medium = true, spacing = 0.04f).apply {
            fontFeatureSettings = "tnum"
        }
        timerPill.addView(timerText)
        root.addView(timerPill, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL)
            .apply { topMargin = dp(80) })

        // ---- Zoom pill
        zoomText = text("", 13f, Df.GOLD_BRIGHT, medium = true).apply {
            background = GlassDrawable(999f)
            setPadding(dp(14), dp(6), dp(14), dp(6))
            fontFeatureSettings = "tnum"
            alpha = 0f
        }
        root.addView(zoomText, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
            .apply { bottomMargin = dp(232) })

        // ---- Countdown
        countdownText = text("", 120f, Color.WHITE).apply {
            typeface = Df.LIGHT
            setShadowLayer(dp(24).toFloat(), 0f, dp(4).toFloat(), Color.argb(160, 0, 0, 0))
        }
        root.addView(countdownText, FrameLayout.LayoutParams(-1, -2, Gravity.CENTER))

        // ---- Teleprompter glass card (never burned into video)
        prompterBox = FrameLayout(this).apply {
            background = GlassDrawable(
                24f,
                top = Color.argb(150, 26, 26, 32),
                bottom = Color.argb(175, 10, 10, 14)
            )
            glassElevation(this@MainActivity, 24f)
            visibility = View.GONE
            clipToOutline = true
            setOnClickListener {
                prompterScrolling = !prompterScrolling
                prompterHint.text = if (prompterScrolling) "TAP TO PAUSE" else "TAP TO SCROLL"
                if (prompterScrolling) uiHandler.post(prompterRunnable)
            }
        }
        prompterText = TextView(this).apply {
            setTextColor(Color.WHITE); textSize = promptSize.toFloat()
            typeface = Df.MEDIUM
            setLineSpacing(0f, 1.35f)
            setPadding(dp(22), dp(34), dp(22), dp(30))
            text = prefs.getString("script", "") ?: ""
        }
        prompterBox.addView(prompterText, FrameLayout.LayoutParams(-1, -2))
        val promptHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(22), dp(13), dp(22), 0)
        }
        promptHeader.addView(microLabel(this, "TELEPROMPTER", Df.GOLD))
        prompterHint = microLabel(this, "TAP TO PAUSE", Df.WHITE_45).apply {
            gravity = Gravity.END
        }
        promptHeader.addView(prompterHint, LinearLayout.LayoutParams(0, -2, 1f))
        prompterBox.addView(promptHeader, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))
        // Fade edges so text melts into the glass.
        for ((gravity, flip) in listOf(Gravity.TOP to false, Gravity.BOTTOM to true)) {
            val fade = View(this).apply {
                background = GradientDrawable(
                    if (flip) GradientDrawable.Orientation.BOTTOM_TOP
                    else GradientDrawable.Orientation.TOP_BOTTOM,
                    intArrayOf(Color.argb(150, 12, 12, 16), Color.argb(0, 12, 12, 16))
                )
                isClickable = false
            }
            prompterBox.addView(fade, FrameLayout.LayoutParams(-1, dp(44), gravity))
        }
        root.addView(prompterBox, FrameLayout.LayoutParams(-1, dp(196), Gravity.TOP)
            .apply { topMargin = dp(128); leftMargin = dp(16); rightMargin = dp(16) })

        // ---- Bottom control deck
        val deck = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
            background = GlassDrawable(
                30f,
                top = Color.argb(120, 34, 34, 42),
                bottom = Color.argb(150, 12, 12, 16)
            )
            glassElevation(this@MainActivity, 30f)
            setPadding(dp(18), dp(14), dp(18), dp(18))
        }
        statusText = text(
            "One take — vertical and horizontal, saved as two files.",
            11.5f, Df.WHITE_45
        ).apply { maxLines = 2 }
        deck.addView(statusText, LinearLayout.LayoutParams(-1, -2))

        modeSeg = SegmentedControl(
            this, listOf("PHOTO", "VIDEO"), if (photoMode) 0 else 1
        ) { idx -> setPhotoMode(idx == 0) }
        deck.addView(modeSeg, LinearLayout.LayoutParams(dp(196), dp(40)).apply { topMargin = dp(12) })

        val controlsRow = FrameLayout(this)
        // Left: last-take thumbnail (pause takes its place while recording)
        thumbView = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = GlassDrawable(14f)
            clipToOutline = true
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, dp(14).toFloat())
                }
            }
            setImageResource(R.drawable.ic_launcher_foreground)
            setPadding(dp(6), dp(6), dp(6), dp(6))
            isClickable = true
            pressable()
            setOnClickListener {
                if (lastOutputs.isNotEmpty()) showReview()
                else toast("Your last take will appear here.")
            }
        }
        controlsRow.addView(thumbView, FrameLayout.LayoutParams(dp(52), dp(52), Gravity.START or Gravity.CENTER_VERTICAL))
        pauseButton = GlassIconButton(this, R.drawable.ic_pause, 52f).apply {
            visibility = View.INVISIBLE
            setOnClickListener { togglePause() }
        }
        controlsRow.addView(pauseButton, FrameLayout.LayoutParams(dp(52), dp(52), Gravity.START or Gravity.CENTER_VERTICAL))

        recordButton = RecordButton(this).apply {
            setOnClickListener { onRecordPressed() }
        }
        controlsRow.addView(recordButton, FrameLayout.LayoutParams(dp(80), dp(80), Gravity.CENTER))

        flipButton = GlassIconButton(this, R.drawable.ic_flip, 52f).apply {
            setOnClickListener { flipCamera() }
        }
        controlsRow.addView(flipButton, FrameLayout.LayoutParams(dp(52), dp(52), Gravity.END or Gravity.CENTER_VERTICAL))
        deck.addView(controlsRow, LinearLayout.LayoutParams(-1, dp(88)).apply { topMargin = dp(8) })

        root.addView(deck, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM)
            .apply { leftMargin = dp(14); rightMargin = dp(14); bottomMargin = dp(16) })
        bottomDeck = deck

        // ---- Floating toast pill
        toastPill = text("", 12.5f, Color.WHITE, medium = true).apply {
            background = GlassDrawable(
                999f,
                top = Color.argb(215, 40, 40, 48),
                bottom = Color.argb(225, 18, 18, 22)
            )
            setPadding(dp(18), dp(10), dp(18), dp(10))
            alpha = 0f; visibility = View.INVISIBLE
            glassElevation(this@MainActivity, 999f)
        }
        root.addView(toastPill, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
            .apply { bottomMargin = dp(252) })

        // ---- Settings sheet + scrim
        sheetScrim = View(this).apply {
            setBackgroundColor(Color.argb(140, 0, 0, 0))
            alpha = 0f; visibility = View.GONE
            setOnClickListener { showSettings(false) }
        }
        root.addView(sheetScrim, FrameLayout.LayoutParams(-1, -1))
        settingsPanel = buildSettingsPanel()
        root.addView(settingsPanel, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))

        // ---- Review + permission overlays
        reviewBox = buildReviewBox()
        root.addView(reviewBox, FrameLayout.LayoutParams(-1, -1))
        permissionBox = buildPermissionBox()
        root.addView(permissionBox, FrameLayout.LayoutParams(-1, -1))
        if (hasPermissions()) permissionBox.visibility = View.GONE

        // Respect notch / gesture-bar insets.
        root.setOnApplyWindowInsetsListener { _, insets ->
            val top = insets.systemWindowInsetTop
            val bottom = insets.systemWindowInsetBottom
            (topBar.layoutParams as FrameLayout.LayoutParams).topMargin = top + dp(10)
            (timerPill.layoutParams as FrameLayout.LayoutParams).topMargin = top + dp(76)
            (bottomDeck.layoutParams as FrameLayout.LayoutParams).bottomMargin = bottom + dp(14)
            topBar.requestLayout(); timerPill.requestLayout(); bottomDeck.requestLayout()
            insets
        }

        setContentView(root)
        refreshSegments()
        updateBadge()
    }

    private fun setGrid(on: Boolean) {
        showGrid = on
        prefs.edit().putBoolean("grid", on).apply()
        guideView.showGrid = on; guideView.invalidate()
        refreshSegments()
    }

    private fun refreshSegments() {
        if (::modeSeg.isInitialized) modeSeg.setSelected(if (photoMode) 0 else 1)
        if (::qualitySeg.isInitialized) qualitySeg.setSelected(if (quality720) 0 else 1)
        if (::fpsSeg.isInitialized) fpsSeg.setSelected(if (fps60) 1 else 0)
        if (::countdownSeg.isInitialized) countdownSeg.setSelected(
            when (countdownSec) { 3 -> 1; 10 -> 2; else -> 0 }
        )
        if (::gridToggle.isInitialized) gridToggle.setChecked(showGrid, animate = true)
        if (::promptToggle.isInitialized) promptToggle.setChecked(prompterVisible, animate = true)
        if (::gridButton.isInitialized) gridButton.active = showGrid
        if (::promptButton.isInitialized) promptButton.active = prompterVisible
        if (::torchButton.isInitialized) torchButton.active = torchOn
    }

    private fun showSettings(show: Boolean) {
        if (show) {
            refreshSegments(); checkStorage()
            sheetScrim.visibility = View.VISIBLE
            sheetScrim.animate().alpha(1f).setDuration(240).start()
            settingsPanel.visibility = View.VISIBLE
            settingsPanel.post {
                settingsPanel.translationY = settingsPanel.height.toFloat()
                settingsPanel.animate().translationY(0f).setDuration(420)
                    .setInterpolator(android.view.animation.DecelerateInterpolator(1.6f)).start()
            }
        } else {
            sheetScrim.animate().alpha(0f).setDuration(220)
                .withEndAction { sheetScrim.visibility = View.GONE }.start()
            settingsPanel.animate()
                .translationY(settingsPanel.height.toFloat()).setDuration(300)
                .setInterpolator(android.view.animation.AccelerateInterpolator(1.4f))
                .withEndAction { settingsPanel.visibility = View.GONE }.start()
        }
    }

    private fun sheetSection(title: String): LinearLayout {
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(microLabel(this, title), LinearLayout.LayoutParams(-1, -2)
            .apply { topMargin = dp(18); bottomMargin = dp(10) })
        return col
    }

    private fun toggleRow(label: String, toggle: GlassToggle): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            background = GlassDrawable(18f)
            setPadding(dp(16), dp(12), dp(14), dp(12))
        }
        row.addView(text(label, 14f, Color.WHITE, gravity = Gravity.START),
            LinearLayout.LayoutParams(0, -2, 1f))
        row.addView(toggle, LinearLayout.LayoutParams(dp(52), dp(32)))
        return row
    }

    private fun sliderRow(
        label: String, valueText: TextView, slider: GlassSlider
    ): LinearLayout {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GlassDrawable(18f)
            setPadding(dp(16), dp(12), dp(16), dp(8))
        }
        val head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
        }
        head.addView(text(label, 14f, Color.WHITE, gravity = Gravity.START),
            LinearLayout.LayoutParams(0, -2, 1f))
        head.addView(valueText)
        col.addView(head)
        col.addView(slider, LinearLayout.LayoutParams(-1, dp(40)))
        return col
    }

    private fun buildSettingsPanel(): LinearLayout {
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GlassDrawable(
                30f, top = Df.SHEET_TOP, bottom = Df.SHEET_BOTTOM,
                border = Color.argb(56, 255, 255, 255)
            )
            glassElevation(this@MainActivity, 30f)
            setPadding(dp(20), dp(10), dp(20), dp(26))
            visibility = View.GONE
            isClickable = true
        }
        // Grab handle
        val handle = View(this).apply {
            background = GradientDrawable().apply {
                cornerRadius = dp(999).toFloat()
                setColor(Color.argb(70, 255, 255, 255))
            }
        }
        panel.addView(handle, LinearLayout.LayoutParams(dp(42), dp(5)).apply {
            gravity = Gravity.CENTER_HORIZONTAL; bottomMargin = dp(14)
        })
        val header = FrameLayout(this)
        header.addView(text("Settings", 19f, Color.WHITE, medium = true, gravity = Gravity.START),
            FrameLayout.LayoutParams(-2, -2, Gravity.START or Gravity.CENTER_VERTICAL))
        val close = GlassIconButton(this, R.drawable.ic_close, 36f).apply {
            setOnClickListener { showSettings(false) }
        }
        header.addView(close, FrameLayout.LayoutParams(dp(36), dp(36), Gravity.END or Gravity.CENTER_VERTICAL))
        panel.addView(header, LinearLayout.LayoutParams(-1, dp(40)))

        val scroll = ScrollView(this).apply { isVerticalScrollBarEnabled = false }
        val body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(body)
        panel.addView(scroll, LinearLayout.LayoutParams(-1, -2))

        val capture = sheetSection("CAPTURE")
        qualitySeg = SegmentedControl(this, listOf("720p", "1080p"), if (quality720) 0 else 1) {
            setQuality(it == 0)
        }
        capture.addView(qualitySeg, LinearLayout.LayoutParams(-1, dp(44)))
        fpsSeg = SegmentedControl(this, listOf("30 FPS", "60 FPS"), if (fps60) 1 else 0) {
            setFps(it == 1)
        }
        capture.addView(fpsSeg, LinearLayout.LayoutParams(-1, dp(44)).apply { topMargin = dp(10) })
        body.addView(capture)

        val timer = sheetSection("COUNTDOWN")
        countdownSeg = SegmentedControl(
            this, listOf("OFF", "3 SEC", "10 SEC"),
            when (countdownSec) { 3 -> 1; 10 -> 2; else -> 0 }
        ) { setCountdown(intArrayOf(0, 3, 10)[it]) }
        timer.addView(countdownSeg, LinearLayout.LayoutParams(-1, dp(44)))
        body.addView(timer)

        val frame = sheetSection("FRAME")
        gridToggle = GlassToggle(this, showGrid) { setGrid(it) }
        frame.addView(toggleRow("Rule-of-thirds grid", gridToggle))
        body.addView(frame)

        val exposure = sheetSection("EXPOSURE")
        exposureValue = text("0.0", 12.5f, Df.GOLD_BRIGHT, medium = true).apply {
            fontFeatureSettings = "tnum"
        }
        exposureSlider = GlassSlider(this, -1f, 1f, 0f) { frac ->
            val range = aeCompRange
            exposureSteps = if (range != null) {
                val mid = (range.lower + range.upper) / 2f
                val half = (range.upper - range.lower) / 2f
                (mid + frac * half).toInt().coerceIn(range.lower, range.upper)
            } else (frac * 12).toInt()
            val ev = aeCompStep?.let {
                exposureSteps * it.numerator.toFloat() / it.denominator
            } ?: exposureSteps / 6f
            exposureValue.text = String.format(Locale.US, "%+.1f EV", ev)
            updateRepeatingRequest()
        }
        exposure.addView(sliderRow("Brightness", exposureValue, exposureSlider))
        body.addView(exposure)

        val prompter = sheetSection("TELEPROMPTER")
        val editRow = FrameLayout(this).apply {
            background = GlassDrawable(18f)
            setPadding(dp(16), dp(15), dp(14), dp(15))
            isClickable = true; pressable()
            setOnClickListener { editScript() }
        }
        editRow.addView(text("Edit script", 14f, Color.WHITE, gravity = Gravity.START),
            FrameLayout.LayoutParams(-2, -2, Gravity.START or Gravity.CENTER_VERTICAL))
        editRow.addView(ImageView(this).apply {
            setImageResource(R.drawable.ic_chevron); setColorFilter(Df.WHITE_45)
        }, FrameLayout.LayoutParams(dp(18), dp(18), Gravity.END or Gravity.CENTER_VERTICAL))
        prompter.addView(editRow, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) })
        promptToggle = GlassToggle(this, prompterVisible) { on ->
            if (on != prompterVisible) togglePrompter()
        }
        prompter.addView(toggleRow("Show overlay", promptToggle))
        val speedValue = text("$promptSpeed", 12.5f, Df.GOLD_BRIGHT, medium = true)
        val speedSlider = GlassSlider(this, 1f, 10f, promptSpeed.toFloat()) { v ->
            promptSpeed = v.toInt().coerceIn(1, 10)
            speedValue.text = "$promptSpeed"
            prefs.edit().putInt("promptSpeed", promptSpeed).apply()
        }
        prompter.addView(sliderRow("Scroll speed", speedValue, speedSlider),
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
        val sizeValue = text("$promptSize", 12.5f, Df.GOLD_BRIGHT, medium = true)
        val sizeSlider = GlassSlider(this, 14f, 38f, promptSize.toFloat()) { v ->
            promptSize = v.toInt().coerceIn(14, 38)
            sizeValue.text = "$promptSize"
            prompterText.textSize = promptSize.toFloat()
            prefs.edit().putInt("promptSize", promptSize).apply()
        }
        prompter.addView(sliderRow("Text size", sizeValue, sizeSlider),
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
        body.addView(prompter)

        body.addView(text(
            "DUALFRAME 2.1 · ONE TAKE, TWO FRAMES", 9.5f, Df.WHITE_25,
            medium = true, spacing = 0.24f
        ), LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(24) })
        return panel
    }

    private fun buildReviewBox(): FrameLayout {
        val box = FrameLayout(this).apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(Color.rgb(20, 20, 26), Df.INK)
            )
            visibility = View.GONE
            isClickable = true
        }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(20), dp(20), dp(20), dp(22))
        }
        col.addView(microLabel(this, "TAKE COMPLETE", Df.GOLD).apply { gravity = Gravity.CENTER })
        reviewTitle = text("", 12f, Df.WHITE_45).apply {
            fontFeatureSettings = "tnum"; maxLines = 1
        }
        col.addView(reviewTitle, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(7) })

        val card = FrameLayout(this).apply {
            background = GlassDrawable(26f)
            glassElevation(this@MainActivity, 26f)
            clipToOutline = true
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, dp(26).toFloat())
                }
            }
        }
        reviewVideo = VideoView(this).apply {
            setOnPreparedListener { it.isLooping = true; start() }
        }
        card.addView(reviewVideo, FrameLayout.LayoutParams(-1, -1))
        reviewPlayIcon = ImageView(this).apply {
            setImageResource(R.drawable.ic_play)
            setColorFilter(Color.WHITE)
            background = GlassDrawable(999f)
            setPadding(dp(20), dp(20), dp(20), dp(20))
            alpha = 0f
        }
        card.addView(reviewPlayIcon, FrameLayout.LayoutParams(dp(72), dp(72), Gravity.CENTER))
        card.setOnClickListener {
            if (reviewVideo.isPlaying) {
                reviewVideo.pause()
                reviewPlayIcon.animate().alpha(1f).setDuration(180).start()
            } else {
                reviewVideo.start()
                reviewPlayIcon.animate().alpha(0f).setDuration(180).start()
            }
        }
        col.addView(card, LinearLayout.LayoutParams(-1, 0, 1f).apply {
            topMargin = dp(18); bottomMargin = dp(18)
        })

        reviewSeg = SegmentedControl(
            this, listOf("9:16 VERTICAL", "16:9 HORIZONTAL"), 0, goldIndicator = true
        ) { showReviewFile(it == 0) }
        col.addView(reviewSeg, LinearLayout.LayoutParams(-1, dp(46)))

        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER
        }
        actions.addView(actionButton("Share both", R.drawable.ic_share, primary = true) {
            shareOutputs()
        }, LinearLayout.LayoutParams(0, dp(52), 1.25f).apply { rightMargin = dp(10) })
        actions.addView(actionButton("Delete", R.drawable.ic_trash, primary = false, danger = true) {
            deleteOutputs()
        }, LinearLayout.LayoutParams(0, dp(52), 1f).apply { rightMargin = dp(10) })
        actions.addView(actionButton("New take", R.drawable.ic_camera, primary = false) {
            hideReview()
        }, LinearLayout.LayoutParams(0, dp(52), 1f))
        col.addView(actions, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })

        box.addView(col, FrameLayout.LayoutParams(-1, -1))
        return box
    }

    private fun buildPermissionBox(): FrameLayout {
        val box = FrameLayout(this).apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(Color.rgb(24, 22, 28), Df.INK)
            )
            isClickable = true
        }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(34), dp(40), dp(34), dp(40))
        }
        col.addView(LogoMarkView(this), LinearLayout.LayoutParams(dp(104), dp(104)))
        col.addView(text("DualFrame", 30f, Color.WHITE, medium = true, spacing = 0.01f),
            LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(22) })
        col.addView(text(
            "One take. Vertical and horizontal,\nsaved as two finished files.",
            14.5f, Df.WHITE_70
        ).apply { setLineSpacing(0f, 1.45f) },
            LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(12) })

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GlassDrawable(24f)
            setPadding(dp(20), dp(18), dp(20), dp(18))
        }
        fun permRow(icon: Int, title: String, body: String): LinearLayout {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            }
            val chip = FrameLayout(this).apply { background = GlassDrawable(999f) }
            chip.addView(ImageView(this).apply {
                setImageResource(icon); setColorFilter(Df.GOLD_BRIGHT)
                setPadding(dp(11), dp(11), dp(11), dp(11))
            }, FrameLayout.LayoutParams(-1, -1))
            row.addView(chip, LinearLayout.LayoutParams(dp(44), dp(44)).apply { rightMargin = dp(14) })
            val texts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            texts.addView(text(title, 14.5f, Color.WHITE, medium = true, gravity = Gravity.START))
            texts.addView(text(body, 12.5f, Df.WHITE_45, gravity = Gravity.START)
                .apply { setLineSpacing(0f, 1.35f) },
                LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(3) })
            row.addView(texts, LinearLayout.LayoutParams(0, -2, 1f))
            return row
        }
        card.addView(permRow(R.drawable.ic_camera, "Camera",
            "Captures the single frame both formats are cut from."))
        val divider = View(this).apply { setBackgroundColor(Color.argb(28, 255, 255, 255)) }
        card.addView(divider, LinearLayout.LayoutParams(-1, dp(1)).apply {
            topMargin = dp(16); bottomMargin = dp(16); leftMargin = dp(58)
        })
        card.addView(permRow(R.drawable.ic_mic, "Microphone",
            "The same audio is written into both files."))
        col.addView(card, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(34) })

        col.addView(actionButton("Continue", null, primary = true) {
            requestPermissions(
                arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO), REQ_PERMS
            )
        }, LinearLayout.LayoutParams(-1, dp(56)).apply { topMargin = dp(26) })
        col.addView(text(
            "Nothing leaves your phone. Recordings save to your Gallery.",
            11.5f, Df.WHITE_45
        ), LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(16) })

        box.addView(col, FrameLayout.LayoutParams(-1, -2, Gravity.CENTER))
        return box
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
    private fun setStatus(s: String) = uiHandler.post { statusText.text = s }

    private fun updateBadge() {
        val q = if (quality720) "720p" else "1080p"
        val fpsNote = if (fps60 && actualFps < 60) "$actualFps fps (60 unsupported)" else "$actualFps fps"
        badgeText.text = "$q · $fpsNote"
    }

    private fun checkStorage() {
        try {
            val free = StatFs(Environment.getDataDirectory().path).availableBytes
            val gb = free / 1_000_000_000.0
            if (free < 1_000_000_000L) {
                setStatus(String.format(Locale.US,
                    "⚠ Low storage: %.1f GB free. Dual recording fills space quickly.", gb))
            }
        } catch (_: Exception) {}
    }

    private fun freeBytes(): Long = try {
        StatFs(Environment.getDataDirectory().path).availableBytes
    } catch (_: Exception) { Long.MAX_VALUE }

    // --------------------------------------------------------- Touch control

    private fun attachTouchHandlers() {
        val scaleDetector = ScaleGestureDetector(this,
            object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScale(detector: ScaleGestureDetector): Boolean {
                    zoomLevel = (zoomLevel * detector.scaleFactor).coerceIn(1f, maxZoom.coerceAtLeast(1f))
                    showZoom()
                    updateRepeatingRequest()
                    return true
                }
            })
        val gestureDetector = GestureDetector(this,
            object : GestureDetector.SimpleOnGestureListener() {
                override fun onDown(e: MotionEvent): Boolean = true
                override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                    tapToFocus(e.x, e.y); return true
                }
                override fun onDoubleTap(e: MotionEvent): Boolean {
                    zoomLevel = 1f; showZoom(); updateRepeatingRequest(); return true
                }
            })
        guideView.setOnTouchListener { _, event ->
            scaleDetector.onTouchEvent(event)
            if (!scaleDetector.isInProgress) gestureDetector.onTouchEvent(event)
            true
        }
    }

    private fun showZoom() {
        uiHandler.post {
            zoomText.text = String.format(Locale.US, "%.1f×", zoomLevel)
            zoomText.animate().cancel()
            zoomText.alpha = 1f
            uiHandler.removeCallbacks(zoomFade)
            uiHandler.postDelayed(zoomFade, 1200)
        }
    }
    private val zoomFade = Runnable {
        zoomText.animate().alpha(0f).setDuration(350).start()
    }

    /** Letterboxed upright-frame rectangle inside the guide view, in view px. */
    private fun frameRect(): FloatArray {
        val w = guideView.width.toFloat(); val h = guideView.height.toFloat()
        val a = uprightAspect()
        var vw = w; var vh = vw / a
        if (vh > h) { vh = h; vw = vh * a }
        val top = ((h - vh) / 2 - h * PREVIEW_SHIFT).coerceAtLeast(0f)
        return floatArrayOf((w - vw) / 2, top, vw, vh)
    }

    private fun tapToFocus(x: Float, y: Float) {
        val array = activeArray ?: return
        val (left, top, vw, vh) = frameRect()
        var u = ((x - left) / vw).coerceIn(0f, 1f)
        var v = ((y - top) / vh).coerceIn(0f, 1f)
        if (facingFront) u = 1f - u
        // Account for the current digital-zoom crop.
        val cropFrac = 1f / zoomLevel.coerceAtLeast(1f)
        u = (1f - cropFrac) / 2 + u * cropFrac
        v = (1f - cropFrac) / 2 + v * cropFrac
        // Upright frame coords -> sensor coords.
        val (sx, sy) = when (sensorOrientation) {
            90 -> Pair(v, 1f - u)
            180 -> Pair(1f - u, 1f - v)
            270 -> Pair(1f - v, u)
            else -> Pair(u, v)
        }
        val cx = (array.left + sx * array.width()).toInt()
        val cy = (array.top + sy * array.height()).toInt()
        val half = (min(array.width(), array.height()) / 16).coerceAtLeast(40)
        val rect = Rect(
            (cx - half).coerceIn(array.left, array.right - 1),
            (cy - half).coerceIn(array.top, array.bottom - 1),
            (cx + half).coerceIn(array.left + 1, array.right),
            (cy + half).coerceIn(array.top + 1, array.bottom)
        )
        focusRegions = arrayOf(MeteringRectangle(rect, MeteringRectangle.METERING_WEIGHT_MAX))
        tapFocusActive = true
        guideView.focusX = x; guideView.focusY = y
        guideView.focusUntilMs = System.currentTimeMillis() + 1400
        guideView.focusStartMs = System.currentTimeMillis()
        guideView.invalidate()
        uiHandler.postDelayed({ guideView.invalidate() }, 1450)
        // Fire AF trigger, then keep metering regions in the repeating request.
        val device = cameraDevice; val sess = captureSession; val surface = cameraSurface
        if (device != null && sess != null && surface != null) {
            try {
                val req = buildRequest(device, surface, afTrigger = true)
                sess.capture(req, null, camHandler)
            } catch (e: Exception) {
                Log.w(TAG, "AF trigger failed", e)
            }
        }
        updateRepeatingRequest()
        uiHandler.removeCallbacks(focusRevert)
        uiHandler.postDelayed(focusRevert, 4000)
    }

    // ------------------------------------------------------------ GL setup

    private fun initGl(previewSurface: Surface) {
        if (egl != null) {
            previewEglSurface?.let { egl?.destroySurface(it) }
            previewEglSurface = egl!!.createWindowSurface(previewSurface)
            if (hasPermissions() && !cameraOpen) openCamera()
            return
        }
        try {
            val core = EglCore()
            egl = core
            previewEglSurface = core.createWindowSurface(previewSurface)
            core.makeCurrent(previewEglSurface!!)
            program = GlProgram()
            val textures = IntArray(1)
            GLES20.glGenTextures(1, textures, 0)
            oesTextureId = textures[0]
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
            val st = SurfaceTexture(oesTextureId)
            st.setOnFrameAvailableListener({ glHandler.post { drawFrame() } }, glHandler)
            surfaceTexture = st
            if (hasPermissions()) openCamera() else setStatus("Grant camera and microphone permission to begin.")
        } catch (e: Exception) {
            Log.e(TAG, "GL init failed", e)
            setStatus("Graphics initialisation failed: ${e.message}")
        }
    }

    /** Runs on glHandler for every camera frame. */
    private fun drawFrame() {
        val core = egl ?: return
        val prog = program ?: return
        val st = surfaceTexture ?: return
        try {
            st.updateTexImage()
            st.getTransformMatrix(texMatrix)
        } catch (e: Exception) {
            Log.w(TAG, "updateTexImage failed", e); return
        }
        val mirror = facingFront
        // Preview: full upright frame letterboxed into the view.
        previewEglSurface?.let { surf ->
            core.makeCurrent(surf)
            GLES20.glClearColor(0f, 0f, 0f, 1f)
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
            val uprightAspect = uprightAspect()
            var vw = previewWidth; var vh = (previewWidth / uprightAspect).toInt()
            if (vh > previewHeight) { vh = previewHeight; vw = (previewHeight * uprightAspect).toInt() }
            val vx = (previewWidth - vw) / 2
            val vy = ((previewHeight - vh) / 2 + previewHeight * PREVIEW_SHIFT)
                .toInt().coerceIn(0, (previewHeight - vh).coerceAtLeast(0))
            GLES20.glViewport(vx, vy, vw, vh)
            prog.draw(oesTextureId, texMatrix, 1f, 1f, mirror)
            core.swapBuffers(surf)
        }
        // Photo capture: render both crops from this exact frame.
        if (pendingPhoto) {
            pendingPhoto = false
            capturePhotoFromGl(core, prog, mirror)
        }
        // Recording: same texture cropped two ways into the two encoders.
        val sess = session
        if (recording && sess != null) {
            val ts = st.timestamp
            if (sess.firstFrameTsNs == 0L) sess.firstFrameTsNs = ts
            sess.lastFrameTsNs = ts
            if (!paused) {
                if (sess.resumePending) {
                    sess.pausedAccumNs += (ts - sess.pauseStartTsNs).coerceAtLeast(0)
                    sess.resumePending = false
                }
                val ptsNs = (ts - sess.firstFrameTsNs - sess.pausedAccumNs).coerceAtLeast(0)
                for (enc in sess.videoEncoders) {
                    val eglSurf = enc.eglSurface ?: continue
                    core.makeCurrent(eglSurf)
                    GLES20.glViewport(0, 0, enc.width, enc.height)
                    GLES20.glClearColor(0f, 0f, 0f, 1f)
                    GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
                    val (cropX, cropY) = cropScale(enc.width.toFloat() / enc.height)
                    prog.draw(oesTextureId, texMatrix, cropX, cropY, mirror)
                    EGLExt.eglPresentationTimeANDROID(core.display, eglSurf, ptsNs)
                    core.swapBuffers(eglSurf)
                    enc.drain(endOfStream = false)
                }
            }
        }
    }

    /** Upright (portrait-held) aspect of the capture frame, e.g. 0.75 for 4:3. */
    private fun uprightAspect(): Float =
        min(captureSize.width, captureSize.height).toFloat() /
            maxOf(captureSize.width, captureSize.height).toFloat()

    /** Fraction of the upright frame retained to reach [targetAspect] by centre crop. */
    private fun cropScale(targetAspect: Float): Pair<Float, Float> {
        val a = uprightAspect()
        return if (targetAspect < a) Pair(targetAspect / a, 1f) else Pair(1f, a / targetAspect)
    }

    // --------------------------------------------------------------- Camera

    private data class CamChoice(val id: String, val size: Size, val chars: CameraCharacteristics)

    private fun chooseCamera(front: Boolean): CamChoice? {
        val cm = getSystemService(CameraManager::class.java)
        val wanted = if (front) CameraCharacteristics.LENS_FACING_FRONT
                     else CameraCharacteristics.LENS_FACING_BACK
        for (id in cm.cameraIdList) {
            val ch = cm.getCameraCharacteristics(id)
            if (ch.get(CameraCharacteristics.LENS_FACING) != wanted) continue
            val map = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: continue
            val sizes = map.getOutputSizes(SurfaceTexture::class.java) ?: continue
            // Prefer the largest 4:3 size up to 1920x1440; fall back gracefully.
            val fourThree = sizes.filter {
                abs(it.width * 3 - it.height * 4) <= 8 && it.width >= it.height
            }.sortedByDescending { it.width.toLong() * it.height }
            var pool = fourThree.filter { it.width <= 1920 }.ifEmpty { fourThree }
            if (fps60) {
                // For 60 fps, prefer sizes whose stream can actually sustain it.
                val fast = pool.filter { s ->
                    val minDur = try {
                        map.getOutputMinFrameDuration(SurfaceTexture::class.java, s)
                    } catch (_: Exception) { 0L }
                    minDur in 1..16_700_000L
                }
                if (fast.isNotEmpty()) pool = fast
            }
            val chosen = pool.firstOrNull()
                ?: sizes.filter { it.width >= it.height }
                    .minByOrNull { abs(it.width - 1920) + abs(it.height - 1440) }
                ?: continue
            return CamChoice(id, chosen, ch)
        }
        return null
    }

    /** Picks an AE FPS range from the device list; sets actualFps honestly. */
    private fun pickFpsRange(chars: CameraCharacteristics): Range<Int>? {
        val ranges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
            ?: return null
        if (fps60) {
            val at60 = ranges.filter { it.upper >= 60 }
            val best = at60.firstOrNull { it.lower == 60 && it.upper == 60 }
                ?: at60.maxByOrNull { it.lower }
            if (best != null) { actualFps = 60; return best }
        }
        val at30 = ranges.filter { it.lower <= 30 && it.upper >= 30 }
        val best30 = at30.firstOrNull { it.lower == 30 && it.upper == 30 }
            ?: at30.filter { it.upper == 30 }.maxByOrNull { it.lower }
            ?: at30.minByOrNull { it.upper }
            ?: ranges.maxByOrNull { it.upper }
        actualFps = best30?.upper?.coerceAtMost(30) ?: 30
        return best30
    }

    private fun openCamera() {
        if (!hasPermissions() || cameraOpen) return
        val chosen = chooseCamera(facingFront) ?: run {
            setStatus("No ${if (facingFront) "front" else "back"} camera found."); return
        }
        captureSize = chosen.size
        val ch = chosen.chars
        activeArray = ch.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
        maxZoom = ch.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 1f
        sensorOrientation = ch.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        flashAvailable = ch.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
        aeCompRange = ch.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)
        aeCompStep = ch.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)
        fpsRange = pickFpsRange(ch)
        if (facingFront) torchOn = false
        uiHandler.post {
            torchButton.visibility =
                if (!facingFront && flashAvailable) View.VISIBLE else View.GONE
            torchButton.active = torchOn
            updateBadge()
            if (fps60 && actualFps < 60) {
                setStatus("This camera does not offer 60 fps here; recording at $actualFps fps.")
            }
        }
        val st = surfaceTexture ?: return
        st.setDefaultBufferSize(captureSize.width, captureSize.height)
        guideView.uprightAspect = uprightAspect()
        uiHandler.post { guideView.invalidate() }
        val cm = getSystemService(CameraManager::class.java)
        try {
            cm.openCamera(chosen.id, object : CameraDevice.StateCallback() {
                override fun onOpened(device: CameraDevice) {
                    cameraDevice = device; cameraOpen = true
                    createSession(device)
                }
                override fun onDisconnected(device: CameraDevice) {
                    device.close(); cameraOpen = false; cameraDevice = null
                }
                override fun onError(device: CameraDevice, error: Int) {
                    device.close(); cameraOpen = false; cameraDevice = null
                    setStatus("Camera error $error")
                }
            }, camHandler)
        } catch (e: SecurityException) {
            setStatus("Camera permission denied.")
        } catch (e: Exception) {
            Log.e(TAG, "openCamera failed", e); setStatus("Could not open camera: ${e.message}")
        }
    }

    private fun cropRegion(): Rect? {
        val array = activeArray ?: return null
        if (zoomLevel <= 1.001f) return null
        val w = (array.width() / zoomLevel).toInt().coerceAtLeast(16)
        val h = (array.height() / zoomLevel).toInt().coerceAtLeast(16)
        val left = array.left + (array.width() - w) / 2
        val top = array.top + (array.height() - h) / 2
        return Rect(left, top, left + w, top + h)
    }

    private fun buildRequest(
        device: CameraDevice, surface: Surface, afTrigger: Boolean = false
    ): CaptureRequest {
        return device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
            addTarget(surface)
            set(
                CaptureRequest.CONTROL_AF_MODE,
                if (tapFocusActive) CaptureRequest.CONTROL_AF_MODE_AUTO
                else CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO
            )
            set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
            fpsRange?.let { set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it) }
            cropRegion()?.let { set(CaptureRequest.SCALER_CROP_REGION, it) }
            val range = aeCompRange
            if (range != null && exposureSteps != 0) {
                set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION,
                    exposureSteps.coerceIn(range.lower, range.upper))
            }
            if (torchOn && !facingFront && flashAvailable) {
                set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_TORCH)
            }
            focusRegions?.let { regions ->
                set(CaptureRequest.CONTROL_AF_REGIONS, regions)
                set(CaptureRequest.CONTROL_AE_REGIONS, regions)
            }
            if (afTrigger) {
                set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START)
            }
        }.build()
    }

    private fun updateRepeatingRequest() {
        val device = cameraDevice ?: return
        val sess = captureSession ?: return
        val surface = cameraSurface ?: return
        try {
            sess.setRepeatingRequest(buildRequest(device, surface), null, camHandler)
        } catch (e: Exception) {
            Log.w(TAG, "updateRepeatingRequest failed", e)
        }
    }

    private fun createSession(device: CameraDevice) {
        val st = surfaceTexture ?: return
        val surface = Surface(st)
        cameraSurface = surface
        try {
            @Suppress("DEPRECATION")
            device.createCaptureSession(listOf(surface), object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(sess: CameraCaptureSession) {
                    captureSession = sess
                    updateRepeatingRequest()
                }
                override fun onConfigureFailed(sess: CameraCaptureSession) {
                    setStatus("Camera session configuration failed.")
                }
            }, camHandler)
        } catch (e: Exception) {
            Log.e(TAG, "createCaptureSession failed", e)
        }
    }

    private fun closeCamera() {
        try { captureSession?.close() } catch (_: Exception) {}
        captureSession = null
        try { cameraDevice?.close() } catch (_: Exception) {}
        cameraDevice = null; cameraOpen = false
    }

    private fun flipCamera() {
        if (recording) { toast("Stop recording before flipping."); return }
        facingFront = !facingFront
        zoomLevel = 1f
        focusRegions = null; tapFocusActive = false
        closeCamera()
        glHandler.postDelayed({ openCamera() }, 150)
    }

    // ------------------------------------------------------------- Settings

    private fun setQuality(q720: Boolean) {
        if (recording) { toast("Stop recording to change quality."); refreshSegments(); return }
        quality720 = q720
        prefs.edit().putBoolean("quality720", q720).apply()
        refreshSegments(); updateBadge()
    }

    private fun setFps(use60: Boolean) {
        if (recording) { toast("Stop recording to change frame rate."); refreshSegments(); return }
        if (fps60 == use60) { refreshSegments(); return }
        fps60 = use60
        prefs.edit().putBoolean("fps60", use60).apply()
        refreshSegments()
        // Capture size / FPS range may change: reopen the camera.
        closeCamera()
        glHandler.postDelayed({ openCamera() }, 150)
    }

    private fun setCountdown(sec: Int) {
        countdownSec = sec
        prefs.edit().putInt("countdown", sec).apply()
        refreshSegments()
    }

    private fun setPhotoMode(photo: Boolean) {
        if (recording) { toast("Stop recording first."); refreshSegments(); return }
        photoMode = photo
        recordButton.state =
            if (photo) RecordButton.State.PHOTO else RecordButton.State.VIDEO_IDLE
        setStatus(
            if (photo) "Photo mode: one tap saves both 9:16 and 16:9 stills."
            else "One take. Vertical 9:16 and horizontal 16:9, saved as two files."
        )
        refreshSegments()
    }

    private fun toggleTorch() {
        if (facingFront || !flashAvailable) { toast("Torch is back-camera only."); return }
        torchOn = !torchOn
        torchButton.active = torchOn
        updateRepeatingRequest()
    }

    private fun togglePrompter() {
        prompterVisible = !prompterVisible
        if (prompterVisible) {
            prompterBox.visibility = View.VISIBLE
            prompterBox.alpha = 0f
            prompterBox.translationY = -dp(14).toFloat()
            prompterBox.animate().alpha(1f).translationY(0f).setDuration(320)
                .setInterpolator(android.view.animation.DecelerateInterpolator(1.5f)).start()
        } else {
            prompterBox.animate().alpha(0f).translationY(-dp(10).toFloat()).setDuration(220)
                .withEndAction { prompterBox.visibility = View.GONE }.start()
        }
        refreshSegments()
        if (prompterVisible) {
            if ((prompterText.text?.length ?: 0) == 0) {
                prompterText.text = "No script yet. Open settings and choose " +
                    "Edit script, then tap here to start or pause scrolling."
            }
            prompterOffset = 0f
            prompterText.translationY = 0f
            prompterScrolling = true
            uiHandler.post(prompterRunnable)
        } else {
            prompterScrolling = false
        }
    }

    private fun editScript() {
        val input = EditText(this).apply {
            setText(prefs.getString("script", "") ?: "")
            hint = "Paste or type your script…"
            setHintTextColor(Df.WHITE_45)
            setTextColor(Color.WHITE)
            textSize = 15f
            setLineSpacing(0f, 1.4f)
            background = GlassDrawable(16f)
            setPadding(dp(16), dp(14), dp(16), dp(14))
            minLines = 6
            gravity = Gravity.TOP
        }
        val wrap = FrameLayout(this).apply {
            setPadding(dp(20), dp(10), dp(20), dp(4))
            addView(input, FrameLayout.LayoutParams(-1, -2))
        }
        AlertDialog.Builder(this, R.style.DfDialog)
            .setTitle("Teleprompter script")
            .setView(wrap)
            .setPositiveButton("Save") { _, _ ->
                val script = input.text.toString()
                prefs.edit().putString("script", script).apply()
                prompterText.text = script
                prompterOffset = 0f; prompterText.translationY = 0f
                if (!prompterVisible) togglePrompter()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // ------------------------------------------------------------ Recording

    private fun onRecordPressed() {
        if (photoMode) {
            if (!cameraOpen) { toast("Camera is not ready yet."); return }
            pendingPhoto = true
            flashView.visibility = View.VISIBLE
            flashView.alpha = 0.85f
            flashView.animate().alpha(0f).setDuration(220)
                .withEndAction { flashView.visibility = View.GONE }.start()
            return
        }
        if (recording) { stopRecording(); return }
        if (countingDown) {
            countingDown = false
            countdownText.text = ""
            setStatus("Countdown cancelled.")
            return
        }
        if (countdownSec > 0) {
            countingDown = true
            var remaining = countdownSec
            showCountdown(remaining)
            val tick = object : Runnable {
                override fun run() {
                    if (!countingDown) return
                    remaining--
                    if (remaining <= 0) {
                        countingDown = false
                        countdownText.text = ""
                        startRecording()
                    } else {
                        showCountdown(remaining)
                        uiHandler.postDelayed(this, 1000)
                    }
                }
            }
            uiHandler.postDelayed(tick, 1000)
        } else {
            startRecording()
        }
    }

    private fun showCountdown(n: Int) {
        countdownText.text = n.toString()
        countdownText.alpha = 0f
        countdownText.scaleX = 1.35f; countdownText.scaleY = 1.35f
        countdownText.animate().alpha(1f).scaleX(1f).scaleY(1f)
            .setDuration(420)
            .setInterpolator(android.view.animation.DecelerateInterpolator(1.8f))
            .withEndAction {
                countdownText.animate().alpha(0.25f).setDuration(480).start()
            }.start()
        recordButton.performHapticFeedback(
            android.view.HapticFeedbackConstants.KEYBOARD_TAP
        )
    }

    private fun startRecording() {
        if (!hasPermissions()) {
            requestPermissions(arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO), REQ_PERMS)
            return
        }
        if (!cameraOpen || egl == null) { toast("Camera is not ready yet."); return }
        if (stopping) return
        if (freeBytes() < 150_000_000L) {
            setStatus("⚠ Almost out of storage — free space before recording.")
            toast("Low storage.")
            return
        }
        try {
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val vertical = createOutput("DualFrame_${stamp}_vertical_9x16.mp4")
            val horizontal = createOutput("DualFrame_${stamp}_horizontal_16x9.mp4")
            val (vw, vh, hw, hh, bitRate) = if (quality720) {
                intArrayOf(720, 1280, 1280, 720, if (actualFps >= 60) 8_000_000 else 6_000_000)
            } else {
                intArrayOf(1080, 1920, 1920, 1080, if (actualFps >= 60) 16_000_000 else 12_000_000)
            }
            val encV = VideoEncoder(vw, vh, bitRate, actualFps, vertical)
            val encH = VideoEncoder(hw, hh, bitRate, actualFps, horizontal)
            val audio = AudioEncoder(listOf(vertical, horizontal))
            val sess = RecordingSession(listOf(encV, encH), audio, listOf(vertical, horizontal))
            session = sess
            // Encoder EGL surfaces must be created on the GL thread.
            val latch = CountDownLatch(1)
            glHandler.post {
                try {
                    val core = egl!!
                    for (enc in sess.videoEncoders) {
                        enc.eglSurface = core.createWindowSurface(enc.inputSurface)
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "encoder EGL surface failed", e)
                } finally { latch.countDown() }
            }
            if (!latch.await(3, TimeUnit.SECONDS)) throw IllegalStateException("GL thread timeout")
            audio.start()
            paused = false
            pausedAccumMs = 0L
            recording = true
            recordStartMs = System.currentTimeMillis()
            uiHandler.post {
                recordButton.state = RecordButton.State.RECORDING
                pauseButton.setIcon(R.drawable.ic_pause)
                pauseButton.visibility = View.VISIBLE
                thumbView.visibility = View.INVISIBLE
                timerText.text = "00:00"
                timerPill.visibility = View.VISIBLE
                timerPill.animate().alpha(1f).setDuration(260).start()
                uiHandler.post(timerRunnable)
                statusText.text = "Recording both frames — pinch to zoom, tap to focus."
            }
        } catch (e: Exception) {
            Log.e(TAG, "startRecording failed", e)
            session?.releaseAll(); session = null; recording = false
            setStatus("Could not start recording: ${e.message}")
        }
    }

    private fun togglePause() {
        val sess = session ?: return
        if (!recording) return
        if (!paused) {
            paused = true
            sess.audio.paused = true
            sess.pauseStartTsNs = sess.lastFrameTsNs
            pauseStartMs = System.currentTimeMillis()
            pauseButton.setIcon(R.drawable.ic_play)
            recordButton.state = RecordButton.State.PAUSED
            setStatus("Paused. Both files hold here; resume continues the same take.")
        } else {
            paused = false
            sess.audio.paused = false
            sess.resumePending = true
            pausedAccumMs += System.currentTimeMillis() - pauseStartMs
            pauseButton.setIcon(R.drawable.ic_pause)
            recordButton.state = RecordButton.State.RECORDING
            setStatus("Recording both frames…")
        }
    }

    private fun stopRecording() {
        val sess = session ?: return
        if (stopping) return
        stopping = true
        recording = false
        paused = false
        uiHandler.post {
            recordButton.state =
                if (photoMode) RecordButton.State.PHOTO else RecordButton.State.VIDEO_IDLE
            timerPill.animate().alpha(0f).setDuration(240)
                .withEndAction { timerPill.visibility = View.INVISIBLE }.start()
            pauseButton.visibility = View.INVISIBLE
            thumbView.visibility = View.VISIBLE
            statusText.text = "Saving both files…"
        }
        Thread {
            var ok = true
            try {
                sess.audio.stopAndDrain()
                for (enc in sess.videoEncoders) {
                    try { enc.signalEndOfStream() } catch (_: Exception) {}
                    enc.drain(endOfStream = true)
                }
                // Destroy encoder EGL surfaces on the GL thread.
                val latch = CountDownLatch(1)
                glHandler.post {
                    for (enc in sess.videoEncoders) {
                        enc.eglSurface?.let { egl?.destroySurface(it) }
                        enc.eglSurface = null
                    }
                    latch.countDown()
                }
                latch.await(3, TimeUnit.SECONDS)
                for (out in sess.outputs) ok = out.finish(this) && ok
            } catch (e: Exception) {
                Log.e(TAG, "stopRecording failed", e); ok = false
            } finally {
                sess.releaseAll()
                session = null; stopping = false
                lastOutputs = sess.outputs
                val names = sess.outputs.joinToString("\n") { it.displayName }
                setStatus(
                    if (ok) "Saved to Movies/DualFrame:\n$names"
                    else "Recording stopped, but a file may be incomplete:\n$names"
                )
                if (ok && sess.outputs.all { it.uri != null }) {
                    uiHandler.post { showReview() }
                }
                checkStorage()
            }
        }.start()
    }

    // ---------------------------------------------------------------- Photo

    /** Runs on glHandler with the current camera frame bound. */
    private fun capturePhotoFromGl(core: EglCore, prog: GlProgram, mirror: Boolean) {
        try {
            previewEglSurface?.let { core.makeCurrent(it) }
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val (vw, vh, hw, hh) = if (quality720) {
                intArrayOf(720, 1280, 1280, 720)
            } else {
                intArrayOf(1080, 1920, 1920, 1080)
            }
            val names = mutableListOf<String>()
            for ((w, h, suffix) in listOf(
                Triple(vw, vh, "vertical_9x16"), Triple(hw, hh, "horizontal_16x9")
            )) {
                val (cropX, cropY) = cropScale(w.toFloat() / h)
                val bmp = renderCropToBitmap(prog, w, h, cropX, cropY, mirror)
                val name = "DualFrame_${stamp}_$suffix.jpg"
                saveJpeg(bmp, name)
                bmp.recycle()
                names.add(name)
            }
            setStatus("Saved to Pictures/DualFrame:\n" + names.joinToString("\n"))
        } catch (e: Exception) {
            Log.e(TAG, "photo capture failed", e)
            setStatus("Photo capture failed: ${e.message}")
        }
    }

    private fun renderCropToBitmap(
        prog: GlProgram, w: Int, h: Int, cropX: Float, cropY: Float, mirror: Boolean
    ): Bitmap {
        val fbo = IntArray(1); val tex = IntArray(1)
        GLES20.glGenFramebuffers(1, fbo, 0)
        GLES20.glGenTextures(1, tex, 0)
        try {
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex[0])
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexImage2D(
                GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, w, h, 0,
                GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null
            )
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo[0])
            GLES20.glFramebufferTexture2D(
                GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0,
                GLES20.GL_TEXTURE_2D, tex[0], 0
            )
            check(GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER) ==
                GLES20.GL_FRAMEBUFFER_COMPLETE) { "FBO incomplete" }
            GLES20.glViewport(0, 0, w, h)
            GLES20.glClearColor(0f, 0f, 0f, 1f)
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
            prog.draw(oesTextureId, texMatrix, cropX, cropY, mirror)
            val buffer = ByteBuffer.allocateDirect(w * h * 4).order(ByteOrder.nativeOrder())
            GLES20.glReadPixels(0, 0, w, h, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, buffer)
            // GL rows are bottom-up; flip into bitmap order.
            val flipped = ByteBuffer.allocateDirect(w * h * 4).order(ByteOrder.nativeOrder())
            val row = ByteArray(w * 4)
            for (y in h - 1 downTo 0) {
                buffer.position(y * w * 4)
                buffer.get(row)
                flipped.put(row)
            }
            flipped.position(0)
            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            bmp.copyPixelsFromBuffer(flipped)
            return bmp
        } finally {
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
            GLES20.glDeleteFramebuffers(1, fbo, 0)
            GLES20.glDeleteTextures(1, tex, 0)
        }
    }

    private fun saveJpeg(bmp: Bitmap, displayName: String) {
        if (Build.VERSION.SDK_INT >= 29) {
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, displayName)
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/DualFrame")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            val uri = contentResolver.insert(
                MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values
            ) ?: throw IllegalStateException("MediaStore insert failed")
            contentResolver.openOutputStream(uri)?.use { out ->
                bmp.compress(Bitmap.CompressFormat.JPEG, 92, out)
            } ?: throw IllegalStateException("Could not open photo output")
            val done = ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }
            contentResolver.update(uri, done, null, null)
        } else {
            val dir = File(getExternalFilesDir(Environment.DIRECTORY_PICTURES), "DualFrame")
                .apply { mkdirs() }
            File(dir, displayName).outputStream().use { out ->
                bmp.compress(Bitmap.CompressFormat.JPEG, 92, out)
            }
        }
    }

    // --------------------------------------------------------------- Review

    private fun showReview() {
        reviewBox.visibility = View.VISIBLE
        reviewBox.alpha = 0f
        reviewBox.translationY = dp(26).toFloat()
        reviewBox.animate().alpha(1f).translationY(0f).setDuration(380)
            .setInterpolator(android.view.animation.DecelerateInterpolator(1.5f)).start()
        reviewPlayIcon.alpha = 0f
        showReviewFile(true)
        updateThumbnail()
    }

    private fun updateThumbnail() {
        val uri = lastOutputs.firstOrNull()?.uri ?: return
        if (Build.VERSION.SDK_INT >= 29) {
            Thread {
                try {
                    val bmp = contentResolver.loadThumbnail(uri, android.util.Size(240, 240), null)
                    uiHandler.post {
                        thumbView.setImageBitmap(bmp)
                        thumbView.setPadding(0, 0, 0, 0)
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "thumbnail failed", e)
                }
            }.start()
        }
    }

    private fun showReviewFile(vertical: Boolean) {
        reviewShowingVertical = vertical
        if (::reviewSeg.isInitialized) reviewSeg.setSelected(if (vertical) 0 else 1)
        reviewPlayIcon.alpha = 0f
        val out = lastOutputs.getOrNull(if (vertical) 0 else 1) ?: return
        reviewTitle.text = out.displayName
        out.uri?.let { uri ->
            reviewVideo.stopPlayback()
            reviewVideo.setVideoURI(uri)
            reviewVideo.start()
        }
    }

    private fun hideReview() {
        reviewVideo.stopPlayback()
        reviewBox.animate().alpha(0f).translationY(dp(18).toFloat()).setDuration(260)
            .withEndAction {
                reviewBox.visibility = View.GONE
                reviewBox.translationY = 0f
            }.start()
    }

    private fun shareOutputs() {
        val uris = ArrayList(lastOutputs.mapNotNull { it.uri })
        if (uris.isEmpty()) { toast("Files are in Movies/DualFrame."); return }
        val intent = Intent(Intent.ACTION_SEND_MULTIPLE).apply {
            type = "video/mp4"
            putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(intent, "Share both frames"))
    }

    private fun deleteOutputs() {
        AlertDialog.Builder(this, R.style.DfDialog)
            .setTitle("Delete both files?")
            .setMessage("The vertical and horizontal recordings from this take will be removed.")
            .setPositiveButton("Delete") { _, _ ->
                reviewVideo.stopPlayback()
                var deleted = 0
                for (out in lastOutputs) {
                    out.uri?.let { uri ->
                        try { deleted += contentResolver.delete(uri, null, null) }
                        catch (e: Exception) { Log.w(TAG, "delete failed", e) }
                    }
                }
                lastOutputs = emptyList()
                hideReview()
                setStatus(if (deleted > 0) "Take deleted." else "Could not delete; check Gallery.")
            }
            .setNegativeButton("Keep", null)
            .show()
    }

    // -------------------------------------------------------------- Outputs

    private fun createOutput(displayName: String): OutputFile {
        return if (Build.VERSION.SDK_INT >= 29) {
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, displayName)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/DualFrame")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
            val uri = contentResolver.insert(
                MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values
            ) ?: throw IllegalStateException("MediaStore insert failed")
            val pfd = contentResolver.openFileDescriptor(uri, "rw")
                ?: throw IllegalStateException("Could not open output file")
            OutputFile(displayName, uri, pfd, MediaMuxer(pfd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4))
        } else {
            val dir = File(getExternalFilesDir(Environment.DIRECTORY_MOVIES), "DualFrame").apply { mkdirs() }
            val file = File(dir, displayName)
            OutputFile(displayName, null, null,
                MediaMuxer(file.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4))
        }
    }

    private val toastHide = Runnable {
        toastPill.animate().alpha(0f).translationY(dp(8).toFloat()).setDuration(260)
            .withEndAction { toastPill.visibility = View.INVISIBLE }.start()
    }

    private fun toast(s: String) = uiHandler.post {
        toastPill.text = s
        toastPill.visibility = View.VISIBLE
        toastPill.translationY = dp(10).toFloat()
        toastPill.animate().cancel()
        toastPill.animate().alpha(1f).translationY(0f).setDuration(300)
            .setInterpolator(android.view.animation.DecelerateInterpolator(1.6f)).start()
        uiHandler.removeCallbacks(toastHide)
        uiHandler.postDelayed(toastHide, 2600)
    }
}

/**
 * Crop-guide overlay (2.1): hairline gold 9:16 + white 16:9 frames with
 * corner ticks and micro labels, a subtle scrim outside the vertical crop
 * (pro-camera style), optional thirds grid, animated focus ring.
 */
class GuideView(context: android.content.Context) : View(context) {
    var uprightAspect: Float = 0.75f
    var showGrid: Boolean = false
    var focusX: Float = -1f
    var focusY: Float = -1f
    var focusUntilMs: Long = 0L
    var focusStartMs: Long = 0L

    private val d get() = resources.displayMetrics.density
    private val scrim = Paint().apply { color = Color.argb(64, 4, 4, 6) }
    private val goldLine = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(215, 201, 164, 92); style = Paint.Style.STROKE
    }
    private val whiteLine = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(150, 255, 255, 255); style = Paint.Style.STROKE
    }
    private val tickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND
    }
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(64, 255, 255, 255); style = Paint.Style.STROKE
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Df.MEDIUM; letterSpacing = 0.14f
        setShadowLayer(6f, 0f, 1f, Color.argb(170, 0, 0, 0))
    }
    private val focusPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Df.GOLD_BRIGHT; style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND
    }

    private fun cornerTicks(
        canvas: Canvas, l: Float, t: Float, r: Float, b: Float,
        color: Int, len: Float, widthPx: Float
    ) {
        tickPaint.color = color; tickPaint.strokeWidth = widthPx
        val rad = 10f * d
        // Four L-shaped corner brackets with rounded joins.
        val path = android.graphics.Path()
        path.moveTo(l, t + len); path.lineTo(l, t + rad)
        path.quadTo(l, t, l + rad, t); path.lineTo(l + len, t)
        path.moveTo(r - len, t); path.lineTo(r - rad, t)
        path.quadTo(r, t, r, t + rad); path.lineTo(r, t + len)
        path.moveTo(r, b - len); path.lineTo(r, b - rad)
        path.quadTo(r, b, r - rad, b); path.lineTo(r - len, b)
        path.moveTo(l + len, b); path.lineTo(l + rad, b)
        path.quadTo(l, b, l, b - rad); path.lineTo(l, b - len)
        canvas.drawPath(path, tickPaint)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        var vw = width.toFloat(); var vh = vw / uprightAspect
        if (vh > height) { vh = height.toFloat(); vw = vh * uprightAspect }
        val left = (width - vw) / 2
        val top = ((height - vh) / 2 - height * PREVIEW_SHIFT).coerceAtLeast(0f)

        // 9:16 crop: full height, narrower width. 16:9: full width.
        val vW = vh * (9f / 16f)
        val vL = left + (vw - vW) / 2; val vR = vL + vW
        val hH = vw * (9f / 16f)
        val hT = top + (vh - hH) / 2; val hB = hT + hH

        // Scrim outside the vertical frame so the Reel crop reads first;
        // the horizontal frame stays visible through it.
        canvas.drawRect(left, top, vL, top + vh, scrim)
        canvas.drawRect(vR, top, left + vw, top + vh, scrim)
        // Letterbox bars above/below the upright frame.
        if (top > 0) {
            canvas.drawRect(0f, 0f, width.toFloat(), top, scrim)
            canvas.drawRect(0f, top + vh, width.toFloat(), height.toFloat(), scrim)
        }

        goldLine.strokeWidth = 1.1f * d
        whiteLine.strokeWidth = 1f * d
        canvas.drawRect(vL, top, vR, top + vh, goldLine)
        canvas.drawRect(left, hT, left + vw, hB, whiteLine)
        cornerTicks(canvas, vL, top, vR, top + vh,
            Color.argb(255, 226, 194, 130), 26f * d, 2.4f * d)
        cornerTicks(canvas, left, hT, left + vw, hB,
            Color.argb(220, 255, 255, 255), 22f * d, 2f * d)

        labelPaint.textSize = 10.5f * d
        labelPaint.color = Df.GOLD_BRIGHT
        canvas.drawText("9:16", vL + 12f * d, top + 22f * d, labelPaint)
        labelPaint.color = Color.argb(220, 255, 255, 255)
        canvas.drawText("16:9", left + 12f * d, hT + 22f * d, labelPaint)

        if (showGrid) {
            gridPaint.strokeWidth = 0.8f * d
            for (i in 1..2) {
                val gx = vL + vW * i / 3f
                canvas.drawLine(gx, top, gx, top + vh, gridPaint)
                val gy = top + vh * i / 3f
                canvas.drawLine(vL, gy, vR, gy, gridPaint)
                val hy = hT + hH * i / 3f
                canvas.drawLine(left, hy, left + vw, hy, gridPaint)
                val hx = left + vw * i / 3f
                canvas.drawLine(hx, hT, hx, hB, gridPaint)
            }
        }

        val now = System.currentTimeMillis()
        if (focusX >= 0 && now < focusUntilMs) {
            val age = (now - focusStartMs).coerceAtLeast(0)
            // Ring settles in (scale 1.35 -> 1) then fades out at the end.
            val settle = 1f + 0.35f * (1f - (age / 260f).coerceIn(0f, 1f))
            val remain = focusUntilMs - now
            val alpha = if (remain < 320) (remain / 320f * 255).toInt() else 255
            val r = 34f * d * settle
            focusPaint.alpha = alpha
            focusPaint.strokeWidth = 1.8f * d
            canvas.drawCircle(focusX, focusY, r, focusPaint)
            val tick = 9f * d
            canvas.drawLine(focusX, focusY - r - tick, focusX, focusY - r + tick * 0.4f, focusPaint)
            canvas.drawLine(focusX, focusY + r - tick * 0.4f, focusX, focusY + r + tick, focusPaint)
            canvas.drawLine(focusX - r - tick, focusY, focusX - r + tick * 0.4f, focusY, focusPaint)
            canvas.drawLine(focusX + r - tick * 0.4f, focusY, focusX + r + tick, focusY, focusPaint)
            postInvalidateDelayed(16)
        }
    }
}

class RecordingSession(
    val videoEncoders: List<VideoEncoder>,
    val audio: AudioEncoder,
    val outputs: List<OutputFile>
) {
    @Volatile var firstFrameTsNs: Long = 0L
    @Volatile var lastFrameTsNs: Long = 0L
    @Volatile var pauseStartTsNs: Long = 0L
    @Volatile var pausedAccumNs: Long = 0L
    @Volatile var resumePending: Boolean = false
    fun releaseAll() {
        videoEncoders.forEach { it.release() }
        audio.release()
    }
}

/**
 * One MP4 file. Encoded samples are queued until both the video and audio
 * track formats are known, because MediaMuxer cannot start before every
 * track has been added.
 */
class OutputFile(
    val displayName: String,
    val uri: Uri?,
    private val pfd: ParcelFileDescriptor?,
    private val muxer: MediaMuxer
) {
    private data class Sample(val data: ByteArray, val ptsUs: Long, val flags: Int)
    private val lock = Object()
    private var videoFormat: MediaFormat? = null
    private var audioFormat: MediaFormat? = null
    private var videoTrack = -1
    private var audioTrack = -1
    private var started = false
    private var finished = false
    private val pendingVideo = ArrayDeque<Sample>()
    private val pendingAudio = ArrayDeque<Sample>()

    fun setVideoFormat(format: MediaFormat) = synchronized(lock) {
        if (videoFormat == null) { videoFormat = format; maybeStartLocked() }
    }

    fun setAudioFormat(format: MediaFormat) = synchronized(lock) {
        if (audioFormat == null) { audioFormat = format; maybeStartLocked() }
    }

    private fun maybeStartLocked() {
        val vf = videoFormat; val af = audioFormat
        if (started || vf == null || af == null) return
        videoTrack = muxer.addTrack(vf)
        audioTrack = muxer.addTrack(af)
        muxer.setOrientationHint(0)
        muxer.start()
        started = true
        flushLocked(pendingVideo, videoTrack)
        flushLocked(pendingAudio, audioTrack)
    }

    private fun flushLocked(queue: ArrayDeque<Sample>, track: Int) {
        while (queue.isNotEmpty()) writeLocked(track, queue.removeFirst())
    }

    private fun writeLocked(track: Int, s: Sample) {
        val info = MediaCodec.BufferInfo().apply {
            set(0, s.data.size, s.ptsUs, s.flags)
        }
        muxer.writeSampleData(track, ByteBuffer.wrap(s.data), info)
    }

    private fun copySample(buffer: ByteBuffer, info: MediaCodec.BufferInfo): Sample? {
        if (info.size <= 0) return null
        if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) return null
        val dup = buffer.duplicate()
        dup.position(info.offset); dup.limit(info.offset + info.size)
        val bytes = ByteArray(info.size); dup.get(bytes)
        return Sample(bytes, info.presentationTimeUs, info.flags)
    }

    fun writeVideo(buffer: ByteBuffer, info: MediaCodec.BufferInfo) {
        val sample = copySample(buffer, info) ?: return
        synchronized(lock) {
            if (finished) return
            if (started) writeLocked(videoTrack, sample) else pendingVideo.addLast(sample)
        }
    }

    fun writeAudio(buffer: ByteBuffer, info: MediaCodec.BufferInfo) {
        val sample = copySample(buffer, info) ?: return
        synchronized(lock) {
            if (finished) return
            if (started) writeLocked(audioTrack, sample) else pendingAudio.addLast(sample)
        }
    }

    /** Stops the muxer and publishes the file. Returns true on clean finish. */
    fun finish(activity: Activity): Boolean {
        var ok = false
        synchronized(lock) {
            if (finished) return true
            finished = true
            try {
                if (started) { muxer.stop(); ok = true }
            } catch (e: Exception) {
                Log.e(TAG, "muxer stop failed for $displayName", e)
            }
            try { muxer.release() } catch (_: Exception) {}
            try { pfd?.close() } catch (_: Exception) {}
        }
        if (uri != null && Build.VERSION.SDK_INT >= 29) {
            try {
                val values = ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }
                activity.contentResolver.update(uri, values, null, null)
            } catch (e: Exception) {
                Log.e(TAG, "publish failed for $displayName", e); ok = false
            }
        }
        return ok
    }
}

/** One H.264 encoder fed by an OpenGL input surface. */
class VideoEncoder(
    val width: Int,
    val height: Int,
    bitRate: Int,
    frameRate: Int,
    private val output: OutputFile
) {
    private val codec: MediaCodec
    val inputSurface: Surface
    var eglSurface: EGLSurface? = null
    private val bufferInfo = MediaCodec.BufferInfo()
    private var released = false

    init {
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, bitRate)
            setInteger(MediaFormat.KEY_FRAME_RATE, frameRate)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)
        }
        codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        try {
            format.setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileHigh)
            format.setInteger(MediaFormat.KEY_LEVEL, if (frameRate > 30) MediaCodecInfo.CodecProfileLevel.AVCLevel42 else MediaCodecInfo.CodecProfileLevel.AVCLevel41)
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        } catch (e: Exception) {
            // Some encoders reject an explicit profile/level; retry with defaults.
            Log.w(TAG, "High profile rejected, retrying default", e)
            format.setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline)
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        }
        inputSurface = codec.createInputSurface()
        codec.start()
    }

    fun signalEndOfStream() = codec.signalEndOfInputStream()

    /** Drains encoded output into the muxer. With EOS, blocks until finished. */
    fun drain(endOfStream: Boolean) {
        while (true) {
            val index = try {
                codec.dequeueOutputBuffer(bufferInfo, if (endOfStream) 10_000 else 0)
            } catch (e: Exception) {
                Log.w(TAG, "dequeueOutputBuffer failed", e); return
            }
            when {
                index == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    if (!endOfStream) return
                    // Keep waiting briefly for the EOS buffer.
                    continue
                }
                index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    output.setVideoFormat(codec.outputFormat)
                }
                index >= 0 -> {
                    val buffer = codec.getOutputBuffer(index)
                    if (buffer != null && bufferInfo.size > 0) {
                        buffer.position(bufferInfo.offset)
                        buffer.limit(bufferInfo.offset + bufferInfo.size)
                        output.writeVideo(buffer, bufferInfo)
                    }
                    val eos = bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                    codec.releaseOutputBuffer(index, false)
                    if (eos) return
                    if (!endOfStream && bufferInfo.size == 0) return
                }
                else -> if (!endOfStream) return
            }
        }
    }

    fun release() {
        if (released) return
        released = true
        try { codec.stop() } catch (_: Exception) {}
        try { codec.release() } catch (_: Exception) {}
        try { inputSurface.release() } catch (_: Exception) {}
    }
}

/** Microphone -> AAC encoder; every sample is duplicated into both files. */
class AudioEncoder(private val outputs: List<OutputFile>) {
    private val sampleRate = 44_100
    private var codec: MediaCodec? = null
    private var record: AudioRecord? = null
    private var thread: Thread? = null
    @Volatile private var running = false
    @Volatile var paused: Boolean = false
    private var released = false

    fun start() {
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, 1).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, 128_000)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16_384)
        }
        val enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        enc.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        enc.start()
        codec = enc

        val minBuf = AudioRecord.getMinBufferSize(
            sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        @Suppress("MissingPermission")
        val rec = AudioRecord(
            MediaRecorder.AudioSource.CAMCORDER, sampleRate,
            AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
            maxOf(minBuf, sampleRate) // ~1s of headroom
        )
        check(rec.state == AudioRecord.STATE_INITIALIZED) { "AudioRecord failed to initialise" }
        record = rec
        running = true
        thread = Thread({ loop(enc, rec) }, "DualFrameAudio").apply { start() }
    }

    private fun loop(enc: MediaCodec, rec: AudioRecord) {
        val pcm = ByteArray(4096)
        var samplesWritten = 0L
        val info = MediaCodec.BufferInfo()
        rec.startRecording()
        try {
            while (running) {
                val read = rec.read(pcm, 0, pcm.size)
                if (paused) {
                    // Discard audio while paused so AAC timestamps stay
                    // continuous with the pause-offset video timeline.
                    drain(enc, info, endOfStream = false)
                    continue
                }
                if (read > 0) {
                    feed(enc, pcm, read, samplesWritten * 1_000_000L / sampleRate, endOfStream = false)
                    samplesWritten += read / 2
                }
                drain(enc, info, endOfStream = false)
            }
            // Flush: queue EOS, then drain to completion.
            feed(enc, ByteArray(0), 0, samplesWritten * 1_000_000L / sampleRate, endOfStream = true)
            drain(enc, info, endOfStream = true)
        } catch (e: Exception) {
            Log.e(TAG, "audio loop failed", e)
        } finally {
            try { rec.stop() } catch (_: Exception) {}
        }
    }

    private fun feed(enc: MediaCodec, data: ByteArray, length: Int, ptsUs: Long, endOfStream: Boolean) {
        while (true) {
            val index = enc.dequeueInputBuffer(10_000)
            if (index >= 0) {
                val buffer = enc.getInputBuffer(index)!!
                buffer.clear()
                if (length > 0) buffer.put(data, 0, min(length, buffer.remaining()))
                enc.queueInputBuffer(
                    index, 0, min(length, buffer.capacity()), ptsUs,
                    if (endOfStream) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0
                )
                return
            }
            if (!running && !endOfStream) return
        }
    }

    private fun drain(enc: MediaCodec, info: MediaCodec.BufferInfo, endOfStream: Boolean) {
        while (true) {
            val index = enc.dequeueOutputBuffer(info, if (endOfStream) 10_000 else 0)
            when {
                index == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    if (!endOfStream) return
                }
                index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    outputs.forEach { it.setAudioFormat(enc.outputFormat) }
                }
                index >= 0 -> {
                    val buffer = enc.getOutputBuffer(index)
                    if (buffer != null && info.size > 0) {
                        for (out in outputs) {
                            buffer.position(info.offset)
                            buffer.limit(info.offset + info.size)
                            out.writeAudio(buffer, info)
                        }
                    }
                    val eos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                    enc.releaseOutputBuffer(index, false)
                    if (eos) return
                }
                else -> if (!endOfStream) return
            }
        }
    }

    fun stopAndDrain() {
        running = false
        thread?.join(5_000)
        thread = null
    }

    fun release() {
        if (released) return
        released = true
        running = false
        try { record?.release() } catch (_: Exception) {}
        record = null
        try { codec?.stop() } catch (_: Exception) {}
        try { codec?.release() } catch (_: Exception) {}
        codec = null
    }
}

/** Minimal EGL14 wrapper: one context, window surfaces for preview/encoders. */
class EglCore {
    val display: EGLDisplay
    private val context: EGLContext
    private val config: EGLConfig

    init {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        check(display != EGL14.EGL_NO_DISPLAY) { "eglGetDisplay failed" }
        val version = IntArray(2)
        check(EGL14.eglInitialize(display, version, 0, version, 1)) { "eglInitialize failed" }
        val attribs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8, EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGLExt.EGL_RECORDABLE_ANDROID, 1,
            EGL14.EGL_NONE
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val num = IntArray(1)
        check(EGL14.eglChooseConfig(display, attribs, 0, configs, 0, 1, num, 0) && num[0] > 0) {
            "eglChooseConfig failed"
        }
        config = configs[0]!!
        val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
        context = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)
        check(context != EGL14.EGL_NO_CONTEXT) { "eglCreateContext failed" }
    }

    fun createWindowSurface(surface: Surface): EGLSurface {
        val attribs = intArrayOf(EGL14.EGL_NONE)
        val eglSurface = EGL14.eglCreateWindowSurface(display, config, surface, attribs, 0)
        check(eglSurface != null && eglSurface != EGL14.EGL_NO_SURFACE) { "eglCreateWindowSurface failed" }
        return eglSurface
    }

    fun makeCurrent(surface: EGLSurface) {
        check(EGL14.eglMakeCurrent(display, surface, surface, context)) { "eglMakeCurrent failed" }
    }

    fun swapBuffers(surface: EGLSurface): Boolean = EGL14.eglSwapBuffers(display, surface)

    fun destroySurface(surface: EGLSurface) {
        EGL14.eglDestroySurface(display, surface)
    }

    fun release() {
        EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
        EGL14.eglDestroyContext(display, context)
        EGL14.eglTerminate(display)
    }
}

/** Full-screen quad sampling the camera OES texture with a centre crop. */
class GlProgram {
    private val program: Int
    private val aPos: Int
    private val aUv: Int
    private val uTexMatrix: Int
    private val uCropScale: Int
    private val uMirror: Int
    private val vertexBuffer: FloatBuffer
    private val uvBuffer: FloatBuffer

    init {
        val vs = """
            attribute vec4 aPos;
            attribute vec2 aUv;
            uniform mat4 uTexMatrix;
            uniform vec2 uCropScale;
            uniform float uMirror;
            varying vec2 vUv;
            void main() {
                vec2 uv = aUv;
                if (uMirror > 0.5) uv.x = 1.0 - uv.x;
                uv = 0.5 + (uv - 0.5) * uCropScale;
                vUv = (uTexMatrix * vec4(uv, 0.0, 1.0)).xy;
                gl_Position = aPos;
            }
        """.trimIndent()
        val fs = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            varying vec2 vUv;
            uniform samplerExternalOES uTexture;
            void main() { gl_FragColor = texture2D(uTexture, vUv); }
        """.trimIndent()
        program = GLES20.glCreateProgram().also { p ->
            GLES20.glAttachShader(p, compile(GLES20.GL_VERTEX_SHADER, vs))
            GLES20.glAttachShader(p, compile(GLES20.GL_FRAGMENT_SHADER, fs))
            GLES20.glLinkProgram(p)
            val status = IntArray(1)
            GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, status, 0)
            check(status[0] != 0) { "GL link failed: " + GLES20.glGetProgramInfoLog(p) }
        }
        aPos = GLES20.glGetAttribLocation(program, "aPos")
        aUv = GLES20.glGetAttribLocation(program, "aUv")
        uTexMatrix = GLES20.glGetUniformLocation(program, "uTexMatrix")
        uCropScale = GLES20.glGetUniformLocation(program, "uCropScale")
        uMirror = GLES20.glGetUniformLocation(program, "uMirror")
        vertexBuffer = floatBuffer(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f))
        uvBuffer = floatBuffer(floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f))
    }

    private fun compile(type: Int, source: String): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, source)
        GLES20.glCompileShader(shader)
        val status = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
        check(status[0] != 0) { "GL shader failed: " + GLES20.glGetShaderInfoLog(shader) }
        return shader
    }

    private fun floatBuffer(data: FloatArray): FloatBuffer =
        ByteBuffer.allocateDirect(data.size * 4).order(ByteOrder.nativeOrder())
            .asFloatBuffer().apply { put(data); position(0) }

    fun draw(textureId: Int, texMatrix: FloatArray, cropX: Float, cropY: Float, mirror: Boolean) {
        GLES20.glUseProgram(program)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
        GLES20.glUniformMatrix4fv(uTexMatrix, 1, false, texMatrix, 0)
        GLES20.glUniform2f(uCropScale, cropX, cropY)
        GLES20.glUniform1f(uMirror, if (mirror) 1f else 0f)
        GLES20.glEnableVertexAttribArray(aPos)
        GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 0, vertexBuffer)
        GLES20.glEnableVertexAttribArray(aUv)
        GLES20.glVertexAttribPointer(aUv, 2, GLES20.GL_FLOAT, false, 0, uvBuffer)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(aPos)
        GLES20.glDisableVertexAttribArray(aUv)
    }

    fun release() = GLES20.glDeleteProgram(program)
}
