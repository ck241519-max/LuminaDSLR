package com.lumina.dslr.processing

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import androidx.exifinterface.media.ExifInterface
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.segmentation.Segmentation
import com.google.mlkit.vision.segmentation.selfie.SelfieSegmenterOptions
import com.lumina.dslr.model.BgColorMode
import com.lumina.dslr.model.BokehMode
import com.lumina.dslr.model.GradeState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.nio.ByteBuffer
import kotlin.coroutines.resume
import kotlin.math.*
import kotlin.random.Random

/**
 * High-resolution DSLR post-processing pipeline:
 * 1. Multi-frame burst stacking (Super Steady / Night noise reduction)
 * 2. On-device ML Kit Selfie Segmentation for accurate subject cutout bokeh
 * 3. Creamy optical bokeh blur with highlight boost (f/1.2 - f/16)
 * 4. Background Color Pop / Moody / Golden / Cool Teal / Studio BW grading
 * 5. Full DSLR film LUT color grading, split toning, vibrance, clarity, vignette & grain
 */
object DslrImageProcessor {

    private val segmenter by lazy {
        val options = SelfieSegmenterOptions.Builder()
            .setDetectorMode(SelfieSegmenterOptions.SINGLE_IMAGE_MODE)
            .enableRawSizeMask()
            .build()
        Segmentation.getClient(options)
    }

    /**
     * Decodes a JPEG byte array with proper EXIF rotation and optional horizontal mirror for front cam.
     */
    fun decodeOrientedBitmap(
        bytes: ByteArray,
        fallbackRotation: Int = 90,
        mirrorHorizontal: Boolean = false,
        maxDimension: Int = 2560
    ): Bitmap {
        val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, boundsOpts)
        val rawW = boundsOpts.outWidth
        val rawH = boundsOpts.outHeight
        var sample = 1
        while (max(rawW / sample, rawH / sample) > maxDimension) {
            sample *= 2
        }

        val decodeOpts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOpts)
            ?: throw IllegalStateException("Could not decode camera frame")

        val rotationDeg = try {
            val exif = ExifInterface(ByteArrayInputStream(bytes))
            when (exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
                ExifInterface.ORIENTATION_ROTATE_90 -> 90
                ExifInterface.ORIENTATION_ROTATE_180 -> 180
                ExifInterface.ORIENTATION_ROTATE_270 -> 270
                else -> if (decoded.width > decoded.height && (fallbackRotation == 90 || fallbackRotation == 270)) {
                    fallbackRotation
                } else 0
            }
        } catch (_: Exception) {
            if (decoded.width > decoded.height) fallbackRotation else 0
        }

        if (rotationDeg == 0 && !mirrorHorizontal) return decoded

        val matrix = Matrix().apply {
            if (rotationDeg != 0) postRotate(rotationDeg.toFloat())
            if (mirrorHorizontal) postScale(-1f, 1f)
        }
        val transformed = Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, matrix, true)
        if (transformed !== decoded) decoded.recycle()
        return transformed
    }

    /**
     * Averages multiple burst frames to reduce sensor noise & stabilize micro-detail.
     */
    suspend fun stackBurstFrames(
        frames: List<ByteArray>,
        sensorOrientation: Int,
        mirrorHorizontal: Boolean,
        maxDimension: Int = 2560
    ): Bitmap = withContext(Dispatchers.Default) {
        if (frames.size <= 1) {
            return@withContext decodeOrientedBitmap(frames.first(), sensorOrientation, mirrorHorizontal, maxDimension)
        }

        val base = decodeOrientedBitmap(frames[0], sensorOrientation, mirrorHorizontal, maxDimension)
        val w = base.width
        val h = base.height
        val count = w * h

        val accR = IntArray(count)
        val accG = IntArray(count)
        val accB = IntArray(count)
        val rowPixels = IntArray(count)

        base.getPixels(rowPixels, 0, w, 0, 0, w, h)
        for (i in 0 until count) {
            val c = rowPixels[i]
            accR[i] = (c shr 16) and 0xFF
            accG[i] = (c shr 8) and 0xFF
            accB[i] = c and 0xFF
        }

        var used = 1
        for (fIdx in 1 until frames.size) {
            val frameBmp = try {
                decodeOrientedBitmap(frames[fIdx], sensorOrientation, mirrorHorizontal, maxDimension)
            } catch (_: Exception) {
                continue
            }
            if (frameBmp.width != w || frameBmp.height != h) {
                frameBmp.recycle()
                continue
            }
            frameBmp.getPixels(rowPixels, 0, w, 0, 0, w, h)
            // Motion-safe weighted blend: if pixel differs heavily from base (subject moved),
            // keep base pixel to prevent ghosting!
            for (i in 0 until count) {
                val c = rowPixels[i]
                val r = (c shr 16) and 0xFF
                val g = (c shr 8) and 0xFF
                val b = c and 0xFF
                val br = accR[i] / used
                val bg = accG[i] / used
                val bb = accB[i] / used
                val diff = abs(r - br) + abs(g - bg) + abs(b - bb)
                if (diff < 85) {
                    accR[i] += r
                    accG[i] += g
                    accB[i] += b
                } else {
                    accR[i] += br
                    accG[i] += bg
                    accB[i] += bb
                }
            }
            used++
            frameBmp.recycle()
        }

        for (i in 0 until count) {
            val r = (accR[i] / used).coerceIn(0, 255)
            val g = (accG[i] / used).coerceIn(0, 255)
            val b = (accB[i] / used).coerceIn(0, 255)
            rowPixels[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }

        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        out.setPixels(rowPixels, 0, w, 0, 0, w, h)
        base.recycle()
        out
    }

    /**
     * Generates a cached ML Kit person confidence mask (0f = background, 1f = subject).
     * Returns null if no clear person is detected so caller can fall back smoothly to radial/tilt-shift.
     */
    suspend fun computeSubjectMask(bitmap: Bitmap): SubjectMaskData? = withContext(Dispatchers.Default) {
        try {
            // Downscale for super-fast segmentation inference
            val targetMax = 512
            val scale = min(1f, targetMax.toFloat() / max(bitmap.width, bitmap.height).toFloat())
            val smallBmp = if (scale < 0.99f) {
                Bitmap.createScaledBitmap(
                    bitmap,
                    (bitmap.width * scale).toInt().coerceAtLeast(32),
                    (bitmap.height * scale).toInt().coerceAtLeast(32),
                    true
                )
            } else bitmap

            val input = InputImage.fromBitmap(smallBmp, 0)
            val maskResult = suspendCancellableCoroutine<SubjectMaskData?> { cont ->
                segmenter.process(input)
                    .addOnSuccessListener { segMask ->
                        try {
                            val mw = segMask.width
                            val mh = segMask.height
                            val buf: ByteBuffer = segMask.buffer
                            buf.rewind()
                            val arr = FloatArray(mw * mh)
                            var fgPixels = 0
                            for (i in arr.indices) {
                                val conf = buf.float
                                arr[i] = conf
                                if (conf > 0.5f) fgPixels++
                            }
                            val coverage = fgPixels.toFloat() / arr.size.toFloat()
                            if (coverage in 0.04f..0.94f) {
                                cont.resume(SubjectMaskData(mw, mh, arr))
                            } else {
                                cont.resume(null)
                            }
                        } catch (_: Exception) {
                            cont.resume(null)
                        }
                    }
                    .addOnFailureListener {
                        cont.resume(null)
                    }
            }
            if (smallBmp !== bitmap) smallBmp.recycle()
            maskResult
        } catch (_: Exception) {
            null
        }
    }

    data class SubjectMaskData(
        val width: Int,
        val height: Int,
        val confidence: FloatArray
    ) {
        /** Bilinear sample with gentle edge feathering. */
        fun sample(nx: Float, ny: Float): Float {
            val fx = (nx * (width - 1)).coerceIn(0f, (width - 1).toFloat())
            val fy = (ny * (height - 1)).coerceIn(0f, (height - 1).toFloat())
            val x0 = fx.toInt()
            val y0 = fy.toInt()
            val x1 = min(x0 + 1, width - 1)
            val y1 = min(y0 + 1, height - 1)
            val tx = fx - x0
            val ty = fy - y0
            val c00 = confidence[y0 * width + x0]
            val c10 = confidence[y0 * width + x1]
            val c01 = confidence[y1 * width + x0]
            val c11 = confidence[y1 * width + x1]
            val top = c00 + (c10 - c00) * tx
            val bot = c01 + (c11 - c01) * tx
            val raw = top + (bot - top) * ty
            // Smoothstep for clean non-jagged hair/shoulder transitions
            return smoothstep(0.28f, 0.72f, raw)
        }
    }

    /**
     * Full end-to-end DSLR rendering pass (bokeh + BG color + clarity + film color grading).
     * Can accept a precomputed [cachedSubjectMask] for instantaneous slider previews in Studio Editor!
     */
    suspend fun processPhoto(
        source: Bitmap,
        grade: GradeState,
        cachedSubjectMask: SubjectMaskData? = null,
        computeMaskIfNeeded: Boolean = true
    ): Bitmap = withContext(Dispatchers.Default) {
        val w = source.width
        val h = source.height
        val count = w * h

        val pixels = IntArray(count)
        source.getPixels(pixels, 0, w, 0, 0, w, h)

        val bokehStrength = grade.bokehStrength()
        val hasBgColorEffect = grade.bgColorMode != BgColorMode.NATURAL ||
            abs(grade.bgSaturation - 1f) > 0.02f ||
            abs(grade.bgBrightness - 1f) > 0.02f
        val needBgMask = bokehStrength > 0.02f || hasBgColorEffect

        val aiMask = if (needBgMask && grade.bokehMode == BokehMode.AUTO_SUBJECT) {
            cachedSubjectMask ?: if (computeMaskIfNeeded) computeSubjectMask(source) else null
        } else null

        // Build blurred background pixels if bokeh > 0
        var blurredPixels: IntArray? = null
        if (bokehStrength > 0.02f) {
            val blurScale = 0.35f // silky smooth & fast DSLR-like optical bokeh
            val bw = (w * blurScale).toInt().coerceAtLeast(32)
            val bh = (h * blurScale).toInt().coerceAtLeast(32)
            val small = Bitmap.createScaledBitmap(source, bw, bh, true)
            val smallPx = IntArray(bw * bh)
            small.getPixels(smallPx, 0, bw, 0, 0, bw, bh)
            small.recycle()

            // Highlight lift before blur creates creamy circular DSLR bokeh balls
            val radius = (bokehStrength * 18f).roundToInt().coerceIn(2, 26)
            val lifted = applyBokehHighlightLift(smallPx)
            fastBoxBlur(lifted, bw, bh, radius)
            fastBoxBlur(lifted, bw, bh, (radius * 0.7f).roundToInt().coerceAtLeast(1))

            val blurBmp = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888)
            blurBmp.setPixels(lifted, 0, bw, 0, 0, bw, bh)
            val upscaledBlur = Bitmap.createScaledBitmap(blurBmp, w, h, true)
            blurBmp.recycle()
            blurredPixels = IntArray(count)
            upscaledBlur.getPixels(blurredPixels, 0, w, 0, 0, w, h)
            upscaledBlur.recycle()
        }

        // Compose Subject + Bokeh + Background Color Pop/Tint
        if (needBgMask) {
            val cx = grade.focusCenterX
            val cy = grade.focusCenterY
            val rad = grade.focusRadius
            val bgMode = grade.bgColorMode
            val bgSat = grade.bgSaturation
            val bgBri = grade.bgBrightness

            for (y in 0 until h) {
                val ny = y.toFloat() / h.toFloat()
                val rowOff = y * w
                for (x in 0 until w) {
                    val nx = x.toFloat() / w.toFloat()
                    val idx = rowOff + x

                    // fgMask = 1 (sharp subject), 0 (background)
                    val bgMask: Float = when {
                        aiMask != null -> 1f - aiMask.sample(nx, ny)
                        grade.bokehMode == BokehMode.TILT_SHIFT -> {
                            smoothstep(rad * 0.52f, rad * 1.38f, abs(ny - cy))
                        }
                        else -> {
                            val dx = nx - cx
                            val dy = (ny - cy) * 0.80f
                            smoothstep(rad * 0.76f, rad * 1.62f, sqrt(dx * dx + dy * dy))
                        }
                    }

                    if (bgMask <= 0.005f) continue

                    val orig = pixels[idx]
                    var r = ((orig shr 16) and 0xFF) / 255f
                    var g = ((orig shr 8) and 0xFF) / 255f
                    var b = (orig and 0xFF) / 255f

                    if (blurredPixels != null) {
                        val bp = blurredPixels[idx]
                        val br = ((bp shr 16) and 0xFF) / 255f
                        val bg = ((bp shr 8) and 0xFF) / 255f
                        val bb = (bp and 0xFF) / 255f
                        r += (br - r) * bgMask
                        g += (bg - g) * bgMask
                        b += (bb - b) * bgMask
                    }

                    if (hasBgColorEffect) {
                        var bgR = r
                        var bgG = g
                        var bgB = b
                        val yLum = 0.299f * bgR + 0.587f * bgG + 0.114f * bgB
                        when (bgMode) {
                            BgColorMode.NATURAL -> Unit
                            BgColorMode.COLOR_POP -> {
                                bgR = yLum * 0.92f
                                bgG = yLum * 0.92f
                                bgB = yLum * 0.92f
                            }
                            BgColorMode.MOODY_DARK -> {
                                bgR = (yLum + (bgR - yLum) * 0.45f) * 0.56f
                                bgG = (yLum + (bgG - yLum) * 0.45f) * 0.58f
                                bgB = (yLum + (bgB - yLum) * 0.45f) * 0.62f + 0.03f
                            }
                            BgColorMode.GOLDEN -> {
                                bgR = bgR * 1.12f * 0.92f
                                bgG = bgG * 0.98f * 0.92f
                                bgB = bgB * 0.75f * 0.92f
                            }
                            BgColorMode.COOL_TEAL -> {
                                bgR = bgR * 0.75f * 0.88f
                                bgG = bgG * 1.04f * 0.88f
                                bgB = bgB * 1.15f * 0.88f
                            }
                            BgColorMode.STUDIO_BLUR -> {
                                val bw = ((yLum - 0.5f) * 1.38f + 0.42f).coerceIn(0f, 1f)
                                bgR = bw; bgG = bw; bgB = bw
                            }
                        }
                        val postY = 0.299f * bgR + 0.587f * bgG + 0.114f * bgB
                        bgR = (postY + (bgR - postY) * bgSat) * bgBri
                        bgG = (postY + (bgG - postY) * bgSat) * bgBri
                        bgB = (postY + (bgB - postY) * bgSat) * bgBri

                        val origR = ((orig shr 16) and 0xFF) / 255f
                        val origG = ((orig shr 8) and 0xFF) / 255f
                        val origB = (orig and 0xFF) / 255f
                        // Keep subject original when bokeh is off, otherwise keep composed bokeh color
                        val subjR = if (blurredPixels != null) r else origR
                        val subjG = if (blurredPixels != null) g else origG
                        val subjB = if (blurredPixels != null) b else origB
                        r = subjR + (bgR.coerceIn(0f, 1f) - subjR) * bgMask
                        g = subjG + (bgG.coerceIn(0f, 1f) - subjG) * bgMask
                        b = subjB + (bgB.coerceIn(0f, 1f) - subjB) * bgMask
                    }

                    val ri = (r.coerceIn(0f, 1f) * 255f).toInt()
                    val gi = (g.coerceIn(0f, 1f) * 255f).toInt()
                    val bi = (b.coerceIn(0f, 1f) * 255f).toInt()
                    pixels[idx] = (0xFF shl 24) or (ri shl 16) or (gi shl 8) or bi
                }
            }
        }

        // Clarity / micro-contrast unsharp mask (applied crisply before final color grading)
        if (grade.clarity > 0.03f) {
            applyClarity(pixels, w, h, grade.clarity * 0.65f)
        }

        // Color Grading Pass (LUT + Manual Tone + Split Toning + Vibrance + Vignette + Grain)
        val expMul = 2.0.pow((grade.effectiveExposure() * 1.15).toDouble()).toFloat()
        val contrastK = 1f + grade.effectiveContrast() * 0.65f
        val highlights = grade.effectiveHighlights() * 0.24f
        val shadows = grade.effectiveShadows() * 0.24f
        val satMul = 1f + grade.effectiveSaturation() * 0.9f
        val vib = grade.effectiveVibrance() * 2.1f
        val temp = grade.effectiveTemp() * 0.12f
        val tint = grade.effectiveTint()
        val fade = grade.effectiveFade()
        val vignette = grade.effectiveVignette() * 0.72f
        val grain = grade.effectiveGrain() * 0.11f
        val grayMix = grade.effectiveGrayscale()
        val lut = grade.lut
        val inten = grade.lutIntensity
        val stR = lut.shadowTintR * inten * 1.15f
        val stG = lut.shadowTintG * inten * 1.15f
        val stB = lut.shadowTintB * inten * 1.15f
        val htR = lut.highlightTintR * inten * 1.15f
        val htG = lut.highlightTintG * inten * 1.15f
        val htB = lut.highlightTintB * inten * 1.15f
        val rng = Random(42)

        for (y in 0 until h) {
            val ny = y.toFloat() / h.toFloat() - 0.5f
            val rowOff = y * w
            for (x in 0 until w) {
                val nx = x.toFloat() / w.toFloat() - 0.5f
                val idx = rowOff + x
                val px = pixels[idx]

                var r = (((px shr 16) and 0xFF) / 255f) * expMul + temp + tint * 0.04f
                var g = (((px shr 8) and 0xFF) / 255f) * expMul - tint * 0.08f
                var b = ((px and 0xFF) / 255f) * expMul - temp + tint * 0.04f

                val lum = (0.299f * r.coerceIn(0f, 1f) + 0.587f * g.coerceIn(0f, 1f) + 0.114f * b.coerceIn(0f, 1f))
                val sMask = 1f - smoothstep(0f, 0.55f, lum)
                val hMask = smoothstep(0.45f, 1f, lum)

                r += shadows * sMask * (0.35f + r) + highlights * hMask
                g += shadows * sMask * (0.35f + g) + highlights * hMask
                b += shadows * sMask * (0.35f + b) + highlights * hMask

                r = (r - 0.5f) * contrastK + 0.5f
                g = (g - 0.5f) * contrastK + 0.5f
                b = (b - 0.5f) * contrastK + 0.5f

                // Split toning
                r += stR * sMask + htR * hMask
                g += stG * sMask + htG * hMask
                b += stB * sMask + htB * hMask

                // Vibrance
                if (abs(vib) > 0.01f) {
                    val avg = (r + g + b) / 3f
                    val mx = max(r, max(g, b))
                    val amt = (mx - avg) * (-vib)
                    r += (mx - r) * amt
                    g += (mx - g) * amt
                    b += (mx - b) * amt
                }

                // Saturation
                val y2 = 0.299f * r.coerceIn(0f, 1f) + 0.587f * g.coerceIn(0f, 1f) + 0.114f * b.coerceIn(0f, 1f)
                r = y2 + (r - y2) * satMul
                g = y2 + (g - y2) * satMul
                b = y2 + (b - y2) * satMul

                // Leica B&W
                if (grayMix > 0.01f) {
                    val bw = ((y2 - 0.5f) * 1.12f + 0.5f).coerceIn(0f, 1f)
                    r += (bw - r) * grayMix
                    g += (bw - g) * grayMix
                    b += (bw - b) * grayMix
                }

                // Matte fade
                if (fade > 0.001f) {
                    val inv = 1f - fade
                    val lift = fade * 0.85f
                    r = r * inv + lift
                    g = g * inv + lift
                    b = b * inv + lift
                }

                // Optical Vignette
                if (vignette > 0.001f) {
                    val dist = sqrt(nx * nx + ny * ny)
                    val v = smoothstep(0.35f, 0.88f, dist) * vignette
                    val mul = 1f - v
                    r *= mul; g *= mul; b *= mul
                }

                // Film grain
                if (grain > 0.001f) {
                    val n = (rng.nextFloat() - 0.5f) * grain
                    r += n; g += n; b += n
                }

                val ri = (r.coerceIn(0f, 1f) * 255f).toInt()
                val gi = (g.coerceIn(0f, 1f) * 255f).toInt()
                val bi = (b.coerceIn(0f, 1f) * 255f).toInt()
                pixels[idx] = (0xFF shl 24) or (ri shl 16) or (gi shl 8) or bi
            }
        }

        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        out.setPixels(pixels, 0, w, 0, 0, w, h)
        out
    }

    private fun applyBokehHighlightLift(px: IntArray): IntArray {
        val out = IntArray(px.size)
        for (i in px.indices) {
            val c = px[i]
            var r = (c shr 16) and 0xFF
            var g = (c shr 8) and 0xFF
            var b = c and 0xFF
            val lum = (r * 77 + g * 150 + b * 29) shr 8
            if (lum > 195) {
                val boost = 1f + ((lum - 195) / 60f) * 0.45f
                r = (r * boost).toInt().coerceAtMost(255)
                g = (g * boost).toInt().coerceAtMost(255)
                b = (b * boost).toInt().coerceAtMost(255)
            }
            out[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
        return out
    }

    /** Fast separable box blur in-place. Two passes closely approximate a Gaussian/optical bokeh disc. */
    private fun fastBoxBlur(pixels: IntArray, w: Int, h: Int, radius: Int) {
        if (radius < 1) return
        val temp = IntArray(pixels.size)
        val div = radius * 2 + 1

        // Horizontal pass
        for (y in 0 until h) {
            val row = y * w
            var rSum = 0
            var gSum = 0
            var bSum = 0
            for (k in -radius..radius) {
                val px = pixels[row + k.coerceIn(0, w - 1)]
                rSum += (px shr 16) and 0xFF
                gSum += (px shr 8) and 0xFF
                bSum += px and 0xFF
            }
            for (x in 0 until w) {
                temp[row + x] = (0xFF shl 24) or ((rSum / div) shl 16) or ((gSum / div) shl 8) or (bSum / div)
                val outX = (x - radius).coerceIn(0, w - 1)
                val inX = (x + radius + 1).coerceIn(0, w - 1)
                val pOut = pixels[row + outX]
                val pIn = pixels[row + inX]
                rSum += ((pIn shr 16) and 0xFF) - ((pOut shr 16) and 0xFF)
                gSum += ((pIn shr 8) and 0xFF) - ((pOut shr 8) and 0xFF)
                bSum += (pIn and 0xFF) - (pOut and 0xFF)
            }
        }

        // Vertical pass
        for (x in 0 until w) {
            var rSum = 0
            var gSum = 0
            var bSum = 0
            for (k in -radius..radius) {
                val px = temp[k.coerceIn(0, h - 1) * w + x]
                rSum += (px shr 16) and 0xFF
                gSum += (px shr 8) and 0xFF
                bSum += px and 0xFF
            }
            for (y in 0 until h) {
                pixels[y * w + x] = (0xFF shl 24) or ((rSum / div) shl 16) or ((gSum / div) shl 8) or (bSum / div)
                val outY = (y - radius).coerceIn(0, h - 1)
                val inY = (y + radius + 1).coerceIn(0, h - 1)
                val pOut = temp[outY * w + x]
                val pIn = temp[inY * w + x]
                rSum += ((pIn shr 16) and 0xFF) - ((pOut shr 16) and 0xFF)
                gSum += ((pIn shr 8) and 0xFF) - ((pOut shr 8) and 0xFF)
                bSum += (pIn and 0xFF) - (pOut and 0xFF)
            }
        }
    }

    private fun applyClarity(pixels: IntArray, w: Int, h: Int, amount: Float) {
        val copy = pixels.copyOf()
        for (y in 1 until h - 1) {
            val row = y * w
            for (x in 1 until w - 1) {
                val idx = row + x
                val c = copy[idx]
                val n = copy[idx - w]
                val s = copy[idx + w]
                val e = copy[idx + 1]
                val ww = copy[idx - 1]
                val avgR = (((n shr 16) and 0xFF) + ((s shr 16) and 0xFF) + ((e shr 16) and 0xFF) + ((ww shr 16) and 0xFF)) shr 2
                val avgG = (((n shr 8) and 0xFF) + ((s shr 8) and 0xFF) + ((e shr 8) and 0xFF) + ((ww shr 8) and 0xFF)) shr 2
                val avgB = ((n and 0xFF) + (s and 0xFF) + (e and 0xFF) + (ww and 0xFF)) shr 2
                val cr = (c shr 16) and 0xFF
                val cg = (c shr 8) and 0xFF
                val cb = c and 0xFF
                val nr = (cr + ((cr - avgR) * amount).toInt()).coerceIn(0, 255)
                val ng = (cg + ((cg - avgG) * amount).toInt()).coerceIn(0, 255)
                val nb = (cb + ((cb - avgB) * amount).toInt()).coerceIn(0, 255)
                pixels[idx] = (0xFF shl 24) or (nr shl 16) or (ng shl 8) or nb
            }
        }
    }

    private fun smoothstep(edge0: Float, edge1: Float, x: Float): Float {
        val t = ((x - edge0) / (edge1 - edge0).coerceAtLeast(0.0001f)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }
}
