package com.lumina.dslr

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Matrix
import android.net.Uri
import android.os.Bundle
import android.view.HapticFeedbackConstants
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.exifinterface.media.ExifInterface
import androidx.lifecycle.lifecycleScope
import com.lumina.dslr.databinding.ActivityStudioEditorBinding
import com.lumina.dslr.model.*
import com.lumina.dslr.processing.DslrImageProcessor
import com.lumina.dslr.processing.MediaSaver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Post-capture DSLR Studio Editor:
 * Re-adjust AI Subject Bokeh f-stop, Background Color Pop/Moody/Golden/Teal,
 * 10 Cinema Film LUTs, and 11 manual color grading sliders on any photo!
 */
class StudioEditorActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_IMAGE_URI = "extra_image_uri"
    }

    private lateinit var binding: ActivityStudioEditorBinding
    private var fullSourceBitmap: Bitmap? = null
    private var previewSourceBitmap: Bitmap? = null
    private var lastRenderedBitmap: Bitmap? = null
    private var cachedSubjectMask: DslrImageProcessor.SubjectMaskData? = null

    private val gradeState = GradeState(
        bokehMode = BokehMode.AUTO_SUBJECT,
        apertureF = 2.0f
    )

    private enum class Tab { BOKEH, BG_COLOR, LUT, GRADE }
    private var activeTab = Tab.BOKEH

    private enum class EditGradeParam(val label: String) {
        EXP("EXP"), CON("CON"), HIGH("HIGH"), SHAD("SHAD"),
        SAT("SAT"), VIB("VIB"), TEMP("TEMP"), TINT("TINT"),
        CLR("CLR"), VIG("VIG"), GRAIN("GRAIN")
    }
    private var activeGradeParam = EditGradeParam.EXP
    private var suppressingSlider = false
    private var renderJob: Job? = null

    private val galleryPicker = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) {
            loadImageUri(uri)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityStudioEditorBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.btnBack.setOnClickListener { finish() }
        binding.btnOpenGallery.setOnClickListener { galleryPicker.launch("image/*") }

        binding.tabBokeh.setOnClickListener { activeTab = Tab.BOKEH; refreshUi() }
        binding.tabBgColor.setOnClickListener { activeTab = Tab.BG_COLOR; refreshUi() }
        binding.tabLut.setOnClickListener { activeTab = Tab.LUT; refreshUi() }
        binding.tabGrade.setOnClickListener { activeTab = Tab.GRADE; refreshUi() }

        // Hold to compare original untouched photo
        binding.btnCompareEdit.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    previewSourceBitmap?.let { binding.imgPreview.setImageBitmap(it) }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    lastRenderedBitmap?.let { binding.imgPreview.setImageBitmap(it) }
                    true
                }
                else -> false
            }
        }

        // Tap anywhere on preview to move Bokeh/Color focus center
        binding.imgPreview.setOnTouchListener { v, event ->
            if (event.action == MotionEvent.ACTION_UP && previewSourceBitmap != null) {
                val nx = (event.x / v.width.toFloat().coerceAtLeast(1f)).coerceIn(0f, 1f)
                val ny = (event.y / v.height.toFloat().coerceAtLeast(1f)).coerceIn(0f, 1f)
                gradeState.focusCenterX = nx
                gradeState.focusCenterY = ny
                v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                scheduleRender()
            }
            true
        }

        binding.btnSaveEdit.setOnClickListener { saveHighResEdit() }

        setupSliders()
        refreshUi()

        val uriStr = intent.getStringExtra(EXTRA_IMAGE_URI)
        if (!uriStr.isNullOrEmpty()) {
            loadImageUri(Uri.parse(uriStr))
        } else {
            galleryPicker.launch("image/*")
        }
    }

    private fun loadImageUri(uri: Uri) {
        binding.progressRendering.visibility = View.VISIBLE
        binding.txtMaskBadge.text = "LOADING PHOTO..."
        lifecycleScope.launch {
            try {
                val bmp = withContext(Dispatchers.IO) {
                    decodeUriBitmap(uri, 2200)
                } ?: throw IllegalStateException("Unable to read image")

                fullSourceBitmap?.recycle()
                previewSourceBitmap?.recycle()
                fullSourceBitmap = bmp

                val pScale = minOf(1f, 960f / max(bmp.width, bmp.height).toFloat())
                previewSourceBitmap = if (pScale < 0.99f) {
                    Bitmap.createScaledBitmap(
                        bmp,
                        (bmp.width * pScale).toInt().coerceAtLeast(64),
                        (bmp.height * pScale).toInt().coerceAtLeast(64),
                        true
                    )
                } else bmp

                binding.imgPreview.setImageBitmap(previewSourceBitmap)
                binding.txtMaskBadge.text = "DETECTING SUBJECT..."

                cachedSubjectMask = DslrImageProcessor.computeSubjectMask(bmp)
                binding.txtMaskBadge.text = if (cachedSubjectMask != null) {
                    "AI SUBJECT LOCKED"
                } else {
                    "OPTICAL RADIAL BOKEH"
                }
                scheduleRender(immediate = true)
            } catch (e: Exception) {
                binding.progressRendering.visibility = View.GONE
                binding.txtMaskBadge.text = "NO PHOTO"
                Toast.makeText(this@StudioEditorActivity, "Failed to open photo", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun decodeUriBitmap(uri: Uri, maxDim: Int): Bitmap? {
        val optsBounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, optsBounds) }
        var sample = 1
        while (max(optsBounds.outWidth / sample, optsBounds.outHeight / sample) > maxDim) {
            sample *= 2
        }
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val raw = contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
            ?: return null

        val rot = try {
            contentResolver.openInputStream(uri)?.use { input ->
                when (ExifInterface(input).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
                    ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                    ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                    ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                    else -> 0f
                }
            } ?: 0f
        } catch (_: Exception) { 0f }

        if (rot == 0f) return raw
        val m = Matrix().apply { postRotate(rot) }
        val rotated = Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, m, true)
        if (rotated !== raw) raw.recycle()
        return rotated
    }

    private fun refreshUi() {
        binding.tabBokeh.setBackgroundResource(if (activeTab == Tab.BOKEH) R.drawable.bg_hud_pill_active else R.drawable.bg_hud_pill)
        binding.tabBgColor.setBackgroundResource(if (activeTab == Tab.BG_COLOR) R.drawable.bg_hud_pill_active else R.drawable.bg_hud_pill)
        binding.tabLut.setBackgroundResource(if (activeTab == Tab.LUT) R.drawable.bg_hud_pill_active else R.drawable.bg_hud_pill)
        binding.tabGrade.setBackgroundResource(if (activeTab == Tab.GRADE) R.drawable.bg_hud_pill_active else R.drawable.bg_hud_pill)

        binding.studioChipRow.removeAllViews()
        suppressingSlider = true

        when (activeTab) {
            Tab.BOKEH -> {
                BokehMode.values().forEach { bm ->
                    addChip(bm.label, gradeState.bokehMode == bm) {
                        gradeState.bokehMode = bm
                        refreshUi()
                        scheduleRender()
                    }
                }
                binding.txtStudioSliderLabel.text = "APERTURE"
                val idx = CameraStops.apertureStops.indexOfFirst { it >= gradeState.apertureF }.takeIf { it >= 0 } ?: 3
                binding.studioSlider.value = (idx.toFloat() / (CameraStops.apertureStops.size - 1)) * 100f
                binding.txtStudioSliderValue.text = CameraStops.formatAperture(gradeState.apertureF)
                binding.studioSlider2Row.visibility = View.GONE
            }

            Tab.BG_COLOR -> {
                BgColorMode.values().forEach { bg ->
                    addChip(bg.label, gradeState.bgColorMode == bg) {
                        gradeState.bgColorMode = bg
                        when (bg) {
                            BgColorMode.NATURAL -> { gradeState.bgSaturation = 1.0f; gradeState.bgBrightness = 1.0f }
                            BgColorMode.COLOR_POP -> { gradeState.bgSaturation = 0.0f; gradeState.bgBrightness = 0.94f }
                            BgColorMode.MOODY_DARK -> { gradeState.bgSaturation = 0.55f; gradeState.bgBrightness = 0.65f }
                            BgColorMode.GOLDEN -> { gradeState.bgSaturation = 1.15f; gradeState.bgBrightness = 0.95f }
                            BgColorMode.COOL_TEAL -> { gradeState.bgSaturation = 1.05f; gradeState.bgBrightness = 0.88f }
                            BgColorMode.STUDIO_BLUR -> { gradeState.bgSaturation = 0.0f; gradeState.bgBrightness = 0.78f }
                        }
                        refreshUi()
                        scheduleRender()
                    }
                }
                binding.txtStudioSliderLabel.text = "BG COLOR"
                binding.studioSlider.value = ((gradeState.bgSaturation / 1.6f) * 100f).coerceIn(0f, 100f)
                binding.txtStudioSliderValue.text = "${(gradeState.bgSaturation * 100).roundToInt()}%"

                binding.studioSlider2Row.visibility = View.VISIBLE
                binding.txtStudioSlider2Label.text = "BG LIGHT"
                binding.studioSlider2.value = (((gradeState.bgBrightness - 0.35f) / 0.9f) * 100f).coerceIn(0f, 100f)
                binding.txtStudioSlider2Value.text = "${(gradeState.bgBrightness * 100).roundToInt()}%"
            }

            Tab.LUT -> {
                LutPreset.values().forEach { lut ->
                    addLutChip(lut, gradeState.lut == lut) {
                        gradeState.lut = lut
                        refreshUi()
                        scheduleRender()
                    }
                }
                binding.txtStudioSliderLabel.text = "INTENSITY"
                binding.studioSlider.value = (gradeState.lutIntensity * 100f).coerceIn(0f, 100f)
                binding.txtStudioSliderValue.text = "${(gradeState.lutIntensity * 100).roundToInt()}%"
                binding.studioSlider2Row.visibility = View.GONE
            }

            Tab.GRADE -> {
                EditGradeParam.values().forEach { gp ->
                    addChip(gp.label, activeGradeParam == gp) {
                        activeGradeParam = gp
                        refreshUi()
                    }
                }
                binding.txtStudioSliderLabel.text = activeGradeParam.label
                val sv = when (activeGradeParam) {
                    EditGradeParam.EXP -> gradeState.exposure * 50f + 50f
                    EditGradeParam.CON -> gradeState.contrast * 50f + 50f
                    EditGradeParam.HIGH -> gradeState.highlights * 50f + 50f
                    EditGradeParam.SHAD -> gradeState.shadows * 50f + 50f
                    EditGradeParam.SAT -> gradeState.saturation * 50f + 50f
                    EditGradeParam.VIB -> gradeState.vibrance * 50f + 50f
                    EditGradeParam.TEMP -> gradeState.temperature * 50f + 50f
                    EditGradeParam.TINT -> gradeState.tint * 50f + 50f
                    EditGradeParam.CLR -> gradeState.clarity * 100f
                    EditGradeParam.VIG -> gradeState.vignette * 100f
                    EditGradeParam.GRAIN -> gradeState.grain * 100f
                }.coerceIn(0f, 100f)
                binding.studioSlider.value = sv
                binding.txtStudioSliderValue.text = when (activeGradeParam) {
                    EditGradeParam.CLR, EditGradeParam.VIG, EditGradeParam.GRAIN -> "${sv.roundToInt()}%"
                    else -> formatSigned((sv - 50f) / 50f)
                }
                binding.studioSlider2Row.visibility = View.GONE
            }
        }
        suppressingSlider = false
    }

    private fun setupSliders() {
        binding.studioSlider.addOnChangeListener { _, value, fromUser ->
            if (!fromUser || suppressingSlider) return@addOnChangeListener
            when (activeTab) {
                Tab.BOKEH -> {
                    val idx = ((value / 100f) * (CameraStops.apertureStops.size - 1))
                        .roundToInt().coerceIn(0, CameraStops.apertureStops.lastIndex)
                    val fStop = CameraStops.apertureStops[idx]
                    gradeState.apertureF = fStop
                    binding.txtStudioSliderValue.text = CameraStops.formatAperture(fStop)
                }
                Tab.BG_COLOR -> {
                    gradeState.bgSaturation = (value / 100f) * 1.6f
                    binding.txtStudioSliderValue.text = "${(gradeState.bgSaturation * 100).roundToInt()}%"
                }
                Tab.LUT -> {
                    gradeState.lutIntensity = value / 100f
                    binding.txtStudioSliderValue.text = "${value.roundToInt()}%"
                }
                Tab.GRADE -> {
                    val v = (value - 50f) / 50f
                    val u = value / 100f
                    when (activeGradeParam) {
                        EditGradeParam.EXP -> { gradeState.exposure = v; binding.txtStudioSliderValue.text = formatSigned(v) }
                        EditGradeParam.CON -> { gradeState.contrast = v; binding.txtStudioSliderValue.text = formatSigned(v) }
                        EditGradeParam.HIGH -> { gradeState.highlights = v; binding.txtStudioSliderValue.text = formatSigned(v) }
                        EditGradeParam.SHAD -> { gradeState.shadows = v; binding.txtStudioSliderValue.text = formatSigned(v) }
                        EditGradeParam.SAT -> { gradeState.saturation = v; binding.txtStudioSliderValue.text = formatSigned(v) }
                        EditGradeParam.VIB -> { gradeState.vibrance = v; binding.txtStudioSliderValue.text = formatSigned(v) }
                        EditGradeParam.TEMP -> { gradeState.temperature = v; binding.txtStudioSliderValue.text = formatSigned(v) }
                        EditGradeParam.TINT -> { gradeState.tint = v; binding.txtStudioSliderValue.text = formatSigned(v) }
                        EditGradeParam.CLR -> { gradeState.clarity = u; binding.txtStudioSliderValue.text = "${value.roundToInt()}%" }
                        EditGradeParam.VIG -> { gradeState.vignette = u; binding.txtStudioSliderValue.text = "${value.roundToInt()}%" }
                        EditGradeParam.GRAIN -> { gradeState.grain = u; binding.txtStudioSliderValue.text = "${value.roundToInt()}%" }
                    }
                }
            }
            scheduleRender()
        }

        binding.studioSlider2.addOnChangeListener { _, value, fromUser ->
            if (!fromUser || suppressingSlider) return@addOnChangeListener
            if (activeTab == Tab.BG_COLOR) {
                gradeState.bgBrightness = 0.35f + (value / 100f) * 0.9f
                binding.txtStudioSlider2Value.text = "${(gradeState.bgBrightness * 100).roundToInt()}%"
                scheduleRender()
            }
        }
    }

    private fun scheduleRender(immediate: Boolean = false) {
        val src = previewSourceBitmap ?: return
        renderJob?.cancel()
        renderJob = lifecycleScope.launch {
            if (!immediate) delay(90L)
            binding.progressRendering.visibility = View.VISIBLE
            val rendered = DslrImageProcessor.processPhoto(
                source = src,
                grade = gradeState.copy(),
                cachedSubjectMask = cachedSubjectMask,
                computeMaskIfNeeded = false
            )
            lastRenderedBitmap = rendered
            binding.imgPreview.setImageBitmap(rendered)
            binding.progressRendering.visibility = View.GONE
        }
    }

    private fun saveHighResEdit() {
        val src = fullSourceBitmap ?: return
        binding.btnSaveEdit.isEnabled = false
        binding.progressRendering.visibility = View.VISIBLE
        binding.txtMaskBadge.text = "EXPORTING HD..."

        lifecycleScope.launch {
            val hd = DslrImageProcessor.processPhoto(
                source = src,
                grade = gradeState.copy(),
                cachedSubjectMask = cachedSubjectMask,
                computeMaskIfNeeded = true
            )
            val uri = MediaSaver.saveJpeg(this@StudioEditorActivity, hd, quality = 96, prefix = "LUMINA_EDIT")
            hd.recycle()
            binding.btnSaveEdit.isEnabled = true
            binding.progressRendering.visibility = View.GONE
            binding.txtMaskBadge.text = if (cachedSubjectMask != null) "AI SUBJECT LOCKED" else "OPTICAL RADIAL BOKEH"
            Toast.makeText(
                this@StudioEditorActivity,
                if (uri != null) "Saved HD to DCIM/LuminaDSLR" else "Save failed",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    private fun addChip(text: String, selected: Boolean, onClick: () -> Unit) {
        val tv = TextView(this).apply {
            this.text = text
            textSize = 10f
            typeface = android.graphics.Typeface.MONOSPACE
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            gravity = Gravity.CENTER
            setTextColor(
                ContextCompat.getColor(context, if (selected) R.color.accent_amber else R.color.text_secondary)
            )
            setBackgroundResource(if (selected) R.drawable.bg_hud_pill_active else R.drawable.bg_hud_pill)
            setPadding(dp(11), dp(6), dp(11), dp(6))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, dp(30)
            ).apply { marginEnd = dp(6) }
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                onClick()
            }
        }
        binding.studioChipRow.addView(tv)
    }

    private fun addLutChip(lut: LutPreset, selected: Boolean, onClick: () -> Unit) {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundResource(if (selected) R.drawable.bg_preset_card_active else R.drawable.bg_preset_card)
            setPadding(dp(10), dp(6), dp(10), dp(6))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, dp(46)
            ).apply { marginEnd = dp(7) }
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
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
            setTextColor(if (selected) ContextCompat.getColor(context, R.color.accent_amber) else Color.WHITE)
        }
        box.addView(swatch)
        box.addView(tv)
        binding.studioChipRow.addView(box)
    }

    private fun formatSigned(v: Float): String {
        val p = (v * 100f).roundToInt()
        return if (p > 0) "+$p" else "$p"
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).roundToInt()

    override fun onDestroy() {
        renderJob?.cancel()
        super.onDestroy()
    }
}
