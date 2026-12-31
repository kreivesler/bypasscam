package com.bypasscam.app.camera

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.Log
import android.view.OrientationEventListener
import android.view.Surface
import android.widget.Toast
import androidx.camera.core.*
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.*
import androidx.camera.video.VideoCapture
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import com.bypasscam.app.usb.AudioEncoder
import com.bypasscam.app.usb.UsbHelper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.text.SimpleDateFormat
import java.util.*
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

data class CameraTake(
    val videoFile: File,
    val audioFile: File?
)

/**
 * Helper class that sets up CameraX components (Preview, ImageCapture, VideoCapture).
 * Optimized to balance performance and avoid frame drops on devices like Moto g04.
 */
class CameraManager(private val context: Context) {

    private var imageCapture: ImageCapture? = null
    private var videoCapture: VideoCapture<Recorder>? = null
    private var recording: Recording? = null
    
    // Single thread executor to ensure operations are sequential
    private val cameraExecutor: ExecutorService = Executors.newSingleThreadExecutor()

    var isFrontCamera = false
    private var currentSurfaceProvider: Preview.SurfaceProvider? = null

    // USB Bypass variables
    var usbHelper: UsbHelper? = null
    private var isUsingUsbMicDuringRecording = false
    private var currentAudioEncoder: AudioEncoder? = null
    private var lastAudioEncoder: AudioEncoder? = null
    private val recordedTakes = mutableListOf<CameraTake>()
    private var currentTakeVideoFile: File? = null
    private var currentTakeAudioFile: File? = null
    private var tempMuxedFile: File? = null
    private var pendingContentValues: ContentValues? = null
    
    // Multi-segment flip during recording variables
    private var isSessionRecording = false
    private var isFlippingDuringRecording = false
    private var currentChannels = 2
    private var onRecordingStateCallback: ((Boolean) -> Unit)? = null
    private var onSegmentFinalizedForFlip: (() -> Unit)? = null

    // Video processing / saving state observable for UI blocking modal
    private val _isProcessingVideo = MutableStateFlow(false)
    val isProcessingVideo: StateFlow<Boolean> = _isProcessingVideo.asStateFlow()

    // Recording timer delegated to RecordingTimer
    private val recordingTimer = RecordingTimer()
    val recordingDurationSeconds: StateFlow<Long> = recordingTimer.durationSeconds
    val isRecordingActive: StateFlow<Boolean> = recordingTimer.isActive
    val isRecordingPaused: StateFlow<Boolean> = recordingTimer.isPaused

    // Orientation handling for both Portrait and Landscape
    private var orientationEventListener: OrientationEventListener? = null
    private var currentTargetRotation: Int = Surface.ROTATION_0
    private val _uiRotationDegrees = MutableStateFlow(0f)
    val uiRotationDegrees: StateFlow<Float> = _uiRotationDegrees.asStateFlow()

    init {
        orientationEventListener = object : OrientationEventListener(context) {
            override fun onOrientationChanged(orientation: Int) {
                if (orientation == ORIENTATION_UNKNOWN) return
                val newRotation = when (orientation) {
                    in 45..134 -> Surface.ROTATION_270
                    in 135..224 -> Surface.ROTATION_180
                    in 225..314 -> Surface.ROTATION_90
                    else -> Surface.ROTATION_0
                }
                if (newRotation != currentTargetRotation) {
                    currentTargetRotation = newRotation
                    _uiRotationDegrees.value = when (newRotation) {
                        Surface.ROTATION_90 -> 90f
                        Surface.ROTATION_270 -> -90f
                        Surface.ROTATION_180 -> 180f
                        else -> 0f
                    }
                    imageCapture?.targetRotation = newRotation
                    // Update video target rotation only between segments or when idle
                    if (!isSessionRecording || isFlippingDuringRecording) {
                        videoCapture?.targetRotation = newRotation
                    }
                }
            }
        }
        if (orientationEventListener?.canDetectOrientation() == true) {
            orientationEventListener?.enable()
        }
    }

    fun startCamera(
        lifecycleOwner: LifecycleOwner,
        surfaceProvider: Preview.SurfaceProvider,
        onReady: (() -> Unit)? = null
    ) {
        this.currentSurfaceProvider = surfaceProvider
        val cameraProviderFuture = ProcessCameraProvider.getInstance(context)

        cameraProviderFuture.addListener({
            val cameraProvider: ProcessCameraProvider = cameraProviderFuture.get()

            // Preview configuration
            val preview = Preview.Builder()
                .build()
                .also {
                    it.setSurfaceProvider(surfaceProvider)
                }

            // ImageCapture configuration with dynamic target rotation
            imageCapture = ImageCapture.Builder()
                .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
                .setTargetRotation(currentTargetRotation)
                .build()

            // VideoCapture configuration - Full HD (1080p) without mirroring and with dynamic target rotation
            val qualitySelector = QualitySelector.from(
                Quality.FHD,
                FallbackStrategy.lowerQualityOrHigherThan(Quality.FHD)
            )

            val recorder = Recorder.Builder()
                .setExecutor(cameraExecutor)
                .setQualitySelector(qualitySelector)
                .build()

            videoCapture = VideoCapture.Builder(recorder)
                .setTargetRotation(currentTargetRotation)
                .setMirrorMode(MirrorMode.MIRROR_MODE_OFF)
                .build()

            val targetSelector = if (isFrontCamera) {
                CameraSelector.DEFAULT_FRONT_CAMERA
            } else {
                CameraSelector.DEFAULT_BACK_CAMERA
            }

            val cameraSelector = if (cameraProvider.hasCamera(targetSelector)) {
                targetSelector
            } else {
                Log.w(TAG, "Selected camera lens is not available, falling back")
                isFrontCamera = !isFrontCamera
                if (isFrontCamera) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA
            }

            try {
                cameraProvider.unbindAll()
                // Bind Preview, ImageCapture and VideoCapture simultaneously
                cameraProvider.bindToLifecycle(
                    lifecycleOwner,
                    cameraSelector,
                    preview,
                    imageCapture,
                    videoCapture
                )
            } catch (exc: Exception) {
                Log.w(TAG, "Binding 3 use cases failed, falling back to preview and video: ${exc.message}")
                try {
                    cameraProvider.unbindAll()
                    cameraProvider.bindToLifecycle(
                        lifecycleOwner,
                        cameraSelector,
                        preview,
                        videoCapture
                    )
                } catch (fallbackExc: Exception) {
                    Log.e(TAG, "Use case binding failed completely", fallbackExc)
                }
            }

            onReady?.invoke()
        }, ContextCompat.getMainExecutor(context))
    }

    /**
     * Toggles between front and rear cameras safely.
     * If recording is currently active, it cleanly finalizes the current segment first,
     * switches the lens, and starts the next segment without interrupting the audio stream.
     */
    fun flipCamera(lifecycleOwner: LifecycleOwner) {
        val surfaceProvider = currentSurfaceProvider ?: run {
            Log.e(TAG, "Surface provider not initialized yet")
            return
        }

        if (isSessionRecording) {
            Log.d(TAG, "Flip requested during active recording. Finalizing current take cleanly...")
            isFlippingDuringRecording = true
            recordingTimer.pause()
            currentAudioEncoder?.stop()
            currentAudioEncoder = null

            onSegmentFinalizedForFlip = {
                Handler(Looper.getMainLooper()).post {
                    Log.d(TAG, "Take finalized. Switching camera lens now (isFrontCamera was $isFrontCamera)...")
                    isFrontCamera = !isFrontCamera
                    startCamera(lifecycleOwner, surfaceProvider) {
                        Log.d(TAG, "Camera preview bound. Starting next take...")
                        if (isSessionRecording) {
                            startNextVideoSegment()
                        }
                    }
                }
            }
            recording?.stop()
            recording = null
            return
        }

        isFrontCamera = !isFrontCamera
        startCamera(lifecycleOwner, surfaceProvider)
    }

    /**
     * Captures a still photo and saves it to MediaStore (Pictures/Camera Vox).
     */
    fun takePhoto() {
        val imageCapture = imageCapture ?: run {
            Log.e(TAG, "ImageCapture use case is null")
            Toast.makeText(context, "Camera not ready for photo", Toast.LENGTH_SHORT).show()
            return
        }

        val name = SimpleDateFormat(FILENAME_FORMAT, Locale.US)
            .format(System.currentTimeMillis())

        val contentValues = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/Camera Vox")
        }

        val outputOptions = ImageCapture.OutputFileOptions
            .Builder(context.contentResolver, MediaStore.Images.Media.EXTERNAL_CONTENT_URI, contentValues)
            .build()

        imageCapture.takePicture(
            outputOptions,
            ContextCompat.getMainExecutor(context),
            object : ImageCapture.OnImageSavedCallback {
                override fun onError(exc: ImageCaptureException) {
                    val errorMsg = "Photo capture failed: ${exc.message}"
                    Log.e(TAG, errorMsg, exc)
                    Toast.makeText(context, errorMsg, Toast.LENGTH_SHORT).show()
                }

                override fun onImageSaved(output: ImageCapture.OutputFileResults) {
                    val msg = "Photo saved to Pictures/Camera Vox"
                    Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                    Log.d(TAG, "Photo capture succeeded: ${output.savedUri}")
                }
            }
        )
    }

    @SuppressLint("MissingPermission")
    fun toggleRecording(
        isUsbMicConnected: Boolean,
        channels: Int = 2,
        onRecordingStateChanged: (Boolean) -> Unit
    ) {
        val videoCapture = this.videoCapture ?: run {
            Log.e(TAG, "videoCapture está nulo!")
            return
        }

        if (isSessionRecording) {
            Log.d(TAG, "Parando sessão de gravação ativa...")
            isSessionRecording = false
            isFlippingDuringRecording = false
            _isProcessingVideo.value = true
            recordingTimer.stop()
            currentAudioEncoder?.stop()
            currentAudioEncoder = null
            val activeRecording = recording
            if (activeRecording != null) {
                activeRecording.stop()
                recording = null
            } else {
                usbHelper?.stopMicStreaming()
                finalizeAndSaveSession()
            }
            onRecordingStateChanged(false)
            return
        }

        val name = SimpleDateFormat(FILENAME_FORMAT, Locale.US)
            .format(System.currentTimeMillis())

        val contentValues = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/Camera Vox")
        }

        isSessionRecording = true
        isFlippingDuringRecording = false
        isUsingUsbMicDuringRecording = isUsbMicConnected
        pendingContentValues = contentValues
        currentChannels = channels
        onRecordingStateCallback = onRecordingStateChanged

        // Clear previous takes
        recordedTakes.clear()
        currentAudioEncoder?.stop()
        currentAudioEncoder = null

        val muxedFile = File(context.cacheDir, "temp_muxed.mp4")
        if (muxedFile.exists()) muxedFile.delete()
        tempMuxedFile = muxedFile

        if (isUsbMicConnected) {
            Log.d(TAG, "Iniciando sessão com bypass de driver USB...")
            usbHelper?.startMicStreaming()
        } else {
            Log.d(TAG, "Iniciando sessão padrão com microfone interno...")
        }

        startNextVideoSegment()
    }

    /**
     * Starts a new video segment/take recording.
     */
    @SuppressLint("MissingPermission")
    private fun startNextVideoSegment() {
        if (!isSessionRecording) return

        val videoCapture = this.videoCapture ?: run {
            Log.e(TAG, "videoCapture nulo ao iniciar segmento!")
            return
        }

        val takeIndex = recordedTakes.size
        val segmentFile = File(context.cacheDir, "temp_video_take_$takeIndex.mp4")
        if (segmentFile.exists()) segmentFile.delete()
        currentTakeVideoFile = segmentFile

        val audioFile = if (isUsingUsbMicDuringRecording) {
            val aFile = File(context.cacheDir, "temp_audio_take_$takeIndex.mp4")
            if (aFile.exists()) aFile.delete()
            currentTakeAudioFile = aFile
            aFile
        } else {
            currentTakeAudioFile = null
            null
        }

        val fileOutputOptions = FileOutputOptions.Builder(segmentFile).build()
        val pendingRecording = if (!isUsingUsbMicDuringRecording) {
            videoCapture.output.prepareRecording(context, fileOutputOptions).withAudioEnabled()
        } else {
            videoCapture.output.prepareRecording(context, fileOutputOptions)
        }

        Log.d(TAG, "Iniciando take #$takeIndex (${segmentFile.name})...")

        recording = pendingRecording.start(cameraExecutor) { recordEvent ->
            when (recordEvent) {
                is VideoRecordEvent.Start -> {
                    Log.d(TAG, "Take #$takeIndex started (Camera Ready)")
                    isFlippingDuringRecording = false
                    Handler(Looper.getMainLooper()).post {
                        onRecordingStateCallback?.invoke(true)
                    }

                    if (isUsingUsbMicDuringRecording && audioFile != null) {
                        val encoder = AudioEncoder()
                        currentAudioEncoder = encoder
                        lastAudioEncoder = encoder
                        val sampleRate = usbHelper?.audioSampleRate ?: 48000
                        val micChannels = usbHelper?.audioChannels ?: currentChannels
                        Log.i(TAG, "Starting AudioEncoder for take #$takeIndex (rate=$sampleRate, channels=$micChannels)")
                        encoder.start(audioFile, sampleRate, micChannels, startPaused = false)
                    }

                    if (takeIndex == 0) {
                        recordingTimer.start()
                    } else {
                        recordingTimer.resume()
                    }
                }
                is VideoRecordEvent.Finalize -> {
                    Log.d(TAG, "Take #$takeIndex finalizado (error: ${recordEvent.hasError()})")

                    currentAudioEncoder?.stop()
                    currentAudioEncoder = null

                    if (!recordEvent.hasError() && segmentFile.exists() && segmentFile.length() > 0L) {
                        val validAudioFile = if (isUsingUsbMicDuringRecording && audioFile != null && audioFile.exists() && audioFile.length() > 0L) {
                            audioFile
                        } else null
                        recordedTakes.add(CameraTake(segmentFile, validAudioFile))
                        Log.d(TAG, "Take #$takeIndex registrado (video=${segmentFile.length()}b, audio=${validAudioFile?.length() ?: 0}b)")
                    }

                    if (isFlippingDuringRecording) {
                        Log.d(TAG, "Segmento finalizado devido a flip de câmera. Executando transição de câmera...")
                        val action = onSegmentFinalizedForFlip
                        onSegmentFinalizedForFlip = null
                        action?.invoke()
                        return@start
                    }

                    if (!isSessionRecording) {
                        // User pressed STOP: finalize complete video
                        recordingTimer.stop()
                        Handler(Looper.getMainLooper()).post {
                            onRecordingStateCallback?.invoke(false)
                        }
                        if (isUsingUsbMicDuringRecording) {
                            usbHelper?.stopMicStreaming()
                        }

                        if (!recordEvent.hasError()) {
                            finalizeAndSaveSession()
                        } else {
                            _isProcessingVideo.value = false
                            recording?.close()
                            recording = null
                            Log.e(TAG, "Recording error: Code ${recordEvent.error} - Details: ${recordEvent.cause?.message}")
                            Handler(Looper.getMainLooper()).post {
                                Toast.makeText(context, "Recording failed: error ${recordEvent.error}", Toast.LENGTH_SHORT).show()
                            }
                        }
                    }
                }
            }
        }
    }

    /**
     * Delegates take muxing, merging, MediaStore export, and cache cleanup to [SessionExporter].
     */
    private fun finalizeAndSaveSession() {
        val takesSnapshot = recordedTakes.toList()
        val mFile = tempMuxedFile
        val cValues = pendingContentValues
        val usingUsbMic = isUsingUsbMicDuringRecording
        val encoderSnapshot = lastAudioEncoder
        val auditText = usbHelper?.hardwareAuditText ?: ""

        Thread {
            SessionExporter.exportSession(
                context = context,
                takes = takesSnapshot,
                muxedFile = mFile,
                contentValues = cValues,
                isUsingUsbMic = usingUsbMic,
                activeEncoder = encoderSnapshot,
                hardwareAuditText = auditText
            ) { videoSavedSuccessfully ->
                if (videoSavedSuccessfully) {
                    recordedTakes.clear()
                }
                _isProcessingVideo.value = false
            }
        }.start()
    }

        fun shutdown() {
        orientationEventListener?.disable()
        cameraExecutor.shutdown()
    }

    companion object {
        private const val TAG = "CameraManager"
        private const val FILENAME_FORMAT = "yyyy-MM-dd-HH-mm-ss-SSS"
    }
}
