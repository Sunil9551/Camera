/*
 * Copyright 2026 Sunil Kumar
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://apache.org
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package camera.pixelcraft.lumina

import android.Manifest
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.database.Cursor
import android.graphics.Color
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.graphics.drawable.GradientDrawable
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.MeteringRectangle
import android.media.AudioAttributes
import android.media.Image
import android.media.ImageReader
import android.media.MediaScannerConnection
import android.media.SoundPool
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.util.Size
import android.view.MotionEvent
import android.view.OrientationEventListener
import android.view.ScaleGestureDetector
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.animation.AlphaAnimation
import android.view.animation.Animation
import android.widget.Button
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.NonNull
import androidx.annotation.Nullable
import androidx.appcompat.app.AppCompatActivity
import androidx.constraintlayout.widget.ConstraintLayout
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.nio.ByteBuffer
import java.util.ArrayList
import java.util.Arrays
import java.util.Collections
import java.util.HashSet
import java.util.Locale
import kotlin.math.roundToInt

/** Kotlin migration candidate. UI resources and camera workflow are retained from the Java implementation. */
class MainActivity : AppCompatActivity() {

    companion object {
        private const val REQUEST_PERMISSIONS = 101
        private const val REQUEST_VIDEO_READ_PERMISSION = 102
        private const val PHOTO_FOLDER = "Images"
        private const val VIDEO_FOLDER = "Videos"
        private const val START_SOUND_GUARD_MS = 0L // Sounds disabled: start recording without waiting.
        private const val FOCUS_LOCK_MS = 1500L
        private const val FOCUS_RING_MS = 1200L
    }

    private lateinit var viewFinder: TextureView
    private lateinit var tvTimer: TextView
    private lateinit var redBlinkingDot: View
    private lateinit var imgPauseIndicator: ImageView
    private lateinit var btnRecord: ImageButton
    private lateinit var btnStop: ImageButton
    private lateinit var btnSwitchCam: ImageButton
    private lateinit var btnFlash: ImageButton
    private lateinit var btnSettings: ImageButton
    private lateinit var btnPhotoMode: TextView
    private lateinit var btnVideoMode: TextView
    private lateinit var btnZoomIn: Button
    private lateinit var btnZoomOut: Button
    private lateinit var tvZoomIndicator: TextView

    // Camera2 variables
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var captureRequestBuilder: CaptureRequest.Builder? = null
    private var cameraId: String? = null
    private var cameraCharacteristics: CameraCharacteristics? = null
    private var activeArray: Rect? = null
    private var config: CameraCapabilities.RecordingConfig? = null
    private var supportedSizes: List<Size> = ArrayList()
    private var previewSurface: Surface? = null
    private var mediaRecorder: CbrVideoRecorder? = null
    private var soundPool: SoundPool? = null
    private var soundCameraClick = 0
    private var soundStartVideo = 0
    private var soundStopVideo = 0
    private var photoImageReader: ImageReader? = null
    private var photoSize: Size? = null

    private var backgroundThread: HandlerThread? = null
    private var backgroundHandler: Handler? = null
    private lateinit var settingsManager: SettingsManager
    private var orientationEventListener: OrientationEventListener? = null

    @Volatile private var resumed = false
    @Volatile private var cameraOpening = false
    private var isRecording = false
    private var recordingStartElapsedMs = 0L
    private var pauseStartedElapsedMs = 0L

    // Start sound is disabled; retain the original guard flow and timing state.
    private var startSoundPlayedAtMs = 0L
    private var startingRecording = false
    private val startRecorderRunnable = Runnable { startRecorderNow() }

    // Touch to focus
    private var meteringRegion: Array<MeteringRectangle>? = null
    private var focusRing: GradientDrawable? = null
    private val releaseFocusRunnable = Runnable { releaseFocusLock() }
    private val hideFocusRingRunnable = Runnable { hideFocusRing() }
    private var isPaused = false
    private var isFlashOn = false
    private var photoMode = true
    private var pendingVideoMode = false
    private var flashSupported = false
    private var deviceOrientationDegrees = 0
    private var sensorOrientation = 0

    /** Lowered automatically if this phone fails to record at a size. */
    private var maxAllowedWidth = Int.MAX_VALUE

    // Where the current video is being written
    private var currentVideoUri: Uri? = null
    private var currentVideoFile: File? = null
    private var currentVideoPfd: ParcelFileDescriptor? = null
    private var currentPhotoUri: Uri? = null
    private var currentPhotoFile: File? = null

    private var secondsElapsed = 0
    private val timerHandler = Handler(Looper.getMainLooper())
    private val timerRunnable = object : Runnable {
        override fun run() {
            secondsElapsed = ((android.os.SystemClock.elapsedRealtime() - recordingStartElapsedMs) / 1000L).toInt()
            val mins = secondsElapsed / 60
            val secs = secondsElapsed % 60
            tvTimer.text = String.format(Locale.US, "%02d:%02d", mins, secs)
            timerHandler.postDelayed(this, 1000)
        }
    }

    private val zoomHandler = Handler(Looper.getMainLooper())
    private var zoomRatio = 1.0f
    private var maxZoomRatio = 1.0f
    private var scaleGestureDetector: ScaleGestureDetector? = null
    private var isScaling = false

    private val surfaceTextureListener = object : TextureView.SurfaceTextureListener {
        override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
            openCameraSafely()
        }
        override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) = Unit
        override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean = true
        override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit
    }

    // Activity lifecycle
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_main)
        setupWindowInsets()
        settingsManager = SettingsManager(this)
        loadSounds()
        initViews()
        setupOrientationListener()
        if (!allPermissionsGranted()) {
            ActivityCompat.requestPermissions(this, requiredPermissions(), REQUEST_PERMISSIONS)
        }
    }

    override fun onResume() {
        super.onResume()
        startCameraIfPossible()
    }

    override fun onPause() {
        resumed = false
        timerHandler.removeCallbacks(releaseFocusRunnable)
        hideFocusRing()
        if (startingRecording) {
            // App left while waiting for the start sound: recording has not begun.
            releaseMediaRecorder()
            finishOutput(false)
        }
        if (isRecording) finishRecording(false)
        closeCamera()
        stopBackgroundThread()
        zoomHandler.removeCallbacksAndMessages(null)
        orientationEventListener?.disable()
        super.onPause()
    }

    override fun onDestroy() {
        timerHandler.removeCallbacks(timerRunnable)
        soundPool?.release()
        soundPool = null
        super.onDestroy()
    }

    /** Sound effects are intentionally disabled (photo shutter and video start/stop). */
    private fun loadSounds() {
        // No SoundPool is created; the camera operates silently.
    }

    private fun playSound(soundId: Int) {
        // Intentionally silent.
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_VIDEO_READ_PERMISSION) {
            val videoPermission = videoReadPermission()
            if (videoPermission != null && hasPermission(videoPermission)) {
                startRecording()
            } else {
                Toast.makeText(
                    this,
                    "Permission to access videos is required to check the names of old videos.",
                    Toast.LENGTH_LONG
                ).show()
            }
            return
        }
        if (requestCode != REQUEST_PERMISSIONS) return
        if (!allPermissionsGranted()) {
            Toast.makeText(this, "Camera permission is needed", Toast.LENGTH_LONG).show()
            return
        }
        if (pendingVideoMode && hasPermission(Manifest.permission.RECORD_AUDIO)) {
            pendingVideoMode = false
            photoMode = false
            closeCaptureSession()
            updateModeUi()
            if (cameraDevice != null) {
                startPreview()
                return
            }
        }
        startCameraIfPossible()
    }

    private fun startCameraIfPossible() {
        if (!allPermissionsGranted()) return
        resumed = true
        startBackgroundThread()
        val listener = orientationEventListener
        if (listener != null && listener.canDetectOrientation()) listener.enable()
        if (viewFinder.isAvailable) {
            openCameraSafely()
        } else {
            viewFinder.surfaceTextureListener = surfaceTextureListener
        }
    }

    // Permissions
    /** Camera (and storage on Android 9 and older); microphone remains optional. */
    private fun requiredPermissions(): Array<String> {
        return if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
            arrayOf(Manifest.permission.CAMERA, Manifest.permission.WRITE_EXTERNAL_STORAGE)
        } else {
            arrayOf(Manifest.permission.CAMERA)
        }
    }

    private fun permissionsToRequest(): Array<String> {
        val list = ArrayList(requiredPermissions().toList())
        list.add(Manifest.permission.RECORD_AUDIO)
        return list.toTypedArray()
    }

    /** Permission needed to read videos made by an earlier installation of this app. */
    private fun videoReadPermission(): String? {
        return when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU -> Manifest.permission.READ_MEDIA_VIDEO
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q -> Manifest.permission.READ_EXTERNAL_STORAGE
            else -> null // Android 9 and older already use WRITE_EXTERNAL_STORAGE.
        }
    }

    private fun hasPermission(permission: String): Boolean =
        ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

    private fun allPermissionsGranted(): Boolean {
        for (permission in requiredPermissions()) {
            if (!hasPermission(permission)) return false
        }
        return true
    }

    // ---------------------------------------------------------------------------------
    // Views (Stage 2)
    // ---------------------------------------------------------------------------------

    /** Applies real system-bar and display-cutout insets without changing the XML layout. */
    private fun setupWindowInsets() {
        window.statusBarColor = Color.BLACK
        window.navigationBarColor = Color.BLACK
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val root = findViewById<View>(R.id.rootLayout)
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            WindowInsetsCompat.CONSUMED
        }
    }

    /** Binds the existing XML views and preserves the original button actions. */
    private fun initViews() {
        viewFinder = findViewById(R.id.viewFinder)
        tvTimer = findViewById(R.id.tvTimer)
        redBlinkingDot = findViewById(R.id.redBlinkingDot)
        imgPauseIndicator = findViewById(R.id.imgPauseIndicator)
        btnRecord = findViewById(R.id.btnRecord)
        btnStop = findViewById(R.id.btnStop)
        btnSwitchCam = findViewById(R.id.btnSwitchCam)
        btnFlash = findViewById(R.id.btnFlash)
        btnSettings = findViewById(R.id.btnSettings)
        btnPhotoMode = findViewById(R.id.btnPhotoMode)
        btnVideoMode = findViewById(R.id.btnVideoMode)
        btnZoomIn = findViewById(R.id.btnZoomIn)
        btnZoomOut = findViewById(R.id.btnZoomOut)
        tvZoomIndicator = findViewById(R.id.tvZoomIndicator)

        btnRecord.setOnClickListener {
            if (photoMode) takePhoto() else toggleRecording()
        }
        btnStop.setOnClickListener { stopRecording() }
        btnPhotoMode.setOnClickListener { switchToPhotoMode() }
        btnVideoMode.setOnClickListener { switchToVideoMode() }
        btnSwitchCam.setOnClickListener { switchCamera() }
        btnFlash.setOnClickListener { toggleFlash() }
        btnSettings.setOnClickListener {
            startActivity(Intent(this@MainActivity, SettingsActivity::class.java))
        }

        setupTouchToFocus()
        setupZoomControls()
        updateModeUi()
    }

    private fun updateModeUi() {
        btnPhotoMode.isSelected = photoMode
        btnVideoMode.isSelected = !photoMode
        btnStop.visibility = if (photoMode) View.GONE else if (isRecording) View.VISIBLE else View.GONE
        // INVISIBLE keeps the top bar from moving while the timer is hidden.
        tvTimer.visibility = if (photoMode || !isRecording) View.INVISIBLE else View.VISIBLE
        redBlinkingDot.visibility = if (photoMode || !isRecording) View.INVISIBLE else View.VISIBLE
        imgPauseIndicator.visibility = if (photoMode || !isPaused) View.GONE else View.VISIBLE
        if (photoMode) {
            tvTimer.text = "PHOTO"
        } else if (!isRecording) {
            tvTimer.text = "00:00"
        }
    }

    private fun switchToPhotoMode() {
        if (photoMode || isRecording) return
        photoMode = true
        closeCaptureSession()
        updateModeUi()
        startPreview()
    }

    private fun switchToVideoMode() {
        if (!photoMode || isRecording) return
        if (!hasPermission(Manifest.permission.RECORD_AUDIO)) {
            pendingVideoMode = true
            ActivityCompat.requestPermissions(
                this, arrayOf(Manifest.permission.RECORD_AUDIO), REQUEST_PERMISSIONS
            )
            return
        }
        photoMode = false
        closeCaptureSession()
        updateModeUi()
        startPreview()
    }

    /** Keeps the viewfinder ratio tied to the selected camera preview size. */
    private fun updateViewfinderRatio() {
        val currentConfig = config ?: return
        val portraitSensor = sensorOrientation == 90 || sensorOrientation == 270
        val width = currentConfig.previewSize.width
        val height = currentConfig.previewSize.height
        val ratio = if (portraitSensor) "$height:$width" else "$width:$height"

        val params = viewFinder.layoutParams as ConstraintLayout.LayoutParams
        if (ratio != params.dimensionRatio) {
            params.dimensionRatio = ratio
            viewFinder.layoutParams = params
        }
    }

    /** Hides controls that the active camera cannot support. */
    private fun updateControlsForCamera() {
        btnFlash.visibility = if (flashSupported) View.VISIBLE else View.INVISIBLE
        btnSwitchCam.visibility = if (findOtherCameraId() != null) View.VISIBLE else View.INVISIBLE
    }

    // Camera opening callback
    private val stateCallback = object : CameraDevice.StateCallback() {
        override fun onOpened(camera: CameraDevice) {
            cameraOpening = false
            if (!resumed) {
                camera.close()
                return
            }
            cameraDevice = camera
            runOnUiThread { startPreview() }
        }

        override fun onDisconnected(camera: CameraDevice) {
            cameraOpening = false
            camera.close()
            if (cameraDevice === camera) cameraDevice = null
            runOnUiThread {
                if (isRecording) finishRecording(false)
            }
        }

        override fun onError(camera: CameraDevice, error: Int) {
            cameraOpening = false
            camera.close()
            if (cameraDevice === camera) cameraDevice = null
            runOnUiThread {
                if (isRecording) finishRecording(false)
                Toast.makeText(this@MainActivity, "Camera error, please try again", Toast.LENGTH_LONG).show()
            }
        }
    }

    // Stage 3: camera opening and preview session
    private fun openCameraSafely() {
        if (!allPermissionsGranted() || cameraDevice != null || cameraOpening ||
            backgroundHandler == null || !resumed
        ) return

        val manager = getSystemService(Context.CAMERA_SERVICE) as CameraManager
        try {
            val id = cameraId ?: CameraCapabilities.findDefaultCameraId(manager)?.also { cameraId = it }
            if (id == null) {
                Toast.makeText(this, "No camera found on this phone", Toast.LENGTH_LONG).show()
                return
            }

            val characteristics = manager.getCameraCharacteristics(id)
            cameraCharacteristics = characteristics
            sensorOrientation = characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
            activeArray = characteristics.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
            flashSupported = CameraCapabilities.hasFlash(characteristics)
            maxZoomRatio = CameraCapabilities.maxZoom(characteristics)
            zoomRatio = 1.0f
            isFlashOn = false

            supportedSizes = CameraCapabilities.getSupportedVideoSizes(characteristics)
            config = CameraCapabilities.createConfig(
                characteristics, supportedSizes, settingsManager.getResolutionWidth(), maxAllowedWidth
            )
            if (config == null) {
                Toast.makeText(this, "This camera cannot record video", Toast.LENGTH_LONG).show()
                return
            }
            updateViewfinderRatio()
            updateControlsForCamera()

            if (ActivityCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                cameraOpening = true
                manager.openCamera(id, stateCallback, backgroundHandler)
            }
        } catch (e: CameraAccessException) {
            cameraOpening = false
            e.printStackTrace()
        } catch (e: SecurityException) {
            cameraOpening = false
            e.printStackTrace()
        } catch (e: IllegalArgumentException) {
            cameraOpening = false
            e.printStackTrace()
        }
    }

    private fun createPreviewSurface(): Surface? {
        val texture = viewFinder.surfaceTexture ?: return null
        val currentConfig = config ?: return null
        texture.setDefaultBufferSize(currentConfig.previewSize.width, currentConfig.previewSize.height)
        previewSurface?.release()
        previewSurface = Surface(texture)
        return previewSurface
    }

    private fun startPreview() {
        val camera = cameraDevice ?: return
        if (config == null || !viewFinder.isAvailable) return
        try {
            closeCaptureSession()
            val surface = createPreviewSurface() ?: return
            captureRequestBuilder = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
            meteringRegion = null
            captureRequestBuilder?.addTarget(surface)
            applyCommonSettings()

            val surfaces = ArrayList<Surface>()
            surfaces.add(surface)
            if (photoMode) {
                ensurePhotoReader()
                photoImageReader?.surface?.let { surfaces.add(it) }
            }

            camera.createCaptureSession(surfaces, object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    captureSession = session
                    updatePreview()
                }

                override fun onConfigureFailed(session: CameraCaptureSession) {
                    runOnUiThread { onPreviewFailed() }
                }
            }, backgroundHandler)
        } catch (e: CameraAccessException) {
            e.printStackTrace()
        } catch (e: IllegalStateException) {
            e.printStackTrace()
        }
    }

    /** If a preview size is rejected, step down and retry. */
    private fun onPreviewFailed() {
        if (!lowerResolution()) {
            Toast.makeText(this, "Preview is not supported on this camera", Toast.LENGTH_LONG).show()
            return
        }
        startPreview()
    }

    private fun updatePreview() {
        val session = captureSession ?: return
        val builder = captureRequestBuilder ?: return
        if (cameraDevice == null) return
        try {
            session.setRepeatingRequest(builder.build(), null, backgroundHandler)
        } catch (e: CameraAccessException) {
            e.printStackTrace()
        } catch (e: IllegalStateException) {
            e.printStackTrace()
        }
    }

    /** Shared camera settings for preview and recording requests. */
    private fun applyCommonSettings() {
        val builder = captureRequestBuilder ?: return
        val currentConfig = config ?: return
        val characteristics = cameraCharacteristics ?: return
        currentConfig.fpsRange?.let {
            builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it)
        }
        CameraCapabilities.pickAntibandingMode(characteristics)?.let {
            builder.set(CaptureRequest.CONTROL_AE_ANTIBANDING_MODE, it)
        }
        if (flashSupported) {
            builder.set(
                CaptureRequest.FLASH_MODE,
                if (isFlashOn) CaptureRequest.FLASH_MODE_TORCH else CaptureRequest.FLASH_MODE_OFF
            )
        }
        applyZoomRegion()
    }



    // ---------------------------------------------------------------------------------
    // Photo capture and sequential image naming
    // ---------------------------------------------------------------------------------

    private fun ensurePhotoReader() {
        if (photoImageReader != null || cameraCharacteristics == null) return
        try {
            val map = cameraCharacteristics?.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            var best: Size? = null
            val sizes = map?.getOutputSizes(android.graphics.ImageFormat.JPEG)
            if (sizes != null) {
                for (size in sizes) {
                    if (size.width > 4096 || size.height > 4096) continue
                    val fourThree = size.width * 3 == size.height * 4
                    val old = best
                    if (old == null || (fourThree && !(old.width * 3 == old.height * 4)) ||
                        (fourThree == (old.width * 3 == old.height * 4) &&
                            size.width.toLong() * size.height > old.width.toLong() * old.height)) {
                        best = size
                    }
                }
            }
            val chosen = best ?: config?.videoSize ?: Size(640, 480)
            photoSize = chosen
            val reader = ImageReader.newInstance(chosen.width, chosen.height, android.graphics.ImageFormat.JPEG, 2)
            photoImageReader = reader
            reader.setOnImageAvailableListener({ imageReader ->
                var image: Image? = null
                try {
                    image = imageReader.acquireLatestImage() ?: return@setOnImageAvailableListener
                    val buffer = image.planes[0].buffer
                    val bytes = ByteArray(buffer.remaining())
                    buffer.get(bytes)
                    savePhoto(bytes)
                } catch (e: Exception) {
                    runOnUiThread {
                        Toast.makeText(this, "Could not save photo", Toast.LENGTH_SHORT).show()
                    }
                } finally {
                    image?.close()
                }
            }, backgroundHandler)
        } catch (e: RuntimeException) {
            photoImageReader = null
        }
    }

    private fun takePhoto() {
        val camera = cameraDevice ?: return
        val session = captureSession ?: return
        val reader = photoImageReader ?: return
        if (!photoMode) return
        try {
            val request = camera.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
            request.addTarget(reader.surface)
            val afModes = cameraCharacteristics?.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)
            afModes?.firstOrNull { it == CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE }?.let {
                request.set(CaptureRequest.CONTROL_AF_MODE, it)
            }
            request.set(CaptureRequest.JPEG_ORIENTATION, getOrientationHint())
            if (flashSupported) {
                request.set(
                    CaptureRequest.FLASH_MODE,
                    if (isFlashOn) CaptureRequest.FLASH_MODE_SINGLE else CaptureRequest.FLASH_MODE_OFF
                )
            }
            applyZoomTo(request)
            applyMeteringRegions(request)
            session.capture(request.build(), object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(
                    session: CameraCaptureSession,
                    request: CaptureRequest,
                    result: android.hardware.camera2.TotalCaptureResult
                ) {
                    playSound(soundCameraClick)
                }
            }, backgroundHandler)
        } catch (e: CameraAccessException) {
            Toast.makeText(this, "Could not take photo", Toast.LENGTH_SHORT).show()
        } catch (e: IllegalStateException) {
            Toast.makeText(this, "Could not take photo", Toast.LENGTH_SHORT).show()
        }
    }

    private fun applyZoomTo(request: CaptureRequest.Builder) {
        val array = activeArray ?: return
        val cropW = (array.width() / zoomRatio).toInt()
        val cropH = (array.height() / zoomRatio).toInt()
        val left = array.left + (array.width() - cropW) / 2
        val top = array.top + (array.height() - cropH) / 2
        request.set(CaptureRequest.SCALER_CROP_REGION, Rect(left, top, left + cropW, top + cropH))
    }

    @Throws(IOException::class)
    private fun savePhoto(bytes: ByteArray) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_DCIM + "/" + PHOTO_FOLDER)
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            val uri = insertWithSequentialName(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values, PHOTO_FOLDER, "Image_%04d.jpg", false
            )
            currentPhotoUri = uri
            try {
                val output = contentResolver.openOutputStream(uri)
                    ?: throw IOException("Could not open photo")
                output.use { it.write(bytes) }
                val done = ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }
                contentResolver.update(uri, done, null, null)
                currentPhotoUri = null
            } catch (e: Exception) {
                contentResolver.delete(uri, null, null)
                currentPhotoUri = null
                throw e
            }
        } else {
            val name = nextPhotoName()
            val dir = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM), PHOTO_FOLDER
            )
            if (!dir.exists() && !dir.mkdirs()) throw IOException("Could not create photo folder")
            val file = File(dir, name)
            currentPhotoFile = file
            java.io.FileOutputStream(file).use { it.write(bytes) }
            MediaScannerConnection.scanFile(
                this, arrayOf(file.absolutePath), arrayOf("image/jpeg"), null
            )
            currentPhotoFile = null
        }
        runOnUiThread { Toast.makeText(this, "Photo saved", Toast.LENGTH_SHORT).show() }
    }

    private fun nextSequentialIndex(used: Set<String>, pattern: String): Int {
        val marker = pattern.indexOf("%04d")
        if (marker < 0) return 0
        val prefix = pattern.substring(0, marker)
        val suffix = pattern.substring(marker + 4)
        var highest = -1
        for (name in used) {
            if (!name.startsWith(prefix) || !name.endsWith(suffix)) continue
            val numberEnd = name.length - suffix.length
            if (numberEnd < prefix.length) continue
            val number = name.substring(prefix.length, numberEnd).toIntOrNull()
            if (number != null) highest = maxOf(highest, number)
        }
        return highest + 1
    }

    @androidx.annotation.RequiresApi(Build.VERSION_CODES.Q)
    @Throws(IOException::class)
    private fun insertWithSequentialName(
        collection: Uri, values: ContentValues, folder: String, pattern: String, afterHighest: Boolean
    ): Uri {
        val used = usedNames(collection, folder)
        var index = if (afterHighest) nextSequentialIndex(used, pattern) else 0
        repeat(2000) {
            while (used.contains(String.format(Locale.US, pattern, index))) index++
            val name = String.format(Locale.US, pattern, index)
            values.put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            val uri = contentResolver.insert(collection, values)
                ?: throw IOException("Could not create the media entry")
            val actual = displayNameOf(uri)
            if (actual == null) {
                contentResolver.delete(uri, null, null)
                throw IOException("Could not verify the filename. Please try again.")
            }
            if (actual == name) return uri
            contentResolver.delete(uri, null, null)
            used.add(name)
            used.add(actual)
            index = maxOf(index + 1, nextSequentialIndex(used, pattern))
        }
        throw IOException("No free file name found")
    }

    @androidx.annotation.RequiresApi(Build.VERSION_CODES.Q)
    private fun usedNames(collection: Uri, folder: String): MutableSet<String> {
        val used = HashSet<String>()
        val projection = arrayOf(MediaStore.MediaColumns.DISPLAY_NAME)
        val selection = MediaStore.MediaColumns.RELATIVE_PATH + "=?"
        val args = arrayOf(Environment.DIRECTORY_DCIM + "/" + folder + "/")
        addNamesFromCollection(used, collection, projection, selection, args)
        addNamesFromCollection(
            used, MediaStore.Files.getContentUri("external"), projection, selection, args
        )
        return used
    }

    @androidx.annotation.RequiresApi(Build.VERSION_CODES.Q)
    @Suppress("DEPRECATION")
    private fun addNamesFromCollection(
        used: MutableSet<String>, collection: Uri, projection: Array<String>,
        selection: String, args: Array<String>
    ) {
        var target = collection
        val queryArgs = Bundle()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            queryArgs.putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE)
            queryArgs.putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_INCLUDE)
            queryArgs.putString(ContentResolver.QUERY_ARG_SQL_SELECTION, selection)
            queryArgs.putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, args)
        } else {
            target = MediaStore.setIncludePending(collection)
        }
        try {
            contentResolver.query(target, projection, selection, args, null)?.use { cursor ->
                while (cursor.moveToNext()) cursor.getString(0)?.let { used.add(it) }
            }
        } catch (e: RuntimeException) {
            e.printStackTrace()
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                contentResolver.query(collection, projection, queryArgs, null)?.use { cursor ->
                    while (cursor.moveToNext()) cursor.getString(0)?.let { used.add(it) }
                }
            } catch (e: RuntimeException) {
                e.printStackTrace()
            }
        }
    }

    @androidx.annotation.RequiresApi(Build.VERSION_CODES.Q)
    @Suppress("DEPRECATION")
    private fun displayNameOf(uri: Uri): String? {
        var target = uri
        val extras = Bundle()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            extras.putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE)
        } else {
            target = MediaStore.setIncludePending(uri)
        }
        return try {
            contentResolver.query(
                target, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), extras, null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val column = cursor.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
                    if (column >= 0) cursor.getString(column) else null
                } else null
            }
        } catch (e: RuntimeException) {
            e.printStackTrace()
            null
        }
    }

    /** Image_0000.jpg, Image_0001.jpg ... sequential image filename. */
    private fun nextPhotoName(): String {
        val used = HashSet<String>()
        val photoDir: File?
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val projection = arrayOf(MediaStore.MediaColumns.DISPLAY_NAME)
            val selection = MediaStore.MediaColumns.RELATIVE_PATH + "=?"
            val args = arrayOf(Environment.DIRECTORY_DCIM + "/" + PHOTO_FOLDER + "/")
            try {
                contentResolver.query(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI, projection, selection, args, null
                )?.use { cursor ->
                    while (cursor.moveToNext()) cursor.getString(0)?.let { used.add(it) }
                }
            } catch (e: RuntimeException) {
                e.printStackTrace()
            }
            photoDir = null
        } else {
            photoDir = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM), PHOTO_FOLDER
            )
        }
        var count = 0
        var name: String
        do {
            name = String.format(Locale.US, "Image_%04d.jpg", count++)
        } while (used.contains(name) || (photoDir != null && File(photoDir, name).exists()))
        return name
    }

    // ---------------------------------------------------------------------------------
    // Video recording (Kotlin migration of the original Java implementation)
    // ---------------------------------------------------------------------------------

    private fun toggleRecording() {
        if (startingRecording) return
        if (!isRecording) startRecording()
        else if (!isPaused) pauseRecording()
        else resumeRecording()
    }

    private fun startRecording() {
        val permission = videoReadPermission()
        if (permission != null && !hasPermission(permission)) {
            ActivityCompat.requestPermissions(this, arrayOf(permission), REQUEST_VIDEO_READ_PERMISSION)
            return
        }
        if (!hasPermission(Manifest.permission.RECORD_AUDIO)) {
            pendingVideoMode = true
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.RECORD_AUDIO), REQUEST_PERMISSIONS)
            return
        }
        val device = cameraDevice ?: return
        if (config == null || !viewFinder.isAvailable) return

        playSound(soundStartVideo)
        startSoundPlayedAtMs = android.os.SystemClock.elapsedRealtime()
        try {
            closeCaptureSession()
            setUpMediaRecorder()
            val surface = createPreviewSurface() ?: return
            val recorderSurface = mediaRecorder?.getSurface() ?: return
            val builder = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
            meteringRegion = null
            builder.addTarget(surface)
            builder.addTarget(recorderSurface)
            captureRequestBuilder = builder
            applyCommonSettings()
            device.createCaptureSession(
                Arrays.asList(surface, recorderSurface),
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        captureSession = session
                        updatePreview()
                        runOnUiThread { beginRecording() }
                    }
                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        runOnUiThread { onRecordingSetupFailed() }
                    }
                }, backgroundHandler
            )
        } catch (e: StorageException) {
            e.printStackTrace()
            onRecordingStorageFailed()
        } catch (e: Exception) {
            e.printStackTrace()
            onRecordingSetupFailed()
        }
    }

    private fun beginRecording() {
        if (mediaRecorder == null || !resumed) return
        val wait = START_SOUND_GUARD_MS -
            (android.os.SystemClock.elapsedRealtime() - startSoundPlayedAtMs)
        if (wait > 0) {
            startingRecording = true
            timerHandler.postDelayed(startRecorderRunnable, wait)
        } else startRecorderNow()
    }

    private fun startRecorderNow() {
        startingRecording = false
        if (mediaRecorder == null || captureSession == null || !resumed) {
            releaseMediaRecorder()
            finishOutput(false)
            return
        }
        try {
            mediaRecorder?.start()
        } catch (e: RuntimeException) {
            e.printStackTrace()
            onRecordingSetupFailed()
            return
        }
        isRecording = true
        isPaused = false
        btnStop.visibility = View.VISIBLE
        imgPauseIndicator.visibility = View.GONE
        startBlinkingDot()
        secondsElapsed = 0
        recordingStartElapsedMs = android.os.SystemClock.elapsedRealtime()
        tvTimer.text = "00:00"
        tvTimer.visibility = View.VISIBLE
        timerHandler.removeCallbacks(timerRunnable)
        timerHandler.postDelayed(timerRunnable, 1000)
    }

    private fun onRecordingStorageFailed() {
        releaseMediaRecorder()
        finishOutput(false)
        isRecording = false
        Toast.makeText(this, "Could not save the video. Please check free storage.", Toast.LENGTH_LONG).show()
        startPreview()
    }

    private fun onRecordingSetupFailed() {
        releaseMediaRecorder()
        finishOutput(false)
        isRecording = false
        if (lowerResolution()) startRecording()
        else {
            Toast.makeText(this, "Recording is not supported on this phone", Toast.LENGTH_LONG).show()
            startPreview()
        }
    }

    private fun lowerResolution(): Boolean {
        val current = config ?: return false
        val characteristics = cameraCharacteristics ?: return false
        val failedWidth = current.videoSize.width
        val lower = CameraCapabilities.createConfig(
            characteristics, supportedSizes, settingsManager.getResolutionWidth(), failedWidth - 1
        ) ?: return false
        maxAllowedWidth = failedWidth - 1
        config = lower
        settingsManager.setResolutionWidth(lower.videoSize.width)
        updateViewfinderRatio()
        Toast.makeText(
            this,
            String.format(Locale.US, "Resolution lowered to %d×%d for this phone", lower.videoSize.width, lower.videoSize.height),
            Toast.LENGTH_LONG
        ).show()
        return true
    }

    private fun pauseRecording() {
        val recorder = mediaRecorder ?: return
        try { recorder.pause() } catch (e: RuntimeException) { e.printStackTrace(); return }
        isPaused = true
        pauseStartedElapsedMs = android.os.SystemClock.elapsedRealtime()
        stopBlinkingDot()
        imgPauseIndicator.visibility = View.VISIBLE
        timerHandler.removeCallbacks(timerRunnable)
    }

    private fun resumeRecording() {
        val recorder = mediaRecorder ?: return
        try { recorder.resume() } catch (e: RuntimeException) { e.printStackTrace(); return }
        isPaused = false
        recordingStartElapsedMs += android.os.SystemClock.elapsedRealtime() - pauseStartedElapsedMs
        imgPauseIndicator.visibility = View.GONE
        startBlinkingDot()
        timerHandler.postDelayed(timerRunnable, 1000)
    }

    private fun stopRecording() = finishRecording(true)

    private fun finishRecording(restartPreview: Boolean) {
        var saved = false
        if (isRecording && mediaRecorder != null) {
            try {
                mediaRecorder?.stop()
                saved = true
            } catch (e: RuntimeException) {
                // A very short recording may not contain a valid MP4.
            }
            playSound(soundStopVideo)
        }
        closeCaptureSession()
        releaseMediaRecorder()
        finishOutput(saved)
        if (saved) Toast.makeText(this, "Video saved", Toast.LENGTH_SHORT).show()
        isRecording = false
        isPaused = false
        btnStop.visibility = View.GONE
        stopBlinkingDot()
        imgPauseIndicator.visibility = View.GONE
        timerHandler.removeCallbacks(timerRunnable)
        tvTimer.text = "00:00"
        updateModeUi()
        if (restartPreview) startPreview()
    }

    private class StorageException(message: String) : IOException(message)

    @Throws(IOException::class)
    private fun setUpMediaRecorder() {
        releaseMediaRecorder()
        val recordingConfig = config ?: throw IOException("Recording configuration unavailable")
        val withAudio = hasPermission(Manifest.permission.RECORD_AUDIO)
        mediaRecorder = CbrVideoRecorder(
            recordingConfig.videoSize.width,
            recordingConfig.videoSize.height,
            recordingConfig.frameRate,
            recordingConfig.bitrate,
            getOrientationHint(),
            withAudio
        )
        try {
            openOutput()
        } catch (e: IOException) {
            throw StorageException(e.message ?: "Could not create video file")
        } catch (e: SecurityException) {
            throw StorageException(e.message ?: "Storage permission denied")
        } catch (e: IllegalArgumentException) {
            throw StorageException(e.message ?: "Invalid video output")
        }
        mediaRecorder?.prepare()
    }

    private fun releaseMediaRecorder() {
        timerHandler.removeCallbacks(startRecorderRunnable)
        startingRecording = false
        try { mediaRecorder?.release() } catch (_: RuntimeException) { }
        mediaRecorder = null
    }

    private fun getOrientationHint(): Int {
        val characteristics = cameraCharacteristics ?: return 0
        val facing = characteristics.get(CameraCharacteristics.LENS_FACING)
        return if (facing != null && facing == CameraCharacteristics.LENS_FACING_FRONT)
            (sensorOrientation - deviceOrientationDegrees + 360) % 360
        else (sensorOrientation + deviceOrientationDegrees) % 360
    }

    private fun nextVideoName(): String {
        val used = HashSet<String>()
        var videoDir: File? = null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val projection = arrayOf(MediaStore.MediaColumns.DISPLAY_NAME)
            val selection = MediaStore.MediaColumns.RELATIVE_PATH + "=?"
            val args = arrayOf(Environment.DIRECTORY_DCIM + "/" + VIDEO_FOLDER + "/")
            try {
                contentResolver.query(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, projection, selection, args, null)?.use { cursor ->
                    while (cursor.moveToNext()) used.add(cursor.getString(0))
                }
            } catch (e: RuntimeException) { e.printStackTrace() }
        } else {
            videoDir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM), VIDEO_FOLDER)
            videoDir.listFiles()?.forEach { used.add(it.name) }
        }
        var count = nextSequentialIndex(used, "Video_%04d.mp4")
        var name: String
        do { name = String.format(Locale.US, "Video_%04d.mp4", count++) }
        while (used.contains(name) || (videoDir != null && File(videoDir, name).exists()))
        return name
    }

    @Throws(IOException::class)
    private fun openOutput() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
                put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DCIM + "/" + VIDEO_FOLDER)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            currentVideoUri = insertWithSequentialName(
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values, VIDEO_FOLDER, "Video_%04d.mp4", true
            )
            val uri = currentVideoUri ?: throw IOException("Could not create the video file")
            currentVideoPfd = contentResolver.openFileDescriptor(uri, "rw")
            val descriptor = currentVideoPfd?.fileDescriptor ?: throw IOException("Could not open the video file")
            mediaRecorder?.setOutputFile(descriptor)
        } else {
            val name = nextVideoName()
            val dcimDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM)
            val videoDir = File(dcimDir, VIDEO_FOLDER)
            if (!videoDir.exists() && !videoDir.mkdirs()) throw IOException("Could not create the folder")
            val file = File(videoDir, name)
            currentVideoFile = file
            mediaRecorder?.setOutputFile(file.absolutePath)
        }
    }

    private fun finishOutput(keep: Boolean) {
        try { currentVideoPfd?.close() } catch (_: IOException) { }
        currentVideoPfd = null
        currentVideoUri?.let { uri ->
            if (keep) {
                val values = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
                contentResolver.update(uri, values, null, null)
            } else contentResolver.delete(uri, null, null)
        }
        currentVideoUri = null
        currentVideoFile?.let { file ->
            if (keep) MediaScannerConnection.scanFile(this, arrayOf(file.absolutePath), null, null)
            else file.delete()
        }
        currentVideoFile = null
    }

    // Stage 6: camera switching, flash, focus, metering, background thread and zoom controls.

    private fun setupOrientationListener() {
        orientationEventListener = object : OrientationEventListener(this) {
            override fun onOrientationChanged(orientation: Int) {
                if (orientation == ORIENTATION_UNKNOWN) return
                deviceOrientationDegrees = when {
                    orientation >= 315 || orientation < 45 -> 0
                    orientation < 135 -> 90
                    orientation < 225 -> 180
                    else -> 270
                }
            }
        }
    }

    private fun findOtherCameraId(): String? {
        val currentId = cameraId ?: return null
        val characteristics = cameraCharacteristics ?: return null
        val manager = getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val facing = characteristics.get(CameraCharacteristics.LENS_FACING)
        val wanted = if (facing == CameraCharacteristics.LENS_FACING_FRONT)
            CameraCharacteristics.LENS_FACING_BACK else CameraCharacteristics.LENS_FACING_FRONT
        val id = CameraCapabilities.findCameraId(manager, wanted)
        return if (id != null && id != currentId) id else null
    }

    private fun switchCamera() {
        if (isRecording) return
        val otherId = findOtherCameraId() ?: return
        closeCamera()
        cameraId = otherId
        openCameraSafely()
    }

    private fun toggleFlash() {
        val builder = captureRequestBuilder ?: return
        if (!flashSupported || cameraDevice == null) return
        isFlashOn = !isFlashOn
        builder.set(CaptureRequest.FLASH_MODE,
            if (isFlashOn) CaptureRequest.FLASH_MODE_TORCH else CaptureRequest.FLASH_MODE_OFF)
        updatePreview()
    }

    private fun closeCamera() {
        closeCaptureSession()
        cameraDevice?.close()
        cameraDevice = null
        releaseMediaRecorder()
        previewSurface?.release()
        previewSurface = null
        photoImageReader?.close()
        photoImageReader = null
        cameraOpening = false
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupTouchToFocus() {
        scaleGestureDetector = object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                isScaling = true
                return true
            }
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                if (cameraDevice != null && maxZoomRatio > 1.0f) {
                    zoomRatio = (zoomRatio * detector.scaleFactor).coerceIn(1.0f, maxZoomRatio)
                    applyZoom()
                    updateZoomIndicator()
                }
                return true
            }
            override fun onScaleEnd(detector: ScaleGestureDetector) { }
        }.let { ScaleGestureDetector(this, it) }

        viewFinder.setOnTouchListener { view, event ->
            scaleGestureDetector?.onTouchEvent(event)
            when (event.actionMasked) {
                MotionEvent.ACTION_POINTER_DOWN -> isScaling = true
                MotionEvent.ACTION_UP -> {
                    if (!isScaling && event.eventTime - event.downTime < 500) {
                        focusAt(event.x, event.y)
                        view.performClick()
                    }
                    isScaling = false
                }
                MotionEvent.ACTION_CANCEL -> isScaling = false
            }
            true
        }
    }

    private fun maxRegions(key: CameraCharacteristics.Key<Int>): Int =
        cameraCharacteristics?.get(key) ?: 0

    private fun canAutoFocus(): Boolean {
        val modes = cameraCharacteristics?.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES) ?: return false
        return modes.any { it != CaptureRequest.CONTROL_AF_MODE_OFF }
    }

    private fun focusAt(viewX: Float, viewY: Float) {
        val device = cameraDevice ?: return
        val session = captureSession ?: return
        val builder = captureRequestBuilder ?: return
        val characteristics = cameraCharacteristics ?: return
        if (!canAutoFocus()) return
        val width = viewFinder.width
        val height = viewFinder.height
        if (width <= 0 || height <= 0) return

        meteringRegion = arrayOf(buildMeteringRectangle(viewX / width, viewY / height))
        try {
            builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
            builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START)
            applyMeteringRegions(builder)
            session.capture(builder.build(), object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(
                    session: CameraCaptureSession,
                    request: CaptureRequest,
                    result: android.hardware.camera2.TotalCaptureResult
                ) {
                    timerHandler.removeCallbacks(releaseFocusRunnable)
                    timerHandler.postDelayed(releaseFocusRunnable, FOCUS_LOCK_MS)
                }
            }, backgroundHandler)
            showFocusRing(viewX, viewY)
        } catch (e: CameraAccessException) { e.printStackTrace() }
        catch (e: IllegalStateException) { e.printStackTrace() }
    }

    private fun releaseFocusLock() {
        val builder = captureRequestBuilder ?: return
        val session = captureSession ?: return
        try {
            builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_CANCEL)
            builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
            builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE)
            meteringRegion = null
            applyMeteringRegions(builder)
            session.setRepeatingRequest(builder.build(), null, backgroundHandler)
        } catch (e: CameraAccessException) { e.printStackTrace() }
        catch (e: IllegalStateException) { e.printStackTrace() }
    }

    private fun applyMeteringRegions(request: CaptureRequest.Builder) {
        val region = meteringRegion ?: return
        if (maxRegions(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) > 0)
            request.set(CaptureRequest.CONTROL_AF_REGIONS, region)
        if (maxRegions(CameraCharacteristics.CONTROL_MAX_REGIONS_AE) > 0)
            request.set(CaptureRequest.CONTROL_AE_REGIONS, region)
    }

    private fun currentCropRegion(): Rect {
        val array = activeArray ?: return Rect()
        val cropW = (array.width() / zoomRatio).toInt()
        val cropH = (array.height() / zoomRatio).toInt()
        val left = array.left + (array.width() - cropW) / 2
        val top = array.top + (array.height() - cropH) / 2
        return Rect(left, top, left + cropW, top + cropH)
    }

    @Suppress("DEPRECATION")
    private fun displayRotationDegrees(): Int = when (windowManager.defaultDisplay.rotation) {
        Surface.ROTATION_90 -> 90
        Surface.ROTATION_180 -> 180
        Surface.ROTATION_270 -> 270
        else -> 0
    }

    private fun buildMeteringRectangle(nx: Float, ny: Float): MeteringRectangle {
        val characteristics = cameraCharacteristics ?: return MeteringRectangle(Rect(0, 0, 1, 1), 1)
        val facing = characteristics.get(CameraCharacteristics.LENS_FACING)
        val front = facing == CameraCharacteristics.LENS_FACING_FRONT
        val display = displayRotationDegrees()
        val x = (if (front) 1f - nx else nx) - 0.5f
        val y = ny - 0.5f
        val turn = if (front) (sensorOrientation + display) % 360
            else (sensorOrientation - display + 360) % 360
        val (sx, sy) = when (turn) {
            90 -> y to -x
            180 -> -x to -y
            270 -> -y to x
            else -> x to y
        }
        val crop = currentCropRegion()
        val centerX = (crop.left + (sx + 0.5f) * crop.width()).roundToInt()
        val centerY = (crop.top + (sy + 0.5f) * crop.height()).roundToInt()
        val half = maxOf(1, (0.1f * minOf(crop.width(), crop.height())).roundToInt())
        val array = activeArray ?: crop
        val area = Rect(
            maxOf(array.left, centerX - half), maxOf(array.top, centerY - half),
            minOf(array.right - 1, centerX + half), minOf(array.bottom - 1, centerY + half)
        )
        return MeteringRectangle(area, MeteringRectangle.METERING_WEIGHT_MAX - 1)
    }

    private fun showFocusRing(viewX: Float, viewY: Float) {
        val parent = viewFinder.parent as? ViewGroup ?: return
        hideFocusRing()
        val density = resources.displayMetrics.density
        val size = (72 * density).roundToInt()
        val cx = (viewFinder.left + viewX).roundToInt()
        val cy = (viewFinder.top + viewY).roundToInt()
        val ring = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.TRANSPARENT)
            setStroke(maxOf(2, (2 * density).roundToInt()), Color.WHITE)
        }
        val startHalf = (size / 2f * 1.6f).roundToInt()
        ring.setBounds(cx - startHalf, cy - startHalf, cx + startHalf, cy + startHalf)
        parent.overlay.add(ring)
        focusRing = ring
        ValueAnimator.ofFloat(1.6f, 1f).apply {
            duration = 180
            addUpdateListener { animation ->
                val half = (size / 2f * (animation.animatedValue as Float)).roundToInt()
                ring.setBounds(cx - half, cy - half, cx + half, cy + half)
                parent.invalidate()
            }
            start()
        }
        timerHandler.removeCallbacks(hideFocusRingRunnable)
        timerHandler.postDelayed(hideFocusRingRunnable, FOCUS_RING_MS)
    }

    private fun hideFocusRing() {
        timerHandler.removeCallbacks(hideFocusRingRunnable)
        val ring = focusRing
        val parent = viewFinder.parent as? ViewGroup
        if (ring != null && parent != null) {
            parent.overlay.remove(ring)
            parent.invalidate()
        }
        focusRing = null
    }

    private fun closeCaptureSession() {
        captureSession?.close()
        captureSession = null
    }

    private fun startBackgroundThread() {
        if (backgroundThread != null) return
        backgroundThread = HandlerThread("CameraBackground").also { it.start() }
        backgroundHandler = Handler(backgroundThread!!.looper)
    }

    private fun stopBackgroundThread() {
        val thread = backgroundThread ?: return
        thread.quitSafely()
        try { thread.join() } catch (e: InterruptedException) { e.printStackTrace() }
        backgroundThread = null
        backgroundHandler = null
    }

    private fun startBlinkingDot() {
        redBlinkingDot.visibility = View.VISIBLE
        AlphaAnimation(1.0f, 0.0f).apply {
            duration = 500
            repeatCount = Animation.INFINITE
            repeatMode = Animation.REVERSE
            redBlinkingDot.startAnimation(this)
        }
    }

    private fun stopBlinkingDot() {
        redBlinkingDot.clearAnimation()
        redBlinkingDot.visibility = View.INVISIBLE
    }

    private fun setupZoomControls() {
        val zoomIn = object : Runnable {
            override fun run() {
                if (cameraDevice != null && zoomRatio < maxZoomRatio) {
                    val step = maxOf(0.12f, zoomRatio * 0.18f)
                    zoomRatio = minOf(zoomRatio + step, maxZoomRatio)
                    applyZoom(); updateZoomIndicator(); zoomHandler.postDelayed(this, 12)
                }
            }
        }
        val zoomOut = object : Runnable {
            override fun run() {
                if (cameraDevice != null && zoomRatio > 1.0f) {
                    val step = maxOf(0.12f, zoomRatio * 0.18f)
                    zoomRatio = maxOf(zoomRatio - step, 1.0f)
                    applyZoom(); updateZoomIndicator(); zoomHandler.postDelayed(this, 12)
                }
            }
        }
        btnZoomIn.setOnTouchListener { view, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> { zoomHandler.removeCallbacks(zoomIn); zoomHandler.post(zoomIn) }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { zoomHandler.removeCallbacks(zoomIn); view.performClick() }
            }
            true
        }
        btnZoomOut.setOnTouchListener { view, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> { zoomHandler.removeCallbacks(zoomOut); zoomHandler.post(zoomOut) }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { zoomHandler.removeCallbacks(zoomOut); view.performClick() }
            }
            true
        }
        updateZoomIndicator()
    }

    private fun updateZoomIndicator() {
        if (::tvZoomIndicator.isInitialized) {
            tvZoomIndicator.text = String.format(Locale.US, "%.1fx", zoomRatio)
            tvZoomIndicator.visibility = View.VISIBLE
        }
    }

    private fun applyZoom() {
        val builder = captureRequestBuilder ?: return
        applyZoomRegion()
        updateZoomIndicator()
        updatePreview()
    }

    private fun applyZoomRegion() {
        val builder = captureRequestBuilder ?: return
        val array = activeArray ?: return
        val cropW = (array.width() / zoomRatio).toInt()
        val cropH = (array.height() / zoomRatio).toInt()
        val left = array.left + (array.width() - cropW) / 2
        val top = array.top + (array.height() - cropH) / 2
        builder.set(CaptureRequest.SCALER_CROP_REGION, Rect(left, top, left + cropW, top + cropH))
    }

}
