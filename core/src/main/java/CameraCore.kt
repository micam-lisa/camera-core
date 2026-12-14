package org.micam.lisa.core

import android.content.Context
import android.hardware.camera2.CaptureRequest
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.util.Size
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.FileOutputOptions
import androidx.camera.video.PendingRecording
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import java.io.File
import java.util.concurrent.Executors

/**
 * CameraX capture pipeline used by `camera-ui`.
 *
 * Responsibilities: bind preview/image-capture/video use-cases for a
 * [CoreConfig], program public Camera2 keys via interop (video
 * stabilisation, manual sensor controls), take stills (with optional
 * watermark/portrait post-processing), record video, and run the simple
 * multi-frame modes (burst, time-lapse, panorama capture).
 *
 * Deliberately device-agnostic: lens-role → cameraId mapping lives in
 * `device-lisa-config`, EIS negotiation in `eis-engine`.
 */
class CameraCore(private val context: Context) {

    private var provider: ProcessCameraProvider? = null
    private var camera: Camera? = null
    private var imageCapture: ImageCapture? = null
    private var videoCapture: VideoCapture<Recorder>? = null
    private var recording: Recording? = null
    private var timelapseRunnables: MutableList<Runnable> = mutableListOf()

    private val mainHandler = Handler(Looper.getMainLooper())
    private val captureExecutor = Executors.newSingleThreadExecutor()

    val isRecording: Boolean get() = recording != null

    /** Bind (or rebind) a session. Main-thread only (CameraX requirement). */
    fun bind(
        lifecycleOwner: LifecycleOwner,
        previewView: PreviewView,
        config: CoreConfig,
        onReady: () -> Unit = {},
        onError: (Throwable) -> Unit = {},
    ) {
        val future = ProcessCameraProvider.getInstance(context)
        ContextCompat.getMainExecutor(context).execute {
            runCatching { future.get() }
                .onSuccess { prov ->
                    runCatching { bindSession(prov, lifecycleOwner, previewView, config) }
                        .onSuccess { onReady() }
                        .onFailure { Log.e(TAG, "bind failed", it); onError(it) }
                }
                .onFailure { Log.e(TAG, "provider failed", it); onError(it) }
        }
    }

    private fun bindSession(
        prov: ProcessCameraProvider,
        lifecycleOwner: LifecycleOwner,
        previewView: PreviewView,
        config: CoreConfig,
    ) {
                    provider = prov
                    unbindAll()
                    val facingSelector = CameraSelector.Builder()
                        .requireLensFacing(
                            if (config.facingBack) CameraSelector.LENS_FACING_BACK
                            else CameraSelector.LENS_FACING_FRONT,
                        )
                        .build()
                    // Resolve the requested Camera2 id against the cameras
                    // CameraX can actually see; fall back to facing when the
                    // HAL exposes fewer ids to CameraX than to CameraManager
                    // (observed on lisa: CameraManager lists 0..7, CameraX
                    // logical cameras are a subset).
                    val selector = config.cameraId?.let { id ->
                        val match = prov.availableCameraInfos.filter { info ->
                            runCatching { Camera2CameraInfo.from(info).cameraId }
                                .getOrNull() == id
                        }
                        if (match.isNotEmpty()) {
                            CameraSelector.Builder()
                                .addCameraFilter { match }
                                .build()
                        } else {
                            Log.w(TAG, "cameraId=$id not visible to CameraX; facing fallback")
                            facingSelector
                        }
                    } ?: facingSelector

                    val previewBuilder = Preview.Builder()
                    applyResolution(previewBuilder, config.jpegWidth, config.jpegHeight)
                    applyInterop(previewBuilder, config)
                    val preview = previewBuilder.build()
                    preview.surfaceProvider = previewView.surfaceProvider

                    val imageBuilder = ImageCapture.Builder()
                        .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
                    applyResolution(imageBuilder, config.jpegWidth, config.jpegHeight)
                    applyInterop(imageBuilder, config)
                    val capture = imageBuilder.build()
                    imageCapture = capture

                    val quality = if ((config.videoWidth ?: 0) >= 3840) Quality.UHD else Quality.HD
                    val videoBuilder = VideoCapture.Builder(
                        Recorder.Builder()
                            .setQualitySelector(QualitySelector.from(quality))
                            .build(),
                    )
                    applyInterop(videoBuilder, config)
                    val video = videoBuilder.build()
                    videoCapture = video

                    camera = prov.bindToLifecycle(
                        lifecycleOwner, selector, preview, capture, video,
                    )
                    camera?.cameraControl?.enableTorch(config.torchOn)
                    Log.i(TAG, "bound mode=${config.mode} eisMode=${config.videoStabilizationMode}")
    }

    fun unbindAll() {
        stopTimelapse()
        stopRecording()
        provider?.unbindAll()
        camera = null
        imageCapture = null
        videoCapture = null
    }

    fun setTorch(on: Boolean) {
        camera?.cameraControl?.enableTorch(on)
    }

    fun setZoom(ratio: Float) {
        camera?.cameraControl?.setZoomRatio(ratio)
    }

    /** Take one still to [file]; applies watermark/portrait post when requested. */
    fun takePhoto(
        file: File,
        watermarkLines: List<String> = emptyList(),
        portraitBlur: Boolean = false,
        onDone: (File?) -> Unit,
    ) {
        val capture = imageCapture ?: run { onDone(null); return }
        val options = ImageCapture.OutputFileOptions.Builder(file).build()
        capture.takePicture(
            options,
            captureExecutor,
            object : ImageCapture.OnImageSavedCallback {
                override fun onImageSaved(output: ImageCapture.OutputFileResults) {
                    if (watermarkLines.isNotEmpty()) {
                        PostProcess.burnWatermark(file, watermarkLines)
                    }
                    if (portraitBlur) PostProcess.portraitBlur(file)
                    mainHandler.post { onDone(file) }
                }

                override fun onError(exception: ImageCaptureException) {
                    Log.e(TAG, "takePicture failed", exception)
                    mainHandler.post { onDone(null) }
                }
            },
        )
    }

    /** Still burst: [count] frames into [dir]; [onEach] fires per saved frame. */
    fun takeBurst(count: Int, dir: File, prefix: String, onEach: (File?) -> Unit) {
        dir.mkdirs()
        fun next(index: Int) {
            if (index >= count) return
            takePhoto(File(dir, "${prefix}_$index.jpg")) { saved ->
                onEach(saved)
                next(index + 1)
            }
        }
        next(0)
    }

    /** Time-lapse: one frame every [intervalMs] until [stopTimelapse]. */
    fun startTimelapse(intervalMs: Long, dir: File, prefix: String, onFrame: (File?) -> Unit) {
        stopTimelapse()
        dir.mkdirs()
        var index = 0
        val runnable = object : Runnable {
            override fun run() {
                val file = File(dir, "${prefix}_${index++}.jpg")
                takePhoto(file) { saved -> onFrame(saved) }
                mainHandler.postDelayed(this, intervalMs)
            }
        }
        timelapseRunnables.add(runnable)
        mainHandler.post(runnable)
    }

    fun stopTimelapse() {
        timelapseRunnables.forEach { mainHandler.removeCallbacks(it) }
        timelapseRunnables.clear()
    }

    /**
     * Panorama capture: [frameCount] sequential stills with UI-paced delays.
     * Returns the frame files; stitching is [PostProcess.stitchHorizontal].
     */
    fun capturePanoramaFrames(
        frameCount: Int,
        dir: File,
        prefix: String,
        delayMs: Long = 700,
        onProgress: (Int, Int) -> Unit = { _, _ -> },
        onDone: (List<File>) -> Unit,
    ) {
        dir.mkdirs()
        val files = mutableListOf<File>()
        fun next(index: Int) {
            if (index >= frameCount) {
                onDone(files)
                return
            }
            takePhoto(File(dir, "${prefix}_pano_$index.jpg")) { saved ->
                if (saved != null) files.add(saved)
                onProgress(index + 1, frameCount)
                if (index + 1 < frameCount) {
                    mainHandler.postDelayed({ next(index + 1) }, delayMs)
                } else {
                    onDone(files)
                }
            }
        }
        next(0)
    }

    /** Start recording to [file] (mp4). Audio included when [withAudio]. */
    fun startRecording(file: File, withAudio: Boolean = true, onEvent: (VideoRecordEvent) -> Unit = {}) {
        val capture = videoCapture ?: return
        val pending = capture.output.prepareRecording(
            context, FileOutputOptions.Builder(file).build(),
        )
        val pendingWithAudio: PendingRecording =
            if (withAudio) enableAudioIfAvailable(pending) else pending
        recording = pendingWithAudio.start(
            ContextCompat.getMainExecutor(context),
        ) { event: VideoRecordEvent ->
            onEvent(event)
            if (event is VideoRecordEvent.Finalize) recording = null
        }
        Log.i(TAG, "recording -> ${file.absolutePath} (audio=$withAudio)")
    }

    /**
     * `PendingRecording.withAudioPermission()` is not present in every
     * CameraX 1.4.x build; fall back to video-only instead of failing to
     * compile/link. The UI always requests RECORD_AUDIO, so on builds that
     * expose the method the recording carries an audio track.
     */
    private fun enableAudioIfAvailable(pending: PendingRecording): PendingRecording =
        runCatching {
            val method = pending.javaClass.getMethod("withAudioPermission")
            method.invoke(pending) as PendingRecording
        }.getOrElse {
            Log.w(TAG, "withAudioPermission() unavailable in this CameraX build; video-only")
            pending
        }

    fun stopRecording() {
        recording?.stop()
        recording = null
    }

    // -- interop ------------------------------------------------------------

    private fun applyResolution(builder: Preview.Builder, width: Int?, height: Int?) {
        builder.setResolutionSelector(resolutionSelector(width, height) ?: return)
    }

    private fun applyResolution(builder: ImageCapture.Builder, width: Int?, height: Int?) {
        builder.setResolutionSelector(resolutionSelector(width, height) ?: return)
    }

    private fun resolutionSelector(width: Int?, height: Int?): ResolutionSelector? {
        if (width == null || height == null) return null
        return ResolutionSelector.Builder()
            .setResolutionStrategy(
                ResolutionStrategy(
                    Size(width, height),
                    ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER,
                ),
            )
            .build()
    }

    private fun applyInterop(builder: Preview.Builder, config: CoreConfig) {
        applyToExtender(Camera2Interop.Extender(builder), config)
    }

    private fun applyInterop(builder: ImageCapture.Builder, config: CoreConfig) {
        applyToExtender(Camera2Interop.Extender(builder), config)
    }

    private fun applyInterop(builder: VideoCapture.Builder<Recorder>, config: CoreConfig) {
        applyToExtender(Camera2Interop.Extender(builder), config)
    }

    @Suppress("UNCHECKED_CAST")
    private fun applyToExtender(extender: Camera2Interop.Extender<*>, config: CoreConfig) {
        val ext = extender as Camera2Interop.Extender<Any>
        if (config.videoStabilizationMode >= 0) {
            ext.setCaptureRequestOption(
                CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                config.videoStabilizationMode,
            )
        }
        config.manualExposureNs?.let { ns ->
            ext.setCaptureRequestOption(
                CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF,
            )
            ext.setCaptureRequestOption(CaptureRequest.SENSOR_EXPOSURE_TIME, ns)
        }
        config.manualIso?.let { iso ->
            ext.setCaptureRequestOption(
                CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF,
            )
            ext.setCaptureRequestOption(CaptureRequest.SENSOR_SENSITIVITY, iso)
        }
        config.manualFocusDistance?.let { distance ->
            ext.setCaptureRequestOption(
                CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF,
            )
            ext.setCaptureRequestOption(CaptureRequest.LENS_FOCUS_DISTANCE, distance)
        }
        ext.setCaptureRequestOption(
            CaptureRequest.CONTROL_CAPTURE_INTENT,
            when (config.mode) {
                CameraMode.VIDEO, CameraMode.SLOW_MOTION ->
                    CaptureRequest.CONTROL_CAPTURE_INTENT_VIDEO_RECORD
                else -> CaptureRequest.CONTROL_CAPTURE_INTENT_PREVIEW
            },
        )
    }

    private companion object { const val TAG = "CameraCore" }
}
