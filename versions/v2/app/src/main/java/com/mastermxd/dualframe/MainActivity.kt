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
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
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
private val GOLD = Color.rgb(212, 175, 105)
private val CREAM = Color.rgb(230, 225, 215)

/**
 * DualFrame 2.0: one 4:3 camera stream -> OpenGL ES -> preview + two live
 * H.264 encoders (9:16 vertical, 16:9 horizontal), AAC audio duplicated
 * into both MP4 muxers. Original implementation; no third-party code.
 * v2 adds quality/fps selection, zoom, tap-to-focus, exposure, torch,
 * countdown, grid, dual-format photo capture, teleprompter, pause/resume
 * and a review screen, on the unchanged v1 recording core.
 */
class MainActivity : Activity() {

    private lateinit var prefs: SharedPreferences
    private lateinit var surfaceView: SurfaceView
    private lateinit var guideView: GuideView
    private lateinit var statusText: TextView
    private lateinit var timerText: TextView
    private lateinit var badgeText: TextView
    private lateinit var zoomText: TextView
    private lateinit var countdownText: TextView
    private lateinit var recordButton: Button
    private lateinit var flipButton: Button
    private lateinit var pauseButton: Button
    private lateinit var torchButton: Button
    private lateinit var settingsPanel: LinearLayout
    private lateinit var prompterBox: FrameLayout
    private lateinit var prompterText: TextView
    private lateinit var reviewBox: FrameLayout
    private lateinit var reviewVideo: VideoView
    private lateinit var reviewTitle: TextView
    private lateinit var flashView: View
    private val segButtons = mutableMapOf<String, Button>()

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
                timerText.text = String.format(
                    Locale.US, "%s %02d:%02d", if (paused) "❚❚" else "●", s / 60, s % 60
                )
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
        if (!hasPermissions()) {
            requestPermissions(arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO), REQ_PERMS)
        }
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
                glHandler.post { if (egl != null && surfaceTexture != null && !cameraOpen) openCamera() }
                setStatus("Ready. One take, two frames.")
            } else {
                setStatus("Camera and microphone permission are required.")
            }
        }
    }

    private fun hasPermissions(): Boolean =
        checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED &&
        checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    // ------------------------------------------------------------------ UI

    private fun pillButton(label: String, onClick: () -> Unit): Button = Button(this).apply {
        text = label
        setTextColor(Color.WHITE)
        textSize = 13f
        background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE; cornerRadius = dp(22).toFloat()
            setColor(Color.argb(90, 0, 0, 0))
            setStroke(dp(1), GOLD)
        }
        setOnClickListener { onClick() }
    }

    private fun buildUi() {
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        surfaceView = SurfaceView(this)
        root.addView(surfaceView, FrameLayout.LayoutParams(-1, -1))
        guideView = GuideView(this).apply { this.showGrid = this@MainActivity.showGrid }
        root.addView(guideView, FrameLayout.LayoutParams(-1, -1))
        attachTouchHandlers()

        flashView = View(this).apply {
            setBackgroundColor(Color.WHITE); alpha = 0f; visibility = View.GONE
        }
        root.addView(flashView, FrameLayout.LayoutParams(-1, -1))

        val title = TextView(this).apply {
            text = "D U A L F R A M E"
            setTextColor(GOLD); textSize = 15f; gravity = Gravity.CENTER
        }
        root.addView(title, FrameLayout.LayoutParams(-1, -2, Gravity.TOP).apply { topMargin = dp(26) })

        badgeText = TextView(this).apply {
            setTextColor(CREAM); textSize = 12f; gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE; cornerRadius = dp(12).toFloat()
                setColor(Color.argb(110, 0, 0, 0)); setStroke(dp(1), GOLD)
            }
            setPadding(dp(10), dp(3), dp(10), dp(3))
        }
        root.addView(badgeText, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL)
            .apply { topMargin = dp(52) })

        timerText = TextView(this).apply {
            text = ""; setTextColor(Color.rgb(255, 90, 90)); textSize = 17f; gravity = Gravity.CENTER
        }
        root.addView(timerText, FrameLayout.LayoutParams(-1, -2, Gravity.TOP).apply { topMargin = dp(84) })

        zoomText = TextView(this).apply {
            text = ""; setTextColor(GOLD); textSize = 15f; gravity = Gravity.CENTER
        }
        root.addView(zoomText, FrameLayout.LayoutParams(-1, -2, Gravity.CENTER).apply { topMargin = dp(120) })

        countdownText = TextView(this).apply {
            text = ""; setTextColor(Color.WHITE); textSize = 110f; gravity = Gravity.CENTER
            setShadowLayer(12f, 0f, 0f, Color.BLACK)
        }
        root.addView(countdownText, FrameLayout.LayoutParams(-1, -2, Gravity.CENTER))

        // Teleprompter overlay (top third, never burned into video)
        prompterBox = FrameLayout(this).apply {
            setBackgroundColor(Color.argb(165, 0, 0, 0))
            visibility = View.GONE
            setOnClickListener {
                prompterScrolling = !prompterScrolling
                if (prompterScrolling) uiHandler.post(prompterRunnable)
            }
        }
        prompterText = TextView(this).apply {
            setTextColor(Color.WHITE); textSize = promptSize.toFloat()
            setPadding(dp(22), dp(14), dp(22), dp(14))
            text = prefs.getString("script", "") ?: ""
        }
        prompterBox.addView(prompterText, FrameLayout.LayoutParams(-1, -2))
        root.addView(prompterBox, FrameLayout.LayoutParams(-1, dp(190), Gravity.TOP)
            .apply { topMargin = dp(118); leftMargin = dp(14); rightMargin = dp(14) })

        // Right-hand quick controls
        val side = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
        }
        torchButton = pillButton("Torch") { toggleTorch() }
        side.addView(torchButton, LinearLayout.LayoutParams(dp(76), dp(44)).apply { bottomMargin = dp(10) })
        side.addView(pillButton("Grid") {
            showGrid = !showGrid
            prefs.edit().putBoolean("grid", showGrid).apply()
            guideView.showGrid = showGrid; guideView.invalidate()
            refreshSegments()
        }, LinearLayout.LayoutParams(dp(76), dp(44)).apply { bottomMargin = dp(10) })
        side.addView(pillButton("Prompt") { togglePrompter() },
            LinearLayout.LayoutParams(dp(76), dp(44)).apply { bottomMargin = dp(10) })
        side.addView(pillButton("⚙") {
            settingsPanel.visibility =
                if (settingsPanel.visibility == View.VISIBLE) View.GONE else View.VISIBLE
            refreshSegments(); checkStorage()
        }, LinearLayout.LayoutParams(dp(76), dp(44)))
        root.addView(side, FrameLayout.LayoutParams(-2, -2, Gravity.END or Gravity.CENTER_VERTICAL)
            .apply { rightMargin = dp(10) })

        settingsPanel = buildSettingsPanel()
        root.addView(settingsPanel, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM)
            .apply { bottomMargin = dp(196); leftMargin = dp(12); rightMargin = dp(12) })

        // Bottom controls
        val bottom = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(20), dp(8), dp(20), dp(24))
            setBackgroundColor(Color.argb(150, 0, 0, 0))
        }
        statusText = TextView(this).apply {
            text = "One take. Vertical 9:16 and horizontal 16:9, saved as two files."
            setTextColor(CREAM); textSize = 13f; gravity = Gravity.CENTER
        }
        bottom.addView(statusText)

        val modeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER
            setPadding(0, dp(10), 0, 0)
        }
        modeRow.addView(segButton("modeVideo", "VIDEO") { setPhotoMode(false) },
            LinearLayout.LayoutParams(dp(110), dp(40)).apply { rightMargin = dp(8) })
        modeRow.addView(segButton("modePhoto", "PHOTO") { setPhotoMode(true) },
            LinearLayout.LayoutParams(dp(110), dp(40)))
        bottom.addView(modeRow)

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER
            setPadding(0, dp(10), 0, 0)
        }
        flipButton = pillButton("Flip") { flipCamera() }
        recordButton = Button(this).apply {
            text = "●"; textSize = 26f; setTextColor(Color.rgb(255, 70, 70))
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.argb(40, 255, 255, 255)); setStroke(dp(3), Color.WHITE)
            }
            setOnClickListener { onRecordPressed() }
        }
        pauseButton = pillButton("❚❚") { togglePause() }.apply { visibility = View.INVISIBLE }
        row.addView(flipButton, LinearLayout.LayoutParams(dp(84), dp(52)).apply { rightMargin = dp(24) })
        row.addView(recordButton, LinearLayout.LayoutParams(dp(84), dp(84)))
        row.addView(pauseButton, LinearLayout.LayoutParams(dp(84), dp(52)).apply { leftMargin = dp(24) })
        bottom.addView(row)
        root.addView(bottom, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))

        reviewBox = buildReviewBox()
        root.addView(reviewBox, FrameLayout.LayoutParams(-1, -1))

        setContentView(root)
        refreshSegments()
        updateBadge()
    }

    private fun segButton(key: String, label: String, onClick: () -> Unit): Button {
        val b = Button(this).apply {
            text = label; textSize = 13f
            setOnClickListener { onClick() }
        }
        segButtons[key] = b
        return b
    }

    private fun styleSeg(b: Button, selected: Boolean) {
        b.setTextColor(if (selected) Color.BLACK else Color.WHITE)
        b.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE; cornerRadius = dp(20).toFloat()
            setColor(if (selected) GOLD else Color.argb(70, 255, 255, 255))
            setStroke(dp(1), GOLD)
        }
    }

    private fun refreshSegments() {
        segButtons["modeVideo"]?.let { styleSeg(it, !photoMode) }
        segButtons["modePhoto"]?.let { styleSeg(it, photoMode) }
        segButtons["q720"]?.let { styleSeg(it, quality720) }
        segButtons["q1080"]?.let { styleSeg(it, !quality720) }
        segButtons["fps30"]?.let { styleSeg(it, !fps60) }
        segButtons["fps60"]?.let { styleSeg(it, fps60) }
        segButtons["cd0"]?.let { styleSeg(it, countdownSec == 0) }
        segButtons["cd3"]?.let { styleSeg(it, countdownSec == 3) }
        segButtons["cd10"]?.let { styleSeg(it, countdownSec == 10) }
        segButtons["grid"]?.let { styleSeg(it, showGrid) }
    }

    private fun settingsRow(label: String, vararg buttons: Button): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(5), 0, dp(5))
        }
        row.addView(TextView(this).apply {
            text = label; setTextColor(GOLD); textSize = 13f
        }, LinearLayout.LayoutParams(dp(96), -2))
        for (b in buttons) {
            row.addView(b, LinearLayout.LayoutParams(0, dp(42), 1f).apply { rightMargin = dp(6) })
        }
        return row
    }

    private fun buildSettingsPanel(): LinearLayout {
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(12))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE; cornerRadius = dp(18).toFloat()
                setColor(Color.argb(235, 18, 16, 12)); setStroke(dp(1), GOLD)
            }
            visibility = View.GONE
        }
        panel.addView(TextView(this).apply {
            text = "SETTINGS"; setTextColor(GOLD); textSize = 14f; gravity = Gravity.CENTER
        })
        panel.addView(settingsRow("Quality",
            segButton("q720", "720p") { setQuality(true) },
            segButton("q1080", "1080p") { setQuality(false) }))
        panel.addView(settingsRow("Frame rate",
            segButton("fps30", "30 fps") { setFps(false) },
            segButton("fps60", "60 fps") { setFps(true) }))
        panel.addView(settingsRow("Countdown",
            segButton("cd0", "Off") { setCountdown(0) },
            segButton("cd3", "3s") { setCountdown(3) },
            segButton("cd10", "10s") { setCountdown(10) }))
        panel.addView(settingsRow("Grid",
            segButton("grid", "Rule of thirds") {
                showGrid = !showGrid
                prefs.edit().putBoolean("grid", showGrid).apply()
                guideView.showGrid = showGrid; guideView.invalidate(); refreshSegments()
            }))

        val expLabel = TextView(this).apply {
            text = "Exposure"; setTextColor(GOLD); textSize = 13f
        }
        panel.addView(expLabel)
        val expBar = SeekBar(this).apply {
            max = 24; progress = 12
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    val range = aeCompRange
                    exposureSteps = if (range != null) {
                        val frac = p / 24f
                        (range.lower + frac * (range.upper - range.lower)).toInt()
                            .coerceIn(range.lower, range.upper)
                    } else p - 12
                    updateRepeatingRequest()
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        panel.addView(expBar)

        panel.addView(settingsRow("Prompter",
            pillButton("Edit script") { editScript() },
            pillButton("Show / hide") { togglePrompter() }))
        panel.addView(TextView(this).apply {
            text = "Scroll speed"; setTextColor(GOLD); textSize = 13f
        })
        panel.addView(SeekBar(this).apply {
            max = 9; progress = promptSpeed - 1
            setOnSeekBarChangeListener(simpleSeek { p ->
                promptSpeed = p + 1
                prefs.edit().putInt("promptSpeed", promptSpeed).apply()
            })
        })
        panel.addView(TextView(this).apply {
            text = "Text size"; setTextColor(GOLD); textSize = 13f
        })
        panel.addView(SeekBar(this).apply {
            max = 24; progress = promptSize - 14
            setOnSeekBarChangeListener(simpleSeek { p ->
                promptSize = p + 14
                prompterText.textSize = promptSize.toFloat()
                prefs.edit().putInt("promptSize", promptSize).apply()
            })
        })
        panel.addView(pillButton("Close settings") { settingsPanel.visibility = View.GONE },
            LinearLayout.LayoutParams(-1, dp(44)).apply { topMargin = dp(8) })
        return panel
    }

    private fun simpleSeek(onChange: (Int) -> Unit) = object : SeekBar.OnSeekBarChangeListener {
        override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
            if (fromUser) onChange(p)
        }
        override fun onStartTrackingTouch(sb: SeekBar?) {}
        override fun onStopTrackingTouch(sb: SeekBar?) {}
    }

    private fun buildReviewBox(): FrameLayout {
        val box = FrameLayout(this).apply {
            setBackgroundColor(Color.argb(242, 8, 8, 8)); visibility = View.GONE
        }
        reviewTitle = TextView(this).apply {
            text = "Review"; setTextColor(GOLD); textSize = 16f; gravity = Gravity.CENTER
        }
        box.addView(reviewTitle, FrameLayout.LayoutParams(-1, -2, Gravity.TOP).apply { topMargin = dp(30) })
        reviewVideo = VideoView(this).apply {
            setOnClickListener { if (isPlaying) pause() else start() }
            setOnPreparedListener { it.isLooping = true; start() }
        }
        box.addView(reviewVideo, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER)
            .apply { topMargin = dp(76); bottomMargin = dp(190) })
        val controls = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(18), dp(8), dp(18), dp(26))
        }
        val toggleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER
        }
        toggleRow.addView(segButton("revV", "9:16 Vertical") { showReviewFile(true) },
            LinearLayout.LayoutParams(0, dp(46), 1f).apply { rightMargin = dp(8) })
        toggleRow.addView(segButton("revH", "16:9 Horizontal") { showReviewFile(false) },
            LinearLayout.LayoutParams(0, dp(46), 1f))
        controls.addView(toggleRow, LinearLayout.LayoutParams(-1, -2))
        val actionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER
            setPadding(0, dp(10), 0, 0)
        }
        actionRow.addView(pillButton("Share both") { shareOutputs() },
            LinearLayout.LayoutParams(0, dp(48), 1f).apply { rightMargin = dp(8) })
        actionRow.addView(pillButton("Delete") { deleteOutputs() },
            LinearLayout.LayoutParams(0, dp(48), 1f).apply { rightMargin = dp(8) })
        actionRow.addView(pillButton("Record another") { hideReview() },
            LinearLayout.LayoutParams(0, dp(48), 1f))
        controls.addView(actionRow, LinearLayout.LayoutParams(-1, -2))
        box.addView(controls, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
        return box
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
    private fun setStatus(s: String) = uiHandler.post { statusText.text = s }

    private fun updateBadge() {
        val q = if (quality720) "720p" else "1080p"
        val fpsNote = if (fps60 && actualFps < 60) "$actualFps fps (60 unsupported)" else "$actualFps fps"
        badgeText.text = "$q · $fpsNote · 9:16 + 16:9"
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
            uiHandler.removeCallbacks(zoomFade)
            uiHandler.postDelayed(zoomFade, 1200)
        }
    }
    private val zoomFade = Runnable { zoomText.text = "" }

    /** Letterboxed upright-frame rectangle inside the guide view, in view px. */
    private fun frameRect(): FloatArray {
        val w = guideView.width.toFloat(); val h = guideView.height.toFloat()
        val a = uprightAspect()
        var vw = w; var vh = vw / a
        if (vh > h) { vh = h; vw = vh * a }
        return floatArrayOf((w - vw) / 2, (h - vh) / 2, vw, vh)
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
            val vx = (previewWidth - vw) / 2; val vy = (previewHeight - vh) / 2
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
            torchButton.text = if (torchOn) "Torch ●" else "Torch"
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
        recordButton.text = if (photo) "◎" else "●"
        recordButton.setTextColor(if (photo) Color.WHITE else Color.rgb(255, 70, 70))
        setStatus(
            if (photo) "Photo mode: one tap saves both 9:16 and 16:9 stills."
            else "One take. Vertical 9:16 and horizontal 16:9, saved as two files."
        )
        refreshSegments()
    }

    private fun toggleTorch() {
        if (facingFront || !flashAvailable) { toast("Torch is back-camera only."); return }
        torchOn = !torchOn
        torchButton.text = if (torchOn) "Torch ●" else "Torch"
        updateRepeatingRequest()
    }

    private fun togglePrompter() {
        prompterVisible = !prompterVisible
        prompterBox.visibility = if (prompterVisible) View.VISIBLE else View.GONE
        if (prompterVisible) {
            if ((prompterText.text?.length ?: 0) == 0) {
                prompterText.text = "No script yet. Open ⚙ settings → Edit script, " +
                    "then tap here to start or pause scrolling."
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
            minLines = 6
            gravity = Gravity.TOP
        }
        AlertDialog.Builder(this)
            .setTitle("Teleprompter script")
            .setView(input)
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
            countdownText.text = remaining.toString()
            val tick = object : Runnable {
                override fun run() {
                    if (!countingDown) return
                    remaining--
                    if (remaining <= 0) {
                        countingDown = false
                        countdownText.text = ""
                        startRecording()
                    } else {
                        countdownText.text = remaining.toString()
                        uiHandler.postDelayed(this, 1000)
                    }
                }
            }
            uiHandler.postDelayed(tick, 1000)
        } else {
            startRecording()
        }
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
                recordButton.text = "■"
                pauseButton.text = "❚❚"
                pauseButton.visibility = View.VISIBLE
                timerText.text = "● 00:00"
                uiHandler.post(timerRunnable)
                statusText.text = "Recording both frames… pinch to zoom, tap to focus."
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
            pauseButton.text = "▶"
            setStatus("Paused. Both files hold here; resume continues the same take.")
        } else {
            paused = false
            sess.audio.paused = false
            sess.resumePending = true
            pausedAccumMs += System.currentTimeMillis() - pauseStartMs
            pauseButton.text = "❚❚"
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
            recordButton.text = "●"; timerText.text = ""
            pauseButton.visibility = View.INVISIBLE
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
        showReviewFile(true)
    }

    private fun showReviewFile(vertical: Boolean) {
        reviewShowingVertical = vertical
        segButtons["revV"]?.let { styleSeg(it, vertical) }
        segButtons["revH"]?.let { styleSeg(it, !vertical) }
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
        reviewBox.visibility = View.GONE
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
        AlertDialog.Builder(this)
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

    private fun toast(s: String) = uiHandler.post {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show()
    }
}

/** Crop-guide overlay: gold = 9:16 vertical, white = 16:9 horizontal. */
class GuideView(context: android.content.Context) : View(context) {
    var uprightAspect: Float = 0.75f
    var showGrid: Boolean = false
    var focusX: Float = -1f
    var focusY: Float = -1f
    var focusUntilMs: Long = 0L
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(90, 255, 255, 255); style = Paint.Style.STROKE; strokeWidth = 1.5f
    }
    private val focusPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(212, 175, 105); style = Paint.Style.STROKE; strokeWidth = 4f
    }
    private val gold = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(212, 175, 105); style = Paint.Style.STROKE; strokeWidth = 3f
    }
    private val white = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(200, 255, 255, 255); style = Paint.Style.STROKE; strokeWidth = 2f
    }
    private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE; textSize = 30f
        setShadowLayer(4f, 0f, 0f, Color.BLACK)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        var vw = width.toFloat(); var vh = vw / uprightAspect
        if (vh > height) { vh = height.toFloat(); vw = vh * uprightAspect }
        val left = (width - vw) / 2; val top = (height - vh) / 2
        // 9:16 crop: full height, narrower width.
        val vW = vh * (9f / 16f)
        canvas.drawRect(left + (vw - vW) / 2, top, left + (vw + vW) / 2, top + vh, gold)
        canvas.drawText("9:16", left + (vw - vW) / 2 + 12f, top + 40f, label)
        // 16:9 crop: full width, shorter height.
        val hH = vw * (9f / 16f)
        canvas.drawRect(left, top + (vh - hH) / 2, left + vw, top + (vh + hH) / 2, white)
        canvas.drawText("16:9", left + 12f, top + (vh - hH) / 2 + 40f, label)
        if (showGrid) {
            // Rule of thirds inside each crop rectangle.
            val vLeft = left + (vw - vW) / 2
            for (i in 1..2) {
                val gx = vLeft + vW * i / 3f
                canvas.drawLine(gx, top, gx, top + vh, gridPaint)
                val gy = top + vh * i / 3f
                canvas.drawLine(vLeft, gy, vLeft + vW, gy, gridPaint)
                val hy = top + (vh - hH) / 2 + hH * i / 3f
                canvas.drawLine(left, hy, left + vw, hy, gridPaint)
                val hx = left + vw * i / 3f
                canvas.drawLine(hx, top + (vh - hH) / 2, hx, top + (vh + hH) / 2, gridPaint)
            }
        }
        if (focusX >= 0 && System.currentTimeMillis() < focusUntilMs) {
            val r = 64f
            canvas.drawCircle(focusX, focusY, r, focusPaint)
            canvas.drawLine(focusX - r - 18f, focusY, focusX - r + 14f, focusY, focusPaint)
            canvas.drawLine(focusX + r - 14f, focusY, focusX + r + 18f, focusY, focusPaint)
            canvas.drawLine(focusX, focusY - r - 18f, focusX, focusY - r + 14f, focusPaint)
            canvas.drawLine(focusX, focusY + r - 14f, focusX, focusY + r + 18f, focusPaint)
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
