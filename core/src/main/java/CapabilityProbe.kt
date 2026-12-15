package org.micam.lisa.core

import android.content.Context
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.params.StreamConfigurationMap
import android.util.Log
import android.util.Size

/**
 * Runtime capability snapshot for one camera. Built from
 * [CameraCharacteristics] on-device; every field is *"advertised by this
 * HAL right now"*, never assumed. This is the single source of truth the UI
 * and `eis-engine` negotiate against (mirroring how stock MiCam gates EIS
 * on `com.xiaomi.capabilities.videoStabilization.*` vendor caps).
 */
data class CamCapabilities(
    val cameraId: String,
    val facingBack: Boolean,
    val focalLengthsMm: FloatArray,
    val minFocusDistance: Float,
    val videoStabilizationModes: IntArray,
    val opticalStabilizationModes: IntArray,
    val jpegSizes: List<Size>,
    val videoSizes: List<Size>,
    val highSpeedVideoSizes: List<Size>,
    val manualSensorControl: Boolean,
    val exposureTimeRangeNs: LongRange?,
    val isoRange: IntRange?,
    val rawCaptureSupported: Boolean,
) {
    val maxJpegSize: Size? get() = jpegSizes.maxByOrNull { it.width.toLong() * it.height }
    val maxVideoSize: Size? get() =
        videoSizes.maxByOrNull { it.width.toLong() * it.height }
    val supportsHighSpeedVideo: Boolean get() = highSpeedVideoSizes.isNotEmpty()

    override fun toString(): String =
        "Cam(id=$cameraId, back=$facingBack, focal=${focalLengthsMm.toList()}, " +
            "minFocus=$minFocusDistance, stabModes=${videoStabilizationModes.toList()}, " +
            "oisModes=${opticalStabilizationModes.toList()}, " +
            "maxJpeg=${maxJpegSize}, maxVideo=$maxVideoSize, hsr=${highSpeedVideoSizes.size}, " +
            "manual=$manualSensorControl, exposureNs=$exposureTimeRangeNs, iso=$isoRange, raw=$rawCaptureSupported)"

    // Arrays in a data class: keep equals/hashCode based on the id + sizes only.
    override fun equals(other: Any?): Boolean =
        other is CamCapabilities && cameraId == other.cameraId &&
            jpegSizes == other.jpegSizes && videoSizes == other.videoSizes

    override fun hashCode(): Int = cameraId.hashCode()
}

/** Probes all cameras via [CameraManager]. Cheap; call when binding a session. */
object CapabilityProbe {

    // Camera characteristics are static per device boot; probing all 8
    // cameras (getOutputSizes IPC) is a measurable cold-start cost.
    private val cache = LinkedHashMap<String, CamCapabilities>()

    fun probeAll(context: Context): List<CamCapabilities> {
        if (cache.isNotEmpty()) return cache.values.toList()
        val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val probed = manager.cameraIdList.mapNotNull { id ->
            runCatching { probeOne(manager, id) }
                .onFailure { Log.w(TAG, "probe failed for $id: ${it.message}") }
                .getOrNull()
        }
        probed.forEach { cache[it.cameraId] = it }
        probed.forEach { VerboseLog.i(TAG, it.toString()) }
        return probed
    }

    private fun probeOne(manager: CameraManager, id: String): CamCapabilities {
        val ch = manager.getCameraCharacteristics(id)
        val map: StreamConfigurationMap? =
            ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val jpegSizes = map?.getOutputSizes(ImageFormat.JPEG)?.toList().orEmpty()
        val videoSizes = map?.getOutputSizes(android.media.MediaRecorder::class.java)
            ?.toList().orEmpty()
        val hsrSizes = runCatching {
            map?.highSpeedVideoSizes?.toList().orEmpty()
        }.getOrDefault(emptyList())
        val sensitivity = ch.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
        val exposure = ch.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
        val caps = ch.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
            ?.toSet().orEmpty()
        @Suppress("DEPRECATION")
        val minFrameDuration = map?.getOutputMinFrameDuration(
            SurfaceTexture::class.java, jpegSizes.firstOrNull() ?: Size(640, 480),
        )
        val concurrent = runCatching {
            ch.get(CameraCharacteristics.Key(
                "android.request.availableConcurrentStreamCombinations",
                IntArray::class.java,
            ))?.size
        }.getOrNull() ?: 0
        VerboseLog.i(TAG, "cam=$id concurrentCombos=$concurrent (dual-video feasibility probe)")
        return CamCapabilities(
            cameraId = id,
            facingBack = ch.get(CameraCharacteristics.LENS_FACING) ==
                CameraCharacteristics.LENS_FACING_BACK,
            focalLengthsMm = ch.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
                ?: floatArrayOf(),
            minFocusDistance = ch.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE)
                ?: 0f,
            videoStabilizationModes = ch.get(
                CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES,
            ) ?: intArrayOf(),
            opticalStabilizationModes = ch.get(
                CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION,
            ) ?: intArrayOf(),
            jpegSizes = jpegSizes,
            videoSizes = videoSizes,
            highSpeedVideoSizes = hsrSizes,
            manualSensorControl = sensitivity != null && exposure != null,
            exposureTimeRangeNs = exposure?.let { it.lower.toLong()..it.upper.toLong() },
            isoRange = sensitivity?.let { it.lower..it.upper },
            rawCaptureSupported =
                caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW),
        ).also { VerboseLog.i(TAG, "minFrameDurationNs=$minFrameDuration") }
    }

    private const val TAG = "CaptureProbe"
}
