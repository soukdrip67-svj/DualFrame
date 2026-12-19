package com.mastermxd.dualframe

import android.Manifest
import android.app.Activity
import android.content.ContentValues
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.SurfaceTexture
import android.graphics.drawable.GradientDrawable
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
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
import android.provider.MediaStore
import android.util.Log
import android.util.Range
import android.util.Size
import android.view.Gravity
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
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

/**
 * DualFrame MVP: one 4:3 camera stream -> OpenGL ES -> preview + two live
 * H.264 encoders (9:16 vertical, 16:9 horizontal), AAC audio duplicated
 * into both MP4 muxers. Original implementation; no third-party code.
 */
class MainActivity : Activity() {

    private lateinit var surfaceView: SurfaceView
    private lateinit var guideView: GuideView
    private lateinit var statusText: TextView
    private lateinit var timerText: TextView
    private lateinit var recordButton: Button
    private lateinit var flipButton: Button

    private val glThread = HandlerThread("DualFrameGL").apply { start() }
    private val glHandler = Handler(glThread.looper)
    private val camThread = HandlerThread("DualFrameCam").apply { start() }
    private val camHandler = Handler(camThread.looper)
    private val uiHandler = Handler(android.os.Looper.getMainLooper())

    // GL state (only touched on glHandler)
    private var egl: EglCore? = null
    private var previewEglSurface: EGLSurface? = null
    private var program: GlProgram? = null
    private var oesTextureId = 0
    private var surfaceTexture: SurfaceTexture? = null
    private var previewWidth = 0
    private var previewHeight = 0
    private val texMatrix = FloatArray(16)

    // Camera state
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var facingFront = false
    private var captureSize = Size(1920, 1440)
    @Volatile private var cameraOpen = false

    // Recording state
    @Volatile private var recording = false
    @Volatile private var stopping = false
    private var session: RecordingSession? = null
    private var recordStartMs = 0L
    private val timerRunnable = object : Runnable {
        override fun run() {
            if (recording) {
                val s = (System.currentTimeMillis() - recordStartMs) / 1000
                timerText.text = String.format(Locale.US, "● %02d:%02d", s / 60, s % 60)
                uiHandler.postDelayed(this, 250)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        buildUi()
        surfaceView.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                glHandler.post { initGl(holder.surface) }
            }
            override fun surfaceChanged(holder: SurfaceHolder, format: Int, w: Int, h: Int) {
                glHandler.post {
                    previewWidth = w; previewHeight = h
                    // Recreate preview EGL surface at the new size.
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

    private fun buildUi() {
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        surfaceView = SurfaceView(this)
        root.addView(surfaceView, FrameLayout.LayoutParams(-1, -1))
        guideView = GuideView(this)
        root.addView(guideView, FrameLayout.LayoutParams(-1, -1))

        val title = TextView(this).apply {
            text = "D U A L F R A M E"
            setTextColor(Color.rgb(212, 175, 105))
            textSize = 15f
            gravity = Gravity.CENTER
        }
        root.addView(title, FrameLayout.LayoutParams(-1, -2, Gravity.TOP).apply { topMargin = dp(28) })

        timerText = TextView(this).apply {
            text = ""
            setTextColor(Color.rgb(255, 90, 90))
            textSize = 16f
            gravity = Gravity.CENTER
        }
        root.addView(timerText, FrameLayout.LayoutParams(-1, -2, Gravity.TOP).apply { topMargin = dp(56) })

        val bottom = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(20), dp(10), dp(20), dp(28))
            setBackgroundColor(Color.argb(140, 0, 0, 0))
        }
        statusText = TextView(this).apply {
            text = "One take. Vertical 9:16 and horizontal 16:9, saved as two files."
            setTextColor(Color.rgb(230, 225, 215))
            textSize = 13f
            gravity = Gravity.CENTER
        }
        bottom.addView(statusText)

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, dp(14), 0, 0)
        }
        flipButton = Button(this).apply {
            text = "Flip"
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE; cornerRadius = dp(24).toFloat()
                setColor(Color.argb(60, 255, 255, 255))
                setStroke(dp(1), Color.rgb(212, 175, 105))
            }
            setOnClickListener { flipCamera() }
        }
        recordButton = Button(this).apply {
            text = "●"
            textSize = 26f
            setTextColor(Color.rgb(255, 70, 70))
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.argb(40, 255, 255, 255))
                setStroke(dp(3), Color.WHITE)
            }
            setOnClickListener { if (recording) stopRecording() else startRecording() }
        }
        row.addView(flipButton, LinearLayout.LayoutParams(dp(84), dp(52)).apply { rightMargin = dp(28) })
        row.addView(recordButton, LinearLayout.LayoutParams(dp(84), dp(84)))
        row.addView(View(this), LinearLayout.LayoutParams(dp(84), dp(52)).apply { leftMargin = dp(28) })
        bottom.addView(row)
        root.addView(bottom, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
        setContentView(root)
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
    private fun setStatus(s: String) = uiHandler.post { statusText.text = s }

    // ------------------------------------------------------------- GL setup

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
        // Recording: same texture cropped two ways into the two encoders.
        val sess = session
        if (recording && sess != null) {
            val ts = st.timestamp
            if (sess.firstFrameTsNs == 0L) sess.firstFrameTsNs = ts
            val ptsNs = (ts - sess.firstFrameTsNs).coerceAtLeast(0)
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

    private fun chooseCamera(front: Boolean): Pair<String, Size>? {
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
            val chosen = fourThree.firstOrNull { it.width <= 1920 }
                ?: fourThree.lastOrNull()
                ?: sizes.filter { it.width >= it.height }
                    .minByOrNull { abs(it.width - 1920) + abs(it.height - 1440) }
                ?: continue
            return Pair(id, chosen)
        }
        return null
    }

    private fun openCamera() {
        if (!hasPermissions() || cameraOpen) return
        val chosen = chooseCamera(facingFront) ?: run {
            setStatus("No ${if (facingFront) "front" else "back"} camera found."); return
        }
        captureSize = chosen.second
        val st = surfaceTexture ?: return
        st.setDefaultBufferSize(captureSize.width, captureSize.height)
        guideView.uprightAspect = uprightAspect()
        uiHandler.post { guideView.invalidate() }
        val cm = getSystemService(CameraManager::class.java)
        try {
            cm.openCamera(chosen.first, object : CameraDevice.StateCallback() {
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

    private fun createSession(device: CameraDevice) {
        val st = surfaceTexture ?: return
        val surface = Surface(st)
        try {
            @Suppress("DEPRECATION")
            device.createCaptureSession(listOf(surface), object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(sess: CameraCaptureSession) {
                    captureSession = sess
                    try {
                        val req = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                            addTarget(surface)
                            set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                            set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                            val ch = getSystemService(CameraManager::class.java)
                                .getCameraCharacteristics(device.id)
                            val ranges = ch.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
                            val fps30 = ranges?.firstOrNull { it.lower <= 30 && it.upper >= 30 }
                            if (fps30 != null) set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, Range(30, 30))
                        }
                        sess.setRepeatingRequest(req.build(), null, camHandler)
                    } catch (e: Exception) {
                        Log.e(TAG, "repeating request failed", e)
                    }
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
        closeCamera()
        glHandler.postDelayed({ openCamera() }, 150)
    }

    // ------------------------------------------------------------ Recording

    private fun startRecording() {
        if (!hasPermissions()) {
            requestPermissions(arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO), REQ_PERMS)
            return
        }
        if (!cameraOpen || egl == null) { toast("Camera is not ready yet."); return }
        if (stopping) return
        try {
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val vertical = createOutput("DualFrame_${stamp}_vertical_9x16.mp4")
            val horizontal = createOutput("DualFrame_${stamp}_horizontal_16x9.mp4")
            val encV = VideoEncoder(1080, 1920, 12_000_000, vertical)
            val encH = VideoEncoder(1920, 1080, 12_000_000, horizontal)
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
            recording = true
            recordStartMs = System.currentTimeMillis()
            uiHandler.post {
                recordButton.text = "■"
                timerText.text = "● 00:00"
                uiHandler.post(timerRunnable)
                statusText.text = "Recording both frames…"
            }
        } catch (e: Exception) {
            Log.e(TAG, "startRecording failed", e)
            session?.releaseAll(); session = null; recording = false
            setStatus("Could not start recording: ${e.message}")
        }
    }

    private fun stopRecording() {
        val sess = session ?: return
        if (stopping) return
        stopping = true
        recording = false
        uiHandler.post {
            recordButton.text = "●"; timerText.text = ""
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
                val names = sess.outputs.joinToString("\n") { it.displayName }
                setStatus(
                    if (ok) "Saved to Movies/DualFrame:\n$names"
                    else "Recording stopped, but a file may be incomplete:\n$names"
                )
            }
        }.start()
    }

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
    }
}

class RecordingSession(
    val videoEncoders: List<VideoEncoder>,
    val audio: AudioEncoder,
    val outputs: List<OutputFile>
) {
    @Volatile var firstFrameTsNs: Long = 0L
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
    private val uri: Uri?,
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
            setInteger(MediaFormat.KEY_FRAME_RATE, 30)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)
        }
        codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        try {
            format.setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileHigh)
            format.setInteger(MediaFormat.KEY_LEVEL, MediaCodecInfo.CodecProfileLevel.AVCLevel41)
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
