package com.lumina.dslr.gl

import android.graphics.SurfaceTexture
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.opengl.Matrix
import com.lumina.dslr.model.BgColorMode
import com.lumina.dslr.model.BokehMode
import com.lumina.dslr.model.FocusPeakingColor
import com.lumina.dslr.model.GradeState
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.min

/**
 * Real-time 60fps OpenGL ES 2.0 camera viewfinder renderer.
 * Runs all DSLR color grading, LUT split toning, film fade, vignette, grain,
 * focus peaking (Sobel edge detection), optical bokeh preview, and background
 * color pop directly on the GPU.
 */
class DslrGlRenderer(
    private val glSurfaceView: GLSurfaceView,
    private val onSurfaceTextureReady: (SurfaceTexture) -> Unit,
    private val onHistogramSample: (IntArray, IntArray, IntArray, IntArray) -> Unit
) : GLSurfaceView.Renderer, SurfaceTexture.OnFrameAvailableListener {

    private var program = 0
    private var textureId = 0
    private var surfaceTexture: SurfaceTexture? = null

    @Volatile
    private var frameAvailable = false

    private val vertexBuffer: FloatBuffer
    private val texBuffer: FloatBuffer
    private val stMatrix = FloatArray(16)
    private val mvpMatrix = FloatArray(16)

    // Uniform handles
    private var uStMatrixLoc = 0
    private var uMvpMatrixLoc = 0
    private var uTexelSizeLoc = 0
    private var uExposureLoc = 0
    private var uContrastLoc = 0
    private var uHighlightsLoc = 0
    private var uShadowsLoc = 0
    private var uSaturationLoc = 0
    private var uVibranceLoc = 0
    private var uTempLoc = 0
    private var uTintLoc = 0
    private var uFadeLoc = 0
    private var uShadowTintLoc = 0
    private var uHighlightTintLoc = 0
    private var uVignetteLoc = 0
    private var uGrainLoc = 0
    private var uClarityLoc = 0
    private var uGrayscaleLoc = 0
    private var uTimeLoc = 0

    private var uBokehStrengthLoc = 0
    private var uBokehModeLoc = 0
    private var uFocusCenterLoc = 0
    private var uFocusRadiusLoc = 0
    private var uBgColorModeLoc = 0
    private var uBgSaturationLoc = 0
    private var uBgBrightnessLoc = 0

    private var uPeakingEnabledLoc = 0
    private var uPeakingColorLoc = 0
    private var uShowOriginalLoc = 0

    private var viewWidth = 1080
    private var viewHeight = 1440
    private var previewWidth = 1440
    private var previewHeight = 1080
    private var isFrontCamera = false

    @Volatile
    var gradeState: GradeState = GradeState()

    @Volatile
    var peakingColor: FocusPeakingColor = FocusPeakingColor.OFF

    @Volatile
    var showOriginal: Boolean = false

    @Volatile
    var histogramEnabled: Boolean = false

    private var lastHistogramMs = 0L
    private val histSampleSize = 32
    private val pixelBuf = ByteBuffer.allocateDirect(histSampleSize * histSampleSize * 4)
        .order(ByteOrder.nativeOrder())

    private val quadCoords = floatArrayOf(
        -1f, -1f,
         1f, -1f,
        -1f,  1f,
         1f,  1f
    )
    private val texCoords = floatArrayOf(
        0f, 0f,
        1f, 0f,
        0f, 1f,
        1f, 1f
    )

    init {
        vertexBuffer = ByteBuffer.allocateDirect(quadCoords.size * 4)
            .order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
                put(quadCoords)
                position(0)
            }
        texBuffer = ByteBuffer.allocateDirect(texCoords.size * 4)
            .order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
                put(texCoords)
                position(0)
            }
        Matrix.setIdentityM(stMatrix, 0)
        Matrix.setIdentityM(mvpMatrix, 0)
    }

    fun setCameraGeometry(previewW: Int, previewH: Int, front: Boolean) {
        previewWidth = previewW
        previewHeight = previewH
        isFrontCamera = front
        updateAspectMatrix()
    }

    private fun updateAspectMatrix() {
        Matrix.setIdentityM(mvpMatrix, 0)
        if (viewWidth <= 0 || viewHeight <= 0 || previewWidth <= 0 || previewHeight <= 0) return
        // Preview comes in landscape from sensor rotated 90 deg -> portrait aspect = min/max
        val camPortraitRatio = min(previewWidth, previewHeight).toFloat() /
            maxOf(previewWidth, previewHeight).toFloat()
        val viewRatio = viewWidth.toFloat() / viewHeight.toFloat()

        // Center-crop fill so there are no black bars inside the viewfinder container
        var scaleX = 1f
        var scaleY = 1f
        if (viewRatio > camPortraitRatio) {
            scaleY = viewRatio / camPortraitRatio
        } else {
            scaleX = camPortraitRatio / viewRatio
        }
        Matrix.scaleM(mvpMatrix, 0, scaleX, scaleY, 1f)
    }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        GLES20.glClearColor(0.03f, 0.035f, 0.047f, 1f)

        val tex = IntArray(1)
        GLES20.glGenTextures(1, tex, 0)
        textureId = tex[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

        program = buildProgram(VERTEX_SHADER, FRAGMENT_SHADER)
        uStMatrixLoc = GLES20.glGetUniformLocation(program, "uStMatrix")
        uMvpMatrixLoc = GLES20.glGetUniformLocation(program, "uMvpMatrix")
        uTexelSizeLoc = GLES20.glGetUniformLocation(program, "uTexelSize")

        uExposureLoc = GLES20.glGetUniformLocation(program, "uExposure")
        uContrastLoc = GLES20.glGetUniformLocation(program, "uContrast")
        uHighlightsLoc = GLES20.glGetUniformLocation(program, "uHighlights")
        uShadowsLoc = GLES20.glGetUniformLocation(program, "uShadows")
        uSaturationLoc = GLES20.glGetUniformLocation(program, "uSaturation")
        uVibranceLoc = GLES20.glGetUniformLocation(program, "uVibrance")
        uTempLoc = GLES20.glGetUniformLocation(program, "uTemp")
        uTintLoc = GLES20.glGetUniformLocation(program, "uTint")
        uFadeLoc = GLES20.glGetUniformLocation(program, "uFade")
        uShadowTintLoc = GLES20.glGetUniformLocation(program, "uShadowTint")
        uHighlightTintLoc = GLES20.glGetUniformLocation(program, "uHighlightTint")
        uVignetteLoc = GLES20.glGetUniformLocation(program, "uVignette")
        uGrainLoc = GLES20.glGetUniformLocation(program, "uGrain")
        uClarityLoc = GLES20.glGetUniformLocation(program, "uClarity")
        uGrayscaleLoc = GLES20.glGetUniformLocation(program, "uGrayscale")
        uTimeLoc = GLES20.glGetUniformLocation(program, "uTime")

        uBokehStrengthLoc = GLES20.glGetUniformLocation(program, "uBokehStrength")
        uBokehModeLoc = GLES20.glGetUniformLocation(program, "uBokehMode")
        uFocusCenterLoc = GLES20.glGetUniformLocation(program, "uFocusCenter")
        uFocusRadiusLoc = GLES20.glGetUniformLocation(program, "uFocusRadius")
        uBgColorModeLoc = GLES20.glGetUniformLocation(program, "uBgColorMode")
        uBgSaturationLoc = GLES20.glGetUniformLocation(program, "uBgSaturation")
        uBgBrightnessLoc = GLES20.glGetUniformLocation(program, "uBgBrightness")

        uPeakingEnabledLoc = GLES20.glGetUniformLocation(program, "uPeakingEnabled")
        uPeakingColorLoc = GLES20.glGetUniformLocation(program, "uPeakingColor")
        uShowOriginalLoc = GLES20.glGetUniformLocation(program, "uShowOriginal")

        val st = SurfaceTexture(textureId)
        st.setOnFrameAvailableListener(this)
        surfaceTexture = st
        glSurfaceView.post { onSurfaceTextureReady(st) }
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        viewWidth = width
        viewHeight = height
        GLES20.glViewport(0, 0, width, height)
        updateAspectMatrix()
    }

    override fun onFrameAvailable(surfaceTexture: SurfaceTexture?) {
        frameAvailable = true
        glSurfaceView.requestRender()
    }

    override fun onDrawFrame(gl: GL10?) {
        val st = surfaceTexture ?: return
        if (frameAvailable) {
            frameAvailable = false
            try {
                st.updateTexImage()
                st.getTransformMatrix(stMatrix)
            } catch (_: Exception) {
            }
        }

        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        GLES20.glUseProgram(program)

        val aPos = GLES20.glGetAttribLocation(program, "aPosition")
        val aTex = GLES20.glGetAttribLocation(program, "aTexCoord")
        GLES20.glEnableVertexAttribArray(aPos)
        GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 0, vertexBuffer)
        GLES20.glEnableVertexAttribArray(aTex)
        GLES20.glVertexAttribPointer(aTex, 2, GLES20.GL_FLOAT, false, 0, texBuffer)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)

        GLES20.glUniformMatrix4fv(uStMatrixLoc, 1, false, stMatrix, 0)
        GLES20.glUniformMatrix4fv(uMvpMatrixLoc, 1, false, mvpMatrix, 0)
        GLES20.glUniform2f(uTexelSizeLoc, 1f / viewWidth.coerceAtLeast(1), 1f / viewHeight.coerceAtLeast(1))

        val g = gradeState
        val lut = g.lut
        val inten = g.lutIntensity

        GLES20.glUniform1f(uExposureLoc, g.effectiveExposure())
        GLES20.glUniform1f(uContrastLoc, g.effectiveContrast())
        GLES20.glUniform1f(uHighlightsLoc, g.effectiveHighlights())
        GLES20.glUniform1f(uShadowsLoc, g.effectiveShadows())
        GLES20.glUniform1f(uSaturationLoc, g.effectiveSaturation())
        GLES20.glUniform1f(uVibranceLoc, g.effectiveVibrance())
        GLES20.glUniform1f(uTempLoc, g.effectiveTemp())
        GLES20.glUniform1f(uTintLoc, g.effectiveTint())
        GLES20.glUniform1f(uFadeLoc, g.effectiveFade())
        GLES20.glUniform3f(
            uShadowTintLoc,
            lut.shadowTintR * inten,
            lut.shadowTintG * inten,
            lut.shadowTintB * inten
        )
        GLES20.glUniform3f(
            uHighlightTintLoc,
            lut.highlightTintR * inten,
            lut.highlightTintG * inten,
            lut.highlightTintB * inten
        )
        GLES20.glUniform1f(uVignetteLoc, g.effectiveVignette())
        GLES20.glUniform1f(uGrainLoc, g.effectiveGrain())
        GLES20.glUniform1f(uClarityLoc, g.clarity)
        GLES20.glUniform1f(uGrayscaleLoc, g.effectiveGrayscale())
        GLES20.glUniform1f(uTimeLoc, ((System.currentTimeMillis() % 10000L) / 1000f))

        GLES20.glUniform1f(uBokehStrengthLoc, g.bokehStrength())
        val bokehIdx = when (g.bokehMode) {
            BokehMode.OFF -> 0
            BokehMode.AUTO_SUBJECT -> 1
            BokehMode.RADIAL -> 1
            BokehMode.TILT_SHIFT -> 2
        }
        GLES20.glUniform1i(uBokehModeLoc, bokehIdx)
        GLES20.glUniform2f(uFocusCenterLoc, g.focusCenterX, 1f - g.focusCenterY)
        GLES20.glUniform1f(uFocusRadiusLoc, g.focusRadius)

        val bgIdx = when (g.bgColorMode) {
            BgColorMode.NATURAL -> 0
            BgColorMode.COLOR_POP -> 1
            BgColorMode.MOODY_DARK -> 2
            BgColorMode.GOLDEN -> 3
            BgColorMode.COOL_TEAL -> 4
            BgColorMode.STUDIO_BLUR -> 5
        }
        GLES20.glUniform1i(uBgColorModeLoc, bgIdx)
        GLES20.glUniform1f(uBgSaturationLoc, g.bgSaturation)
        GLES20.glUniform1f(uBgBrightnessLoc, g.bgBrightness)

        val peak = peakingColor
        GLES20.glUniform1i(uPeakingEnabledLoc, if (peak != FocusPeakingColor.OFF) 1 else 0)
        GLES20.glUniform3f(uPeakingColorLoc, peak.r, peak.g, peak.b)
        GLES20.glUniform1i(uShowOriginalLoc, if (showOriginal) 1 else 0)

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

        GLES20.glDisableVertexAttribArray(aPos)
        GLES20.glDisableVertexAttribArray(aTex)

        // Lightweight live RGB/Luminance histogram sampling
        if (histogramEnabled && viewWidth > histSampleSize && viewHeight > histSampleSize) {
            val now = System.currentTimeMillis()
            if (now - lastHistogramMs > 240L) {
                lastHistogramMs = now
                sampleHistogram()
            }
        }
    }

    private fun sampleHistogram() {
        val sx = (viewWidth - histSampleSize) / 2
        val sy = (viewHeight - histSampleSize) / 2
        pixelBuf.position(0)
        GLES20.glReadPixels(sx, sy, histSampleSize, histSampleSize, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, pixelBuf)
        val bins = 32
        val lum = IntArray(bins)
        val rHist = IntArray(bins)
        val gHist = IntArray(bins)
        val bHist = IntArray(bins)
        val total = histSampleSize * histSampleSize
        for (i in 0 until total) {
            val r = pixelBuf.get(i * 4).toInt() and 0xFF
            val g = pixelBuf.get(i * 4 + 1).toInt() and 0xFF
            val b = pixelBuf.get(i * 4 + 2).toInt() and 0xFF
            val y = (0.299f * r + 0.587f * g + 0.114f * b).toInt().coerceIn(0, 255)
            rHist[r / 8]++
            gHist[g / 8]++
            bHist[b / 8]++
            lum[y / 8]++
        }
        onHistogramSample(lum, rHist, gHist, bHist)
    }

    fun release() {
        surfaceTexture?.release()
        surfaceTexture = null
        if (program != 0) {
            GLES20.glDeleteProgram(program)
            program = 0
        }
    }

    private fun buildProgram(vs: String, fs: String): Int {
        val vShader = compileShader(GLES20.GL_VERTEX_SHADER, vs)
        val fShader = compileShader(GLES20.GL_FRAGMENT_SHADER, fs)
        val prog = GLES20.glCreateProgram()
        GLES20.glAttachShader(prog, vShader)
        GLES20.glAttachShader(prog, fShader)
        GLES20.glLinkProgram(prog)
        GLES20.glDeleteShader(vShader)
        GLES20.glDeleteShader(fShader)
        return prog
    }

    private fun compileShader(type: Int, src: String): Int {
        val s = GLES20.glCreateShader(type)
        GLES20.glShaderSource(s, src)
        GLES20.glCompileShader(s)
        return s
    }

    companion object {
        private const val VERTEX_SHADER = """
            attribute vec4 aPosition;
            attribute vec2 aTexCoord;
            uniform mat4 uStMatrix;
            uniform mat4 uMvpMatrix;
            varying vec2 vTexCoord;
            varying vec2 vScreenUv;
            void main() {
                gl_Position = uMvpMatrix * aPosition;
                vScreenUv = aTexCoord;
                vTexCoord = (uStMatrix * vec4(aTexCoord, 0.0, 1.0)).xy;
            }
        """

        private const val FRAGMENT_SHADER = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;

            uniform samplerExternalOES sTexture;
            uniform vec2 uTexelSize;

            uniform float uExposure;
            uniform float uContrast;
            uniform float uHighlights;
            uniform float uShadows;
            uniform float uSaturation;
            uniform float uVibrance;
            uniform float uTemp;
            uniform float uTint;
            uniform float uFade;
            uniform vec3 uShadowTint;
            uniform vec3 uHighlightTint;
            uniform float uVignette;
            uniform float uGrain;
            uniform float uClarity;
            uniform float uGrayscale;
            uniform float uTime;

            uniform float uBokehStrength;
            uniform int uBokehMode;
            uniform vec2 uFocusCenter;
            uniform float uFocusRadius;
            uniform int uBgColorMode;
            uniform float uBgSaturation;
            uniform float uBgBrightness;

            uniform int uPeakingEnabled;
            uniform vec3 uPeakingColor;
            uniform int uShowOriginal;

            varying vec2 vTexCoord;
            varying vec2 vScreenUv;

            float luma(vec3 c) {
                return dot(c, vec3(0.299, 0.587, 0.114));
            }

            float rand(vec2 co) {
                return fract(sin(dot(co.xy, vec2(12.9898, 78.233))) * 43758.5453);
            }

            vec3 applyColorGrade(vec3 c, vec2 uv) {
                // Exposure
                c *= exp2(uExposure * 1.15);

                // Temperature & Tint
                c.r += uTemp * 0.12;
                c.b -= uTemp * 0.12;
                c.g -= uTint * 0.08;
                c.r += uTint * 0.04;
                c.b += uTint * 0.04;

                // Highlights & Shadows
                float y = luma(clamp(c, 0.0, 1.0));
                float shadowMask = (1.0 - smoothstep(0.0, 0.55, y));
                float highlightMask = smoothstep(0.45, 1.0, y);
                c += uShadows * 0.24 * shadowMask * (0.35 + c);
                c += uHighlights * 0.24 * highlightMask;

                // Filmic Contrast
                float k = 1.0 + uContrast * 0.65;
                c = (c - 0.5) * k + 0.5;

                // Split Toning (DSLR LUT shadows/highlights)
                c += uShadowTint * shadowMask * 1.15;
                c += uHighlightTint * highlightMask * 1.15;

                // Vibrance (boost muted colors, preserve skin)
                float avg = (c.r + c.g + c.b) / 3.0;
                float mx = max(c.r, max(c.g, c.b));
                float amt = (mx - avg) * (-uVibrance * 2.1);
                c = mix(c, vec3(mx), amt);

                // Saturation
                float gray = luma(clamp(c, 0.0, 1.0));
                c = mix(vec3(gray), c, 1.0 + uSaturation * 0.9);

                // Grayscale (Leica B&W)
                if (uGrayscale > 0.01) {
                    float bw = luma(clamp(c, 0.0, 1.0));
                    bw = (bw - 0.5) * 1.12 + 0.5;
                    c = mix(c, vec3(bw), uGrayscale);
                }

                // Matte Film Fade
                if (uFade > 0.001) {
                    c = c * (1.0 - uFade) + vec3(uFade * 0.85);
                }

                // Optical Vignette
                if (uVignette > 0.001) {
                    float d = distance(uv, vec2(0.5));
                    float v = smoothstep(0.35, 0.88, d);
                    c *= (1.0 - v * uVignette * 0.72);
                }

                // Subtle organic grain
                if (uGrain > 0.001) {
                    float g = (rand(uv * 320.0 + uTime) - 0.5) * uGrain * 0.14;
                    c += g;
                }

                return clamp(c, 0.0, 1.0);
            }

            void main() {
                vec3 base = texture2D(sTexture, vTexCoord).rgb;

                if (uShowOriginal == 1) {
                    gl_FragColor = vec4(base, 1.0);
                    return;
                }

                // Live Clarity sharpening (fast 4-tap unsharp mask)
                vec3 sharp = base;
                if (uClarity > 0.01) {
                    vec2 pxStep = uTexelSize * 1.6;
                    vec3 n = texture2D(sTexture, vTexCoord + vec2(0.0, pxStep.y)).rgb;
                    vec3 s = texture2D(sTexture, vTexCoord - vec2(0.0, pxStep.y)).rgb;
                    vec3 e = texture2D(sTexture, vTexCoord + vec2(pxStep.x, 0.0)).rgb;
                    vec3 w = texture2D(sTexture, vTexCoord - vec2(pxStep.x, 0.0)).rgb;
                    vec3 blur1 = (n + s + e + w) * 0.25;
                    sharp = clamp(base + (base - blur1) * (uClarity * 0.9), 0.0, 1.0);
                }

                // Compute Depth / Bokeh mask for real-time preview
                float bgMask = 0.0;
                if (uBokehMode == 1) {
                    vec2 diff = (vScreenUv - uFocusCenter);
                    diff.y *= 0.82; // slight portrait oval
                    float dist = length(diff);
                    bgMask = smoothstep(uFocusRadius * 0.78, uFocusRadius * 1.65, dist);
                } else if (uBokehMode == 2) {
                    float dy = abs(vScreenUv.y - uFocusCenter.y);
                    bgMask = smoothstep(uFocusRadius * 0.55, uFocusRadius * 1.35, dy);
                } else if (uBgColorMode != 0) {
                    // When only BG Color is active without bokeh, use soft centered subject oval
                    vec2 diff = (vScreenUv - uFocusCenter);
                    diff.y *= 0.78;
                    bgMask = smoothstep(uFocusRadius * 0.85, uFocusRadius * 1.55, length(diff));
                }

                vec3 composed = sharp;
                if (uBokehStrength > 0.02 && bgMask > 0.02) {
                    float rad = uBokehStrength * bgMask * 14.0;
                    vec2 px = uTexelSize * rad;
                    // 8-tap creamy disc bokeh preview with subtle highlight lift
                    vec3 acc = sharp;
                    float wSum = 1.0;
                    vec2 offsets[8];
                    offsets[0] = vec2( 1.0,  0.0);
                    offsets[1] = vec2(-1.0,  0.0);
                    offsets[2] = vec2( 0.0,  1.0);
                    offsets[3] = vec2( 0.0, -1.0);
                    offsets[4] = vec2( 0.707,  0.707);
                    offsets[5] = vec2(-0.707,  0.707);
                    offsets[6] = vec2( 0.707, -0.707);
                    offsets[7] = vec2(-0.707, -0.707);
                    for (int i = 0; i < 8; i++) {
                        vec3 smp = texture2D(sTexture, clamp(vTexCoord + offsets[i] * px, 0.002, 0.998)).rgb;
                        float wt = 1.0 + smoothstep(0.75, 1.0, luma(smp)) * 0.9; // bokeh ball lift
                        acc += smp * wt;
                        wSum += wt;
                    }
                    composed = mix(sharp, acc / wSum, bgMask);
                }

                // Background Color Pop / Moody / Tint preview
                if (bgMask > 0.02 && (uBgColorMode != 0 || abs(uBgSaturation - 1.0) > 0.02 || abs(uBgBrightness - 1.0) > 0.02)) {
                    vec3 bg = composed;
                    float bgY = luma(bg);
                    if (uBgColorMode == 1) { // COLOR POP: B&W bg
                        bg = vec3(bgY) * 0.92;
                    } else if (uBgColorMode == 2) { // MOODY DARK
                        bg = mix(vec3(bgY), bg, 0.45) * 0.58;
                        bg.b += 0.03;
                    } else if (uBgColorMode == 3) { // GOLDEN BG
                        bg = bg * vec3(1.12, 0.98, 0.76) * 0.92;
                    } else if (uBgColorMode == 4) { // COOL TEAL BG
                        bg = bg * vec3(0.76, 1.04, 1.14) * 0.88;
                    } else if (uBgColorMode == 5) { // STUDIO BW high contrast
                        float bw = (bgY - 0.5) * 1.35 + 0.42;
                        bg = vec3(clamp(bw, 0.0, 1.0));
                    }
                    // Apply manual BG Sat & Brightness sliders
                    bg = mix(vec3(luma(bg)), bg, uBgSaturation) * uBgBrightness;
                    composed = mix(composed, clamp(bg, 0.0, 1.0), bgMask);
                }

                vec3 graded = applyColorGrade(composed, vScreenUv);

                // Focus Peaking (real-time Sobel edge highlight for razor sharp Manual Focus)
                if (uPeakingEnabled == 1) {
                    vec2 st = uTexelSize * 1.5;
                    float tl = luma(texture2D(sTexture, vTexCoord + vec2(-st.x,  st.y)).rgb);
                    float tc = luma(texture2D(sTexture, vTexCoord + vec2( 0.0,   st.y)).rgb);
                    float tr = luma(texture2D(sTexture, vTexCoord + vec2( st.x,  st.y)).rgb);
                    float ml = luma(texture2D(sTexture, vTexCoord + vec2(-st.x,  0.0)).rgb);
                    float mr = luma(texture2D(sTexture, vTexCoord + vec2( st.x,  0.0)).rgb);
                    float bl = luma(texture2D(sTexture, vTexCoord + vec2(-st.x, -st.y)).rgb);
                    float bc = luma(texture2D(sTexture, vTexCoord + vec2( 0.0,  -st.y)).rgb);
                    float br = luma(texture2D(sTexture, vTexCoord + vec2( st.x, -st.y)).rgb);
                    float gx = -tl - 2.0 * ml - bl + tr + 2.0 * mr + br;
                    float gy = -tl - 2.0 * tc - tr + bl + 2.0 * bc + br;
                    float edge = sqrt(gx * gx + gy * gy);
                    if (edge > 0.34) {
                        float strength = clamp((edge - 0.34) * 2.4, 0.0, 0.85);
                        graded = mix(graded, uPeakingColor, strength);
                    }
                }

                gl_FragColor = vec4(graded, 1.0);
            }
        """
    }
}
