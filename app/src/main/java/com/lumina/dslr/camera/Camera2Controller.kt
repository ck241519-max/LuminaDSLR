package com.lumina.dslr.camera

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.*
import android.hardware.camera2.params.MeteringRectangle
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Range
import android.util.Size
import android.view.Surface
import com.lumina.dslr.model.AspectRatioMode
import com.lumina.dslr.model.FlashMode
import com.lumina.dslr.model.WbPreset
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

data class CameraCapabilities(
    val cameraId: String,
    val isFront: Boolean,
    val sensorOrientation: Int,
    val isoRange: Range<Int>?,
    val exposureTimeRange: Range<Long>?,
    val evRange: Range<Int>,
    val evStep: Float,
    val minFocusDistance: Float,
    val supportsManualFocus: Boolean,
    val supportsManualExposure: Boolean,
    val supportsOis: Boolean,
    val supportsEis: Boolean,
    val supportsRaw: Boolean,
    val hasFlash: Boolean,
    val maxZoom: Float,
    val focalLengthMm: Float,
    val activeArray: Rect?,
    val hardwareLevel: Int
)

data class LiveTelemetry(
    val iso: Int,
    val exposureTimeNs: Long,
    val focusDistanceDiopters: Float,
    val focalLengthMm: Float,
    val aeLocked: Boolean,
    val afLocked: Boolean
)

class Camera2Controller(private val context: Context) {

    interface Callbacks {
        fun onCameraOpened(caps: CameraCapabilities, previewSize: Size)
        fun onTelemetry(telemetry: LiveTelemetry)
        fun onFocusResult(locked: Boolean, success: Boolean)
        fun onError(message: String)
    }

    var callbacks: Callbacks? = null

    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private var bgThread: HandlerThread? = null
    private var bgHandler: Handler? = null

    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var previewSurface: Surface? = null
    private var previewTexture: SurfaceTexture? = null
    private var jpegReader: ImageReader? = null
    private var rawReader: ImageReader? = null

    var capabilities: CameraCapabilities? = null
        private set

    private var currentLensFacing = CameraCharacteristics.LENS_FACING_BACK
    private var currentAspect = AspectRatioMode.RATIO_4_3
    private var selectedPreviewSize = Size(1440, 1080)
    private var selectedJpegSize = Size(4032, 3024)
    private var selectedRawSize: Size? = null
    val currentRawSize: Size? get() = selectedRawSize

    // Manual & Pro Controls state
    var isoValue: Int = 0                 // 0 = AUTO
    var shutterNs: Long = 0L              // 0 = AUTO
    var evSteps: Int = 0
    var wbPreset: WbPreset = WbPreset.AUTO
    var flashMode: FlashMode = FlashMode.OFF
    var manualFocusActive: Boolean = false
    var manualFocusNormalized: Float = 0.5f // 0 = infinity, 1 = macro
    var zoomRatio: Float = 1.0f
    var rawEnabled: Boolean = false
    var afAeLocked: Boolean = false

    private var latestCharacteristics: CameraCharacteristics? = null
    private var latestCaptureResult: TotalCaptureResult? = null
    private var lastTelemetryMs = 0L

    // Capture callbacks
    private val pendingBurstFrames = mutableListOf<ByteArray>()
    private var burstExpected = 1
    private var burstCallback: ((List<ByteArray>, Int) -> Unit)? = null
    private var rawCallback: ((ByteArray, TotalCaptureResult, CameraCharacteristics) -> Unit)? = null
    private var lastRawBytes: ByteArray? = null
    private var lastRawResult: TotalCaptureResult? = null

    private var previewRequestBuilder: CaptureRequest.Builder? = null

    private fun ensureBackgroundThread() {
        if (bgThread == null) {
            bgThread = HandlerThread("LuminaCamera2Thread").apply { start() }
            bgHandler = Handler(bgThread!!.looper)
        }
    }

    fun shutdownThread() {
        closeCamera()
        bgThread?.quitSafely()
        try {
            bgThread?.join(500)
        } catch (_: InterruptedException) {}
        bgThread = null
        bgHandler = null
    }

    fun findCameraId(lensFacing: Int): String? {
        return try {
            cameraManager.cameraIdList.firstOrNull { id ->
                val chars = cameraManager.getCameraCharacteristics(id)
                chars.get(CameraCharacteristics.LENS_FACING) == lensFacing
            } ?: cameraManager.cameraIdList.firstOrNull()
        } catch (_: Exception) {
            null
        }
    }

    @SuppressLint("MissingPermission")
    fun openCamera(surfaceTexture: SurfaceTexture, aspect: AspectRatioMode, front: Boolean) {
        ensureBackgroundThread()
        closeCamera()
        this.previewTexture = surfaceTexture
        this.currentAspect = aspect
        this.currentLensFacing = if (front) {
            CameraCharacteristics.LENS_FACING_FRONT
        } else {
            CameraCharacteristics.LENS_FACING_BACK
        }

        val cameraId = findCameraId(currentLensFacing) ?: run {
            callbacks?.onError("No camera found on this device")
            return
        }

        try {
            val chars = cameraManager.getCameraCharacteristics(cameraId)
            latestCharacteristics = chars
            val caps = readCapabilities(cameraId, chars)
            capabilities = caps

            val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            if (map == null) {
                callbacks?.onError("Camera stream map unavailable")
                return
            }

            selectedPreviewSize = choosePreviewSize(map.getOutputSizes(SurfaceTexture::class.java), aspect)
            selectedJpegSize = chooseBestJpegSize(map.getOutputSizes(ImageFormat.JPEG), aspect)
            selectedRawSize = if (caps.supportsRaw) {
                map.getOutputSizes(ImageFormat.RAW_SENSOR)?.maxByOrNull { it.width * it.height }
            } else null

            surfaceTexture.setDefaultBufferSize(selectedPreviewSize.width, selectedPreviewSize.height)
            previewSurface = Surface(surfaceTexture)

            jpegReader = ImageReader.newInstance(
                selectedJpegSize.width,
                selectedJpegSize.height,
                ImageFormat.JPEG,
                5
            ).apply {
                setOnImageAvailableListener({ reader ->
                    val img = reader.acquireNextImage() ?: return@setOnImageAvailableListener
                    try {
                        val buffer = img.planes[0].buffer
                        val bytes = ByteArray(buffer.remaining())
                        buffer.get(bytes)
                        synchronized(pendingBurstFrames) {
                            pendingBurstFrames.add(bytes)
                            if (pendingBurstFrames.size >= burstExpected) {
                                val out = pendingBurstFrames.toList()
                                pendingBurstFrames.clear()
                                val cb = burstCallback
                                burstCallback = null
                                cb?.invoke(out, caps.sensorOrientation)
                            }
                        }
                    } finally {
                        img.close()
                    }
                }, bgHandler)
            }

            if (caps.supportsRaw && selectedRawSize != null && rawEnabled) {
                rawReader = ImageReader.newInstance(
                    selectedRawSize!!.width,
                    selectedRawSize!!.height,
                    ImageFormat.RAW_SENSOR,
                    2
                ).apply {
                    setOnImageAvailableListener({ reader ->
                        val img = reader.acquireNextImage() ?: return@setOnImageAvailableListener
                        try {
                            val buf = img.planes[0].buffer
                            val bytes = ByteArray(buf.remaining())
                            buf.get(bytes)
                            lastRawBytes = bytes
                            tryDispatchRaw()
                        } finally {
                            img.close()
                        }
                    }, bgHandler)
                }
            }

            cameraManager.openCamera(cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    cameraDevice = camera
                    createSession()
                    callbacks?.onCameraOpened(caps, selectedPreviewSize)
                }

                override fun onDisconnected(camera: CameraDevice) {
                    camera.close()
                    cameraDevice = null
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    camera.close()
                    cameraDevice = null
                    callbacks?.onError("Camera error ($error)")
                }
            }, bgHandler)

        } catch (e: Exception) {
            callbacks?.onError("Failed to open camera: ${e.message}")
        }
    }

    private fun readCapabilities(cameraId: String, chars: CameraCharacteristics): CameraCapabilities {
        val hwLevel = chars.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)
            ?: CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY
        val isFront = chars.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_FRONT
        val sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        val isoRange = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
        val exposureRange = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
        val evRange = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE) ?: Range(0, 0)
        val evStepRational = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)
        val evStep = evStepRational?.toFloat() ?: 0.33f
        val minFocus = chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
        val afModes = chars.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES) ?: IntArray(0)
        val supportsManualFocus = minFocus > 0f && afModes.contains(CaptureRequest.CONTROL_AF_MODE_OFF)
        val capsArr = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: IntArray(0)
        val supportsManualExposure = capsArr.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR)
            && isoRange != null && exposureRange != null
        val supportsRaw = capsArr.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW)
        val oisModes = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION) ?: IntArray(0)
        val eisModes = chars.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES) ?: IntArray(0)
        val hasFlash = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
        val maxZoom = chars.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 1f
        val focalLengths = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
        val focal = focalLengths?.firstOrNull() ?: 4.5f
        val activeArray = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)

        return CameraCapabilities(
            cameraId = cameraId,
            isFront = isFront,
            sensorOrientation = sensorOrientation,
            isoRange = isoRange,
            exposureTimeRange = exposureRange,
            evRange = evRange,
            evStep = evStep,
            minFocusDistance = minFocus,
            supportsManualFocus = supportsManualFocus,
            supportsManualExposure = supportsManualExposure,
            supportsOis = oisModes.contains(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON),
            supportsEis = eisModes.contains(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON),
            supportsRaw = supportsRaw,
            hasFlash = hasFlash,
            maxZoom = max(1f, min(maxZoom, 8f)),
            focalLengthMm = focal,
            activeArray = activeArray,
            hardwareLevel = hwLevel
        )
    }

    private fun choosePreviewSize(sizes: Array<Size>?, aspect: AspectRatioMode): Size {
        if (sizes.isNullOrEmpty()) return Size(1280, 960)
        val targetRatio = 1f / aspect.ratio // sensor landscape ratio (e.g. 4/3)
        val filtered = sizes.filter {
            val r = it.width.toFloat() / it.height.toFloat()
            abs(r - targetRatio) < 0.08f && it.width <= 1920 && it.height <= 1440
        }
        return filtered.maxByOrNull { it.width * it.height }
            ?: sizes.filter { it.width <= 1920 }.maxByOrNull { it.width * it.height }
            ?: sizes.first()
    }

    private fun chooseBestJpegSize(sizes: Array<Size>?, aspect: AspectRatioMode): Size {
        if (sizes.isNullOrEmpty()) return Size(3264, 2448)
        val targetRatio = 1f / aspect.ratio
        // Keep max resolution reasonable (~12-16MP) for crisp DSLR output & fast bokeh/color grading
        val matched = sizes.filter {
            val r = it.width.toFloat() / it.height.toFloat()
            abs(r - targetRatio) < 0.08f && it.width * it.height <= 16_500_000L
        }
        return matched.maxByOrNull { it.width * it.height }
            ?: sizes.filter { it.width * it.height <= 16_500_000L }.maxByOrNull { it.width * it.height }
            ?: sizes.first()
    }

    private fun createSession() {
        val device = cameraDevice ?: return
        val pSurface = previewSurface ?: return
        val jReader = jpegReader ?: return

        val surfaces = mutableListOf(pSurface, jReader.surface)
        rawReader?.let { surfaces.add(it.surface) }

        try {
            previewRequestBuilder = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(pSurface)
            }
            @Suppress("DEPRECATION")
            device.createCaptureSession(surfaces, object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    captureSession = session
                    updatePreviewRequest()
                }

                override fun onConfigureFailed(session: CameraCaptureSession) {
                    callbacks?.onError("Failed to configure camera preview")
                }
            }, bgHandler)
        } catch (e: Exception) {
            callbacks?.onError("Session error: ${e.message}")
        }
    }

    fun updatePreviewRequest() {
        val session = captureSession ?: return
        val builder = previewRequestBuilder ?: return
        applyCommonControls(builder, isCapture = false)
        try {
            session.setRepeatingRequest(builder.build(), previewCaptureCallback, bgHandler)
        } catch (_: Exception) {
        }
    }

    private fun applyCommonControls(builder: CaptureRequest.Builder, isCapture: Boolean) {
        val caps = capabilities ?: return

        // Hardware Stabilization (OIS + EIS)
        if (caps.supportsOis) {
            builder.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON)
        }
        if (caps.supportsEis) {
            builder.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON)
        }

        // High-quality edge sharpening & noise reduction
        if (isCapture) {
            builder.set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_HIGH_QUALITY)
            builder.set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY)
            builder.set(CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE, CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE_HIGH_QUALITY)
            builder.set(CaptureRequest.JPEG_QUALITY, 96.toByte())
        } else {
            builder.set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_FAST)
            builder.set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_FAST)
        }

        // Manual Focus vs Continuous Auto Focus
        if (manualFocusActive && caps.supportsManualFocus) {
            builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
            // manualFocusNormalized: 0 = infinity (0 diopters), 1 = closest macro (minFocusDistance)
            val diopters = (manualFocusNormalized.coerceIn(0f, 1f) * caps.minFocusDistance)
            builder.set(CaptureRequest.LENS_FOCUS_DISTANCE, diopters)
        } else {
            builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
        }

        // White Balance Preset
        val awbMode = when (wbPreset) {
            WbPreset.AUTO -> CaptureRequest.CONTROL_AWB_MODE_AUTO
            WbPreset.DAYLIGHT -> CaptureRequest.CONTROL_AWB_MODE_DAYLIGHT
            WbPreset.CLOUDY -> CaptureRequest.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT
            WbPreset.SHADE -> CaptureRequest.CONTROL_AWB_MODE_SHADE
            WbPreset.TUNGSTEN -> CaptureRequest.CONTROL_AWB_MODE_INCANDESCENT
            WbPreset.FLUORESCENT -> CaptureRequest.CONTROL_AWB_MODE_FLUORESCENT
        }
        builder.set(CaptureRequest.CONTROL_AWB_MODE, awbMode)

        // Exposure: Manual ISO / Shutter vs Auto AE
        val wantManual = (isoValue > 0 || shutterNs > 0L) && caps.supportsManualExposure
        if (wantManual) {
            builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
            val targetIso = if (isoValue > 0) isoValue else (latestCaptureResult?.get(CaptureResult.SENSOR_SENSITIVITY) ?: 200)
            val targetShutter = if (shutterNs > 0L) shutterNs else (latestCaptureResult?.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 8_000_000L)
            caps.isoRange?.let { builder.set(CaptureRequest.SENSOR_SENSITIVITY, targetIso.coerceIn(it.lower, it.upper)) }
            caps.exposureTimeRange?.let { builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, targetShutter.coerceIn(it.lower, it.upper)) }
            builder.set(CaptureRequest.SENSOR_FRAME_DURATION, 33_333_333L)
            // Keep torch if explicitly enabled
            if (caps.hasFlash && flashMode == FlashMode.TORCH) {
                builder.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_TORCH)
            } else {
                builder.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_OFF)
            }
        } else {
            val clampedEv = evSteps.coerceIn(caps.evRange.lower, caps.evRange.upper)
            builder.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, clampedEv)
            if (caps.hasFlash) {
                when (flashMode) {
                    FlashMode.OFF -> {
                        builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                        builder.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_OFF)
                    }
                    FlashMode.AUTO -> {
                        builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON_AUTO_FLASH)
                        builder.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_OFF)
                    }
                    FlashMode.ON -> {
                        builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON_ALWAYS_FLASH)
                        builder.set(CaptureRequest.FLASH_MODE, if (isCapture) CaptureRequest.FLASH_MODE_SINGLE else CaptureRequest.FLASH_MODE_OFF)
                    }
                    FlashMode.TORCH -> {
                        builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                        builder.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_TORCH)
                    }
                }
            } else {
                builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
            }
        }

        builder.set(CaptureRequest.CONTROL_AE_LOCK, afAeLocked)

        // Zoom
        val clampedZoom = zoomRatio.coerceIn(1f, caps.maxZoom)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            builder.set(CaptureRequest.CONTROL_ZOOM_RATIO, clampedZoom)
        } else {
            caps.activeArray?.let { active ->
                val cropW = (active.width() / clampedZoom).toInt()
                val cropH = (active.height() / clampedZoom).toInt()
                val left = (active.width() - cropW) / 2
                val top = (active.height() - cropH) / 2
                builder.set(CaptureRequest.SCALER_CROP_REGION, Rect(left, top, left + cropW, top + cropH))
            }
        }
    }

    private val previewCaptureCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(
            session: CameraCaptureSession,
            request: CaptureRequest,
            result: TotalCaptureResult
        ) {
            latestCaptureResult = result
            val now = System.currentTimeMillis()
            if (now - lastTelemetryMs > 180L) {
                lastTelemetryMs = now
                val iso = result.get(CaptureResult.SENSOR_SENSITIVITY) ?: isoValue.takeIf { it > 0 } ?: 100
                val exp = result.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: shutterNs.takeIf { it > 0L } ?: 8_000_000L
                val fd = result.get(CaptureResult.LENS_FOCUS_DISTANCE) ?: 0f
                val fl = result.get(CaptureResult.LENS_FOCAL_LENGTH) ?: capabilities?.focalLengthMm ?: 4.5f
                val afState = result.get(CaptureResult.CONTROL_AF_STATE)
                val afLocked = afState == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED
                callbacks?.onTelemetry(LiveTelemetry(iso, exp, fd, fl, afAeLocked, afLocked))
            }
        }
    }

    fun triggerTapFocus(normX: Float, normY: Float, lockAfAe: Boolean = false) {
        val session = captureSession ?: return
        val builder = previewRequestBuilder ?: return
        val caps = capabilities ?: return
        val active = caps.activeArray ?: return

        manualFocusActive = false
        afAeLocked = lockAfAe

        // Map portrait view coords (0..1) into sensor coords based on orientation
        val sx: Float
        val sy: Float
        when (caps.sensorOrientation) {
            90 -> {
                sx = normY
                sy = if (caps.isFront) normX else (1f - normX)
            }
            270 -> {
                sx = 1f - normY
                sy = if (caps.isFront) (1f - normX) else normX
            }
            else -> {
                sx = if (caps.isFront) (1f - normX) else normX
                sy = normY
            }
        }

        val halfSize = (min(active.width(), active.height()) * 0.08f).toInt().coerceAtLeast(80)
        val cx = (sx * active.width()).toInt().coerceIn(halfSize, active.width() - halfSize)
        val cy = (sy * active.height()).toInt().coerceIn(halfSize, active.height() - halfSize)
        val rect = Rect(cx - halfSize, cy - halfSize, cx + halfSize, cy + halfSize)
        val metering = arrayOf(MeteringRectangle(rect, MeteringRectangle.METERING_WEIGHT_MAX))

        builder.set(CaptureRequest.CONTROL_AF_REGIONS, metering)
        builder.set(CaptureRequest.CONTROL_AE_REGIONS, metering)
        builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
        builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_START)
        if (lockAfAe) {
            builder.set(CaptureRequest.CONTROL_AE_LOCK, true)
        } else {
            builder.set(CaptureRequest.CONTROL_AE_LOCK, false)
        }

        try {
            session.capture(builder.build(), object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(
                    session: CameraCaptureSession,
                    request: CaptureRequest,
                    result: TotalCaptureResult
                ) {
                    val state = result.get(CaptureResult.CONTROL_AF_STATE)
                    val ok = state == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED ||
                        state == CaptureResult.CONTROL_AF_STATE_PASSIVE_FOCUSED
                    callbacks?.onFocusResult(lockAfAe, ok)
                }
            }, bgHandler)
            builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_IDLE)
            if (!lockAfAe) {
                // Return to continuous picture shortly after lock feedback
                bgHandler?.postDelayed({
                    if (!manualFocusActive && !afAeLocked) {
                        updatePreviewRequest()
                    }
                }, 2200L)
            } else {
                session.setRepeatingRequest(builder.build(), previewCaptureCallback, bgHandler)
            }
        } catch (_: Exception) {
        }
    }

    /**
     * Captures either 1 crisp full-res frame or a multi-frame burst (e.g. 3 frames)
     * for Super Steady noise reduction & dynamic range stacking.
     */
    fun captureStill(
        burstCount: Int = 1,
        onFramesReady: (frames: List<ByteArray>, sensorOrientation: Int) -> Unit,
        onRawReady: ((dngBytes: ByteArray, result: TotalCaptureResult, chars: CameraCharacteristics) -> Unit)? = null
    ) {
        val device = cameraDevice ?: return
        val session = captureSession ?: return
        val jReader = jpegReader ?: return

        val clampedBurst = burstCount.coerceIn(1, 3)
        synchronized(pendingBurstFrames) {
            pendingBurstFrames.clear()
            burstExpected = clampedBurst
            burstCallback = onFramesReady
        }
        rawCallback = onRawReady
        lastRawBytes = null
        lastRawResult = null

        try {
            val requests = mutableListOf<CaptureRequest>()
            for (i in 0 until clampedBurst) {
                val reqBuilder = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                    addTarget(jReader.surface)
                    if (i == 0 && rawEnabled && rawReader != null && onRawReady != null) {
                        addTarget(rawReader!!.surface)
                    }
                    applyCommonControls(this, isCapture = true)
                    // Keep AF locked cleanly for burst consistency
                    if (clampedBurst > 1) {
                        set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                    }
                }
                requests.add(reqBuilder.build())
            }

            if (clampedBurst == 1) {
                session.capture(requests[0], object : CameraCaptureSession.CaptureCallback() {
                    override fun onCaptureCompleted(
                        session: CameraCaptureSession,
                        request: CaptureRequest,
                        result: TotalCaptureResult
                    ) {
                        lastRawResult = result
                        tryDispatchRaw()
                    }
                }, bgHandler)
            } else {
                session.captureBurst(requests, object : CameraCaptureSession.CaptureCallback() {
                    override fun onCaptureCompleted(
                        session: CameraCaptureSession,
                        request: CaptureRequest,
                        result: TotalCaptureResult
                    ) {
                        if (lastRawResult == null) {
                            lastRawResult = result
                            tryDispatchRaw()
                        }
                    }
                }, bgHandler)
            }
        } catch (e: Exception) {
            callbacks?.onError("Capture failed: ${e.message}")
            burstCallback = null
        }
    }

    private fun tryDispatchRaw() {
        val bytes = lastRawBytes ?: return
        val res = lastRawResult ?: return
        val chars = latestCharacteristics ?: return
        val cb = rawCallback ?: return
        rawCallback = null
        lastRawBytes = null
        lastRawResult = null
        cb.invoke(bytes, res, chars)
    }

    fun closeCamera() {
        try {
            captureSession?.close()
            captureSession = null
        } catch (_: Exception) {}
        try {
            cameraDevice?.close()
            cameraDevice = null
        } catch (_: Exception) {}
        try {
            jpegReader?.close()
            jpegReader = null
        } catch (_: Exception) {}
        try {
            rawReader?.close()
            rawReader = null
        } catch (_: Exception) {}
        try {
            previewSurface?.release()
            previewSurface = null
        } catch (_: Exception) {}
    }
}
