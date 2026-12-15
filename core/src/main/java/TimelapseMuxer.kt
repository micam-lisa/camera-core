package org.micam.lisa.core

import android.graphics.BitmapFactory
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.MediaMuxer
import android.util.Log
import java.io.File
import java.nio.ByteBuffer

/**
 * Timelapse frames → MP4 (app-layer; the HAL has no timelapse session).
 * Re-encodes JPEG frames to H.264 via MediaCodec (byte-buffer input,
 * NV12/I420 conversion in pure Kotlin) and muxes at [fps]. Frames stay
 * saved individually as well; any failure falls back to frames-only.
 * Bounded: output ≤1920×1080, frames processed one at a time.
 */
object TimelapseMuxer {

    private const val TAG = "TimelapseMuxer"
    private const val MAX_W = 1920
    private const val MAX_H = 1080

    fun muxFrames(frames: List<File>, outMp4: File, fps: Int = 30): Boolean {
        VerboseLog.d(TAG, "mux start frames=${frames.size} fps=$fps out=${outMp4.absolutePath}")
        if (frames.size < 2) return false
        val first = BitmapFactory.decodeFile(frames.first().absolutePath) ?: return false
        val scale = minOf(
            MAX_W.toFloat() / first.width.coerceAtLeast(1),
            MAX_H.toFloat() / first.height.coerceAtLeast(1),
            1f,
        )
        val width = ((first.width * scale).toInt() and -2).coerceAtLeast(2)
        val height = ((first.height * scale).toInt() and -2).coerceAtLeast(2)
        first.recycle()

        var encoder: MediaCodec? = null
        var muxer: MediaMuxer? = null
        return runCatching {
            val mime = "video/avc"
            encoder = MediaCodecList(MediaCodecList.REGULAR_CODECS)
                .findEncoderForFormat(MediaFormat.createVideoFormat(mime, width, height).apply {
                    setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar)
                    setInteger(MediaFormat.KEY_BIT_RATE, 6_000_000)
                    setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                })?.let { MediaCodec.createByCodecName(it) }
                ?: MediaCodec.createEncoderByType(mime)
            val enc = encoder!!
            val format = MediaFormat.createVideoFormat(mime, width, height).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar)
                setInteger(MediaFormat.KEY_BIT_RATE, 6_000_000)
                setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            }
            enc.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            enc.start()

            outMp4.parentFile?.mkdirs()
            muxer = MediaMuxer(outMp4.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val mux = muxer!!
            var trackIndex = -1
            var muxerStarted = false
            val info = MediaCodec.BufferInfo()

            fun drain(endOfStream: Boolean): Boolean {
                while (true) {
                    val outIdx = enc.dequeueOutputBuffer(info, if (endOfStream) 10_000 else 0)
                    when (outIdx) {
                        MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            if (!muxerStarted) {
                                trackIndex = mux.addTrack(enc.outputFormat)
                                mux.start()
                                muxerStarted = true
                            }
                        }
                        MediaCodec.INFO_TRY_AGAIN_LATER -> {
                            if (!endOfStream) return true
                        }
                        else -> {
                            if (outIdx < 0) {
                                if (endOfStream) return muxerStarted
                                return true
                            }
                            val outBuf = enc.getOutputBuffer(outIdx)!!
                            if (info.size > 0 && muxerStarted) {
                                outBuf.position(info.offset)
                                outBuf.limit(info.offset + info.size)
                                mux.writeSampleData(trackIndex, outBuf, info)
                            }
                            enc.releaseOutputBuffer(outIdx, false)
                            if (endOfStream && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
                                // config packet: keep draining until EOS below
                            }
                            if (endOfStream && info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                                return muxerStarted
                            }
                        }
                    }
                }
            }

            val frameDurationUs = 1_000_000L / fps.coerceAtLeast(1)
            var index = 0
            for (file in frames) {
                val bmp = BitmapFactory.decodeFile(file.absolutePath) ?: continue
                val scaled = if (bmp.width == width && bmp.height == height) bmp else
                    android.graphics.Bitmap.createScaledBitmap(bmp, width, height, true)
                if (scaled !== bmp) bmp.recycle()
                val pixels = IntArray(width * height)
                scaled.getPixels(pixels, 0, width, 0, 0, width, height)
                scaled.recycle()
                val nv12 = argbToNv12(pixels, width, height)
                // Queue input (drain opportunistically while waiting for a free slot).
                var queued = false
                var guard = 0
                while (!queued && guard++ < 100) {
                    val inIdx = enc.dequeueInputBuffer(10_000)
                    if (inIdx >= 0) {
                        val inBuf = enc.getInputBuffer(inIdx)!!
                        inBuf.clear()
                        inBuf.put(nv12)
                        enc.queueInputBuffer(inIdx, 0, nv12.size, index * frameDurationUs, 0)
                        queued = true
                    } else {
                        drain(false)
                    }
                }
                if (!queued) throw IllegalStateException("encoder input starved at frame $index")
                drain(false)
                index++
            }
            // EOS
            var eosQueued = false
            var guard2 = 0
            while (!eosQueued && guard2++ < 100) {
                val inIdx = enc.dequeueInputBuffer(10_000)
                if (inIdx >= 0) {
                    enc.queueInputBuffer(inIdx, 0, 0, index * frameDurationUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                    eosQueued = true
                } else {
                    drain(false)
                }
            }
            val muxed = drain(true)
            enc.stop()
            if (muxerStarted) mux.stop()
            muxed && outMp4.exists() && outMp4.length() > 0
        }.onFailure {
            Log.e(TAG, "timelapse mux failed", it)
        }.also { r ->
            VerboseLog.d(TAG, "mux done ok=${r.getOrNull() == true} frames=${frames.size} outBytes=${outMp4.length()}")
        }.also {
            runCatching { encoder?.release() }
            runCatching { muxer?.release() }
        }.getOrDefault(false)
    }

    /** ARGB → NV12 (Y plane + interleaved UV), BT.601 limited range. */
    fun argbToNv12(argb: IntArray, width: Int, height: Int): ByteArray {
        val out = ByteArray(width * height * 3 / 2)
        for (y in 0 until height) {
            for (x in 0 until width) {
                val px = argb[y * width + x]
                val r = (px shr 16) and 0xFF
                val g = (px shr 8) and 0xFF
                val b = px and 0xFF
                val yy = ((66 * r + 129 * g + 25 * b + 128) shr 8) + 16
                out[y * width + x] = yy.coerceIn(0, 255).toByte()
            }
        }
        val uvOffset = width * height
        var uvIndex = uvOffset
        for (y in 0 until height step 2) {
            for (x in 0 until width step 2) {
                val px = argb[y * width + x]
                val r = (px shr 16) and 0xFF
                val g = (px shr 8) and 0xFF
                val b = px and 0xFF
                val u = ((-38 * r - 74 * g + 112 * b + 128) shr 8) + 128
                val v = ((112 * r - 94 * g - 18 * b + 128) shr 8) + 128
                out[uvIndex++] = u.coerceIn(0, 255).toByte()
                out[uvIndex++] = v.coerceIn(0, 255).toByte()
            }
        }
        return out
    }
}
