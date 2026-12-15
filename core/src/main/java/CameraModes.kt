package org.micam.lisa.core

/**
 * User-visible capture modes. Each maps to the closest public CameraX/Camera2
 * behaviour; vendor-session equivalents (stock MiCam) are documented in
 * `re-camera-app/docs/feature-matrix.md`.
 */
enum class CameraMode(val label: String) {
    PHOTO("Photo"),
    PORTRAIT("Portrait"),
    NIGHT("Night"),
    PRO("Pro"),
    VIDEO("Video"),
    SLOW_MOTION("Slow-Mo"),
    TIMELAPSE("Time-Lapse"),
    PANORAMA("Pano"),
    BARCODE("Scan"),
    CLONE("Clone"),
    SUPERMOON("Moon"),
    TIMEFREEZE("Freeze"),
}

/**
 * Configuration for one bound session. `null` fields mean "CameraX default".
 * EIS/manual values are passed through Camera2Interop by [CameraCore];
 * negotiation of [videoStabilizationMode] is the caller's job (`eis-engine`).
 */
data class CoreConfig(
    /** Camera2 camera id, or null for the default facing camera. */
    val cameraId: String? = null,
    val facingBack: Boolean = true,
    val mode: CameraMode = CameraMode.PHOTO,
    /** Requested still resolution (null = CameraX default / max sensible). */
    val jpegWidth: Int? = null,
    val jpegHeight: Int? = null,
    /** Requested video resolution/fps (null = auto quality). */
    val videoWidth: Int? = null,
    val videoHeight: Int? = null,
    val videoFps: Int? = null,
    /**
     * `CONTROL_VIDEO_STABILIZATION_MODE` value to program
     * (0=OFF, 1=ON, 2=PREVIEW_STABILIZATION), or -1 to leave untouched.
     */
    val videoStabilizationMode: Int = -1,
    /** Manual controls (null = auto). Only applied together via interop. */
    val manualExposureNs: Long? = null,
    val manualIso: Int? = null,
    val manualFocusDistance: Float? = null,
    val torchOn: Boolean = false,
    /** AE exposure compensation in steps (ignored when manual exposure set). */
    val exposureCompensation: Int = 0,
    /** Request HEIC stills when advertised (falls back to JPEG with a log). */
    val useHeic: Boolean = false,
    /**
     * Vendor session operation mode (e.g. CamX HSR session ids recovered
     * from GCam configs: 61448). 0 = legacy session (default). When set, the
     * session is created via SessionConfiguration + session parameters;
     * configure failure falls back to the legacy path automatically.
     */
    val sessionOperationMode: Int = 0,
)
