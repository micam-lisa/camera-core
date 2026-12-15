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
import androidx.camera.core.ImageAnalysis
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
@androidx.annotation.OptIn(androidx.camera.camera2.interop.ExperimentalCamera2Interop::class)
class CameraCore(private val context: Context) {

    private var lastLifecycleOwner: LifecycleOwner? = null
    private var lastPreviewView: PreviewView? = null
    private var lastConfig: CoreConfig? = null
    private var provider: ProcessCameraProvider? = null
    private var camera: Camera? = null
    private var imageCapture: ImageCapture? = null
    private var videoCapture: VideoCapture<Recorder>? = null
    private var recording: Recording? = null
    private var timelapseRunnables: MutableList<Runnable> = mutableListOf()

    private val mainHandler = Handler(Looper.getMainLooper())
    private val captureExecutor = Executors.newSingleThreadExecutor()

    // Serialises still captures with session (re)binds. Verified follow-up:
    // captures issued mid-rebind were silently dropped on lisa (2026-12-14);
    // they now queue FIFO and drain once bound/idle (see CaptureQueue).
    private val captureQueue = CaptureQueue<PendingCapture>()

    private data class PendingCapture(
        val file: File,
        val watermarkLines: List<String>,
        val portraitBlur: Boolean,
        val onDone: (File?) -> Unit,
        val colorFilter: ColorFilter = ColorFilter.NONE,
        val attempts: Int = 0,
    )

    val isRecording: Boolean get() = recording != null

    /** Live barcode callback (BARCODE mode); invoked off the main thread. */
    var onBarcode: ((String) -> Unit)? = null
    private var barcodeAnalyzer: BarcodeAnalyzer? = null

    /** Face analysis (smile/beauty/auto-zoom); set before bind(). */
    var faceAnalysisEnabled: Boolean = false
    var onFace: ((android.graphics.Rect, Float, Int, Int) -> Unit)? = null
    private var faceAnalyzer: FaceAnalyzer? = null
    private var dollyRunnable: Runnable? = null

    /** Bind (or rebind) a session. Main-thread only (CameraX requirement). */
    fun bind(
        lifecycleOwner: LifecycleOwner,
        previewView: PreviewView,
        config: CoreConfig,
        onReady: () -> Unit = {},
        onError: (Throwable) -> Unit = {},
    ) {
        lastLifecycleOwner = lifecycleOwner
        lastPreviewView = previewView
        lastConfig = config
        synchronized(captureQueue) { captureQueue.onBindingStarted() }
        val future = ProcessCameraProvider.getInstance(context)
        // Non-blocking completion: blocking get() on the main executor can
        // deadlock first-launch provider init (observed on lisa 2026-12-14:
        // binding stuck true, queued captures never drained).
        future.addListener({
            runCatching { future.get() }
                .onSuccess { prov ->
                    runCatching { bindSession(prov, lifecycleOwner, previewView, config) }
                        .onSuccess {
                            synchronized(captureQueue) { captureQueue.finishBinding() }
                            onReady()
                            drainCaptureQueue()
                        }
                        .onFailure {
                            Log.e(TAG, "bind failed", it)
                            synchronized(captureQueue) { captureQueue.finishBinding() }
                            onError(it)
                            drainCaptureQueue()
                        }
                }
                .onFailure {
                    Log.e(TAG, "provider failed", it)
                    synchronized(captureQueue) { captureQueue.finishBinding() }
                    onError(it)
                    drainCaptureQueue()
                }
        }, ContextCompat.getMainExecutor(context))
    }

    /** Execute the next queued capture on the main thread, if idle. */
    private fun drainCaptureQueue() {
        mainHandler.post {
            val next = synchronized(captureQueue) { captureQueue.pollNextToExecute() }
                ?: return@post
            synchronized(captureQueue) { captureQueue.onCaptureStarted() }
            Log.i(TAG, "draining queued capture -> ${next.file.name}")
            executeTake(next)
        }
    }

    private fun bindSession(
        prov: ProcessCameraProvider,
        lifecycleOwner: LifecycleOwner,
        previewView: PreviewView,
        config: CoreConfig,
    ) {
                    provider = prov
                    unbindAll(clearQueue = false)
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
                    // NOTE: exact-size clamping to the largest advertised size
                    // stalled CamX session configuration on lisa (black
                    // preview, hung captures, 2026-12-15). Pass the requested
                    // size through and let CameraX ResolutionStrategy pick the
                    // closest supported stream (pre-clamp behaviour, verified
                    // working 21:52). StillSizeSelector kept for picker-side
                    // validation/tests.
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

                    val useCases = mutableListOf<androidx.camera.core.UseCase>(
                        preview, capture, video,
                    )
                    if (faceAnalysisEnabled && config.mode != CameraMode.BARCODE) {
                        faceAnalyzer?.close()
                        val fa = FaceAnalyzer { rect, smile, iw, ih ->
                            onFace?.invoke(rect, smile, iw, ih)
                        }
                        faceAnalyzer = fa
                        if (fa.isAvailable) {
                            val analysis = ImageAnalysis.Builder()
                                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                                .build()
                            analysis.setAnalyzer(captureExecutor, fa)
                            useCases.add(analysis)
                            Log.i(TAG, "face analysis use-case attached")
                        } else {
                            Log.w(TAG, "face analysis unavailable (ML Kit); continuing without")
                        }
                    }
                    if (config.mode == CameraMode.BARCODE) {
                        barcodeAnalyzer?.close()
                        val analyzer = BarcodeAnalyzer { code -> onBarcode?.invoke(code) }
                        barcodeAnalyzer = analyzer
                        val analysis = ImageAnalysis.Builder()
                            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                            .build()
                        analysis.setAnalyzer(captureExecutor, analyzer)
                        useCases.add(analysis)
                        Log.i(TAG, "barcode analysis use-case attached")
                    }
                    camera = prov.bindToLifecycle(
                        lifecycleOwner, selector, *useCases.toTypedArray(),
                    )
                    camera?.cameraControl?.enableTorch(config.torchOn)
                    Log.i(TAG, "bound mode=${config.mode} eisMode=${config.videoStabilizationMode}")
    }

    fun unbindAll(clearQueue: Boolean = true) {
        stopTimelapse()
        stopRecording()
        provider?.unbindAll()
        camera = null
        imageCapture = null
        videoCapture = null
        if (clearQueue) {
            val drained = synchronized(captureQueue) { captureQueue.clear() }
            if (drained.isNotEmpty()) {
                Log.w(TAG, "unbindAll dropped ${drained.size} queued capture(s)")
                mainHandler.post { drained.forEach { it.onDone(null) } }
            }
        }
    }

    /**
     * Clamp the requested still size to the active camera's advertised JPEG
     * sizes (picker honesty; see StillSizeSelector). Returns the request
     * unchanged when no advertised list is available.
     */
    private fun clampedStillSize(config: CoreConfig): Pair<Int, Int>? {
        val w = config.jpegWidth ?: return null
        val h = config.jpegHeight ?: return null
        val advertised = advertisedJpegSizes(config.cameraId) ?: return w to h
        return StillSizeSelector.clamp(w, h, advertised) ?: (w to h)
    }

    /** Closest advertised AE fps range for [fps] (exact match preferred). */
    private fun bestFpsRange(cameraId: String?, fps: Int): android.util.Range<Int>? = runCatching {
        val manager = context.getSystemService(Context.CAMERA_SERVICE)
            as android.hardware.camera2.CameraManager
        val id = cameraId ?: manager.cameraIdList.firstOrNull() ?: return null
        val ranges = manager.getCameraCharacteristics(id).get(
            android.hardware.camera2.CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES,
        ) ?: return null
        ranges.firstOrNull { it.lower == fps && it.upper == fps }
            ?: ranges.filter { fps in it.lower..it.upper }.minByOrNull { it.upper - it.lower }
            ?: ranges.minByOrNull { kotlin.math.abs(it.lower - fps) }
    }.getOrNull()

    private fun advertisedJpegSizes(cameraId: String?): List<Pair<Int, Int>>? = runCatching {
        val manager = context.getSystemService(Context.CAMERA_SERVICE)
            as android.hardware.camera2.CameraManager
        val id = cameraId ?: manager.cameraIdList.firstOrNull() ?: return null
        val map = manager.getCameraCharacteristics(id)
            .get(android.hardware.camera2.CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?: return null
        map.getOutputSizes(android.graphics.ImageFormat.JPEG)
            ?.map { it.width to it.height }
    }.getOrNull()

    fun setTorch(on: Boolean) {
        camera?.cameraControl?.enableTorch(on)
    }

    fun setZoom(ratio: Float) {
        camera?.cameraControl?.setZoomRatio(ratio)
    }

    /**
     * Take one still to [file]; applies watermark/portrait post when requested.
     *
     * Requests issued while a (re)bind is in flight or another capture is
     * running are queued FIFO and executed once idle (see [CaptureQueue]);
     * past [CaptureQueue.DEFAULT_MAX_PENDING] queued requests the call is
     * rejected immediately via `onDone(null)` (camera busy) instead of being
     * dropped silently.
     */
    fun takePhoto(
        file: File,
        watermarkLines: List<String> = emptyList(),
        portraitBlur: Boolean = false,
        colorFilter: ColorFilter = ColorFilter.NONE,
        onDone: (File?) -> Unit,
    ) {
        val request = PendingCapture(file, watermarkLines, portraitBlur, onDone, colorFilter)
        val decision = synchronized(captureQueue) {
            val d = captureQueue.decide()
            when (d) {
                CaptureDecision.EXECUTE -> {
                    captureQueue.onCaptureStarted()
                    d
                }
                CaptureDecision.QUEUE -> {
                    captureQueue.enqueue(request)
                    Log.i(TAG, "capture queued (binding/capture in flight): ${file.name}")
                    d
                }
                CaptureDecision.REJECT_BUSY -> d
            }
        }
        when (decision) {
            CaptureDecision.EXECUTE -> executeTake(request)
            CaptureDecision.QUEUE -> Unit // drained by bind/capture completion
            CaptureDecision.REJECT_BUSY -> {
                Log.w(TAG, "capture rejected (queue full): ${file.name}")
                mainHandler.post { onDone(null) }
            }
        }
    }

    @Volatile private var captureGeneration = 0L

    private fun executeTake(request: PendingCapture) {
        val file = request.file
        val generation = synchronized(captureQueue) { ++captureGeneration }
        // Watchdog: a HAL capture that never calls back (observed on lisa
        // after rebind storms) must not wedge the queue forever.
        mainHandler.postDelayed({
            val stuck = synchronized(captureQueue) {
                captureQueue.captureInFlight && captureGeneration == generation
            }
            if (stuck) {
                Log.e(TAG, "capture watchdog fired (no callback in ${CAPTURE_WATCHDOG_MS}ms): ${file.name}")
                synchronized(captureQueue) { captureQueue.finishCapture() }
                request.onDone(null)
                drainCaptureQueue()
            }
        }, CAPTURE_WATCHDOG_MS)
        val capture = imageCapture
        if (capture == null) {
            synchronized(captureQueue) { captureQueue.finishCapture() }
            Log.w(TAG, "capture executed with no bound ImageCapture: ${file.name}")
            mainHandler.post { request.onDone(null) }
            drainCaptureQueue()
            return
        }
        val options = ImageCapture.OutputFileOptions.Builder(file).build()
        capture.takePicture(
            options,
            captureExecutor,
            object : ImageCapture.OnImageSavedCallback {
                override fun onImageSaved(output: ImageCapture.OutputFileResults) {
                    if (request.colorFilter != ColorFilter.NONE) {
                        PostProcess.applyColorFilter(file, request.colorFilter)
                    }
                    if (request.watermarkLines.isNotEmpty()) {
                        PostProcess.burnWatermark(file, request.watermarkLines)
                    }
                    if (request.portraitBlur) PostProcess.portraitBlur(file)
                    mainHandler.post {
                        if (captureGeneration != generation) return@post
                        synchronized(captureQueue) { captureQueue.finishCapture() }
                        request.onDone(file)
                        drainCaptureQueue()
                    }
                }

                override fun onError(exception: ImageCaptureException) {
                    Log.e(TAG, "takePicture failed", exception)
                    mainHandler.post {
                        if (captureGeneration != generation) return@post
                        synchronized(captureQueue) { captureQueue.finishCapture() }
                        if (isRetryable(exception) && request.attempts < MAX_CAPTURE_RETRIES) {
                            // Session still OPENING after a rebind (observed on
                            // lisa): requeue at head and retry shortly — the
                            // user's capture must not vanish because the drain
                            // raced camera activation.
                            val retry = request.copy(attempts = request.attempts + 1)
                            val requeued = synchronized(captureQueue) {
                                captureQueue.enqueueFirst(retry)
                            }
                            Log.i(TAG, "capture retry ${retry.attempts}/$MAX_CAPTURE_RETRIES requeued=$requeued: ${file.name}")
                            if (requeued) {
                                mainHandler.postDelayed({ drainCaptureQueue() }, RETRY_DELAY_MS)
                            } else {
                                request.onDone(null)
                            }
                        } else {
                            request.onDone(null)
                        }
                        drainCaptureQueue()
                    }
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

    /**
     * Night stack (app-layer Super Night equivalent): burst [count] frames
     * and mean-stack them (static scene; replaces in-HAL MFNR fusion).
     */
    fun takeNightStack(
        count: Int = 4,
        dir: File,
        prefix: String,
        onDone: (File?) -> Unit,
    ) {
        dir.mkdirs()
        val frames = mutableListOf<File>()
        var completed = 0
        takeBurst(count, dir, prefix) { saved ->
            if (saved != null) frames.add(saved)
            completed++
            if (completed >= count) {
                val out = File(dir, "${prefix}_night.jpg")
                val ok = frames.size >= 2 && PostProcess.averageStackFiles(frames, out)
                onDone(if (ok) out else frames.firstOrNull())
            }
        }
    }

    /**
     * HDR bracket (app-layer AlgoUp-HDR equivalent): capture −2/0/+2 EV via
     * CameraX exposure compensation and merge. Resets compensation to 0.
     */
    /**
     * HDR bracket via manual-exposure rebinds (CameraX 1.4.2 has no
     * exposure-compensation control): −2/0/+2 EV around an 8 ms base,
     * rebinding per bracket, then weighted merge. Restores the prior config.
     */
    fun takeHdrBracket(dir: File, prefix: String, onDone: (File?) -> Unit) {
        dir.mkdirs()
        val owner = lastLifecycleOwner
        val preview = lastPreviewView
        val base = lastConfig
        if (owner == null || preview == null || base == null) {
            onDone(null); return
        }
        val files = mutableListOf<File>()
        val evs = listOf(-2, 0, 2)
        val baseNs = (base.manualExposureNs ?: 8_000_000L).coerceIn(100_000L, 1_000_000_000L)
        fun next(index: Int) {
            if (index >= evs.size) {
                bind(owner, preview, base) // restore prior session
                val out = File(dir, "${prefix}_hdr.jpg")
                val ok = files.size == 3 && PostProcess.mergeHdrFiles(files, out)
                onDone(if (ok) out else files.getOrNull(1))
                return
            }
            val ns = (baseNs * Math.pow(2.0, evs[index].toDouble())).toLong()
                .coerceIn(100_000L, 1_000_000_000L)
            bind(owner, preview, base.copy(mode = CameraMode.PRO, manualExposureNs = ns)) {
                takePhoto(File(dir, "${prefix}_ev${evs[index]}.jpg")) { saved ->
                    if (saved != null) files.add(saved)
                    next(index + 1)
                }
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

    /**
     * Record with a synchronised zoom ramp (app-layer dolly-zoom
     * approximation, feature-matrix row 32): zoom animates
     * [fromRatio] -> [toRatio] over [durationMs] during recording.
     */
    fun startRecordingDolly(
        file: File,
        withAudio: Boolean = true,
        fromRatio: Float = 1f,
        toRatio: Float = 2.5f,
        durationMs: Long = 6000,
        onEvent: (VideoRecordEvent) -> Unit = {},
    ) {
        startRecording(file, withAudio) { event ->
            if (event is VideoRecordEvent.Finalize) {
                dollyRunnable?.let { mainHandler.removeCallbacks(it) }
                dollyRunnable = null
            }
            onEvent(event)
        }
        val startNs = System.nanoTime()
        val ramp = object : Runnable {
            override fun run() {
                val elapsedMs = (System.nanoTime() - startNs) / 1_000_000
                val f = (elapsedMs.toFloat() / durationMs).coerceIn(0f, 1f)
                setZoom(fromRatio + (toRatio - fromRatio) * f)
                if (f < 1f && recording != null) mainHandler.postDelayed(this, 100)
            }
        }
        dollyRunnable = ramp
        mainHandler.post(ramp)
    }

    fun stopRecording() {
        dollyRunnable?.let { mainHandler.removeCallbacks(it) }
        dollyRunnable = null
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
        config.videoFps?.let { fps ->
            bestFpsRange(config.cameraId, fps)?.let { range ->
                ext.setCaptureRequestOption(
                    CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, range,
                )
                Log.i(TAG, "AE fps range ${range.lower}..${range.upper} for requested $fps")
            }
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

    // CameraX 1.4.2 ImageCaptureException exposes no stable type constants
    // usable here, so match the messages observed on-device for the
    // session-OPENING race ("Camera is closed.", "Failed to submit capture
    // request", "Camera is not active").
    private fun isRetryable(exception: ImageCaptureException): Boolean {
        val msg = exception.message?.lowercase().orEmpty()
        return "closed" in msg || "not active" in msg || "failed to submit" in msg
    }

    private companion object {
        const val TAG = "CameraCore"
        const val MAX_CAPTURE_RETRIES = 3
        const val RETRY_DELAY_MS = 400L
        const val CAPTURE_WATCHDOG_MS = 6000L
    }
}
