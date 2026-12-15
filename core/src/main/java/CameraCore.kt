package org.micam.lisa.core

import android.content.Context
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.SessionConfiguration
import android.media.ImageReader
import android.media.MediaRecorder
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Log
import android.util.Range
import android.view.Surface
import android.view.TextureView
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import java.io.File
import java.util.concurrent.Executors

/**
 * Camera2 capture pipeline (direct CameraManager/CameraDevice API — no
 * CameraX, per project direction 2026-12-15 after CameraX session stalls
 * on the lisa CamX HAL). Same public API as the previous CameraX backend:
 * bind/unbind, stills (queued across rebinds via [CaptureQueue]), bursts,
 * night stack, HDR brackets (AE compensation, no rebind needed), time-lapse,
 * panorama frames, recording (MediaRecorder), dolly ramp, torch/zoom,
 * live barcode + face analysis readers.
 *
 * Device-agnostic: lens-role → cameraId mapping lives in
 * `device-lisa-config`, EIS negotiation in `eis-engine`.
 */
// Permission contract: every public entry is gated by the CAMERA check in
// bind()/openCameraInternal (direct checkSelfPermission + SecurityException
// handling); the lint detector cannot follow the callback/deferred-bind
// call chains, hence one class-level suppression instead of per-callsite noise.
@android.annotation.SuppressLint("MissingPermission")
class CameraCore(private val context: Context) {

    private var cameraManager: CameraManager =
        context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var imageReader: ImageReader? = null
    private var analysisReader: ImageReader? = null
    private var barcodeAnalyzer: BarcodeAnalyzer? = null
    private var faceAnalyzer: FaceAnalyzer? = null
    private var mediaRecorder: MediaRecorder? = null
    private var recordingFile: File? = null
    private var dollyRunnable: Runnable? = null

    private var lastLifecycleOwner: LifecycleOwner? = null
    private var lastPreviewView: TextureView? = null
    private var lastConfig: CoreConfig? = null
    private var activeCameraId: String? = null
    private var previewSurface: Surface? = null
    private var activeReaderFormat: Int = ImageFormat.JPEG
    private var currentRequestBuilder: CaptureRequest.Builder? = null
    private var zoomRatio: Float = 1f
    private var aeExposureCompensation: Int = 0
    private var torchOn: Boolean = false
    private var cropOffsetX: Float = 0f
    private var afRegion: android.graphics.Rect? = null
    private var cropOffsetY: Float = 0f
    private var sensorActiveArray: android.graphics.Rect? = null
    private var cachedSensorOrientation: Int = 90

    private var cameraThread = HandlerThread("camera2-bg").apply { start() }
    private var cameraHandler = Handler(cameraThread.looper)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val captureExecutor = Executors.newSingleThreadExecutor()
    private val mainExecutor = ContextCompat.getMainExecutor(context)

    private val captureQueue = CaptureQueue<PendingCapture>()

    private data class PendingCapture(
        val file: File,
        val watermarkLines: List<String>,
        val portraitBlur: Boolean,
        val onDone: (File?) -> Unit,
        val colorFilter: ColorFilter = ColorFilter.NONE,
        val attempts: Int = 0,
    )

    @Volatile private var captureGeneration = 0L

    val isRecording: Boolean get() = mediaRecorder != null

    /** Live barcode callback (BARCODE mode); invoked off the main thread. */
    var onBarcode: ((String) -> Unit)? = null

    /** Face analysis (smile/beauty/auto-zoom); set before bind(). */
    var faceAnalysisEnabled: Boolean = false

    /** Gesture (palm trigger) analysis; set before bind(). */
    var gestureAnalysisEnabled: Boolean = false
    var onPalm: ((Int, Int, Int, Int, Int, Int) -> Unit)? = null
    private var gestureAnalyzer: GestureAnalyzer? = null
    var onFace: ((android.graphics.Rect, Float, Int, Int) -> Unit)? = null

    // -- binding ------------------------------------------------------------

    // Runtime CAMERA guard at entry (checkSelfPermission + SecurityException
    // handling); SuppressLint only for the detector's lambda limitation.
    @android.annotation.SuppressLint("MissingPermission")
    @androidx.annotation.RequiresPermission(android.Manifest.permission.CAMERA)
    fun bind(
        lifecycleOwner: LifecycleOwner,
        previewView: TextureView,
        config: CoreConfig,
        onReady: () -> Unit = {},
        onError: (Throwable) -> Unit = {},
    ) {
        lastLifecycleOwner = lifecycleOwner
        lastPreviewView = previewView
        lastConfig = config
        VerboseLog.d(TAG, "bind mode=${config.mode} facingBack=${config.facingBack} cam=${config.cameraId} jpeg=${config.jpegWidth}x${config.jpegHeight} eis=${config.videoStabilizationMode} torch=${config.torchOn} heic=${config.useHeic} opMode=${config.sessionOperationMode}")
        synchronized(captureQueue) {
            if (mediaRecorder != null && !captureQueue.captureInFlight) {
                // Rebinding mid-recording would tear down the recorder
                // session and corrupt the file: defer until stopRecording().
                deferredBind = DeferredBind(lifecycleOwner, previewView, config, onReady, onError)
                VerboseLog.i(TAG, "bind deferred (recording in progress)")
                return
            }
            if (captureQueue.binding && !captureQueue.captureInFlight) {
                // Coalesce rapid rebinds (lens/mode storms): keep only the
                // latest config; it runs when the current bind finishes.
                deferredBind = DeferredBind(lifecycleOwner, previewView, config, onReady, onError)
                VerboseLog.i(TAG, "bind coalesced (latest config wins)")
                return
            }
            if (captureQueue.captureInFlight) {
                // Rebinds abort in-flight stills on this HAL (session teardown
                // kills the pending capture). Serialize: run this bind after
                // the capture (and any queued captures) complete.
                deferredBind = DeferredBind(lifecycleOwner, previewView, config, onReady, onError)
                VerboseLog.i(TAG, "bind deferred until in-flight capture completes")
                return
            }
        }
        if (ContextCompat.checkSelfPermission(context, android.Manifest.permission.CAMERA) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            val err = SecurityException("CAMERA permission not granted")
            Log.e(TAG, "bind rejected: CAMERA permission denied")
            synchronized(captureQueue) { captureQueue.onBindingStarted() }
            synchronized(captureQueue) { captureQueue.finishBinding() }
            onError(err)
            return
        }
        synchronized(captureQueue) { captureQueue.onBindingStarted() }
        stillFallbackTried = false
        vendorSessionFailed = false
        bindCandidates = resolveCandidates(config)
        bindCandidateIndex = 0
        // closeCameraLocked() can block (session teardown binder calls);
        // never run it on the caller's (main) thread — ANR observed on lisa.
        cameraHandler.post { closeCameraLocked() }
        if (!previewView.isAvailable) {
            // Defer open until the TextureView surface exists (first frames).
            previewView.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                    VerboseLog.d(TAG, "surface available ${w}x${h}; opening deferred bind")
                    previewView.surfaceTextureListener = null
                    try {
                        openCameraInternal(config, previewView, onReady, onError)
                    } catch (e: SecurityException) {
                        Log.e(TAG, "openCamera denied", e)
                        synchronized(captureQueue) { captureQueue.finishBinding() }
                        onError(e)
                        drainCaptureQueue()
                    }
                }
                override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) = Unit
                override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean = true
                override fun onSurfaceTextureUpdated(st: SurfaceTexture) = Unit
            }
            return
        }
        try {
            openCameraInternal(config, previewView, onReady, onError)
        } catch (e: SecurityException) {
            Log.e(TAG, "openCamera denied", e)
            synchronized(captureQueue) { captureQueue.finishBinding() }
            onError(e)
            drainCaptureQueue()
        }
    }

    @android.annotation.SuppressLint("MissingPermission")
    @androidx.annotation.RequiresPermission(android.Manifest.permission.CAMERA)
    private fun openCameraInternal(
        config: CoreConfig,
        previewView: TextureView,
        onReady: () -> Unit,
        onError: (Throwable) -> Unit,
    ) {
        val cameraId = bindCandidates.getOrNull(bindCandidateIndex)
        if (cameraId == null) {
            val err = IllegalStateException("no camera for config facingBack=${config.facingBack}")
            Log.e(TAG, "bind failed", err)
            synchronized(captureQueue) { captureQueue.finishBinding() }
            onError(err)
            drainCaptureQueue()
            return
        }
        activeCameraId = cameraId
        VerboseLog.i(TAG, "opening cameraId=$cameraId candidateIdx=$bindCandidateIndex/${bindCandidates.size}")
        if (ContextCompat.checkSelfPermission(context, android.Manifest.permission.CAMERA) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            val err = SecurityException("CAMERA permission not granted")
            Log.e(TAG, "bind failed: CAMERA permission denied")
            synchronized(captureQueue) { captureQueue.finishBinding() }
            onError(err)
            drainCaptureQueue()
            return
        }
        torchOn = config.torchOn
        aeExposureCompensation = 0
        runCatching {
            cameraManager.openCamera(cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(device: CameraDevice) {
                    VerboseLog.v(TAG, "onOpened id=${device.id}")
                    cameraDevice = device
                    createSession(config, previewView, onReady, onError)
                }

                override fun onDisconnected(device: CameraDevice) {
                    VerboseLog.w(TAG, "onDisconnected id=${device.id}")
                    device.close()
                    if (cameraDevice === device) cameraDevice = null
                    synchronized(captureQueue) { captureQueue.finishBinding() }
                    try {
                        drainCaptureQueue()
                    } catch (e: SecurityException) {
                        Log.e(TAG, "drain denied", e)
                    }
                }

                override fun onError(device: CameraDevice, error: Int) {
                    device.close()
                    if (cameraDevice === device) cameraDevice = null
                    val err = IllegalStateException("camera error $error")
                    Log.e(TAG, "camera device error", err)
                    synchronized(captureQueue) { captureQueue.finishBinding() }
                    onError(err)
                    try {
                        drainCaptureQueue()
                    } catch (e: SecurityException) {
                        Log.e(TAG, "drain denied", e)
                    }
                }
            }, cameraHandler)
        }.onFailure {
            Log.e(TAG, "openCamera failed", it)
            synchronized(captureQueue) { captureQueue.finishBinding() }
            onError(it)
            drainCaptureQueue()
        }
    }

    /**
     * Ordered camera-id candidates for a bind. Logical multi-camera first
     * when the requested id is an alias of the same lens (physical aliases
     * reject direct public sessions on lisa's CamX — configure failures
     * 2026-12-15); the requested physical id first when it is a genuinely
     * different lens (ultrawide/macro). Bind tries candidates in order.
     */
    private fun resolveCandidates(config: CoreConfig): List<String> {
        val ids = cameraManager.cameraIdList
        val wantFacing = if (config.facingBack) {
            CameraCharacteristics.LENS_FACING_BACK
        } else {
            CameraCharacteristics.LENS_FACING_FRONT
        }
        fun focal(id: String): Float =
            cameraManager.getCameraCharacteristics(id)
                .get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
                ?.firstOrNull() ?: 0f
        fun logicalType(id: String): Byte? = runCatching {
            cameraManager.getCameraCharacteristics(id).get(
                CameraCharacteristics.Key(
                    "org.codeaurora.qcamera3.logicalCameraType.logical_camera_type",
                    Byte::class.java,
                ),
            )
        }.getOrNull()
        // Prefer the first logical-multi camera (dual logical id4 on lisa —
        // proven to configure with preview+JPEG; the type-7 triple logical
        // id6 rejects the same combos, kept only as a later candidate).
        val logical = ids.firstOrNull { id ->
            val ch = cameraManager.getCameraCharacteristics(id)
            ch.get(CameraCharacteristics.LENS_FACING) == wantFacing &&
                (ch.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
                    ?.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA) == true)
        }
        val requested = config.cameraId?.takeIf { it in ids }
        val ordered = mutableListOf<String>()
        if (!config.facingBack) {
            // Front: physical front camera first (id1) — the type-7 front
            // logical (id7) intermittently rejects session configuration on
            // lisa's CamX; the physical front configures reliably. Logical
            // remains the fallback candidate below.
            val physicalFront = ids.firstOrNull { id ->
                val ch = cameraManager.getCameraCharacteristics(id)
                ch.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_FRONT &&
                    (ch.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
                        ?.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA) != true)
            }
            physicalFront?.let { ordered.add(it) }
        }
        if (requested != null && logical != null && focal(requested) != focal(logical)) {
            ordered.add(requested)
        }
        logical?.let { ordered.add(it) }
        requested?.let { if (it !in ordered) ordered.add(it) }
        ids.firstOrNull { id ->
            val ch = cameraManager.getCameraCharacteristics(id)
            ch.get(CameraCharacteristics.LENS_FACING) == wantFacing && logicalType(id) == 7.toByte()
        }?.let { if (it !in ordered) ordered.add(it) }
        ids.firstOrNull { id ->
            cameraManager.getCameraCharacteristics(id)
                .get(CameraCharacteristics.LENS_FACING) == wantFacing
        }?.let { if (it !in ordered) ordered.add(it) }
        if (ordered.isEmpty()) ids.firstOrNull()?.let { ordered.add(it) }
        // Proven-candidate fast path: skip ladder rungs that failed before.
        val provenKey = "${config.facingBack}|${config.cameraId}"
        provenCandidates[provenKey]?.let { proven ->
            if (proven in ids && proven !in ordered) ordered.add(0, proven)
            else if (proven in ordered) {
                ordered.remove(proven)
                ordered.add(0, proven)
            }
        }
        VerboseLog.i(TAG, "candidates for cameraId=${config.cameraId}: $ordered")
        return ordered
    }

    private data class DeferredBind(
        val lifecycleOwner: LifecycleOwner,
        val previewView: TextureView,
        val config: CoreConfig,
        val onReady: () -> Unit,
        val onError: (Throwable) -> Unit,
    )

    private var deferredBind: DeferredBind? = null

    @androidx.annotation.RequiresPermission(android.Manifest.permission.CAMERA)
    private fun maybeRunDeferredBind() {
        synchronized(captureQueue) {
            if (captureQueue.binding || captureQueue.captureInFlight || captureQueue.pendingCount > 0 || mediaRecorder != null) return
            val pending = deferredBind ?: return
            deferredBind = null
            Log.i(TAG, "running deferred bind (capture idle)")
            // Posted to main to keep bind() thread contract simple.
            mainHandler.post {
                try {
                    bind(pending.lifecycleOwner, pending.previewView, pending.config, pending.onReady, pending.onError)
                } catch (e: SecurityException) {
                    Log.e(TAG, "deferred bind denied", e)
                    pending.onError(e)
                }
            }
        }
    }

    private val provenCandidates = mutableMapOf<String, String>() // key -> cameraId that configured OK
    private var bindCandidates: List<String> = emptyList()
    private var bindCandidateIndex: Int = 0

    private var stillFallbackTried = false
    private var vendorSessionFailed = false

    /**
     * Attempt a SessionConfiguration with vendor operation-mode parameters
     * (GCam-recovered CamX HSR session ids). Returns true when the session
     * creation was issued; onConfigureFailed there retries via legacy.
     */
    @androidx.annotation.RequiresApi(android.os.Build.VERSION_CODES.TIRAMISU)
    private fun tryCreateVendorSession(
        config: CoreConfig,
        device: CameraDevice,
        surfaces: List<Surface>,
        previewSurfaceLocal: Surface,
        stillReader: ImageReader,
        recordingSurface: Surface?,
        onReady: () -> Unit,
        onError: (Throwable) -> Unit,
        previewView: TextureView,
    ): Boolean {
        fun oc(surface: Surface, useCase: Long): android.hardware.camera2.params.OutputConfiguration {
            val conf = android.hardware.camera2.params.OutputConfiguration(surface)
            conf.setStreamUseCase(useCase)
            return conf
        }
        val outputConfigs = mutableListOf<android.hardware.camera2.params.OutputConfiguration>()
        outputConfigs.add(oc(previewSurfaceLocal, 1L)) // USE_CASE_PREVIEW
        outputConfigs.add(oc(stillReader.surface, 2L)) // USE_CASE_STILL_CAPTURE
        analysisReader?.let { outputConfigs.add(oc(it.surface, 1L)) }
        recordingSurface?.let { outputConfigs.add(oc(it, 3L)) } // USE_CASE_VIDEO_RECORD
        val sessionParams = runCatching {
            val b = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
            // Vendor session-operation key (from HAL dump: com.xiaomi.sessionparams.operation,
            // int32 tag 80910000) — the public CONTROL_OPERATION_MODE key is hidden.
            b.set(
                CaptureRequest.Key<Int>("com.xiaomi.sessionparams.operation", Int::class.java),
                config.sessionOperationMode,
            )
            b.build()
        }.getOrElse {
            Log.w(TAG, "vendor op-mode request build failed: ${it.message}")
            return false
        }
        val sessionConfig = android.hardware.camera2.params.SessionConfiguration(
            android.hardware.camera2.params.SessionConfiguration.SESSION_REGULAR,
            outputConfigs,
            mainExecutor,
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    captureSession = session
                    runCatching {
                        val builder = buildRequest(config, device, previewSurfaceLocal, recordingSurface != null, recorderTarget = recordingSurface)
                        currentRequestBuilder = builder
                        session.setRepeatingRequest(builder.build(), null, cameraHandler)
                        Log.i(TAG, "prepared VENDOR session opMode=${config.sessionOperationMode} cam=${device.id}")
                    }.onFailure { Log.e(TAG, "vendor start preview failed", it) }
                    synchronized(captureQueue) { captureQueue.finishBinding() }
                    runCatching { onReady() }.onFailure { Log.e(TAG, "onReady callback failed", it) }
                    drainCaptureQueue()
                }
                override fun onConfigureFailed(session: CameraCaptureSession) {
                    Log.e(TAG, "vendor session configure failed (opMode=${config.sessionOperationMode}); legacy fallback")
                    vendorSessionFailed = true
                    createSession(config, previewView, onReady, onError, recordingSurface)
                }
            },
        )
        sessionConfig.setSessionParameters(sessionParams)
        return runCatching {
            device.createCaptureSession(sessionConfig)
            Log.i(TAG, "vendor session creation issued opMode=${config.sessionOperationMode}")
            true
        }.onFailure {
            Log.w(TAG, "vendor session creation failed: ${it.message}")
        }.getOrDefault(false)
    }


    @android.annotation.SuppressLint("MissingPermission")
    private fun createSession(
        config: CoreConfig,
        previewView: TextureView,
        onReady: () -> Unit,
        onError: (Throwable) -> Unit,
        recordingSurface: Surface? = null,
        stillOverride: android.util.Size? = null,
    ) {
        val device = cameraDevice ?: return
        val characteristics = cameraManager.getCameraCharacteristics(device.id)
        sensorActiveArray = characteristics.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
        cachedSensorOrientation =
            characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        val map = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)

        // Preview surface (create/reuse TextureView surface).
        val surfaceTexture = previewView.surfaceTexture ?:
            SurfaceTexture(0).also { previewView.setSurfaceTexture(it) }
        // Preview independent of still size: asking for the max JPEG size
        // (3472x3472) as preview makes the concurrent stream combination
        // exceed CamX limits -> onConfigureFailed (observed on lisa).
        val previewSize = choosePreviewSize(
            map?.getOutputSizes(SurfaceTexture::class.java)?.toList().orEmpty(),
        ) ?: android.util.Size(1280, 720)
        val effectivePreviewSize = when {
            recordingSurface != null && isConstrainedLens(characteristics) ->
                android.util.Size(1280, 720)
            // Front sessions reject 1920x1440 preview + large JPEG combos
            // intermittently on lisa CamX (configure failures 2026-12-15).
            !config.facingBack -> android.util.Size(1280, 960)
            else -> previewSize
        }
        surfaceTexture.setDefaultBufferSize(effectivePreviewSize.width, effectivePreviewSize.height)
        previewBufferSize = effectivePreviewSize.width to effectivePreviewSize.height
        previewSurface?.release()
        val pSurface = Surface(surfaceTexture)
        previewSurface = pSurface
        configurePreviewTransform(previewView)

        // Still reader (JPEG, or HEIC when requested + advertised).
        imageReader?.close()
        val stillSize = chooseStillSize(config, characteristics)
        val heicSizes = runCatching {
            map?.getOutputSizes(ImageFormat.HEIC)?.toList().orEmpty()
        }.getOrDefault(emptyList())
        val readerFormat = if (config.useHeic && heicSizes.isNotEmpty()) {
            Log.i(TAG, "HEIC stills advertised (${heicSizes.size} sizes); using HEIC reader")
            ImageFormat.HEIC
        } else {
            if (config.useHeic) Log.w(TAG, "HEIC requested but not advertised; JPEG fallback")
            ImageFormat.JPEG
        }
        activeReaderFormat = readerFormat
        val effectiveStill = when {
            stillOverride != null -> stillOverride
            !config.facingBack && stillSize.width > 1920 ->
                android.util.Size(1920, 1440)
            else -> stillSize
        }
        val reader = ImageReader.newInstance(effectiveStill.width, effectiveStill.height, readerFormat, 2)
        reader.setOnImageAvailableListener({ r ->
            val image = r.acquireLatestImage() ?: return@setOnImageAvailableListener
            val buffer = image.planes[0].buffer
            val bytes = ByteArray(buffer.remaining())
            buffer.get(bytes)
            image.close()
            captureExecutor.execute {
                runCatching {
                    recordingFile?.let { /* stills during video unused */ }
                    // Deliver to the pending capture file queue via generation check in completeStill.
                    completeStill(bytes)
                }
            }
        }, cameraHandler)
        imageReader = reader

        VerboseLog.i(TAG, "createSession constrained=${isConstrainedLens(characteristics)} mode=${config.mode} eisMode=${config.videoStabilizationMode}")
        Log.i(TAG, "session streams: cam=${device.id} preview=${effectivePreviewSize.width}x${effectivePreviewSize.height} still=${stillSize.width}x${stillSize.height} rec=${recordingSurface != null}")
        val surfaces = mutableListOf(pSurface, reader.surface)
        recordingSurface?.let { surfaces.add(it) }

        // Analysis readers (barcode / face) — small YUV streams.
        analysisReader?.close()
        analysisReader = null
        if (config.mode == CameraMode.BARCODE) {
            barcodeAnalyzer?.close()
            val analyzer = BarcodeAnalyzer { code -> onBarcode?.invoke(code) }
            barcodeAnalyzer = analyzer
            val ar = ImageReader.newInstance(640, 480, ImageFormat.YUV_420_888, 2)
            ar.setOnImageAvailableListener({ r ->
                val image = r.acquireLatestImage()
                if (image != null) {
                    analyzer.analyze(image, jpegOrientationDegrees(config.facingBack))
                }
            }, cameraHandler)
            analysisReader = ar
            surfaces.add(ar.surface)
        } else if (gestureAnalysisEnabled) {
            gestureAnalyzer?.let { /* single-shot analyzer, no close needed */ }
            val ga = GestureAnalyzer { l, tp, r, b, iw, ih -> onPalm?.invoke(l, tp, r, b, iw, ih) }
            gestureAnalyzer = ga
            val ar = ImageReader.newInstance(640, 480, ImageFormat.YUV_420_888, 2)
            ar.setOnImageAvailableListener({ r ->
                val image = r.acquireLatestImage()
                if (image != null) {
                    ga.analyze(image)
                }
            }, cameraHandler)
            analysisReader = ar
            surfaces.add(ar.surface)
            Log.i(TAG, "gesture analysis attached (clean-room palm detector)")
        } else if (faceAnalysisEnabled) {
            faceAnalyzer?.close()
            val fa = FaceAnalyzer { rect, smile, iw, ih -> onFace?.invoke(rect, smile, iw, ih) }
            faceAnalyzer = fa
            // Attach unconditionally: ML Kit initializes lazily on first
            // frame (camera thread); isAvailable is false until then.
            val ar = ImageReader.newInstance(640, 480, ImageFormat.YUV_420_888, 2)
            ar.setOnImageAvailableListener({ r ->
                val image = r.acquireLatestImage()
                if (image != null) {
                    fa.analyze(image, jpegOrientationDegrees(config.facingBack))
                }
            }, cameraHandler)
            analysisReader = ar
            surfaces.add(ar.surface)
            Log.i(TAG, "face analysis attached (lazy ML Kit init)")
        }

        // Vendor session-operation-mode path (HSR experiment): when the
        // config requests one, try SessionConfiguration + session parameters
        // first; any failure falls back to the legacy path below.
        if (false && config.sessionOperationMode != 0 && !vendorSessionFailed &&
            android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU
        ) {
            val vendorOk = tryCreateVendorSession(
                config, device, surfaces, pSurface, reader, recordingSurface,
                onReady, onError, previewView,
            )
            if (vendorOk) return
            Log.w(TAG, "vendor session setup failed; legacy fallback")
        }

        // Legacy session API: this CamX HAL (chi-cdk from the Android 14 era
        // vendor image) rejects SessionConfiguration/OutputConfiguration
        // negotiation (onConfigureFailed at every size, 2026-12-15), while
        // the legacy surface-list path configures fine (as CameraX did).
        VerboseLog.i(TAG, "creating legacy session with ${surfaces.size} surfaces")
        val stateCallback = object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(session: CameraCaptureSession) {
                captureSession = session
                runCatching {
                    val builder = buildRequest(config, device, pSurface, recordingSurface != null, recorderTarget = recordingSurface)
                    currentRequestBuilder = builder
                    session.setRepeatingRequest(builder.build(), null, cameraHandler)
                    VerboseLog.i(TAG, "prepared session mode=${config.mode} cam=${device.id}")
                }.onFailure {
                    Log.e(TAG, "start preview failed", it)
                    synchronized(captureQueue) { captureQueue.finishBinding() }
                    onError(it)
                    drainCaptureQueue()
                    return
                }
                // onReady may touch UI (callers hop threads themselves); never
                // let its exceptions masquerade as preview-start failures.
                synchronized(captureQueue) { captureQueue.finishBinding() }
                runCatching { onReady() }
                    .onFailure { Log.e(TAG, "onReady callback failed", it) }
                drainCaptureQueue()
                try {
                    maybeRunDeferredBind()
                } catch (e: SecurityException) {
                    Log.e(TAG, "deferred bind denied", e)
                }
            }

            override fun onConfigureFailed(session: CameraCaptureSession) {
                Log.e(TAG, "session configure failed (still=${effectiveStill.width}x${effectiveStill.height} preview=${effectivePreviewSize.width}x${effectivePreviewSize.height})")
                VerboseLog.d(TAG, "onConfigureFailed cam=${device.id} candidate=$bindCandidateIndex/${bindCandidates.size} stillFallbackTried=$stillFallbackTried")
                if (!stillFallbackTried && effectiveStill.width > 1920) {
                    stillFallbackTried = true
                    Log.w(TAG, "retrying session with still 1920x1440")
                    createSession(config, previewView, onReady, onError, recordingSurface, stillOverride = android.util.Size(1920, 1440))
                } else if (bindCandidateIndex + 1 < bindCandidates.size) {
                    bindCandidateIndex++
                    stillFallbackTried = false
                    Log.w(TAG, "trying next camera candidate ${bindCandidates[bindCandidateIndex]}")
                    closeCameraLocked()
                    try {
                        openCameraInternal(config, previewView, onReady, onError)
                    } catch (e: SecurityException) {
                        Log.e(TAG, "candidate open denied", e)
                        synchronized(captureQueue) { captureQueue.finishBinding() }
                        onError(e)
                        drainCaptureQueue()
                    }
                } else {
                    val err = IllegalStateException("session configure failed")
                    synchronized(captureQueue) { captureQueue.finishBinding() }
                    onError(err)
                    drainCaptureQueue()
                }
            }
        }
        runCatching { device.createCaptureSession(surfaces, stateCallback, cameraHandler) }
            .onFailure {
                Log.e(TAG, "createCaptureSession failed", it)
                synchronized(captureQueue) { captureQueue.finishBinding() }
                onError(it)
                drainCaptureQueue()
            }
    }

    /** Display rotation in degrees (0/90/180/270 from natural orientation). */
    private fun displayRotationDegrees(): Int {
        @Suppress("DEPRECATION")
        val rotation = (context.getSystemService(Context.WINDOW_SERVICE) as android.view.WindowManager)
            .defaultDisplay.rotation
        return when (rotation) {
            android.view.Surface.ROTATION_90 -> 90
            android.view.Surface.ROTATION_180 -> 180
            android.view.Surface.ROTATION_270 -> 270
            else -> 0
        }
    }

    /** JPEG/orientation-hint degrees for the current facing + display rotation. */
    private fun jpegOrientationDegrees(facingBack: Boolean): Int {
        val display = displayRotationDegrees()
        return if (facingBack) {
            (cachedSensorOrientation - display + 360) % 360
        } else {
            (cachedSensorOrientation + display) % 360
        }
    }

    /** Canonical Camera2 preview transform (corrects sensor rotation/stretch). */
    private fun configurePreviewTransform(textureView: TextureView) {
        val rotation = displayRotationDegrees()
        if (rotation == 0) {
            textureView.setTransform(null)
            return
        }
        val viewW = textureView.width.toFloat()
        val viewH = textureView.height.toFloat()
        if (viewW <= 0f || viewH <= 0f) return
        val bufferW = previewSurfaceSizeWidth().toFloat()
        val bufferH = previewSurfaceSizeHeight().toFloat()
        if (bufferW <= 0f || bufferH <= 0f) return
        val matrix = android.graphics.Matrix()
        val viewRect = android.graphics.RectF(0f, 0f, viewW, viewH)
        val bufferRect = android.graphics.RectF(0f, 0f, bufferW, bufferH)
        val centerX = viewRect.centerX()
        val centerY = viewRect.centerY()
        if (rotation == 90 || rotation == 270) {
            bufferRect.offset(centerX - bufferRect.centerX(), centerY - bufferRect.centerY())
            matrix.setRectToRect(viewRect, bufferRect, android.graphics.Matrix.ScaleToFit.FILL)
            val scale = maxOf(viewH / bufferRect.height(), viewW / bufferRect.width())
            matrix.postScale(scale, scale, centerX, centerY)
            matrix.postRotate(rotation.toFloat(), centerX, centerY)
        } else if (rotation == 180) {
            matrix.postRotate(180f, centerX, centerY)
        }
        textureView.setTransform(matrix)
        VerboseLog.i(TAG, "preview transform rotation=$rotation sensor=$cachedSensorOrientation")
    }

    private fun previewSurfaceSizeWidth(): Int =
        runCatching { previewViewSurfaceTextureSize()?.first }?.getOrNull() ?: 0

    private fun previewSurfaceSizeHeight(): Int =
        runCatching { previewViewSurfaceTextureSize()?.second }?.getOrNull() ?: 0

    private fun previewViewSurfaceTextureSize(): Pair<Int, Int>? {
        val st = lastPreviewView?.surfaceTexture ?: return null
        // TextureView buffer size was set via setDefaultBufferSize in createSession;
        // approximate from the tag we stored alongside the surface.
        return previewBufferSize
    }

    private var previewBufferSize: Pair<Int, Int>? = null

    private fun buildRequest(
        config: CoreConfig,
        device: CameraDevice,
        previewSurface: Surface,
        forRecording: Boolean,
        stillTarget: Surface? = null,
        recorderTarget: Surface? = null,
    ): CaptureRequest.Builder {
        val template = when {
            stillTarget != null -> CameraDevice.TEMPLATE_STILL_CAPTURE
            forRecording -> CameraDevice.TEMPLATE_RECORD
            else -> CameraDevice.TEMPLATE_PREVIEW
        }
        val builder = device.createCaptureRequest(template)
        // Every request needs at least one Surface target (framework throws
        // IllegalArgumentException otherwise — observed on lisa 2026-12-15).
        builder.addTarget(previewSurface)
        recorderTarget?.let { builder.addTarget(it) }
        stillTarget?.let { builder.addTarget(it) }
        // Analysis surface MUST be a target or the reader never receives
        // frames (face/barcode/gesture starved since introduction).
        analysisReader?.surface?.let { builder.addTarget(it) }
        if (config.videoStabilizationMode >= 0) {
            builder.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, config.videoStabilizationMode)
        }
        config.manualExposureNs?.let { ns ->
            builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
            builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, ns)
        }
        config.manualIso?.let { iso ->
            builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
            builder.set(CaptureRequest.SENSOR_SENSITIVITY, iso)
        }
        config.manualFocusDistance?.let { d ->
            builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
            builder.set(CaptureRequest.LENS_FOCUS_DISTANCE, d)
        }
        afRegion?.let { region ->
            // TrackFocus: face-driven AF region (stock ComponentConfigTrackFocus
            // equivalent at the app layer via CONTROL_AF_REGIONS).
            builder.set(
                CaptureRequest.CONTROL_AF_REGIONS,
                arrayOf(MeteringRectangle(region, 800)),
            )
            if (config.manualFocusDistance == null) {
                builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
            }
        }
        config.videoFps?.let { fps ->
            bestFpsRange(device.id, fps)?.let { range ->
                builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, range)
            }
        }
        val totalEvComp = aeExposureCompensation + config.exposureCompensation
        if (totalEvComp != 0) {
            builder.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, totalEvComp)
        }
        if (zoomRatio != 1f && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
            runCatching { builder.set(CaptureRequest.CONTROL_ZOOM_RATIO, zoomRatio) }
        }
        VerboseLog.d(TAG, "buildRequest eis=${config.videoStabilizationMode} expNs=${config.manualExposureNs} iso=${config.manualIso} ev=$totalEvComp fps=${config.videoFps} zoom=$zoomRatio torch=$torchOn")
        builder.set(CaptureRequest.CONTROL_CAPTURE_INTENT,
            when (config.mode) {
                CameraMode.VIDEO, CameraMode.SLOW_MOTION ->
                    CaptureRequest.CONTROL_CAPTURE_INTENT_VIDEO_RECORD
                else -> CaptureRequest.CONTROL_CAPTURE_INTENT_PREVIEW
            })
        if (cropOffsetX != 0f || cropOffsetY != 0f) {
            sensorActiveArray?.let { active ->
                val cw = (active.width() * 0.92f).toInt().coerceAtLeast(2)
                val ch = (active.height() * 0.92f).toInt().coerceAtLeast(2)
                val cx = active.left + ((active.width() - cw) / 2f + cropOffsetX * active.width() * 0.04f).toInt()
                val cy = active.top + ((active.height() - ch) / 2f + cropOffsetY * active.height() * 0.04f).toInt()
                builder.set(
                    CaptureRequest.SCALER_CROP_REGION,
                    android.graphics.Rect(
                        cx.coerceIn(active.left, active.right - cw),
                        cy.coerceIn(active.top, active.bottom - ch),
                        cx.coerceIn(active.left, active.right - cw) + cw,
                        cy.coerceIn(active.top, active.bottom - ch) + ch,
                    ),
                )
            }
        }
        if (forRecording && config.sessionOperationMode != 0) {
            // Per-request vendor session-operation key (com.xiaomi.sessionparams.operation):
            // the new-API session path is rejected by this HAL, but CamX may
            // honor the key on the record request itself (GCam-recovered id).
            runCatching {
                builder.set(
                    CaptureRequest.Key<Int>("com.xiaomi.sessionparams.operation", Int::class.java),
                    config.sessionOperationMode,
                )
                VerboseLog.i(TAG, "vendor opMode set on record request: ${config.sessionOperationMode}")
            }.onFailure { Log.w(TAG, "vendor opMode request key rejected: ${it.message}") }
        }
        if (torchOn) {
            builder.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_TORCH)
        }
        return builder
    }

    private fun applyRequestUpdate() {
        val session = captureSession ?: return
        val config = lastConfig ?: return
        val device = cameraDevice ?: return
        val surface = previewSurface ?: return
        runCatching {
            val builder = buildRequest(config, device, surface, mediaRecorder != null, recorderTarget = mediaRecorder?.surface)
            currentRequestBuilder = builder
            session.setRepeatingRequest(builder.build(), null, cameraHandler)
        }.onFailure { Log.w(TAG, "request update failed: ${it.message}") }
    }

    // -- teardown -----------------------------------------------------------

    fun unbindAll(clearQueue: Boolean = true) {
        stopTimelapse()
        stopRecordingInternal()
        closeCameraLocked()
        if (clearQueue) {
            val drained = synchronized(captureQueue) { captureQueue.clear() }
            if (drained.isNotEmpty()) {
                Log.w(TAG, "unbindAll dropped ${drained.size} queued capture(s)")
                mainHandler.post { drained.forEach { it.onDone(null) } }
            }
        }
    }

    private fun closeCameraLocked() {
        runCatching { captureSession?.close() }
        captureSession = null
        runCatching { cameraDevice?.close() }
        cameraDevice = null
        runCatching { imageReader?.close() }
        imageReader = null
        runCatching { analysisReader?.close() }
        analysisReader = null
        runCatching { barcodeAnalyzer?.close() }
        barcodeAnalyzer = null
        runCatching { faceAnalyzer?.close() }
        faceAnalyzer = null
        runCatching { previewSurface?.release() }
        previewSurface = null
    }

    fun setTorch(on: Boolean) {
        torchOn = on
        val id = activeCameraId ?: return
        runCatching { cameraManager.setTorchMode(id, on) }
            .onFailure { Log.w(TAG, "setTorchMode failed: ${it.message}") }
        applyRequestUpdate()
    }

    /**
     * Software-EIS crop offset in [-1, 1] (fraction of compensation range).
     * Applied via SCALER_CROP_REGION on the repeating request — this is what
     * stabilizes the RECORDED stream under the gyro fallback (preview
     * transform in the UI handles the viewfinder).
     */
    /**
     * Set the AF metering region (sensor coords) for face-track focus.
     * Pass null to clear. Rebuilds the repeating request.
     */
    fun setAfRegion(rect: android.graphics.Rect?) {
        afRegion = rect
        applyRequestUpdate()
        VerboseLog.i(TAG, "AF region set: $rect")
    }

    fun setCropOffset(fx: Float, fy: Float) {
        cropOffsetX = fx.coerceIn(-1f, 1f)
        cropOffsetY = fy.coerceIn(-1f, 1f)
        applyRequestUpdate()
    }

    /** Dynamic AE exposure compensation (steps) for Ambilight-style pulsing. */
    fun setExposureCompensationSteps(steps: Int) {
        aeExposureCompensation = steps.coerceIn(-6, 6)
        applyRequestUpdate()
    }

    fun setZoom(ratio: Float) {
        zoomRatio = ratio.coerceIn(1f, 8f)
        applyRequestUpdate()
    }

    // -- stills (queue) ------------------------------------------------------

    @androidx.annotation.RequiresPermission(android.Manifest.permission.CAMERA)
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
                    VerboseLog.i(TAG, "capture queued (binding/capture in flight): ${file.name}")
                    d
                }
                CaptureDecision.REJECT_BUSY -> d
            }
        }
        when (decision) {
            CaptureDecision.EXECUTE -> {
                VerboseLog.d(TAG, "takePhoto execute file=${file.name} filter=$colorFilter portrait=$portraitBlur watermark=${watermarkLines.isNotEmpty()}")
                executeTake(request)
            }
            CaptureDecision.QUEUE -> Unit
            CaptureDecision.REJECT_BUSY -> {
                Log.w(TAG, "capture rejected (queue full): ${file.name}")
                mainHandler.post { onDone(null) }
            }
        }
    }

    @Volatile private var pendingStill: PendingCapture? = null
    @Volatile private var pendingGeneration = 0L

    @androidx.annotation.RequiresPermission(android.Manifest.permission.CAMERA)
    private fun executeTake(request: PendingCapture) {
        val generation = synchronized(captureQueue) { ++captureGeneration }
        pendingGeneration = generation
        pendingStill = request
        mainHandler.postDelayed({
            val stuck = synchronized(captureQueue) {
                captureQueue.captureInFlight && captureGeneration == generation
            }
            if (stuck) {
                Log.e(TAG, "capture watchdog fired (no callback in ${CAPTURE_WATCHDOG_MS}ms): ${request.file.name}")
                synchronized(captureQueue) { captureQueue.finishCapture() }
                if (pendingGeneration == generation) pendingStill = null
                if (request.attempts < MAX_CAPTURE_RETRIES) {
                    val retry = request.copy(attempts = request.attempts + 1)
                    val requeued = synchronized(captureQueue) { captureQueue.enqueueFirst(retry) }
                    VerboseLog.i(TAG, "watchdog retry ${retry.attempts}/$MAX_CAPTURE_RETRIES requeued=$requeued: ${request.file.name}")
                    if (!requeued) request.onDone(null) else {
                        mainHandler.postDelayed({ drainCaptureQueue() }, RETRY_DELAY_MS)
                    }
                } else {
                    request.onDone(null)
                }
                drainCaptureQueue()
                try {
                    try {
                maybeRunDeferredBind()
            } catch (e: SecurityException) {
                Log.e(TAG, "deferred bind denied", e)
            }
                } catch (e: SecurityException) {
                    Log.e(TAG, "deferred bind denied", e)
                }
            }
        }, CAPTURE_WATCHDOG_MS)

        val device = cameraDevice
        val session = captureSession
        if (device == null || session == null) {
            // Bind still in flight (candidate ladder can take seconds on
            // lisa): requeue like other not-active errors instead of dropping.
            synchronized(captureQueue) { captureQueue.finishCapture() }
            Log.w(TAG, "capture executed with no bound session: ${request.file.name}")
            if (request.attempts < MAX_CAPTURE_RETRIES) {
                val retry = request.copy(attempts = request.attempts + 1)
                val requeued = synchronized(captureQueue) { captureQueue.enqueueFirst(retry) }
                VerboseLog.i(TAG, "null-session retry ${retry.attempts}/$MAX_CAPTURE_RETRIES requeued=$requeued: ${request.file.name}")
                if (!requeued) {
                    mainHandler.post { request.onDone(null) }
                }
                // No drain here: bind completion (onConfigured/onError) drains
                // the queue when the session actually exists. Draining now
                // would burn the retry budget against a still-null session.
            } else {
                mainHandler.post { request.onDone(null) }
            }
            return
        }
        val config = lastConfig ?: CoreConfig(cameraId = activeCameraId)
        val builder = buildRequest(config, device, previewSurface ?: Surface(SurfaceTexture(0)), false, stillTarget = imageReader?.surface)
        // Still capture template overrides for JPEG quality/orientation.
        builder.set(CaptureRequest.JPEG_QUALITY, 95.toByte())
        builder.set(CaptureRequest.JPEG_ORIENTATION, jpegOrientationDegrees(config.facingBack))
        VerboseLog.i(TAG, "still submit file=${request.file.name} gen=$generation attempts=${request.attempts}")
        runCatching {
            session.capture(builder.build(), null, cameraHandler)
        }.onFailure {
            Log.e(TAG, "still capture submit failed", it)
            handleCaptureError(request, generation, it)
        }
    }

    private fun File.copyForRequest(request: PendingCapture): File {
        pendingStill = request.copy(file = this)
        return this
    }

    @androidx.annotation.RequiresPermission(android.Manifest.permission.CAMERA)
    private fun completeStill(jpegBytes: ByteArray) {
        VerboseLog.i(TAG, "reader frame bytes=${jpegBytes.size} format=$activeReaderFormat")
        val request = pendingStill ?: return
        val generation = pendingGeneration
        // Honour actual reader format: a JPEG fallback must not keep a
        // .heic name (observed on lisa: HEIC unadvertised on logical cam).
        var file = request.file
        if (activeReaderFormat == ImageFormat.JPEG && file.name.endsWith(".heic")) {
            val renamed = File(file.parentFile, file.name.removeSuffix(".heic") + ".jpg")
            file = renamed.copyForRequest(request)
        }
        runCatching {
            file.parentFile?.mkdirs()
            file.writeBytes(jpegBytes)
            if (request.colorFilter != ColorFilter.NONE) {
                PostProcess.applyColorFilter(file, request.colorFilter)
            }
            if (request.watermarkLines.isNotEmpty()) {
                PostProcess.burnWatermark(file, request.watermarkLines)
            }
            if (request.portraitBlur) PostProcess.portraitBlur(file)
        }
        VerboseLog.i(TAG, "still written file=${file.name} bytes=${jpegBytes.size} filter=${request.colorFilter} watermark=${request.watermarkLines.isNotEmpty()} portrait=${request.portraitBlur}")
        mainHandler.post {
            if (captureGeneration != generation) return@post
            synchronized(captureQueue) { captureQueue.finishCapture() }
            pendingStill = null
            request.onDone(file)
            drainCaptureQueue()
            try {
                maybeRunDeferredBind()
            } catch (e: SecurityException) {
                Log.e(TAG, "deferred bind denied", e)
            }
        }
    }

    private fun handleCaptureError(request: PendingCapture, generation: Long, error: Throwable) {
        mainHandler.post {
            if (captureGeneration != generation) return@post
            synchronized(captureQueue) { captureQueue.finishCapture() }
            if (isRetryable(error.message) && request.attempts < MAX_CAPTURE_RETRIES) {
                val retry = request.copy(attempts = request.attempts + 1)
                val requeued = synchronized(captureQueue) { captureQueue.enqueueFirst(retry) }
                VerboseLog.i(TAG, "capture retry ${retry.attempts}/$MAX_CAPTURE_RETRIES requeued=$requeued: ${request.file.name}")
                if (requeued) {
                    mainHandler.postDelayed({ drainCaptureQueue() }, RETRY_DELAY_MS)
                } else {
                    request.onDone(null)
                }
            } else {
                request.onDone(null)
            }
            drainCaptureQueue()
            try {
                maybeRunDeferredBind()
            } catch (e: SecurityException) {
                Log.e(TAG, "deferred bind denied", e)
            }
        }
    }

    private fun isRetryable(message: String?): Boolean {
        val msg = message?.lowercase().orEmpty()
        return "closed" in msg || "not active" in msg || "failed to submit" in msg ||
            "camera closed" in msg || "disconnected" in msg
    }

    @androidx.annotation.RequiresPermission(android.Manifest.permission.CAMERA)
    private fun drainCaptureQueue() {
        mainHandler.post {
            val next = synchronized(captureQueue) { captureQueue.pollNextToExecute() }
                ?: return@post
            synchronized(captureQueue) { captureQueue.onCaptureStarted() }
            VerboseLog.i(TAG, "draining queued capture -> ${next.file.name}")
            executeTake(next)
        }
    }

    @androidx.annotation.RequiresPermission(android.Manifest.permission.CAMERA)
    fun takeBurst(count: Int, dir: File, prefix: String, onEach: (File?) -> Unit) {
        VerboseLog.d(TAG, "burst start count=$count prefix=$prefix dir=${dir.absolutePath}")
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

    @androidx.annotation.RequiresPermission(android.Manifest.permission.CAMERA)
    fun takeNightStack(count: Int = 8, dir: File, prefix: String, onDone: (File?) -> Unit) {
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

    /** HDR bracket via AE exposure compensation (no rebind needed on Camera2). */
    @androidx.annotation.RequiresPermission(android.Manifest.permission.CAMERA)
    fun takeHdrBracket(dir: File, prefix: String, onDone: (File?) -> Unit) {
        dir.mkdirs()
        val files = mutableListOf<File>()
        val evs = listOf(-2, 0, 2)
        fun next(index: Int) {
            if (index >= evs.size) {
                aeExposureCompensation = 0
                applyRequestUpdate()
                val out = File(dir, "${prefix}_hdr.jpg")
                val ok = files.size == 3 && PostProcess.mergeHdrFiles(files, out)
                onDone(if (ok) out else files.getOrNull(1))
                return
            }
            aeExposureCompensation = evs[index]
            applyRequestUpdate()
            // Small settle for AE to apply before the still.
            mainHandler.postDelayed({
                takePhoto(File(dir, "${prefix}_ev${evs[index]}.jpg")) { saved ->
                    if (saved != null) files.add(saved)
                    next(index + 1)
                }
            }, 250)
        }
        next(0)
    }

    // -- timelapse / panorama ------------------------------------------------

    private var timelapseRunnables = mutableListOf<Runnable>()

    @androidx.annotation.RequiresPermission(android.Manifest.permission.CAMERA)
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

    /** Mux timelapse frames to MP4 off-thread; callback on main thread. */
    fun muxTimelapseAsync(frames: List<File>, outMp4: File, onDone: (File?) -> Unit) {
        captureExecutor.execute {
            val ok = TimelapseMuxer.muxFrames(frames, outMp4)
            Log.i(TAG, "timelapse mux ok=$ok frames=${frames.size} -> ${outMp4.name}")
            mainHandler.post { onDone(if (ok) outMp4 else null) }
        }
    }

    fun stopTimelapse() {
        timelapseRunnables.forEach { mainHandler.removeCallbacks(it) }
        timelapseRunnables.clear()
    }

    @androidx.annotation.RequiresPermission(android.Manifest.permission.CAMERA)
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

    // -- video ----------------------------------------------------------------

    @androidx.annotation.RequiresPermission(android.Manifest.permission.CAMERA)
    fun startRecording(file: File, withAudio: Boolean = true, onFinished: () -> Unit = {}) {
        VerboseLog.i(TAG, "startRecording file=${file.absolutePath} audio=$withAudio")
        val device = cameraDevice
        val previewView = lastPreviewView
        val config = lastConfig
        if (device == null || previewView == null || config == null) {
            Log.e(TAG, "startRecording with no bound camera")
            onFinished()
            return
        }
        stopRecordingInternal()
        file.parentFile?.mkdirs()
        recordingFile = file
        recordingFinishedCallback = onFinished
        val recorder = buildRecorder(device, config, file, withAudio)
        if (recorder == null && withAudio) {
            Log.w(TAG, "recorder prepare failed with audio; retrying video-only")
            val retry = buildRecorder(device, config, file, withAudio = false)
            if (retry == null) {
                recordingFinishedCallback = null
                onFinished()
                return
            }
            startRecorderSession(retry, file, previewView, config)
            return
        }
        if (recorder == null) {
            recordingFinishedCallback = null
            onFinished()
            return
        }
        startRecorderSession(recorder, file, previewView, config)
    }

    @Suppress("DEPRECATION")
    private fun buildRecorder(device: CameraDevice, config: CoreConfig, file: File, withAudio: Boolean): MediaRecorder? {
        val size = chooseVideoSize(config, device.id)
        VerboseLog.i(TAG, "recorder build size=${size.width}x${size.height} audio=$withAudio fps=${config.videoFps}")
        return runCatching {
            MediaRecorder().apply {
                // No setCamera(): Camera2 session drives the recorder surface.
                if (withAudio &&
                    ContextCompat.checkSelfPermission(context, android.Manifest.permission.RECORD_AUDIO) ==
                    PackageManager.PERMISSION_GRANTED
                ) {
                    setAudioSource(MediaRecorder.AudioSource.MIC)
                }
                setVideoSource(MediaRecorder.VideoSource.SURFACE)
                setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                setOutputFile(file.absolutePath)
                setVideoSize(size.width, size.height)
                setVideoEncoder(MediaRecorder.VideoEncoder.H264)
                if (withAudio) runCatching { setAudioEncoder(MediaRecorder.AudioEncoder.AAC) }
                config.videoFps?.let { runCatching { setVideoFrameRate(it) } }
                setOrientationHint(jpegOrientationDegrees(config.facingBack))
                prepare()
            }
        }.onFailure { Log.e(TAG, "recorder prepare failed (size=${size.width}x${size.height} audio=$withAudio)", it) }
            .getOrNull()
    }

    private fun startRecorderSession(
        recorder: MediaRecorder, file: File, previewView: TextureView, config: CoreConfig,
    ) {
        mediaRecorder = recorder
        createSession(config, previewView, onReady = {
            runCatching {
                recorder.start()
                Log.i(TAG, "recording -> ${file.absolutePath}")
            }.onFailure {
                Log.e(TAG, "recorder start failed", it)
                stopRecording()
            }
        }, onError = { err ->
            Log.e(TAG, "record session failed", err)
            stopRecording()
        }, recordingSurface = recorder.surface)
    }

    private var recordingFinishedCallback: (() -> Unit)? = null

    @androidx.annotation.RequiresPermission(android.Manifest.permission.CAMERA)
    fun startRecordingDolly(
        file: File,
        withAudio: Boolean = true,
        fromRatio: Float = 1f,
        toRatio: Float = 2.5f,
        durationMs: Long = 6000,
        onFinished: () -> Unit = {},
    ) {
        startRecording(file, withAudio, onFinished)
        val startNs = System.nanoTime()
        val ramp = object : Runnable {
            override fun run() {
                val elapsedMs = (System.nanoTime() - startNs) / 1_000_000
                val f = (elapsedMs.toFloat() / durationMs).coerceIn(0f, 1f)
                setZoom(fromRatio + (toRatio - fromRatio) * f)
                if (f < 1f && mediaRecorder != null) mainHandler.postDelayed(this, 100)
            }
        }
        dollyRunnable = ramp
        mainHandler.post(ramp)
    }

    fun stopRecording() {
        dollyRunnable?.let { mainHandler.removeCallbacks(it) }
        dollyRunnable = null
        val cb = recordingFinishedCallback
        recordingFinishedCallback = null
        VerboseLog.i(TAG, "stopRecording file=${recordingFile?.absolutePath} bytes=${recordingFile?.length() ?: 0}")
        stopRecordingInternal()
        cb?.invoke()
        try {
            maybeRunDeferredBind()
        } catch (e: SecurityException) {
            Log.e(TAG, "deferred bind denied", e)
        }
    }

    private fun stopRecordingInternal() {
        val recorder = mediaRecorder ?: return
        mediaRecorder = null
        runCatching { recorder.stop() }
        runCatching { recorder.reset() }
        runCatching { recorder.release() }
        recordingFile = null
        // Rebuild preview-only session.
        val view = lastPreviewView
        val cfg = lastConfig
        if (view != null && cfg != null && cameraDevice != null) {
            createSession(cfg, view, onReady = {}, onError = {
                Log.w(TAG, "preview restore failed: ${it.message}")
            })
        }
    }

    // -- sizing helpers ---------------------------------------------------------

    private fun chooseStillSize(config: CoreConfig, characteristics: CameraCharacteristics): android.util.Size {
        val advertised = advertisedJpegSizes(characteristics).map { it.width to it.height }
        val wantW = config.jpegWidth
        val wantH = config.jpegHeight
        if (wantW != null && wantH != null && advertised.isNotEmpty()) {
            StillSizeSelector.clamp(wantW, wantH, advertised)?.let { (w, h) ->
                return android.util.Size(w, h)
            }
        }
        val best = advertised.maxByOrNull { it.first.toLong() * it.second }
        return best?.let { android.util.Size(it.first, it.second) }
            ?: android.util.Size(1920, 1440)
    }

    private fun chooseVideoSize(config: CoreConfig, cameraId: String): android.util.Size {
        val characteristics = cameraManager.getCameraCharacteristics(cameraId)
        val map = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        // Cap to encoder-validated sizes: the still picker may request
        // 3472x3472, which MediaRecorder.prepare() rejects on lisa.
        val constrained = isConstrainedLens(characteristics)
        val maxW = if (constrained) 1280 else 1920
        val maxH = if (constrained) 960 else 1920
        val sizes = map?.getOutputSizes(MediaRecorder::class.java)?.toList().orEmpty()
            .filter { it.width <= maxW && it.height <= maxH }
        if (config.videoWidth != null && config.videoHeight != null && sizes.isNotEmpty()) {
            StillSizeSelector.clamp(config.videoWidth!!, config.videoHeight!!,
                sizes.map { it.width to it.height })?.let { (w, h) -> return android.util.Size(w, h) }
        }
        return sizes.maxByOrNull { it.width.toLong() * it.height }
            ?: android.util.Size(1280, 720)
    }

    /**
     * Preview size: largest advertised size fitting a 1920x1440 box
     * (never clamp UP to multi-MP sizes — oversized preview + JPEG streams
     * make CamX reject the session, observed on lisa).
     */
    /** Ultrawide/macro lenses reject large concurrent stream combos on CamX. */
    private fun isConstrainedLens(characteristics: CameraCharacteristics): Boolean {
        val focal = characteristics.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
            ?.firstOrNull() ?: 0f
        val minFocus = characteristics.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
        return focal in 0.1f..2.8f || minFocus >= 20f
    }

    private fun choosePreviewSize(sizes: List<android.util.Size>): android.util.Size? {
        if (sizes.isEmpty()) return null
        val fitting = sizes.filter { it.width <= 1920 && it.height <= 1920 }
        return (fitting.ifEmpty { sizes }).maxByOrNull { it.width.toLong() * it.height }
    }

    private fun chooseSize(
        sizes: List<android.util.Size>, wantW: Int, wantH: Int,
    ): android.util.Size? {
        if (sizes.isEmpty()) return null
        StillSizeSelector.clamp(wantW, wantH, sizes.map { it.width to it.height })
            ?.let { (w, h) -> return android.util.Size(w, h) }
        return sizes.firstOrNull()
    }

    private fun advertisedJpegSizes(characteristics: CameraCharacteristics): List<android.util.Size> {
        val map = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        return map?.getOutputSizes(ImageFormat.JPEG)?.toList().orEmpty()
    }

    private fun bestFpsRange(cameraId: String, fps: Int): Range<Int>? = runCatching {
        val ranges = cameraManager.getCameraCharacteristics(cameraId).get(
            CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES,
        ) ?: return null
        ranges.firstOrNull { it.lower == fps && it.upper == fps }
            ?: ranges.filter { fps in it.lower..it.upper }.minByOrNull { it.upper - it.lower }
            ?: ranges.minByOrNull { kotlin.math.abs(it.lower - fps) }
    }.getOrNull()

    private companion object {
        const val TAG = "CameraCore"
        const val MAX_CAPTURE_RETRIES = 3
        const val RETRY_DELAY_MS = 400L
        const val CAPTURE_WATCHDOG_MS = 6000L
    }
}
