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
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.graphics.drawable.GradientDrawable
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.MeteringRectangle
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
import android.os.SystemClock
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
import androidx.annotation.RequiresApi
import androidx.appcompat.app.AppCompatActivity
import androidx.constraintlayout.widget.ConstraintLayout
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.Locale
import kotlin.math.max
import kotlin.math.min

@Suppress("DEPRECATION")
class MainActivity : AppCompatActivity() {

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
    private var supportedSizes: List<Size> = emptyList()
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

    // Start sound: recording begins only after it has finished playing, so it is never recorded.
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
    private var currentVideoUri: Uri? = null               // Android 10+ (MediaStore)
    private var currentVideoFile: File? = null             // Android 9 and older
    private var currentVideoPfd: ParcelFileDescriptor? = null
    private var currentPhotoUri: Uri? = null
    private var currentPhotoFile: File? = null

    private var secondsElapsed = 0
    private val timerHandler = Handler(Looper.getMainLooper())
    private val timerRunnable = object : Runnable {
        override fun run() {
            secondsElapsed = ((SystemClock.elapsedRealtime() - recordingStartElapsedMs) / 1000L).toInt()
            val mins = secondsElapsed / 60
            val secs = secondsElapsed % 60
            tvTimer.text = String.format(Locale.US, "%02d:%02d", mins, secs)
            timerHandler.postDelayed(this, 1000)
        }
    }

    private val zoomHandler = Handler(Looper.getMainLooper())
    private var zoomRatio = 1.0f
    private var maxZoomRatio = 1.0f
    private lateinit var scaleGestureDetector: ScaleGestureDetector
    private var isScaling = false

    private val surfaceTextureListener = object : TextureView.SurfaceTextureListener {
        override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
            openCameraSafely()
        }

        override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {}

        override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean = true

        override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {}
    }

    // ---------------------------------------------------------------------------------
    // Activity lifecycle
    // ---------------------------------------------------------------------------------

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
            // Left the app while waiting for the start sound to finish: nothing recorded yet.
            releaseMediaRecorder()
            finishOutput(false)
        }
        if (isRecording) {
            finishRecording(false) // save what we have instead of losing the video
        }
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

    @Suppress("UNUSED_PARAMETER")
    private fun playSound(soundId: Int) {
        // Intentionally silent.
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<String>,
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
                    "पुरानी वीडियो के नाम जाँचने के लिए Videos access की अनुमति जरूरी है",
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
        if (listener != null && listener.canDetectOrientation()) {
            listener.enable()
        }
        if (viewFinder.isAvailable) {
            openCameraSafely()
        } else {
            viewFinder.surfaceTextureListener = surfaceTextureListener
        }
    }

    // ---------------------------------------------------------------------------------
    // Permissions
    // ---------------------------------------------------------------------------------

    /** Must have: camera (and storage on Android 9 and older). Microphone is optional. */
    private fun requiredPermissions(): Array<String> {
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
            return arrayOf(Manifest.permission.CAMERA, Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }
        return arrayOf(Manifest.permission.CAMERA)
    }

    /** Permission needed to read videos made by an earlier installation of this app. */
    private fun videoReadPermission(): String? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            return Manifest.permission.READ_MEDIA_VIDEO
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            return Manifest.permission.READ_EXTERNAL_STORAGE
        }
        return null // Android 9 and older already use WRITE_EXTERNAL_STORAGE.
    }

    private fun hasPermission(permission: String): Boolean {
        return ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED
    }

    private fun allPermissionsGranted(): Boolean {
        for (permission in requiredPermissions()) {
            if (!hasPermission(permission)) return false
        }
        return true
    }

    // ---------------------------------------------------------------------------------
    // Views
    // ---------------------------------------------------------------------------------

    /**
     * Gives the screen the same look on every phone: the layout is padded by the REAL status bar,
     * notch/cutout and navigation bar sizes of the device instead of fixed dp margins.
     */
    private fun setupWindowInsets() {
        window.statusBarColor = Color.BLACK
        window.navigationBarColor = Color.BLACK
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val root = findViewById<View>(R.id.rootLayout)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            WindowInsetsCompat.CONSUMED
        }
    }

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
        btnStop.visibility = if (photoMode) View.GONE else (if (isRecording) View.VISIBLE else View.GONE)
        // Timer shows only while recording. INVISIBLE (not GONE) keeps the top bar from moving.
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

    /** Makes the viewfinder the same shape as the selected capture mode. */
    private fun updateViewfinderRatio() {
        val cfg = config ?: return
        val portraitSensor = sensorOrientation == 90 || sensorOrientation == 270
        val w = cfg.previewSize.width
        val h = cfg.previewSize.height
        val ratio = if (portraitSensor) "$h:$w" else "$w:$h"

        val params = viewFinder.layoutParams as ConstraintLayout.LayoutParams
        if (ratio != params.dimensionRatio) {
            params.dimensionRatio = ratio
            viewFinder.layoutParams = params
        }
    }

    /** Hides buttons this camera cannot use (flash on a front camera, switch on a one-camera phone). */
    private fun updateControlsForCamera() {
        btnFlash.visibility = if (flashSupported) View.VISIBLE else View.INVISIBLE
        btnSwitchCam.visibility = if (findOtherCameraId() != null) View.VISIBLE else View.INVISIBLE
    }

    // ---------------------------------------------------------------------------------
    // Opening the camera
    // ---------------------------------------------------------------------------------

    private fun openCameraSafely() {
        if (!allPermissionsGranted() || cameraDevice != null || cameraOpening
            || backgroundHandler == null || !resumed
        ) {
            return
        }

        val manager = getSystemService(Context.CAMERA_SERVICE) as CameraManager
        try {
            var id = cameraId
            if (id == null) {
                id = CameraCapabilities.findDefaultCameraId(manager)
                cameraId = id
            }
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

            // Ask the phone what it can do, then pick the best match for the user's choice
            supportedSizes = CameraCapabilities.getSupportedVideoSizes(characteristics)
            val newConfig = CameraCapabilities.createConfig(
                characteristics, supportedSizes,
                settingsManager.resolutionWidth, maxAllowedWidth
            )
            config = newConfig
            if (newConfig == null) {
                Toast.makeText(this, "This camera cannot record video", Toast.LENGTH_LONG).show()
                return
            }
            updateViewfinderRatio()
            updateControlsForCamera()

            if (ActivityCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
                == PackageManager.PERMISSION_GRANTED
            ) {
                cameraOpening = true
                manager.openCamera(id, stateCallback, backgroundHandler)
            }
        } catch (e: CameraAccessException) {
            onOpenCameraError(e)
        } catch (e: SecurityException) {
            onOpenCameraError(e)
        } catch (e: IllegalArgumentException) {
            onOpenCameraError(e)
        }
    }

    private fun onOpenCameraError(e: Exception) {
        cameraOpening = false
        e.printStackTrace()
    }

    private val stateCallback = object : CameraDevice.StateCallback() {
        override fun onOpened(camera: CameraDevice) {
            cameraOpening = false
            if (!resumed) { // the user left while the camera was opening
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

    // ---------------------------------------------------------------------------------
    // Preview
    // ---------------------------------------------------------------------------------

    private fun createPreviewSurface(): Surface? {
        val texture = viewFinder.surfaceTexture
        val cfg = config
        if (texture == null || cfg == null) return null
        texture.setDefaultBufferSize(cfg.previewSize.width, cfg.previewSize.height)
        previewSurface?.release()
        val surface = Surface(texture)
        previewSurface = surface
        return surface
    }

    private fun startPreview() {
        val device = cameraDevice
        if (device == null || config == null || !viewFinder.isAvailable) return
        try {
            closeCaptureSession()
            val surface = createPreviewSurface() ?: return

            val builder = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
            captureRequestBuilder = builder
            meteringRegion = null
            builder.addTarget(surface)
            applyCommonSettings()

            val surfaces = ArrayList<Surface>()
            surfaces.add(surface)
            if (photoMode) {
                ensurePhotoReader()
                photoImageReader?.let { surfaces.add(it.surface) }
            }

            device.createCaptureSession(surfaces, object : CameraCaptureSession.StateCallback() {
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

    /** The phone refused the preview at this size: step down one size and try again. */
    private fun onPreviewFailed() {
        if (!lowerResolution()) {
            Toast.makeText(this, "Preview is not supported on this camera", Toast.LENGTH_LONG).show()
            return
        }
        startPreview()
    }

    private fun updatePreview() {
        val session = captureSession
        val builder = captureRequestBuilder
        if (cameraDevice == null || session == null || builder == null) return
        try {
            session.setRepeatingRequest(builder.build(), null, backgroundHandler)
        } catch (e: CameraAccessException) {
            e.printStackTrace()
        } catch (e: IllegalStateException) {
            e.printStackTrace()
        }
    }

    /** Settings shared by the preview and the recording request. */
    private fun applyCommonSettings() {
        val builder = captureRequestBuilder
        val cfg = config
        if (builder == null || cfg == null) return

        cfg.fpsRange?.let {
            builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it)
        }
        val antibanding = cameraCharacteristics?.let { CameraCapabilities.pickAntibandingMode(it) }
        if (antibanding != null) {
            builder.set(CaptureRequest.CONTROL_AE_ANTIBANDING_MODE, antibanding)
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
    // Photo capture
    // ---------------------------------------------------------------------------------

    private fun ensurePhotoReader() {
        val characteristics = cameraCharacteristics
        if (photoImageReader != null || characteristics == null) return
        try {
            val map = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            var best: Size? = null
            if (map != null) {
                val sizes: Array<Size>? = map.getOutputSizes(ImageFormat.JPEG)
                if (sizes != null) {
                    for (s in sizes) {
                        if (s.width > 4096 || s.height > 4096) continue
                        val fourThree = s.width * 3 == s.height * 4
                        if (best == null || (fourThree && !(best.width * 3 == best.height * 4))
                            || (fourThree == (best.width * 3 == best.height * 4)
                                    && s.width.toLong() * s.height > best.width.toLong() * best.height)
                        ) {
                            best = s
                        }
                    }
                }
            }
            val chosen = best ?: (config?.videoSize ?: Size(640, 480))
            photoSize = chosen
            val reader = ImageReader.newInstance(chosen.width, chosen.height, ImageFormat.JPEG, 2)
            photoImageReader = reader
            reader.setOnImageAvailableListener({ r ->
                var image: Image? = null
                try {
                    image = r.acquireLatestImage()
                    if (image == null) return@setOnImageAvailableListener
                    val buffer = image.planes[0].buffer
                    val bytes = ByteArray(buffer.remaining())
                    buffer.get(bytes)
                    savePhoto(bytes)
                } catch (e: Exception) {
                    runOnUiThread {
                        Toast.makeText(this@MainActivity, "Could not save photo", Toast.LENGTH_SHORT).show()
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
        val device = cameraDevice
        val session = captureSession
        val reader = photoImageReader
        val characteristics = cameraCharacteristics
        if (photoMode && device != null && session != null && reader != null && characteristics != null) {
            try {
                val request = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
                request.addTarget(reader.surface)
                val afModes = characteristics.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)
                if (afModes != null) {
                    for (mode in afModes) {
                        if (mode == CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE) {
                            request.set(CaptureRequest.CONTROL_AF_MODE, mode)
                            break
                        }
                    }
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
                        result: TotalCaptureResult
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
    }

    private fun applyZoomTo(request: CaptureRequest.Builder) {
        val area = activeArray ?: return
        val cropW = (area.width() / zoomRatio).toInt()
        val cropH = (area.height() / zoomRatio).toInt()
        val left = area.left + (area.width() - cropW) / 2
        val top = area.top + (area.height() - cropH) / 2
        request.set(CaptureRequest.SCALER_CROP_REGION, Rect(left, top, left + cropW, top + cropH))
    }

    @Throws(IOException::class)
    private fun savePhoto(bytes: ByteArray) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues()
            values.put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            values.put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_DCIM + "/" + PHOTO_FOLDER)
            values.put(MediaStore.Images.Media.IS_PENDING, 1)
            val uri = insertWithSequentialName(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values, PHOTO_FOLDER, "Image_%04d.jpg", false
            )
            currentPhotoUri = uri
            val out = contentResolver.openOutputStream(uri) ?: throw IOException("Could not open photo")
            out.use { it.write(bytes) }
            val done = ContentValues()
            done.put(MediaStore.Images.Media.IS_PENDING, 0)
            contentResolver.update(uri, done, null, null)
            currentPhotoUri = null
        } else {
            val name = nextPhotoName()
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM), PHOTO_FOLDER)
            if (!dir.exists() && !dir.mkdirs()) throw IOException("Could not create photo folder")
            val file = File(dir, name)
            currentPhotoFile = file
            FileOutputStream(file).use { it.write(bytes) }
            MediaScannerConnection.scanFile(this, arrayOf(file.absolutePath), arrayOf("image/jpeg"), null)
            currentPhotoFile = null
        }
        runOnUiThread { Toast.makeText(this, "Photo saved", Toast.LENGTH_SHORT).show() }
    }

    /**
     * Finds the next free number for a sequential name
     * (Video_0000.mp4, Video_0001.mp4 ...): one more than the highest number already used.
     *
     * Includes pending/trashed MediaStore rows while checking names, so interrupted
     * recordings are not overlooked before choosing the next sequential filename.
     */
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
            try {
                val number = name.substring(prefix.length, numberEnd)
                highest = max(highest, number.toInt())
            } catch (ignored: NumberFormatException) {
            }
        }
        return highest + 1
    }

    /** Creates the MediaStore entry with the next free sequential name. */
    @RequiresApi(Build.VERSION_CODES.Q)
    @Throws(IOException::class)
    private fun insertWithSequentialName(
        collection: Uri,
        values: ContentValues,
        folder: String,
        pattern: String,
        afterHighest: Boolean
    ): Uri {
        val used = usedNames(collection, folder)
        var index = if (afterHighest) nextSequentialIndex(used, pattern) else 0

        repeat(2000) {
            while (used.contains(String.format(Locale.US, pattern, index))) {
                index++
            }
            val name = String.format(Locale.US, pattern, index)

            values.put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            val uri = contentResolver.insert(collection, values)
                ?: throw IOException("Could not create the media entry")

            val actual = displayNameOf(uri)

            // Never accept an entry unless Android confirms its exact display name.
            // A null result is not proof that the requested name was assigned.
            if (actual == null) {
                contentResolver.delete(uri, null, null)
                throw IOException("Could not verify the filename. Please try again.")
            }

            if (actual == name) {
                return uri
            }

            // Android found a name collision and silently changed the name (for example,
            // to Video_0000 (1).mp4). Delete that entry and retry with the next sequence.
            contentResolver.delete(uri, null, null)
            used.add(name)
            used.add(actual)
            index = max(index + 1, nextSequentialIndex(used, pattern))
        }
        throw IOException("No free file name found")
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun usedNames(collection: Uri, folder: String): MutableSet<String> {
        val used = HashSet<String>()
        val projection = arrayOf(MediaStore.MediaColumns.DISPLAY_NAME)
        val selection = MediaStore.MediaColumns.RELATIVE_PATH + "=?"
        val args = arrayOf(Environment.DIRECTORY_DCIM + "/" + folder + "/")

        // Include pending entries too. A previous recording may have been interrupted
        // before IS_PENDING was cleared; ordinary MediaStore queries hide those rows,
        // but the underlying filename can still block a new file with the same name.
        addNamesFromCollection(used, collection, projection, selection, args)
        addNamesFromCollection(
            used, MediaStore.Files.getContentUri("external"),
            projection, selection, args
        )
        return used
    }

    private fun collectNames(cursor: Cursor?, used: MutableSet<String>) {
        cursor?.use {
            while (it.moveToNext()) {
                val name: String? = it.getString(0)
                if (name != null) used.add(name)
            }
        }
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun addNamesFromCollection(
        used: MutableSet<String>,
        collection: Uri,
        projection: Array<String>,
        selection: String,
        args: Array<String>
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
            collectNames(contentResolver.query(target, projection, selection, args, null), used)
        } catch (e: RuntimeException) {
            e.printStackTrace()
        }

        // Android 11+ supports the Bundle query form for explicitly including pending
        // and trashed rows. Use it as well so provider filtering cannot hide old entries.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                collectNames(contentResolver.query(collection, projection, queryArgs, null), used)
            } catch (e: RuntimeException) {
                e.printStackTrace()
            }
        }
    }

    /** The name Android really gave the new entry (it is still "pending", so ask for those too). */
    @RequiresApi(Build.VERSION_CODES.Q)
    private fun displayNameOf(uri: Uri): String? {
        var target = uri
        val extras = Bundle()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            extras.putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE)
        } else {
            target = MediaStore.setIncludePending(uri)
        }
        try {
            contentResolver.query(
                target, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), extras, null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameColumn = cursor.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
                    if (nameColumn >= 0) return cursor.getString(nameColumn)
                }
            }
        } catch (e: RuntimeException) {
            e.printStackTrace()
        }
        return null
    }

    /** Image_0000.jpg, Image_0001.jpg ... sequential image filename. */
    private fun nextPhotoName(): String {
        val used = HashSet<String>()
        var photoDir: File? = null

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val projection = arrayOf(MediaStore.MediaColumns.DISPLAY_NAME)
            val selection = MediaStore.MediaColumns.RELATIVE_PATH + "=?"
            val args = arrayOf(Environment.DIRECTORY_DCIM + "/" + PHOTO_FOLDER + "/")
            try {
                collectNames(
                    contentResolver.query(
                        MediaStore.Images.Media.EXTERNAL_CONTENT_URI, projection, selection, args, null
                    ), used
                )
            } catch (e: RuntimeException) {
                e.printStackTrace()
            }
        } else {
            photoDir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM), PHOTO_FOLDER)
        }

        var count = 0
        var name: String
        do {
            name = String.format(Locale.US, "Image_%04d.jpg", count++)
        } while (used.contains(name) || (photoDir != null && File(photoDir, name).exists()))
        return name
    }

    // ---------------------------------------------------------------------------------
    // Recording
    // ---------------------------------------------------------------------------------

    private fun toggleRecording() {
        if (startingRecording) return
        if (!isRecording) {
            startRecording()
        } else if (!isPaused) {
            pauseRecording()
        } else {
            resumeRecording()
        }
    }

    private fun startRecording() {
        // Without this permission MediaStore may hide videos created before the app was
        // reinstalled, causing the sequential filename scan to miss an existing name.
        val videoPermission = videoReadPermission()
        if (videoPermission != null && !hasPermission(videoPermission)) {
            ActivityCompat.requestPermissions(
                this, arrayOf(videoPermission), REQUEST_VIDEO_READ_PERMISSION
            )
            return
        }

        if (!hasPermission(Manifest.permission.RECORD_AUDIO)) {
            pendingVideoMode = true
            ActivityCompat.requestPermissions(
                this, arrayOf(Manifest.permission.RECORD_AUDIO), REQUEST_PERMISSIONS
            )
            return
        }
        val device = cameraDevice
        if (device == null || config == null || !viewFinder.isAvailable) return

        // Start sound plays now, while the camera gets ready. Recording itself starts after it.
        playSound(soundStartVideo)
        startSoundPlayedAtMs = SystemClock.elapsedRealtime()

        try {
            closeCaptureSession()
            setUpMediaRecorder()

            val surface = createPreviewSurface() ?: return
            val recorderSurface = mediaRecorder?.surface
                ?: throw IllegalStateException("Recorder has no surface")

            val builder = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
            captureRequestBuilder = builder
            meteringRegion = null
            builder.addTarget(surface)
            builder.addTarget(recorderSurface)
            applyCommonSettings()

            device.createCaptureSession(
                listOf(surface, recorderSurface),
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

        // The start sound began when the button was tapped. Recording starts only once it has
        // finished, otherwise the microphone would record it. The camera usually needs longer
        // than that to get ready anyway, so this adds little or no extra waiting.
        val wait = START_SOUND_GUARD_MS - (SystemClock.elapsedRealtime() - startSoundPlayedAtMs)
        if (wait > 0) {
            startingRecording = true
            timerHandler.postDelayed(startRecorderRunnable, wait)
        } else {
            startRecorderNow()
        }
    }

    private fun startRecorderNow() {
        startingRecording = false

        val recorder = mediaRecorder
        if (recorder == null || captureSession == null || !resumed) {
            // The camera was closed or switched while we waited: drop this recording quietly.
            releaseMediaRecorder()
            finishOutput(false)
            return
        }

        try {
            recorder.start()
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
        recordingStartElapsedMs = SystemClock.elapsedRealtime()
        tvTimer.text = "00:00"
        tvTimer.visibility = View.VISIBLE
        timerHandler.removeCallbacks(timerRunnable)
        timerHandler.postDelayed(timerRunnable, 1000)
    }

    /** The video file could not be created (storage full or blocked) - a smaller size will not help. */
    private fun onRecordingStorageFailed() {
        releaseMediaRecorder()
        finishOutput(false)
        isRecording = false
        Toast.makeText(this, "Could not save the video. Please check free storage.", Toast.LENGTH_LONG).show()
        startPreview()
    }

    /**
     * This phone could not record at the current size. Instead of failing silently the app
     * steps down to the next smaller size, remembers it, and tries again by itself.
     */
    private fun onRecordingSetupFailed() {
        releaseMediaRecorder()
        finishOutput(false)
        isRecording = false

        if (lowerResolution()) {
            startRecording()
        } else {
            Toast.makeText(this, "Recording is not supported on this phone", Toast.LENGTH_LONG).show()
            startPreview()
        }
    }

    /** Switches to the next smaller supported size. Returns false if there is none. */
    private fun lowerResolution(): Boolean {
        val cfg = config
        val characteristics = cameraCharacteristics
        if (cfg == null || characteristics == null) return false

        val failedWidth = cfg.videoSize.width
        val lower = CameraCapabilities.createConfig(
            characteristics, supportedSizes,
            settingsManager.resolutionWidth, failedWidth - 1
        ) ?: return false

        maxAllowedWidth = failedWidth - 1
        config = lower
        settingsManager.resolutionWidth = lower.videoSize.width
        updateViewfinderRatio()
        Toast.makeText(
            this,
            String.format(
                Locale.US, "Resolution lowered to %d×%d for this phone",
                lower.videoSize.width, lower.videoSize.height
            ),
            Toast.LENGTH_LONG
        ).show()
        return true
    }

    private fun pauseRecording() {
        val recorder = mediaRecorder ?: return
        try {
            recorder.pause()
        } catch (e: RuntimeException) {
            e.printStackTrace()
            return
        }
        isPaused = true
        pauseStartedElapsedMs = SystemClock.elapsedRealtime()
        stopBlinkingDot()
        imgPauseIndicator.visibility = View.VISIBLE
        timerHandler.removeCallbacks(timerRunnable)
    }

    private fun resumeRecording() {
        val recorder = mediaRecorder ?: return
        try {
            recorder.resume()
        } catch (e: RuntimeException) {
            e.printStackTrace()
            return
        }
        isPaused = false
        // The time spent paused is not recording time: move the start forward by that much,
        // so 5 s + pause + resume carries on from 5 s, not from 5 s + pause length.
        recordingStartElapsedMs += SystemClock.elapsedRealtime() - pauseStartedElapsedMs
        imgPauseIndicator.visibility = View.GONE
        startBlinkingDot()
        timerHandler.postDelayed(timerRunnable, 1000)
    }

    private fun stopRecording() {
        finishRecording(true)
    }

    private fun finishRecording(restartPreview: Boolean) {
        var saved = false
        val recorder = mediaRecorder
        if (isRecording && recorder != null) {
            try {
                recorder.stop()
                saved = true
            } catch (e: RuntimeException) {
                // stop() fails when almost nothing was recorded - that file is useless
            }
            playSound(soundStopVideo)
        }
        closeCaptureSession()
        releaseMediaRecorder()
        finishOutput(saved)
        if (saved) {
            Toast.makeText(this, "Video saved", Toast.LENGTH_SHORT).show()
        }

        isRecording = false
        isPaused = false
        btnStop.visibility = View.GONE

        stopBlinkingDot()
        imgPauseIndicator.visibility = View.GONE
        timerHandler.removeCallbacks(timerRunnable)
        tvTimer.text = "00:00"

        updateModeUi()
        if (restartPreview) {
            startPreview()
        }
    }

    /** Problem with the output file itself (not with the camera or encoder). */
    private class StorageException(message: String) : IOException(message)

    @Throws(IOException::class)
    private fun setUpMediaRecorder() {
        releaseMediaRecorder()

        val cfg = config ?: throw IOException("No recording setup is ready")
        val withAudio = hasPermission(Manifest.permission.RECORD_AUDIO)

        // Constant-bitrate recorder: H.264 + AAC, audio + video never above the size's cap.
        val recorder = CbrVideoRecorder(
            cfg.videoSize.width,
            cfg.videoSize.height,
            cfg.frameRate,
            cfg.bitrate,
            getOrientationHint(),
            withAudio
        )
        mediaRecorder = recorder

        try {
            openOutput(recorder)
        } catch (e: IOException) {
            throw StorageException(e.message.toString())
        } catch (e: SecurityException) {
            throw StorageException(e.message.toString())
        } catch (e: IllegalArgumentException) {
            throw StorageException(e.message.toString())
        }

        recorder.prepare()
    }

    private fun releaseMediaRecorder() {
        timerHandler.removeCallbacks(startRecorderRunnable)
        startingRecording = false
        mediaRecorder?.let {
            try {
                it.release()
            } catch (ignored: RuntimeException) {
            }
        }
        mediaRecorder = null
    }

    private fun getOrientationHint(): Int {
        val characteristics = cameraCharacteristics ?: return 0

        val facing = characteristics.get(CameraCharacteristics.LENS_FACING)
        val isFrontFacing = (facing != null && facing == CameraCharacteristics.LENS_FACING_FRONT)

        return if (isFrontFacing) {
            (sensorOrientation - deviceOrientationDegrees + 360) % 360
        } else {
            (sensorOrientation + deviceOrientationDegrees) % 360
        }
    }

    // ---------------------------------------------------------------------------------
    // Saving the file (MediaStore on Android 10+, plain file on Android 9 and older)
    // ---------------------------------------------------------------------------------

    /** Video_0000.mp4, Video_0001.mp4 ... starts after the highest existing number. */
    private fun nextVideoName(): String {
        val used = HashSet<String>()
        var videoDir: File? = null

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val projection = arrayOf(MediaStore.MediaColumns.DISPLAY_NAME)
            val selection = MediaStore.MediaColumns.RELATIVE_PATH + "=?"
            val args = arrayOf(Environment.DIRECTORY_DCIM + "/" + VIDEO_FOLDER + "/")
            try {
                collectNames(
                    contentResolver.query(
                        MediaStore.Video.Media.EXTERNAL_CONTENT_URI, projection, selection, args, null
                    ), used
                )
            } catch (e: RuntimeException) {
                e.printStackTrace()
            }
        } else {
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM), VIDEO_FOLDER)
            videoDir = dir
            val files = dir.listFiles()
            if (files != null) {
                for (file in files) {
                    used.add(file.name)
                }
            }
        }

        var count = nextSequentialIndex(used, "Video_%04d.mp4")
        var name: String
        do {
            name = String.format(Locale.US, "Video_%04d.mp4", count++)
        } while (used.contains(name) || (videoDir != null && File(videoDir, name).exists()))
        return name
    }

    @Throws(IOException::class)
    private fun openOutput(recorder: CbrVideoRecorder) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues()
            values.put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
            values.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DCIM + "/" + VIDEO_FOLDER)
            values.put(MediaStore.MediaColumns.IS_PENDING, 1)

            val uri = insertWithSequentialName(
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values, VIDEO_FOLDER, "Video_%04d.mp4", true
            )
            currentVideoUri = uri

            val pfd = contentResolver.openFileDescriptor(uri, "rw")
                ?: throw IOException("Could not open the video file")
            currentVideoPfd = pfd
            recorder.setOutputFile(pfd.fileDescriptor)
        } else {
            val name = nextVideoName()
            val dcimDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM)
            val videoDir = File(dcimDir, VIDEO_FOLDER)
            if (!videoDir.exists() && !videoDir.mkdirs()) throw IOException("Could not create the folder")

            val file = File(videoDir, name)
            currentVideoFile = file
            recorder.setOutputFile(file.absolutePath)
        }
    }

    /** Closes the output. keep = true publishes the video, false throws the empty file away. */
    private fun finishOutput(keep: Boolean) {
        currentVideoPfd?.let {
            try {
                it.close()
            } catch (ignored: IOException) {
            }
        }
        currentVideoPfd = null

        val uri = currentVideoUri
        if (uri != null) {
            if (keep) {
                val values = ContentValues()
                values.put(MediaStore.MediaColumns.IS_PENDING, 0)
                contentResolver.update(uri, values, null, null)
            } else {
                contentResolver.delete(uri, null, null)
            }
            currentVideoUri = null
        }

        val file = currentVideoFile
        if (file != null) {
            if (keep) {
                MediaScannerConnection.scanFile(this, arrayOf(file.absolutePath), null, null)
            } else {
                file.delete()
            }
            currentVideoFile = null
        }
    }

    // ---------------------------------------------------------------------------------
    // Device orientation
    // ---------------------------------------------------------------------------------

    private fun setupOrientationListener() {
        orientationEventListener = object : OrientationEventListener(this@MainActivity) {
            override fun onOrientationChanged(orientation: Int) {
                if (orientation == ORIENTATION_UNKNOWN) return
                deviceOrientationDegrees = when {
                    orientation >= 315 || orientation < 45 -> 0
                    orientation in 45 until 135 -> 90
                    orientation in 135 until 225 -> 180
                    else -> 270
                }
            }
        }
    }

    // ---------------------------------------------------------------------------------
    // Camera switch, flash, close
    // ---------------------------------------------------------------------------------

    /** The camera facing the other way (back <-> front), or null if this phone has only one. */
    private fun findOtherCameraId(): String? {
        val currentId = cameraId
        val characteristics = cameraCharacteristics
        if (currentId == null || characteristics == null) return null
        val manager = getSystemService(Context.CAMERA_SERVICE) as CameraManager

        val facing = characteristics.get(CameraCharacteristics.LENS_FACING)
        val wanted = if (facing != null && facing == CameraCharacteristics.LENS_FACING_FRONT) {
            CameraCharacteristics.LENS_FACING_BACK
        } else {
            CameraCharacteristics.LENS_FACING_FRONT
        }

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
        val builder = captureRequestBuilder
        if (!flashSupported || cameraDevice == null || builder == null) return
        isFlashOn = !isFlashOn
        builder.set(
            CaptureRequest.FLASH_MODE,
            if (isFlashOn) CaptureRequest.FLASH_MODE_TORCH else CaptureRequest.FLASH_MODE_OFF
        )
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

    // ---------------------------------------------------------------------------------
    // Touch to focus
    // ---------------------------------------------------------------------------------

    @SuppressLint("ClickableViewAccessibility")
    private fun setupTouchToFocus() {
        scaleGestureDetector = ScaleGestureDetector(
            this,
            object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                    isScaling = true
                    return true
                }

                override fun onScale(detector: ScaleGestureDetector): Boolean {
                    if (cameraDevice != null && maxZoomRatio > 1.0f) {
                        zoomRatio = max(1.0f, min(maxZoomRatio, zoomRatio * detector.scaleFactor))
                        applyZoom()
                        updateZoomIndicator()
                    }
                    return true
                }

                override fun onScaleEnd(detector: ScaleGestureDetector) {
                    // The next single-finger gesture can focus normally.
                }
            })

        viewFinder.setOnTouchListener { v, event ->
            scaleGestureDetector.onTouchEvent(event)

            when (event.actionMasked) {
                MotionEvent.ACTION_POINTER_DOWN -> isScaling = true
                MotionEvent.ACTION_UP -> {
                    if (!isScaling && event.eventTime - event.downTime < 500) {
                        focusAt(event.x, event.y)
                        v.performClick()
                    }
                    isScaling = false
                }
                MotionEvent.ACTION_CANCEL -> isScaling = false
            }
            true
        }
    }

    private fun maxRegions(key: CameraCharacteristics.Key<Int>): Int {
        val characteristics = cameraCharacteristics ?: return 0
        return characteristics.get(key) ?: 0
    }

    private fun canAutoFocus(): Boolean {
        val characteristics = cameraCharacteristics ?: return false
        val modes = characteristics.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES) ?: return false
        for (mode in modes) {
            if (mode != CaptureRequest.CONTROL_AF_MODE_OFF) return true
        }
        return false
    }

    /**
     * Tap on the picture: focus (and measure the light) on that spot.
     * Works in photo mode, in video mode and while recording.
     */
    private fun focusAt(viewX: Float, viewY: Float) {
        val device = cameraDevice
        val session = captureSession
        val builder = captureRequestBuilder
        val characteristics = cameraCharacteristics
        val area = activeArray
        if (device == null || session == null || builder == null
            || characteristics == null || area == null
            || backgroundHandler == null || !resumed
        ) {
            return
        }
        val w = viewFinder.width
        val h = viewFinder.height
        if (w <= 0 || h <= 0) return

        val canFocus = canAutoFocus() && maxRegions(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) > 0
        val canMeter = maxRegions(CameraCharacteristics.CONTROL_MAX_REGIONS_AE) > 0
        if (!canFocus && !canMeter) return // fixed-focus camera: nothing to do

        meteringRegion = arrayOf(buildMeteringRectangle(viewX / w, viewY / h, characteristics, area))
        showFocusRing(viewX, viewY)

        try {
            applyMeteringRegions(builder)

            // 1) stop any earlier focus run, 2) start a new one on the tapped spot,
            // 3) carry on with the normal picture, which now looks at that spot.
            builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_CANCEL)
            session.capture(builder.build(), null, backgroundHandler)

            if (canFocus) {
                builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START)
                session.capture(builder.build(), null, backgroundHandler)
            }

            builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE)
            session.setRepeatingRequest(builder.build(), null, backgroundHandler)

            if (canFocus) {
                // After the quick focus scan, hand over to continuous focus again.
                // It keeps watching the tapped area, so a moving subject stays sharp.
                timerHandler.removeCallbacks(releaseFocusRunnable)
                timerHandler.postDelayed(releaseFocusRunnable, FOCUS_LOCK_MS)
            }
        } catch (e: CameraAccessException) {
            e.printStackTrace()
        } catch (e: IllegalStateException) {
            e.printStackTrace()
        }
    }

    private fun releaseFocusLock() {
        val session = captureSession
        val builder = captureRequestBuilder
        if (session == null || builder == null || backgroundHandler == null) return
        try {
            builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_CANCEL)
            session.capture(builder.build(), null, backgroundHandler)
            builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE)
            session.setRepeatingRequest(builder.build(), null, backgroundHandler)
        } catch (e: CameraAccessException) {
            e.printStackTrace()
        } catch (e: IllegalStateException) {
            e.printStackTrace()
        }
    }

    /** Puts the last tapped area (if any) into a request - used by preview, recording and photo. */
    private fun applyMeteringRegions(request: CaptureRequest.Builder) {
        val region = meteringRegion ?: return
        if (maxRegions(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) > 0) {
            request.set(CaptureRequest.CONTROL_AF_REGIONS, region)
        }
        if (maxRegions(CameraCharacteristics.CONTROL_MAX_REGIONS_AE) > 0) {
            request.set(CaptureRequest.CONTROL_AE_REGIONS, region)
        }
    }

    /** The part of the sensor the picture currently shows (same rule as the zoom code). */
    private fun currentCropRegion(area: Rect): Rect {
        val cropW = (area.width() / zoomRatio).toInt()
        val cropH = (area.height() / zoomRatio).toInt()
        val left = area.left + (area.width() - cropW) / 2
        val top = area.top + (area.height() - cropH) / 2
        return Rect(left, top, left + cropW, top + cropH)
    }

    private fun displayRotationDegrees(): Int {
        return when (windowManager.defaultDisplay.rotation) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }
    }

    /**
     * Turns a point on the screen (0..1 across and down the picture) into an area on the sensor.
     * The sensor is turned relative to the screen, the front camera is shown as a mirror
     * image, and zoom shows only the middle of the sensor - all of that is handled here.
     */
    private fun buildMeteringRectangle(
        nx: Float,
        ny: Float,
        characteristics: CameraCharacteristics,
        active: Rect
    ): MeteringRectangle {
        val facing = characteristics.get(CameraCharacteristics.LENS_FACING)
        val front = facing != null && facing == CameraCharacteristics.LENS_FACING_FRONT
        val display = displayRotationDegrees()

        val x = (if (front) 1f - nx else nx) - 0.5f
        val y = ny - 0.5f

        val turn = if (front) {
            (sensorOrientation + display) % 360
        } else {
            (sensorOrientation - display + 360) % 360
        }

        val sx: Float
        val sy: Float
        when (turn) {
            90 -> {
                sx = y
                sy = -x
            }
            180 -> {
                sx = -x
                sy = -y
            }
            270 -> {
                sx = -y
                sy = x
            }
            else -> {
                sx = x
                sy = y
            }
        }

        val crop = currentCropRegion(active)
        val centerX = Math.round(crop.left + (sx + 0.5f) * crop.width())
        val centerY = Math.round(crop.top + (sy + 0.5f) * crop.height())
        val half = max(1, Math.round(0.1f * min(crop.width(), crop.height())))

        val area = Rect(
            max(active.left, centerX - half),
            max(active.top, centerY - half),
            min(active.right - 1, centerX + half),
            min(active.bottom - 1, centerY + half)
        )

        return MeteringRectangle(area, MeteringRectangle.METERING_WEIGHT_MAX - 1)
    }

    /** A thin white ring that pops onto the tapped spot and fades away. */
    private fun showFocusRing(viewX: Float, viewY: Float) {
        val parent = viewFinder.parent as? ViewGroup ?: return

        hideFocusRing()

        val density = resources.displayMetrics.density
        val size = Math.round(72 * density)
        val cx = Math.round(viewFinder.left + viewX)
        val cy = Math.round(viewFinder.top + viewY)

        val ring = GradientDrawable()
        ring.shape = GradientDrawable.OVAL
        ring.setColor(Color.TRANSPARENT)
        ring.setStroke(max(2, Math.round(2 * density)), Color.WHITE)
        val startHalf = Math.round(size / 2f * 1.6f)
        ring.setBounds(cx - startHalf, cy - startHalf, cx + startHalf, cy + startHalf)

        parent.overlay.add(ring)
        focusRing = ring

        val pop = ValueAnimator.ofFloat(1.6f, 1f)
        pop.duration = 180
        pop.addUpdateListener { animation ->
            val scale = animation.animatedValue as Float
            val half = Math.round(size / 2f * scale)
            ring.setBounds(cx - half, cy - half, cx + half, cy + half)
            parent.invalidate()
        }
        pop.start()

        timerHandler.removeCallbacks(hideFocusRingRunnable)
        timerHandler.postDelayed(hideFocusRingRunnable, FOCUS_RING_MS)
    }

    private fun hideFocusRing() {
        timerHandler.removeCallbacks(hideFocusRingRunnable)
        val ring = focusRing
        val parent = viewFinder.parent
        if (ring != null && parent is ViewGroup) {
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
        val thread = HandlerThread("CameraBackground")
        thread.start()
        backgroundThread = thread
        backgroundHandler = Handler(thread.looper)
    }

    private fun stopBackgroundThread() {
        val thread = backgroundThread ?: return
        thread.quitSafely()
        try {
            thread.join()
        } catch (e: InterruptedException) {
            e.printStackTrace()
        }
        backgroundThread = null
        backgroundHandler = null
    }

    // ---------------------------------------------------------------------------------
    // Recording indicator and zoom
    // ---------------------------------------------------------------------------------

    private fun startBlinkingDot() {
        redBlinkingDot.visibility = View.VISIBLE
        val blink = AlphaAnimation(1.0f, 0.0f)
        blink.duration = 500
        blink.repeatCount = Animation.INFINITE
        blink.repeatMode = Animation.REVERSE
        redBlinkingDot.startAnimation(blink)
    }

    private fun stopBlinkingDot() {
        redBlinkingDot.clearAnimation()
        redBlinkingDot.visibility = View.INVISIBLE
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupZoomControls() {
        val zoomIn = object : Runnable {
            override fun run() {
                if (cameraDevice != null && zoomRatio < maxZoomRatio) {
                    // Accelerated, continuous zoom while the button is held.
                    val step = max(0.12f, zoomRatio * 0.18f)
                    zoomRatio = min(zoomRatio + step, maxZoomRatio)
                    applyZoom()
                    updateZoomIndicator()
                    zoomHandler.postDelayed(this, 12)
                }
            }
        }

        val zoomOut = object : Runnable {
            override fun run() {
                if (cameraDevice != null && zoomRatio > 1.0f) {
                    val step = max(0.12f, zoomRatio * 0.18f)
                    zoomRatio = max(zoomRatio - step, 1.0f)
                    applyZoom()
                    updateZoomIndicator()
                    zoomHandler.postDelayed(this, 12)
                }
            }
        }

        btnZoomIn.setOnTouchListener { v, event ->
            if (event.action == MotionEvent.ACTION_DOWN) {
                zoomHandler.removeCallbacks(zoomIn)
                zoomHandler.post(zoomIn)
            } else if (event.action == MotionEvent.ACTION_UP
                || event.action == MotionEvent.ACTION_CANCEL
            ) {
                zoomHandler.removeCallbacks(zoomIn)
                v.performClick()
            }
            true
        }

        btnZoomOut.setOnTouchListener { v, event ->
            if (event.action == MotionEvent.ACTION_DOWN) {
                zoomHandler.removeCallbacks(zoomOut)
                zoomHandler.post(zoomOut)
            } else if (event.action == MotionEvent.ACTION_UP
                || event.action == MotionEvent.ACTION_CANCEL
            ) {
                zoomHandler.removeCallbacks(zoomOut)
                v.performClick()
            }
            true
        }
        updateZoomIndicator()
    }

    private fun updateZoomIndicator() {
        tvZoomIndicator.text = String.format(Locale.US, "%.1fx", zoomRatio)
        tvZoomIndicator.visibility = View.VISIBLE
    }

    private fun applyZoom() {
        if (captureRequestBuilder == null) return
        applyZoomRegion()
        updateZoomIndicator()
        updatePreview()
    }

    /** Digital zoom by cropping the centre of the sensor. Also re-applied when recording starts. */
    private fun applyZoomRegion() {
        val builder = captureRequestBuilder
        val area = activeArray
        if (builder == null || area == null) return

        val cropW = (area.width() / zoomRatio).toInt()
        val cropH = (area.height() / zoomRatio).toInt()
        val left = area.left + (area.width() - cropW) / 2
        val top = area.top + (area.height() - cropH) / 2

        builder.set(CaptureRequest.SCALER_CROP_REGION, Rect(left, top, left + cropW, top + cropH))
    }

    companion object {
        private const val REQUEST_PERMISSIONS = 101
        private const val REQUEST_VIDEO_READ_PERMISSION = 102
        private const val PHOTO_FOLDER = "Images"
        private const val VIDEO_FOLDER = "Videos"

        // Time from the tap until recording may begin. Raise it if the start sound is still audible.
        // Sounds disabled: start recording without waiting.
        private const val START_SOUND_GUARD_MS = 0L

        // Touch to focus
        private const val FOCUS_LOCK_MS = 1500L
        private const val FOCUS_RING_MS = 1200L
    }
}
