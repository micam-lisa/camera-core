package org.micam.lisa.core

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import kotlin.math.abs

/**
 * Lightweight post-capture processing (pure framework graphics, no natives).
 *
 * - [burnWatermark]: timestamp/device text burned into a JPEG (equivalent of
 *   stock MiCam's `libYuvWatermark` path).
 * - [portraitBlur]: background-blur composite (downscaled box blur + sharp
 *   centre ellipse). An approximation of stock `ALGO_UP_SINGLE_BOKEH`;
 *   deliberately documented as such in the UI/feature matrix.
 * - [stitchHorizontal]: naive overlap-blend panorama from sequential frames.
 */
object PostProcess {

    /** Film-dream glow: downscale-blur-upscale screen-blended over original. */
    fun applyGlowFilter(jpeg: File): Boolean = runCatching {
        val bmp = BitmapFactory.decodeFile(jpeg.absolutePath) ?: return false
        val w = bmp.width; val h = bmp.height
        val smallW = (w / 8).coerceAtLeast(16)
        val smallH = (h.toFloat() * smallW / w).toInt().coerceAtLeast(16)
        val small = Bitmap.createScaledBitmap(bmp, smallW, smallH, true)
        val blurredSmall = boxBlur(small, radius = 3)
        val blurred = Bitmap.createScaledBitmap(blurredSmall, w, h, true)
        small.recycle(); blurredSmall.recycle()
        val orig = IntArray(w * h); bmp.getPixels(orig, 0, w, 0, 0, w, h)
        val blurPx = IntArray(w * h); blurred.getPixels(blurPx, 0, w, 0, 0, w, h)
        blurred.recycle()
        val out = IntArray(w * h)
        for (i in orig.indices) {
            val o = orig[i]; val b = blurPx[i]
            val r = ColorFilters.screenBlend((o shr 16) and 0xFF, (b shr 16) and 0xFF)
            val g = ColorFilters.screenBlend((o shr 8) and 0xFF, (b shr 8) and 0xFF)
            val bl = ColorFilters.screenBlend(o and 0xFF, b and 0xFF)
            // 35% glow mix keeps original detail dominant.
            val mixR = (((o shr 16) and 0xFF) * 65 + r * 35) / 100
            val mixG = (((o shr 8) and 0xFF) * 65 + g * 35) / 100
            val mixB = ((o and 0xFF) * 65 + bl * 35) / 100
            out[i] = (0xFF shl 24) or (mixR shl 16) or (mixG shl 8) or mixB
        }
        bmp.setPixels(out, 0, w, 0, 0, w, h)
        val ok = bmp.compress(Bitmap.CompressFormat.JPEG, 92, FileOutputStream(jpeg))
        bmp.recycle()
        ok
    }.onFailure { Log.w(TAG, "glow filter failed: ${it.message}") }
        .also { r -> VerboseLog.d(TAG, "op=glow ok=${r.getOrNull() == true} file=${jpeg.name}") }
        .getOrDefault(false)


    // -- native-linked conversions (micam-native kernels with Kotlin fallback) --

    private fun bitmapToRgba(bmp: Bitmap): ByteArray {
        val px = IntArray(bmp.width * bmp.height)
        bmp.getPixels(px, 0, bmp.width, 0, 0, bmp.width, bmp.height)
        val out = ByteArray(px.size * 4)
        for (i in px.indices) {
            val o = i * 4
            out[o] = ((px[i] shr 16) and 0xFF).toByte()
            out[o + 1] = ((px[i] shr 8) and 0xFF).toByte()
            out[o + 2] = (px[i] and 0xFF).toByte()
            out[o + 3] = ((px[i] ushr 24) and 0xFF).toByte()
        }
        return out
    }

    private fun rgbaToBitmap(rgba: ByteArray, w: Int, h: Int): Bitmap {
        val px = IntArray(w * h)
        for (i in px.indices) {
            val o = i * 4
            px[i] = ((rgba[o + 3].toInt() and 0xFF) shl 24) or
                ((rgba[o].toInt() and 0xFF) shl 16) or
                ((rgba[o + 1].toInt() and 0xFF) shl 8) or
                (rgba[o + 2].toInt() and 0xFF)
        }
        return Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)
    }

    private fun colorKind(filter: ColorFilter): Int = when (filter) {
        ColorFilter.NONE, ColorFilter.GLOW -> 0
        ColorFilter.MONO -> 1
        ColorFilter.SEPIA -> 2
        ColorFilter.VIVID -> 3
        ColorFilter.COOL -> 4
        ColorFilter.WARM -> 5
    }

    /** Apply an app-layer [ColorFilter] to a JPEG in place (row 13). */
    fun applyColorFilter(jpeg: File, filter: ColorFilter): Boolean {
        if (filter == ColorFilter.NONE) return true
        if (filter == ColorFilter.GLOW) return applyGlowFilter(jpeg)
        if (org.micam.lisa.nativelib.NativeKernels.isNativeAvailable) {
            return runCatching {
                val bmp = BitmapFactory.decodeFile(jpeg.absolutePath) ?: return false
                val rgba = bitmapToRgba(bmp)
                org.micam.lisa.nativelib.NativeKernels.colorFix(rgba, bmp.width, bmp.height, colorKind(filter))
                val out = rgbaToBitmap(rgba, bmp.width, bmp.height)
                val ok = out.compress(Bitmap.CompressFormat.JPEG, 92, FileOutputStream(jpeg))
                bmp.recycle(); out.recycle()
                ok
            }.onFailure { Log.w(TAG, "native colorFix failed: ${it.message}") }
                .also { r -> VerboseLog.d(TAG, "op=colorFix-native ok=${r.getOrNull() == true} filter=$filter file=${jpeg.name}") }
                .getOrDefault(false)
        }
        return runCatching {
            val bmp = BitmapFactory.decodeFile(jpeg.absolutePath) ?: return false
            val pixels = IntArray(bmp.width * bmp.height)
            bmp.getPixels(pixels, 0, bmp.width, 0, 0, bmp.width, bmp.height)
            ColorFilters.applyToPixels(pixels, filter)
            bmp.setPixels(pixels, 0, bmp.width, 0, 0, bmp.width, bmp.height)
            val ok = bmp.compress(Bitmap.CompressFormat.JPEG, 92, FileOutputStream(jpeg))
            bmp.recycle()
            ok
        }.onFailure { Log.w(TAG, "color filter failed: ${it.message}") }
            .also { r -> VerboseLog.d(TAG, "op=colorFix-kotlin ok=${r.getOrNull() == true} filter=$filter file=${jpeg.name}") }
            .getOrDefault(false)
    }

    /** Document scan enhancement in place (grayscale/contrast/binary). */
    fun applyDocumentEnhance(jpeg: File, threshold: Int? = null): Boolean {
        if (org.micam.lisa.nativelib.NativeKernels.isNativeAvailable) {
            return runCatching {
                val bmp = BitmapFactory.decodeFile(jpeg.absolutePath) ?: return false
                val rgba = bitmapToRgba(bmp)
                org.micam.lisa.nativelib.NativeKernels.document(
                    rgba, bmp.width, bmp.height, threshold ?: -1,
                )
                val out = rgbaToBitmap(rgba, bmp.width, bmp.height)
                val ok = out.compress(Bitmap.CompressFormat.JPEG, 92, FileOutputStream(jpeg))
                bmp.recycle(); out.recycle()
                ok
            }.onFailure { Log.w(TAG, "native document failed: ${it.message}") }
                .also { r -> VerboseLog.d(TAG, "op=document-native ok=${r.getOrNull() == true} file=${jpeg.name}") }
                .getOrDefault(false)
        }
        return applyDocumentEnhanceKotlin(jpeg, threshold)
    }

    private fun applyDocumentEnhanceKotlin(jpeg: File, threshold: Int? = null): Boolean = runCatching {
        val bmp = BitmapFactory.decodeFile(jpeg.absolutePath) ?: return false
        val pixels = IntArray(bmp.width * bmp.height)
        bmp.getPixels(pixels, 0, bmp.width, 0, 0, bmp.width, bmp.height)
        val enhanced = DocumentEnhance.enhance(pixels, threshold)
        bmp.setPixels(enhanced, 0, bmp.width, 0, 0, bmp.width, bmp.height)
        val ok = bmp.compress(Bitmap.CompressFormat.JPEG, 92, FileOutputStream(jpeg))
        bmp.recycle()
        ok
    }.onFailure { Log.w(TAG, "document enhance failed: ${it.message}") }
        .also { r -> VerboseLog.d(TAG, "op=document-kotlin ok=${r.getOrNull() == true} file=${jpeg.name}") }
        .getOrDefault(false)

    fun burnWatermark(jpeg: File, lines: List<String>): Boolean = runCatching {
        val bmp = BitmapFactory.decodeFile(jpeg.absolutePath) ?: return false
        val canvas = Canvas(bmp)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            alpha = 220
            textSize = bmp.height / 28f
            setShadowLayer(6f, 2f, 2f, Color.BLACK)
        }
        val margin = bmp.width * 0.03f
        var y = bmp.height - margin
        for (line in lines.asReversed()) {
            canvas.drawText(line, margin, y, paint)
            y -= paint.textSize * 1.3f
        }
        bmp.compress(Bitmap.CompressFormat.JPEG, 92, FileOutputStream(jpeg))
        bmp.recycle()
        true
    }.onFailure { Log.w(TAG, "watermark failed: ${it.message}") }
        .also { r -> VerboseLog.d(TAG, "op=watermark ok=${r.getOrNull() == true} lines=${lines.size} file=${jpeg.name}") }
        .getOrDefault(false)

    fun portraitBlur(jpeg: File): Boolean = runCatching {
        val original = BitmapFactory.decodeFile(jpeg.absolutePath) ?: return false
        val smallWidth = (original.width / 8f).toInt().coerceAtLeast(16)
        val smallHeight = (original.height.toFloat() * smallWidth / original.width)
            .toInt().coerceAtLeast(16)
        val small = Bitmap.createScaledBitmap(original, smallWidth, smallHeight, true)
        val blurredSmall = if (org.micam.lisa.nativelib.NativeKernels.isNativeAvailable) {
            val rgba = bitmapToRgba(small)
            org.micam.lisa.nativelib.NativeKernels.boxBlur(rgba, small.width, small.height, radius = 3)
            rgbaToBitmap(rgba, small.width, small.height)
        } else {
            boxBlur(small, radius = 3)
        }
        val blurred = Bitmap.createScaledBitmap(blurredSmall, original.width, original.height, true)
        small.recycle(); blurredSmall.recycle()

        val out = Bitmap.createBitmap(original.width, original.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        canvas.drawBitmap(blurred, 0f, 0f, null)
        // Sharp subject region: centred ellipse (portrait framing assumption).
        val save = canvas.save()
        val cx = original.width / 2f
        val cy = original.height / 2f
        val rx = original.width * 0.30f
        val ry = original.height * 0.38f
        canvas.clipPath(android.graphics.Path().apply {
            addOval(RectF(cx - rx, cy - ry, cx + rx, cy + ry), android.graphics.Path.Direction.CW)
        })
        canvas.drawBitmap(original, 0f, 0f, null)
        canvas.restoreToCount(save)
        out.compress(Bitmap.CompressFormat.JPEG, 92, FileOutputStream(jpeg))
        original.recycle(); blurred.recycle(); out.recycle()
        true
    }.onFailure { Log.w(TAG, "portrait blur failed: ${it.message}") }
        .also { r -> VerboseLog.d(TAG, "op=portraitBlur ok=${r.getOrNull() == true} file=${jpeg.name}") }
        .getOrDefault(false)

    /** Separable box blur on a small bitmap. */
    private fun boxBlur(src: Bitmap, radius: Int): Bitmap {
        val w = src.width; val h = src.height
        val pixels = IntArray(w * h)
        src.getPixels(pixels, 0, w, 0, 0, w, h)
        fun channel(px: Int, shift: Int) = (px shr shift) and 0xFF
        val tmp = IntArray(w * h)
        for (y in 0 until h) {
            for (x in 0 until w) {
                var r = 0; var g = 0; var b = 0; var n = 0
                for (dx in -radius..radius) {
                    val sx = (x + dx).coerceIn(0, w - 1)
                    val px = pixels[y * w + sx]
                    r += channel(px, 16); g += channel(px, 8); b += channel(px, 0); n++
                }
                tmp[y * w + x] =
                    (0xFF shl 24) or ((r / n) shl 16) or ((g / n) shl 8) or (b / n)
            }
        }
        val dst = IntArray(w * h)
        for (y in 0 until h) {
            for (x in 0 until w) {
                var r = 0; var g = 0; var b = 0; var n = 0
                for (dy in -radius..radius) {
                    val sy = (y + dy).coerceIn(0, h - 1)
                    val px = tmp[sy * w + x]
                    r += channel(px, 16); g += channel(px, 8); b += channel(px, 0); n++
                }
                dst[y * w + x] =
                    (0xFF shl 24) or ((r / n) shl 16) or ((g / n) shl 8) or (b / n)
            }
        }
        return Bitmap.createBitmap(dst, w, h, Bitmap.Config.ARGB_8888)
    }

    /**
     * Naive horizontal panorama: frames resized to a common height, overlapped
     * by 25% with linear alpha blending. Experimental by design (stock uses a
     * CamX pano pipeline); exposures should be locked by the caller.
     */
    fun stitchHorizontal(frames: List<File>, outJpeg: File, targetHeight: Int = 1600): Boolean =
        runCatching {
            require(frames.size >= 2) { "need >= 2 frames" }
            val bitmaps = frames.mapNotNull { f ->
                val bmp = BitmapFactory.decodeFile(f.absolutePath) ?: return@mapNotNull null
                val w = (bmp.width.toFloat() * targetHeight / bmp.height).toInt()
                val scaled = Bitmap.createScaledBitmap(bmp, w, targetHeight, true)
                if (scaled !== bmp) bmp.recycle()
                scaled
            }
            require(bitmaps.size >= 2) { "fewer than 2 decodable frames" }
            val overlap = (bitmaps.first().width * 0.25f).toInt()
            val step = bitmaps.first().width - overlap
            val totalWidth = step * (bitmaps.size - 1) + bitmaps.first().width
            val pano = Bitmap.createBitmap(totalWidth, targetHeight, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(pano)
            bitmaps.forEachIndexed { index, bmp ->
                val left = index * step
                if (index == 0) {
                    canvas.drawBitmap(bmp, left.toFloat(), 0f, null)
                } else {
                    // Blend the overlap strip: draw incoming frame, then feather.
                    canvas.drawBitmap(bmp, left.toFloat(), 0f, null)
                    val fade = Paint().apply { alpha = 255 }
                    fade.alpha = 128
                    canvas.drawRect(
                        RectF(left.toFloat(), 0f, (left + overlap).toFloat(), targetHeight.toFloat()),
                        fade.apply { color = Color.TRANSPARENT; xfermode = null },
                    )
                    // Simple alpha feather pass over the seam columns.
                    for (x in 0 until overlap) {
                        val a = (abs(overlap - x).toFloat() / overlap * 255).toInt()
                        val prev = bitmaps[index - 1]
                        val px = prev.getPixel((prev.width - overlap + x).coerceIn(0, prev.width - 1), 0)
                        val nx = bmp.getPixel(x.coerceIn(0, bmp.width - 1), 0)
                        for (yy in 0 until targetHeight) {
                            val p1 = prev.getPixel((prev.width - overlap + x).coerceIn(0, prev.width - 1), yy)
                            val p2 = bmp.getPixel(x.coerceIn(0, bmp.width - 1), yy)
                            val blended = blend(p1, p2, a)
                            pano.setPixel(left + x, yy, blended)
                        }
                        if (px == nx) continue
                    }
                }
            }
            pano.compress(Bitmap.CompressFormat.JPEG, 90, FileOutputStream(outJpeg))
            bitmaps.forEach { it.recycle() }
            pano.recycle()
            true
        }.onFailure { Log.w(TAG, "stitch failed: ${it.message}") }
            .also { r -> VerboseLog.d(TAG, "op=stitch ok=${r.getOrNull() == true} frames=${frames.size} out=${outJpeg.name}") }
            .getOrDefault(false)

    private fun blend(a: Int, b: Int, alphaA: Int): Int {
        val t = alphaA / 255f
        val r = (((a shr 16) and 0xFF) * t + ((b shr 16) and 0xFF) * (1 - t)).toInt()
        val g = (((a shr 8) and 0xFF) * t + ((b shr 8) and 0xFF) * (1 - t)).toInt()
        val bl = ((a and 0xFF) * t + (b and 0xFF) * (1 - t)).toInt()
        return (0xFF shl 24) or (r shl 16) or (g shl 8) or bl
    }

    /**
     * Mean-stack frame files into [outJpeg] (MFNR-lite, static scene).
     * Streams one frame at a time with a per-channel Int accumulator at
     * <= [MAX_STACK_WIDTH] px wide — holding 8 full-res frames in memory
     * OOMs on lisa (observed 2026-12-15: merge failed, single frame fell back).
     */
    fun averageStackFiles(frames: List<File>, outJpeg: File): Boolean = runCatching {
        require(frames.isNotEmpty()) { "no frames" }
        var acc: IntArray? = null
        var width = 0; var height = 0; var count = 0
        var refGray: IntArray? = null
        var refGrayW = 0; var refGrayH = 0
        fun grayDownscale(px: IntArray, w: Int, h: Int): Pair<IntArray, Pair<Int, Int>> {
            val step = maxOf(1, w / 480)
            val gw = (w + step - 1) / step; val gh = (h + step - 1) / step
            val g = IntArray(gw * gh)
            for (y in 0 until gh) for (x in 0 until gw) {
                val p0 = px[minOf(y * step, h - 1) * w + minOf(x * step, w - 1)]
                g[y * gw + x] = (0.299 * ((p0 shr 16) and 0xFF) +
                    0.587 * ((p0 shr 8) and 0xFF) + 0.114 * (p0 and 0xFF)).toInt()
            }
            return g to (gw to gh)
        }
        for (f in frames) {
            val bmp = BitmapFactory.decodeFile(f.absolutePath) ?: continue
            val scale = MAX_STACK_WIDTH.toFloat() / bmp.width.coerceAtLeast(1)
            val scaled = if (scale < 1f) {
                Bitmap.createScaledBitmap(
                    bmp,
                    (bmp.width * scale).toInt().coerceAtLeast(1),
                    (bmp.height * scale).toInt().coerceAtLeast(1),
                    true,
                )
            } else {
                bmp
            }
            if (acc == null) {
                width = scaled.width; height = scaled.height
                acc = IntArray(width * height * 3)
            }
            if (scaled.width == width && scaled.height == height) {
                var px = IntArray(width * height)
                scaled.getPixels(px, 0, width, 0, 0, width, height)
                // Align handheld drift to the first frame (integer shift).
                val (gray, gSize) = grayDownscale(px, width, height)
                if (refGray == null) {
                    refGray = gray; refGrayW = gSize.first; refGrayH = gSize.second
                } else if (count > 0) {
                    val (sdx, sdy) = ShiftAlign.estimateShift(
                        refGray, refGrayW, refGrayH, gray, gSize.first, gSize.second,
                        maxShift = 12,
                    )
                    if (sdx != 0 || sdy != 0) {
                        val scaleX = width.toFloat() / refGrayW.coerceAtLeast(1)
                        val scaleY = height.toFloat() / refGrayH.coerceAtLeast(1)
                        px = ShiftAlign.shift(
                            px, width, height,
                            (sdx * scaleX).toInt(), (sdy * scaleY).toInt(),
                        )
                    }
                }
                for (i in px.indices) {
                    acc[i * 3] += (px[i] shr 16) and 0xFF
                    acc[i * 3 + 1] += (px[i] shr 8) and 0xFF
                    acc[i * 3 + 2] += px[i] and 0xFF
                }
                count++
            }
            if (scaled !== bmp) scaled.recycle()
            bmp.recycle()
        }
        val sums = acc ?: return false
        require(count >= 2) { "need >=2 decodable frames, got $count" }
        val outPx = IntArray(width * height)
        for (i in outPx.indices) {
            outPx[i] = (0xFF shl 24) or
                ((sums[i * 3] / count) shl 16) or
                ((sums[i * 3 + 1] / count) shl 8) or
                (sums[i * 3 + 2] / count)
        }
        val out = Bitmap.createBitmap(outPx, width, height, Bitmap.Config.ARGB_8888)
        val ok = out.compress(Bitmap.CompressFormat.JPEG, 92, FileOutputStream(outJpeg))
        out.recycle()
        ok
    }.onFailure { Log.w(TAG, "average stack failed: ${it.message}") }
        .also { r -> VerboseLog.d(TAG, "op=averageStack ok=${r.getOrNull() == true} frames=${frames.size} out=${outJpeg.name}") }
        .getOrDefault(false)

    private const val MAX_STACK_WIDTH = 1920

    /** Merge −2/0/+2 EV bracket files into [outJpeg] (app-layer HDR). */
    fun mergeHdrFiles(brackets: List<File>, outJpeg: File): Boolean = runCatching {
        require(brackets.size == 3) { "need exactly 3 brackets" }
        // Downscale to <=2560px wide before merging: 3 full-res (3472^2)
        // frame arrays (~144 MB) risk OOM on lisa (observed with 8-frame stack).
        val bitmaps = brackets.mapNotNull { f ->
            val bmp = BitmapFactory.decodeFile(f.absolutePath) ?: return@mapNotNull null
            val scale = 2560f / bmp.width.coerceAtLeast(1)
            if (scale < 1f) {
                val scaled = Bitmap.createScaledBitmap(
                    bmp,
                    (bmp.width * scale).toInt().coerceAtLeast(1),
                    (bmp.height * scale).toInt().coerceAtLeast(1),
                    true,
                )
                bmp.recycle()
                scaled
            } else {
                bmp
            }
        }
        require(bitmaps.size == 3) { "undecodable bracket frame" }
        val w = bitmaps.first().width; val h = bitmaps.first().height
        val arrays = bitmaps.map { bmp ->
            val px = IntArray(w * h)
            bmp.getPixels(px, 0, w, 0, 0, w, h)
            px
        }
        // Align brackets to the mid exposure (handheld drift compensation).
        val aligned = arrays.mapIndexed { idx, arr ->
            if (idx == 0) {
                arr
            } else {
                val ref = arrays[0]
                val (sdx, sdy) = ShiftAlign.estimateShift(
                    DocumentPerspective.toGrayscale(ref), w, h,
                    DocumentPerspective.toGrayscale(arr), w, h,
                    maxShift = 16,
                )
                if (sdx == 0 && sdy == 0) arr else ShiftAlign.shift(arr, w, h, sdx, sdy)
            }
        }
        val merged = HdrAndStack.mergeHdr(aligned)
        val out = Bitmap.createBitmap(merged, w, h, Bitmap.Config.ARGB_8888)
        val ok = out.compress(Bitmap.CompressFormat.JPEG, 92, FileOutputStream(outJpeg))
        bitmaps.forEach { it.recycle() }; out.recycle()
        ok
    }.onFailure { Log.w(TAG, "hdr merge failed: ${it.message}") }
        .also { r -> VerboseLog.d(TAG, "op=hdrMerge ok=${r.getOrNull() == true} brackets=${brackets.size} out=${outJpeg.name}") }
        .getOrDefault(false)

    /**
     * Full document scan: perspective-warp the detected quad (downscaled
     * detection, full-res warp sampling nearest) then enhance. Falls back
     * to plain enhancement when no quad is found.
     */
    fun warpDocument(jpeg: File, threshold: Int? = 128): Boolean = runCatching {
        val bmp = BitmapFactory.decodeFile(jpeg.absolutePath) ?: return false
        val w = bmp.width; val h = bmp.height
        val px = IntArray(w * h)
        bmp.getPixels(px, 0, w, 0, 0, w, h)
        val gray = DocumentPerspective.toGrayscale(px)
        val quad = DocumentPerspective.detectQuad(gray, w, h)
            ?: return applyDocumentEnhance(jpeg, threshold)
        val (warped, size) = DocumentPerspective.warp(gray, w, h, quad) ?: return false
        val enhanced = DocumentEnhance.enhance(
            IntArray(warped.size) { i ->
                val v = warped[i]
                (0xFF shl 24) or (v shl 16) or (v shl 8) or v
            },
            threshold,
        )
        val out = Bitmap.createBitmap(enhanced, size.first, size.second, Bitmap.Config.ARGB_8888)
        val ok = out.compress(Bitmap.CompressFormat.JPEG, 92, FileOutputStream(jpeg))
        bmp.recycle(); out.recycle()
        ok
    }.onFailure { Log.w(TAG, "document warp failed: ${it.message}") }
        .also { r -> VerboseLog.d(TAG, "op=documentWarp ok=${r.getOrNull() == true} file=${jpeg.name}") }
        .getOrDefault(false)

    /** Beauty skin-smoothing inside a fractional rect (0..1 coords). */
    fun applyBeautySmooth(jpeg: File, l: Float, t: Float, r: Float, b: Float): Boolean = runCatching {
        val bmp = BitmapFactory.decodeFile(jpeg.absolutePath) ?: return false
        val w = bmp.width; val h = bmp.height
        val pixels = IntArray(w * h)
        bmp.getPixels(pixels, 0, w, 0, 0, w, h)
        val smoothed = FaceEffects.smoothRegion(
            pixels, w, h,
            (l * w).toInt(), (t * h).toInt(), (r * w).toInt(), (b * h).toInt(),
        )
        bmp.setPixels(smoothed, 0, w, 0, 0, w, h)
        val ok = bmp.compress(Bitmap.CompressFormat.JPEG, 92, FileOutputStream(jpeg))
        bmp.recycle()
        ok
    }.onFailure { Log.w(TAG, "beauty smooth failed: ${it.message}") }
        .also { r -> VerboseLog.d(TAG, "op=beautySmooth ok=${r.getOrNull() == true} file=${jpeg.name}") }
        .getOrDefault(false)

    /** Two-shot clone composite (static camera; plate + subject JPEGs). */
    fun cloneCompositeFiles(plateJpeg: File, subjectJpeg: File, outJpeg: File): Boolean = runCatching {
        val plate = BitmapFactory.decodeFile(plateJpeg.absolutePath) ?: return false
        val subject = BitmapFactory.decodeFile(subjectJpeg.absolutePath) ?: run {
            plate.recycle(); return false
        }
        val w = minOf(plate.width, subject.width); val h = minOf(plate.height, subject.height)
        fun argb(bmp: android.graphics.Bitmap): IntArray {
            val px = IntArray(w * h)
            // centre-crop sample region implicitly by reading top-left w*h block
            val tmp = IntArray(bmp.width * bmp.height)
            bmp.getPixels(tmp, 0, bmp.width, 0, 0, bmp.width, bmp.height)
            for (y in 0 until h) for (x in 0 until w) px[y * w + x] = tmp[y * bmp.width + x]
            return px
        }
        val merged = CloneComposite.composite(argb(plate), argb(subject))
        val out = Bitmap.createBitmap(merged, w, h, Bitmap.Config.ARGB_8888)
        val ok = out.compress(Bitmap.CompressFormat.JPEG, 92, FileOutputStream(outJpeg))
        plate.recycle(); subject.recycle(); out.recycle()
        ok
    }.onFailure { Log.w(TAG, "clone composite failed: ${it.message}") }
        .also { r -> VerboseLog.d(TAG, "op=clone ok=${r.getOrNull() == true} out=${outJpeg.name}") }
        .getOrDefault(false)

    private const val TAG = "PostProcess"
}
