package com.lumina.dslr

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.SurfaceTexture
import android.net.Uri
import android.opengl.GLSurfaceView
import android.os.Build
import android.os.Bundle
import android.os.CountDownTimer
import android.view.HapticFeedbackConstants
import android.util.Size
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.lumina.dslr.camera.Camera2Controller
import com.lumina.dslr.camera.CameraCapabilities
import com.lumina.dslr.camera.LiveTelemetry
import com.lumina.dslr.camera.StabilitySensor
import com.lumina.dslr.databinding.ActivityMainBinding
import com.lumina.dslr.gl.DslrGlRenderer
import com.lumina.dslr.model.*
import com.lumina.dslr.processing.DslrImageProcessor
import com.lumina.dslr.processing.MediaSaver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity(), Camera2Controller.Callbacks, StabilitySensor.Listener {

    private lateinit var binding: ActivityMainBinding
    private lateinit var cameraController: Camera2Controller
    private lateinit var stabilitySensor: StabilitySensor
    private lateinit var glRenderer: DslrGlRenderer

    private var activeSurfaceTexture: SurfaceTexture? = null
    private var isFrontCamera = false
    private var aspectRatio = AspectRatioMode.RATIO_4_3
    private var currentMode = CameraMode.AUTO
    private var gridMode = GridMode.THIRDS
    private var timerSeconds = 0
    private var steadyModeEnabled = true
    private var histogramVisible = false
    private var isCapturing = false
    private var countdownTimer: CountDownTimer? = null
    private var lastSavedUri: Uri? = null

    private val gradeState = GradeState()

    private enum class DrawerType { NONE, BOKEH, PRO, GRADE }
    private var activeDrawer = DrawerType.NONE

    private enum class ProParam(val label: String) {
        ISO("ISO"), SHUTTER("SHUTTER"), EV("EV"), WB("WB"), MF("MF FOCUS")
    }
    private var activeProParam = ProParam.ISO

    private enum class GradeParam(val label: String) {
        EXP("EXP"), CON("CON"), HIGH("HIGH"), SHAD("SHAD"),
        SAT("SAT"), VIB("VIB"), TEMP("TEMP"), TINT("TINT"),
        CLR("CLR"), VIG("VIG"), GRAIN("GRAIN")
    }
    private var activeGradeParam = GradeParam.EXP
    private var suppressingSlider = false

    private lateinit var scaleDetector: ScaleGestureDetector
    private lateinit var gestureDetector: GestureDetector

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        if (results[Manifest.permission.CAMERA] == true) {
            binding.permissionOverlay.visibility = View.GONE
            openCameraIfReady()
        } else {
            binding.permissionOverlay.visibility = View.VISIBLE
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        cameraController = Camera2Controller(this).apply { callbacks = this@MainActivity }
        stabilitySensor = StabilitySensor(this).apply { listener = this@MainActivity }

        setupGlView()
        setupTouchGestures()
        setupTopBar()
        setupModeStrip()
        setupBottomDock()
        setupDrawerSlider()
        updateModeUi()

        binding.btnGrantPermission.setOnClickListener { requestPermissions() }
        if (!hasCameraPermission()) {
            binding.permissionOverlay.visibility = View.VISIBLE
            requestPermissions()
        }
    }

    private fun setupGlView() {
        binding.glView.setEGLContextClientVersion(2)
        glRenderer = DslrGlRenderer(
            glSurfaceView = binding.glView,
            onSurfaceTextureReady = { st ->
                activeSurfaceTexture = st
                if (hasCameraPermission()) {
                    openCameraIfReady()
                }
            },
            onHistogramSample = { lum, r, g, b ->
                binding.histogramView.update(lum, r, g, b)
            }
        )
        glRenderer.gradeState = gradeState
        binding.glView.setRenderer(glRenderer)
        binding.glView.renderMode = GLSurfaceView.RENDERMODE_WHEN_DIRTY
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupTouchGestures() {
        scaleDetector = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                val maxZ = cameraController.capabilities?.maxZoom ?: 6f
                cameraController.zoomRatio = (cameraController.zoomRatio * detector.scaleFactor).coerceIn(1f, maxZ)
                cameraController.updatePreviewRequest()
                highlightZoomPills()
                return true
            }
        })

        gestureDetector = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onSingleTapUp(e: MotionEvent): Boolean {
                handleFocusTap(e.x, e.y, lock = false)
                return true
            }

            override fun onLongPress(e: MotionEvent) {
                binding.hudOverlay.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                handleFocusTap(e.x, e.y, lock = true)
            }
        })

        binding.viewfinderContainer.setOnTouchListener { _, event ->
            scaleDetector.onTouchEvent(event)
            if (!scaleDetector.isInProgress) {
                gestureDetector.onTouchEvent(event)
            }
            true
        }
    }

    private fun handleFocusTap(px: Float, py: Float, lock: Boolean) {
        val vw = binding.viewfinderContainer.width.toFloat().coerceAtLeast(1f)
        val vh = binding.viewfinderContainer.height.toFloat().coerceAtLeast(1f)
        val nx = (px / vw).coerceIn(0f, 1f)
        val ny = (py / vh).coerceIn(0f, 1f)

        gradeState.focusCenterX = nx
        gradeState.focusCenterY = ny
        binding.hudOverlay.focusCenterX = nx
        binding.hudOverlay.focusCenterY = ny
        binding.hudOverlay.showFocusReticle(px, py, locked = lock, success = true)
        cameraController.triggerTapFocus(nx, ny, lockAfAe = lock)
        binding.glView.requestRender()

        if (lock) {
            showStatus("AF / AE LOCKED", 1400L)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupTopBar() {
        binding.btnFlash.setOnClickListener {
            tick(it)
            val modes = FlashMode.values()
            cameraController.flashMode = modes[(cameraController.flashMode.ordinal + 1) % modes.size]
            cameraController.updatePreviewRequest()
            val iconRes = when (cameraController.flashMode) {
                FlashMode.OFF -> R.drawable.ic_flash_off
                FlashMode.AUTO -> R.drawable.ic_flash_auto
                FlashMode.ON, FlashMode.TORCH -> R.drawable.ic_flash_on
            }
            binding.btnFlash.setImageResource(iconRes)
            showStatus("FLASH: ${cameraController.flashMode.label}", 1000L)
        }

        binding.btnGrid.setOnClickListener {
            tick(it)
            val modes = GridMode.values()
            gridMode = modes[(gridMode.ordinal + 1) % modes.size]
            binding.hudOverlay.gridMode = gridMode
            binding.hudOverlay.showHorizonLevel = gridMode != GridMode.OFF
            showStatus("GRID: ${gridMode.label}", 1000L)
        }

        binding.btnHistogram.setOnClickListener {
            tick(it)
            histogramVisible = !histogramVisible
            glRenderer.histogramEnabled = histogramVisible
            binding.histogramView.visibility = if (histogramVisible) View.VISIBLE else View.GONE
            binding.btnHistogram.alpha = if (histogramVisible) 1f else 0.6f
        }

        binding.btnTimer.setOnClickListener {
            tick(it)
            timerSeconds = when (timerSeconds) {
                0 -> 3
                3 -> 10
                else -> 0
            }
            val label = if (timerSeconds == 0) "TIMER OFF" else "TIMER ${timerSeconds}s"
            binding.btnTimer.alpha = if (timerSeconds > 0) 1f else 0.65f
            showStatus(label, 1100L)
        }

        binding.btnSteady.setOnClickListener {
            tick(it)
            steadyModeEnabled = !steadyModeEnabled
            binding.btnSteady.text = if (steadyModeEnabled) "STEADY" else "STD"
            binding.btnSteady.setTextColor(
                ContextCompat.getColor(this, if (steadyModeEnabled) R.color.accent_emerald else R.color.text_muted)
            )
            showStatus(
                if (steadyModeEnabled) "ANTI-SHAKE + BURST ON" else "STANDARD SHUTTER",
                1200L
            )
        }

        binding.btnAspect.setOnClickListener {
            tick(it)
            val ratios = AspectRatioMode.values()
            aspectRatio = ratios[(aspectRatio.ordinal + 1) % ratios.size]
            binding.btnAspect.text = aspectRatio.label
            openCameraIfReady()
        }

        binding.btnRaw.setOnClickListener {
            tick(it)
            val caps = cameraController.capabilities
            if (caps?.supportsRaw == true) {
                cameraController.rawEnabled = !cameraController.rawEnabled
                binding.btnRaw.text = if (cameraController.rawEnabled) "RAW+JPG" else "JPG"
                binding.btnRaw.setBackgroundResource(
                    if (cameraController.rawEnabled) R.drawable.bg_hud_pill_active else R.drawable.bg_hud_pill
                )
                openCameraIfReady()
                showStatus(if (cameraController.rawEnabled) "RAW DNG ENABLED" else "JPEG ONLY", 1200L)
            } else {
                showStatus("RAW NOT SUPPORTED ON THIS SENSOR", 1500L)
            }
        }

        // Focus Peaking toggle
        binding.btnPeaking.setOnClickListener {
            tick(it)
            val values = FocusPeakingColor.values()
            glRenderer.peakingColor = values[(glRenderer.peakingColor.ordinal + 1) % values.size]
            val active = glRenderer.peakingColor != FocusPeakingColor.OFF
            binding.btnPeaking.text = if (active) "PEAK:${glRenderer.peakingColor.label.take(1)}" else "PEAK"
            binding.btnPeaking.setBackgroundResource(
                if (active) R.drawable.bg_hud_pill_active else R.drawable.bg_hud_pill
            )
            binding.glView.requestRender()
            showStatus("FOCUS PEAKING: ${glRenderer.peakingColor.label}", 1100L)
        }

        // Hold to compare original vs live color grade / bokeh
        binding.btnCompare.setOnTouchListener { v, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    glRenderer.showOriginal = true
                    binding.glView.requestRender()
                    v.setBackgroundResource(R.drawable.bg_hud_pill_active)
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    glRenderer.showOriginal = false
                    binding.glView.requestRender()
                    v.setBackgroundResource(R.drawable.bg_hud_pill)
                    true
                }
                else -> false
            }
        }

        // Quick Zoom chips
        binding.btnZoom1.setOnClickListener { setZoom(1f) }
        binding.btnZoom2.setOnClickListener { setZoom(2f) }
        binding.btnZoom3.setOnClickListener { setZoom(3f) }
        binding.btnZoom5.setOnClickListener { setZoom(5f) }
    }

    private fun setZoom(z: Float) {
        val maxZ = cameraController.capabilities?.maxZoom ?: 6f
        cameraController.zoomRatio = z.coerceIn(1f, maxZ)
        cameraController.updatePreviewRequest()
        highlightZoomPills()
    }

    private fun highlightZoomPills() {
        val z = cameraController.zoomRatio
        val activeColor = ContextCompat.getColor(this, R.color.accent_amber)
        val idleColor = ContextCompat.getColor(this, R.color.text_secondary)
        binding.btnZoom1.setTextColor(if (z < 1.5f) activeColor else idleColor)
        binding.btnZoom2.setTextColor(if (z in 1.5f..2.5f) activeColor else idleColor)
        binding.btnZoom3.setTextColor(if (z in 2.5f..4.0f) activeColor else idleColor)
        binding.btnZoom5.setTextColor(if (z >= 4.0f) activeColor else idleColor)
    }

    private fun setupModeStrip() {
        binding.modeAuto.setOnClickListener { switchMode(CameraMode.AUTO) }
        binding.modePortrait.setOnClickListener { switchMode(CameraMode.PORTRAIT) }
        binding.modePro.setOnClickListener { switchMode(CameraMode.PRO) }
        binding.modeNight.setOnClickListener { switchMode(CameraMode.NIGHT) }
        binding.modeGrade.setOnClickListener { switchMode(CameraMode.GRADE) }
    }

    private fun switchMode(mode: CameraMode) {
        tick(binding.modeStrip)
        currentMode = mode
        when (mode) {
            CameraMode.AUTO -> {
                cameraController.isoValue = 0
                cameraController.shutterNs = 0L
                cameraController.manualFocusActive = false
                activeDrawer = DrawerType.NONE
            }
            CameraMode.PORTRAIT -> {
                cameraController.isoValue = 0
                cameraController.shutterNs = 0L
                cameraController.manualFocusActive = false
                if (gradeState.bokehMode == BokehMode.OFF) {
                    gradeState.bokehMode = BokehMode.AUTO_SUBJECT
                    gradeState.apertureF = 1.8f
                }
                if (gradeState.lut == LutPreset.NATURAL) {
                    gradeState.lut = LutPreset.CANON_WARM
                    gradeState.lutIntensity = 0.65f
                }
                activeDrawer = DrawerType.BOKEH
            }
            CameraMode.PRO -> {
                activeDrawer = DrawerType.PRO
            }
            CameraMode.NIGHT -> {
                cameraController.isoValue = 0
                cameraController.shutterNs = 0L
                steadyModeEnabled = true
                binding.btnSteady.text = "STEADY"
                binding.btnSteady.setTextColor(ContextCompat.getColor(this, R.color.accent_emerald))
                gradeState.shadows = 0.25f
                gradeState.highlights = -0.22f
                activeDrawer = DrawerType.NONE
                showStatus("NIGHT: 3-FRAME DENOISE STACK", 1600L)
            }
            CameraMode.GRADE -> {
                activeDrawer = DrawerType.GRADE
            }
        }
        cameraController.updatePreviewRequest()
        updateModeUi()
        renderDrawer()
        binding.glView.requestRender()
    }

    private fun updateModeUi() {
        val active = ContextCompat.getColor(this, R.color.accent_amber)
        val idle = ContextCompat.getColor(this, R.color.text_secondary)
        binding.modeAuto.setTextColor(if (currentMode == CameraMode.AUTO) active else idle)
        binding.modePortrait.setTextColor(if (currentMode == CameraMode.PORTRAIT) active else idle)
        binding.modePro.setTextColor(if (currentMode == CameraMode.PRO) active else idle)
        binding.modeNight.setTextColor(if (currentMode == CameraMode.NIGHT) active else idle)
        binding.modeGrade.setTextColor(if (currentMode == CameraMode.GRADE) active else idle)
    }

    private fun setupBottomDock() {
        binding.btnShutter.setOnClickListener {
            if (!isCapturing) startCaptureSequence()
        }

        binding.btnSwitchCam.setOnClickListener {
            tick(it)
            isFrontCamera = !isFrontCamera
            cameraController.zoomRatio = 1f
            highlightZoomPills()
            openCameraIfReady()
        }

        binding.btnQuickBokeh.setOnClickListener {
            tick(it)
            activeDrawer = if (activeDrawer == DrawerType.BOKEH) DrawerType.NONE else DrawerType.BOKEH
            renderDrawer()
        }

        binding.btnQuickGrade.setOnClickListener {
            tick(it)
            activeDrawer = if (activeDrawer == DrawerType.GRADE) DrawerType.NONE else DrawerType.GRADE
            renderDrawer()
        }

        binding.btnStudioThumb.setOnClickListener {
            tick(it)
            val intent = Intent(this, StudioEditorActivity::class.java)
            lastSavedUri?.let { uri -> intent.putExtra(StudioEditorActivity.EXTRA_IMAGE_URI, uri.toString()) }
            startActivity(intent)
        }

        binding.btnDrawerReset.setOnClickListener {
            tick(it)
            when (activeDrawer) {
                DrawerType.BOKEH -> {
                    gradeState.bokehMode = BokehMode.OFF
                    gradeState.apertureF = 2.0f
                    gradeState.bgColorMode = BgColorMode.NATURAL
                    gradeState.bgSaturation = 1.0f
                    gradeState.bgBrightness = 1.0f
                }
                DrawerType.PRO -> {
                    cameraController.isoValue = 0
                    cameraController.shutterNs = 0L
                    cameraController.evSteps = 0
                    cameraController.wbPreset = WbPreset.AUTO
                    cameraController.manualFocusActive = false
                    cameraController.updatePreviewRequest()
                }
                DrawerType.GRADE -> {
                    gradeState.lut = LutPreset.NATURAL
                    gradeState.lutIntensity = 0.85f
                    gradeState.resetColorAdjustments()
                }
                DrawerType.NONE -> Unit
            }
            renderDrawer()
            binding.glView.requestRender()
        }
    }

    private fun renderDrawer() {
        val visible = activeDrawer != DrawerType.NONE
        binding.controlDrawer.visibility = if (visible) View.VISIBLE else View.GONE
        binding.hudOverlay.showBokehGuide = (activeDrawer == DrawerType.BOKEH)
        binding.hudOverlay.bokehMode = gradeState.bokehMode
        binding.hudOverlay.invalidate()
        if (!visible) return

        binding.drawerPrimaryRow.removeAllViews()
        binding.drawerSecondaryRow.removeAllViews()
        binding.drawerFooterRow.visibility = View.VISIBLE

        when (activeDrawer) {
            DrawerType.BOKEH -> {
                binding.txtFooterInfo.text = "Tap viewfinder to place focus · f/1.2 = max DSLR blur"
                BokehMode.values().forEach { bm ->
                    addChip(binding.drawerPrimaryRow, bm.label, gradeState.bokehMode == bm) {
                        gradeState.bokehMode = bm
                        binding.hudOverlay.bokehMode = bm
                        binding.hudOverlay.invalidate()
                        renderDrawer()
                        binding.glView.requestRender()
                    }
                }
                binding.drawerSecondaryScroll.visibility = View.VISIBLE
                BgColorMode.values().forEach { bg ->
                    addChip(binding.drawerSecondaryRow, bg.label, gradeState.bgColorMode == bg) {
                        gradeState.bgColorMode = bg
                        // Auto-tune comfortable preset values for instant visual pop
                        when (bg) {
                            BgColorMode.NATURAL -> { gradeState.bgSaturation = 1.0f; gradeState.bgBrightness = 1.0f }
                            BgColorMode.COLOR_POP -> { gradeState.bgSaturation = 0.0f; gradeState.bgBrightness = 0.94f }
                            BgColorMode.MOODY_DARK -> { gradeState.bgSaturation = 0.55f; gradeState.bgBrightness = 0.65f }
                            BgColorMode.GOLDEN -> { gradeState.bgSaturation = 1.15f; gradeState.bgBrightness = 0.95f }
                            BgColorMode.COOL_TEAL -> { gradeState.bgSaturation = 1.05f; gradeState.bgBrightness = 0.88f }
                            BgColorMode.STUDIO_BLUR -> { gradeState.bgSaturation = 0.0f; gradeState.bgBrightness = 0.78f }
                        }
                        renderDrawer()
                        binding.glView.requestRender()
                    }
                }
                updateDrawerSlider()
            }

            DrawerType.PRO -> {
                binding.txtFooterInfo.text = "Hardware manual DSLR controls (adapts to sensor)"
                ProParam.values().forEach { p ->
                    addChip(binding.drawerPrimaryRow, p.label, activeProParam == p) {
                        activeProParam = p
                        renderDrawer()
                    }
                }
                binding.drawerSecondaryScroll.visibility = View.VISIBLE
                when (activeProParam) {
                    ProParam.ISO -> {
                        CameraStops.isoValues.forEach { v ->
                            addChip(binding.drawerSecondaryRow, CameraStops.formatIso(v), cameraController.isoValue == v) {
                                cameraController.isoValue = v
                                cameraController.updatePreviewRequest()
                                renderDrawer()
                            }
                        }
                    }
                    ProParam.SHUTTER -> {
                        CameraStops.shutterNs.forEach { v ->
                            addChip(binding.drawerSecondaryRow, CameraStops.formatShutter(v), cameraController.shutterNs == v) {
                                cameraController.shutterNs = v
                                cameraController.updatePreviewRequest()
                                renderDrawer()
                            }
                        }
                    }
                    ProParam.WB -> {
                        WbPreset.values().forEach { wb ->
                            addChip(binding.drawerSecondaryRow, wb.label, cameraController.wbPreset == wb) {
                                cameraController.wbPreset = wb
                                cameraController.updatePreviewRequest()
                                renderDrawer()
                            }
                        }
                    }
                    ProParam.EV, ProParam.MF -> {
                        binding.drawerSecondaryScroll.visibility = View.GONE
                    }
                }
                updateDrawerSlider()
            }

            DrawerType.GRADE -> {
                binding.txtFooterInfo.text = "Pro LUT Film Profiles + Manual Color Grading"
                LutPreset.values().forEach { lut ->
                    addLutChip(binding.drawerPrimaryRow, lut, gradeState.lut == lut) {
                        gradeState.lut = lut
                        renderDrawer()
                        binding.glView.requestRender()
                    }
                }
                binding.drawerSecondaryScroll.visibility = View.VISIBLE
                GradeParam.values().forEach { gp ->
                    addChip(binding.drawerSecondaryRow, gp.label, activeGradeParam == gp) {
                        activeGradeParam = gp
                        renderDrawer()
                    }
                }
                updateDrawerSlider()
            }

            DrawerType.NONE -> Unit
        }
    }

    private fun setupDrawerSlider() {
        binding.drawerSlider.addOnChangeListener { _, value, fromUser ->
            if (!fromUser || suppressingSlider) return@addOnChangeListener
            when (activeDrawer) {
                DrawerType.BOKEH -> {
                    val idx = ((value / 100f) * (CameraStops.apertureStops.size - 1))
                        .roundToInt().coerceIn(0, CameraStops.apertureStops.lastIndex)
                    val fStop = CameraStops.apertureStops[idx]
                    gradeState.apertureF = fStop
                    binding.txtSliderValue.text = CameraStops.formatAperture(fStop)
                    binding.glView.requestRender()
                }
                DrawerType.PRO -> {
                    when (activeProParam) {
                        ProParam.EV -> {
                            val caps = cameraController.capabilities
                            val minEv = caps?.evRange?.lower ?: -6
                            val maxEv = caps?.evRange?.upper ?: 6
                            val ev = (minEv + (value / 100f) * (maxEv - minEv)).roundToInt()
                            cameraController.evSteps = ev
                            cameraController.updatePreviewRequest()
                            val evFloat = ev * (caps?.evStep ?: 0.33f)
                            binding.txtSliderValue.text = String.format("%+.1f", evFloat)
                        }
                        ProParam.MF -> {
                            cameraController.manualFocusActive = true
                            cameraController.manualFocusNormalized = (value / 100f).coerceIn(0f, 1f)
                            cameraController.updatePreviewRequest()
                            binding.txtSliderValue.text = if (value < 8f) "∞" else if (value > 92f) "MACRO" else "${value.toInt()}%"
                        }
                        ProParam.ISO -> {
                            val idx = ((value / 100f) * (CameraStops.isoValues.size - 1))
                                .roundToInt().coerceIn(0, CameraStops.isoValues.lastIndex)
                            val iso = CameraStops.isoValues[idx]
                            cameraController.isoValue = iso
                            cameraController.updatePreviewRequest()
                            binding.txtSliderValue.text = CameraStops.formatIso(iso)
                        }
                        ProParam.SHUTTER -> {
                            val idx = ((value / 100f) * (CameraStops.shutterNs.size - 1))
                                .roundToInt().coerceIn(0, CameraStops.shutterNs.lastIndex)
                            val ns = CameraStops.shutterNs[idx]
                            cameraController.shutterNs = ns
                            cameraController.updatePreviewRequest()
                            binding.txtSliderValue.text = CameraStops.formatShutter(ns)
                        }
                        ProParam.WB -> {
                            val idx = ((value / 100f) * (WbPreset.values().size - 1))
                                .roundToInt().coerceIn(0, WbPreset.values().lastIndex)
                            val wb = WbPreset.values()[idx]
                            cameraController.wbPreset = wb
                            cameraController.updatePreviewRequest()
                            binding.txtSliderValue.text = wb.label
                        }
                    }
                }
                DrawerType.GRADE -> {
                    val v = (value - 50f) / 50f // -1..+1
                    val u = value / 100f         // 0..1
                    when (activeGradeParam) {
                        GradeParam.EXP -> { gradeState.exposure = v; binding.txtSliderValue.text = formatSigned(v) }
                        GradeParam.CON -> { gradeState.contrast = v; binding.txtSliderValue.text = formatSigned(v) }
                        GradeParam.HIGH -> { gradeState.highlights = v; binding.txtSliderValue.text = formatSigned(v) }
                        GradeParam.SHAD -> { gradeState.shadows = v; binding.txtSliderValue.text = formatSigned(v) }
                        GradeParam.SAT -> { gradeState.saturation = v; binding.txtSliderValue.text = formatSigned(v) }
                        GradeParam.VIB -> { gradeState.vibrance = v; binding.txtSliderValue.text = formatSigned(v) }
                        GradeParam.TEMP -> { gradeState.temperature = v; binding.txtSliderValue.text = formatSigned(v) }
                        GradeParam.TINT -> { gradeState.tint = v; binding.txtSliderValue.text = formatSigned(v) }
                        GradeParam.CLR -> { gradeState.clarity = u; binding.txtSliderValue.text = "${value.toInt()}%" }
                        GradeParam.VIG -> { gradeState.vignette = u; binding.txtSliderValue.text = "${value.toInt()}%" }
                        GradeParam.GRAIN -> { gradeState.grain = u; binding.txtSliderValue.text = "${value.toInt()}%" }
                    }
                    binding.glView.requestRender()
                }
                DrawerType.NONE -> Unit
            }
        }
    }

    private fun updateDrawerSlider() {
        suppressingSlider = true
        when (activeDrawer) {
            DrawerType.BOKEH -> {
                binding.txtSliderLabel.text = "APERTURE"
                val idx = CameraStops.apertureStops.indexOfFirst { it >= gradeState.apertureF }.takeIf { it >= 0 } ?: 3
                binding.drawerSlider.value = (idx.toFloat() / (CameraStops.apertureStops.size - 1)) * 100f
                binding.txtSliderValue.text = CameraStops.formatAperture(gradeState.apertureF)
            }
            DrawerType.PRO -> {
                binding.txtSliderLabel.text = activeProParam.label
                when (activeProParam) {
                    ProParam.EV -> {
                        val caps = cameraController.capabilities
                        val minEv = caps?.evRange?.lower ?: -6
                        val maxEv = caps?.evRange?.upper ?: 6
                        val span = (maxEv - minEv).coerceAtLeast(1)
                        binding.drawerSlider.value = (((cameraController.evSteps - minEv).toFloat() / span) * 100f).coerceIn(0f, 100f)
                        binding.txtSliderValue.text = String.format("%+.1f", cameraController.evSteps * (caps?.evStep ?: 0.33f))
                    }
                    ProParam.MF -> {
                        val pct = (cameraController.manualFocusNormalized * 100f).coerceIn(0f, 100f)
                        binding.drawerSlider.value = pct
                        binding.txtSliderValue.text = if (pct < 8f) "∞" else if (pct > 92f) "MACRO" else "${pct.toInt()}%"
                    }
                    ProParam.ISO -> {
                        val idx = CameraStops.isoValues.indexOf(cameraController.isoValue).coerceAtLeast(0)
                        binding.drawerSlider.value = (idx.toFloat() / (CameraStops.isoValues.size - 1)) * 100f
                        binding.txtSliderValue.text = CameraStops.formatIso(cameraController.isoValue)
                    }
                    ProParam.SHUTTER -> {
                        val idx = CameraStops.shutterNs.indexOf(cameraController.shutterNs).coerceAtLeast(0)
                        binding.drawerSlider.value = (idx.toFloat() / (CameraStops.shutterNs.size - 1)) * 100f
                        binding.txtSliderValue.text = CameraStops.formatShutter(cameraController.shutterNs)
                    }
                    ProParam.WB -> {
                        val idx = cameraController.wbPreset.ordinal
                        binding.drawerSlider.value = (idx.toFloat() / (WbPreset.values().size - 1)) * 100f
                        binding.txtSliderValue.text = cameraController.wbPreset.label
                    }
                }
            }
            DrawerType.GRADE -> {
                binding.txtSliderLabel.text = activeGradeParam.label
                val sliderVal = when (activeGradeParam) {
                    GradeParam.EXP -> gradeState.exposure * 50f + 50f
                    GradeParam.CON -> gradeState.contrast * 50f + 50f
                    GradeParam.HIGH -> gradeState.highlights * 50f + 50f
                    GradeParam.SHAD -> gradeState.shadows * 50f + 50f
                    GradeParam.SAT -> gradeState.saturation * 50f + 50f
                    GradeParam.VIB -> gradeState.vibrance * 50f + 50f
                    GradeParam.TEMP -> gradeState.temperature * 50f + 50f
                    GradeParam.TINT -> gradeState.tint * 50f + 50f
                    GradeParam.CLR -> gradeState.clarity * 100f
                    GradeParam.VIG -> gradeState.vignette * 100f
                    GradeParam.GRAIN -> gradeState.grain * 100f
                }
                binding.drawerSlider.value = sliderVal.coerceIn(0f, 100f)
                binding.txtSliderValue.text = when (activeGradeParam) {
                    GradeParam.CLR, GradeParam.VIG, GradeParam.GRAIN -> "${sliderVal.toInt()}%"
                    else -> formatSigned((sliderVal - 50f) / 50f)
                }
            }
            DrawerType.NONE -> Unit
        }
        suppressingSlider = false
    }

    private fun addChip(parent: LinearLayout, text: String, selected: Boolean, onClick: () -> Unit) {
        val tv = TextView(this).apply {
            this.text = text
            textSize = 10f
            typeface = android.graphics.Typeface.MONOSPACE
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            gravity = Gravity.CENTER
            setTextColor(
                ContextCompat.getColor(
                    context,
                    if (selected) R.color.accent_amber else R.color.text_secondary
                )
            )
            setBackgroundResource(if (selected) R.drawable.bg_hud_pill_active else R.drawable.bg_hud_pill)
            setPadding(dp(11), dp(6), dp(11), dp(6))
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                dp(30)
            ).apply {
                marginEnd = dp(6)
            }
            layoutParams = lp
            setOnClickListener {
                tick(this)
                onClick()
            }
        }
        parent.addView(tv)
    }

    private fun addLutChip(parent: LinearLayout, lut: LutPreset, selected: Boolean, onClick: () -> Unit) {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundResource(if (selected) R.drawable.bg_preset_card_active else R.drawable.bg_preset_card)
            setPadding(dp(10), dp(6), dp(10), dp(6))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                dp(46)
            ).apply { marginEnd = dp(7) }
            setOnClickListener {
                tick(this)
                onClick()
            }
        }
        val swatch = View(this).apply {
            setBackgroundColor(lut.badgeColorHex)
            layoutParams = LinearLayout.LayoutParams(dp(26), dp(5)).apply { bottomMargin = dp(4) }
        }
        val tv = TextView(this).apply {
            text = lut.label
            textSize = 10f
            typeface = android.graphics.Typeface.MONOSPACE
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setTextColor(
                if (selected) ContextCompat.getColor(context, R.color.accent_amber)
                else Color.WHITE
            )
        }
        container.addView(swatch)
        container.addView(tv)
        parent.addView(container)
    }

    private fun startCaptureSequence() {
        if (timerSeconds > 0) {
            binding.txtCountdown.visibility = View.VISIBLE
            countdownTimer?.cancel()
            countdownTimer = object : CountDownTimer(timerSeconds * 1000L, 1000L) {
                override fun onTick(ms: Long) {
                    binding.txtCountdown.text = ((ms + 999) / 1000).toString()
                }
                override fun onFinish() {
                    binding.txtCountdown.visibility = View.GONE
                    triggerStabilizedCapture()
                }
            }.start()
        } else {
            triggerStabilizedCapture()
        }
    }

    private fun triggerStabilizedCapture() {
        isCapturing = true
        binding.btnShutter.isCapturing = true
        binding.btnShutter.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)

        if (steadyModeEnabled && stabilitySensor.currentStability < 0.72f) {
            showStatus("STABILIZING SHOT...", 900L)
            stabilitySensor.awaitSteadyMoment(maxWaitMs = 900L) {
                executeCapture()
            }
        } else {
            executeCapture()
        }
    }

    private fun executeCapture() {
        // Quick shutter flash visual feedback
        binding.shutterFlash.alpha = 0.85f
        binding.shutterFlash.animate().alpha(0f).setDuration(190L).start()

        val burstCount = when {
            currentMode == CameraMode.NIGHT -> 3
            steadyModeEnabled && currentMode != CameraMode.PRO -> 2
            else -> 1
        }
        val snapshotGrade = gradeState.copy()
        val mirrorFront = isFrontCamera

        cameraController.captureStill(
            burstCount = burstCount,
            onFramesReady = { frames, sensorOrient ->
                lifecycleScope.launch {
                    try {
                        withContext(Dispatchers.Main) {
                            showStatus(
                                if (snapshotGrade.bokehMode == BokehMode.AUTO_SUBJECT) "AI BOKEH & GRADING..."
                                else "DEVELOPING DSLR...",
                                1500L
                            )
                        }
                        val stacked = DslrImageProcessor.stackBurstFrames(
                            frames = frames,
                            sensorOrientation = sensorOrient,
                            mirrorHorizontal = mirrorFront,
                            maxDimension = 2560
                        )
                        val processed = DslrImageProcessor.processPhoto(
                            source = stacked,
                            grade = snapshotGrade,
                            computeMaskIfNeeded = (snapshotGrade.bokehMode == BokehMode.AUTO_SUBJECT)
                        )
                        val uri = MediaSaver.saveJpeg(this@MainActivity, processed, quality = 95)
                        val thumb = Bitmap.createScaledBitmap(processed, 140, 140, true)
                        if (stacked !== processed) stacked.recycle()

                        withContext(Dispatchers.Main) {
                            if (uri != null) {
                                lastSavedUri = uri
                                binding.imgLastThumb.setImageBitmap(thumb)
                                binding.imgLastThumb.setPadding(0, 0, 0, 0)
                                showStatus("SAVED · DCIM/LuminaDSLR", 1400L)
                            } else {
                                Toast.makeText(this@MainActivity, "Failed to save photo", Toast.LENGTH_SHORT).show()
                            }
                            isCapturing = false
                            binding.btnShutter.isCapturing = false
                        }
                        processed.recycle()
                    } catch (e: Exception) {
                        withContext(Dispatchers.Main) {
                            isCapturing = false
                            binding.btnShutter.isCapturing = false
                            Toast.makeText(this@MainActivity, "Error: ${e.message}", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            },
            onRawReady = { dngBytes, result, chars ->
                val rawSize = cameraController.currentRawSize ?: return@captureStill
                lifecycleScope.launch {
                    MediaSaver.saveRawDng(this@MainActivity, dngBytes, rawSize, result, chars)
                }
            }
        )
    }

    // Camera2Controller callbacks
    override fun onCameraOpened(caps: CameraCapabilities, previewSize: Size) {
        runOnUiThread {
            glRenderer.setCameraGeometry(previewSize.width, previewSize.height, caps.isFront)
            val oisTag = if (caps.supportsOis) "OIS" else if (caps.supportsEis) "EIS" else "SW"
            val rawTag = if (caps.supportsRaw) "RAW OK" else "JPG"
            showStatus("$oisTag · ${caps.hardwareLevelLabel()} · $rawTag", 1500L)
        }
    }

    override fun onTelemetry(telemetry: LiveTelemetry) {
        runOnUiThread {
            val isoStr = "ISO ${telemetry.iso}"
            val shStr = CameraStops.formatShutter(telemetry.exposureTimeNs)
            val fStr = CameraStops.formatAperture(gradeState.apertureF)
            val oisStr = if (cameraController.capabilities?.supportsOis == true) " · OIS" else ""
            val lockStr = if (telemetry.aeLocked) " · LOCK" else ""
            binding.txtTelemetry.text = "$isoStr · $shStr · $fStr$oisStr$lockStr"
        }
    }

    override fun onFocusResult(locked: Boolean, success: Boolean) {
        runOnUiThread {
            binding.hudOverlay.invalidate()
        }
    }

    override fun onError(message: String) {
        runOnUiThread {
            isCapturing = false
            binding.btnShutter.isCapturing = false
            Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
        }
    }

    // StabilitySensor callback
    override fun onSensorUpdate(rollDeg: Float, pitchDeg: Float, stability: Float, isLevel: Boolean) {
        binding.hudOverlay.updateHorizon(rollDeg, isLevel, stability)
        binding.btnShutter.stability = stability
    }

    private fun openCameraIfReady() {
        val st = activeSurfaceTexture ?: return
        if (!hasCameraPermission()) return
        cameraController.openCamera(st, aspectRatio, isFrontCamera)
    }

    private fun hasCameraPermission(): Boolean {
        return ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
    }

    private fun requestPermissions() {
        val perms = mutableListOf(Manifest.permission.CAMERA)
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
            perms.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }
        permissionLauncher.launch(perms.toTypedArray())
    }

    private fun showStatus(msg: String, durationMs: Long) {
        binding.txtStatusToast.text = msg
        binding.txtStatusToast.visibility = View.VISIBLE
        binding.txtStatusToast.removeCallbacks(hideToastRunnable)
        binding.txtStatusToast.postDelayed(hideToastRunnable, durationMs)
    }

    private val hideToastRunnable = Runnable {
        binding.txtStatusToast.visibility = View.GONE
    }

    private fun formatSigned(v: Float): String {
        val pct = (v * 100f).roundToInt()
        return if (pct > 0) "+$pct" else "$pct"
    }

    private fun tick(view: View) {
        view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).roundToInt()

    private fun CameraCapabilities.hardwareLevelLabel(): String = when (hardwareLevel) {
        android.hardware.camera2.CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_3 -> "L3 PRO"
        android.hardware.camera2.CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_FULL -> "FULL PRO"
        android.hardware.camera2.CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED -> "LIMITED"
        else -> "STD"
    }

    override fun onResume() {
        super.onResume()
        binding.glView.onResume()
        stabilitySensor.start()
        if (hasCameraPermission() && activeSurfaceTexture != null) {
            openCameraIfReady()
        }
    }

    override fun onPause() {
        countdownTimer?.cancel()
        stabilitySensor.stop()
        cameraController.closeCamera()
        binding.glView.onPause()
        super.onPause()
    }

    override fun onDestroy() {
        cameraController.shutdownThread()
        glRenderer.release()
        super.onDestroy()
    }
}
