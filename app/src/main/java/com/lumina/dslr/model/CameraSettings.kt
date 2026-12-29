package com.lumina.dslr.model

enum class CameraMode(val label: String) {
    AUTO("AUTO"),
    PORTRAIT("PORTRAIT"),
    PRO("PRO"),
    NIGHT("NIGHT"),
    GRADE("GRADE")
}

enum class BokehMode(val label: String) {
    OFF("OFF"),
    AUTO_SUBJECT("AI SUBJECT"),
    RADIAL("RADIAL"),
    TILT_SHIFT("TILT-SHIFT")
}

enum class BgColorMode(val label: String) {
    NATURAL("NATURAL"),
    COLOR_POP("COLOR POP"),
    MOODY_DARK("MOODY"),
    GOLDEN("GOLDEN BG"),
    COOL_TEAL("TEAL BG"),
    STUDIO_BLUR("STUDIO BW")
}

enum class GridMode(val label: String) {
    OFF("OFF"),
    THIRDS("3x3"),
    GOLDEN("PHI"),
    CROSSHAIR("LEVEL")
}

enum class FlashMode(val label: String) {
    OFF("OFF"),
    AUTO("AUTO"),
    ON("ON"),
    TORCH("TORCH")
}

enum class AspectRatioMode(val label: String, val ratio: Float) {
    RATIO_4_3("4:3", 3f / 4f),
    RATIO_16_9("16:9", 9f / 16f),
    RATIO_1_1("1:1", 1f)
}

enum class WbPreset(val label: String, val kelvin: Int) {
    AUTO("AUTO", 0),
    DAYLIGHT("5500K", 5500),
    CLOUDY("6500K", 6500),
    SHADE("7500K", 7500),
    TUNGSTEN("3200K", 3200),
    FLUORESCENT("4200K", 4200)
}

enum class FocusPeakingColor(val label: String, val r: Float, val g: Float, val b: Float) {
    OFF("OFF", 0f, 0f, 0f),
    GREEN("GREEN", 0.13f, 0.94f, 0.45f),
    RED("RED", 1.0f, 0.22f, 0.22f),
    AMBER("AMBER", 0.96f, 0.65f, 0.14f)
}

/**
 * Color grading LUT profiles inspired by cinema & flagship mirrorless cameras.
 * Each preset provides subtle calibrated defaults for shadow/highlight split toning,
 * saturation, contrast, warmth, and tint.
 */
enum class LutPreset(
    val label: String,
    val badgeColorHex: Int,
    val exposureOffset: Float = 0f,
    val contrast: Float = 0f,
    val highlights: Float = 0f,
    val shadows: Float = 0f,
    val saturation: Float = 0f,
    val vibrance: Float = 0f,
    val temperature: Float = 0f,
    val tint: Float = 0f,
    val fade: Float = 0f,
    val shadowTintR: Float = 0f,
    val shadowTintG: Float = 0f,
    val shadowTintB: Float = 0f,
    val highlightTintR: Float = 0f,
    val highlightTintG: Float = 0f,
    val highlightTintB: Float = 0f,
    val grain: Float = 0f,
    val vignette: Float = 0f,
    val grayscale: Boolean = false
) {
    NATURAL(
        label = "Natural",
        badgeColorHex = 0xFF94A3B8.toInt(),
        contrast = 0.08f,
        vibrance = 0.12f,
        highlights = -0.08f,
        shadows = 0.08f
    ),
    CANON_WARM(
        label = "Canon Warm",
        badgeColorHex = 0xFFE07A5F.toInt(),
        contrast = 0.14f,
        highlights = -0.12f,
        shadows = 0.12f,
        saturation = 0.12f,
        vibrance = 0.20f,
        temperature = 0.22f,
        tint = 0.06f,
        shadowTintR = 0.03f,
        highlightTintR = 0.06f,
        highlightTintG = 0.02f,
        vignette = 0.12f
    ),
    SONY_CINE(
        label = "Sony Cine",
        badgeColorHex = 0xFF38BDF8.toInt(),
        contrast = 0.22f,
        highlights = -0.18f,
        shadows = 0.06f,
        saturation = -0.05f,
        vibrance = 0.16f,
        temperature = -0.08f,
        shadowTintB = 0.05f,
        shadowTintG = 0.02f,
        highlightTintR = 0.03f,
        vignette = 0.18f
    ),
    FUJI_FILM(
        label = "Fuji Film",
        badgeColorHex = 0xFF2DD4BF.toInt(),
        contrast = 0.16f,
        highlights = -0.14f,
        shadows = 0.14f,
        saturation = 0.06f,
        vibrance = 0.18f,
        temperature = 0.06f,
        tint = -0.06f,
        fade = 0.06f,
        shadowTintG = 0.04f,
        shadowTintB = 0.05f,
        highlightTintR = 0.05f,
        highlightTintG = 0.03f,
        grain = 0.12f
    ),
    TEAL_ORANGE(
        label = "Teal&Org",
        badgeColorHex = 0xFFF59E0B.toInt(),
        contrast = 0.24f,
        highlights = -0.10f,
        shadows = -0.05f,
        saturation = 0.14f,
        vibrance = 0.22f,
        temperature = 0.14f,
        shadowTintR = -0.06f,
        shadowTintG = 0.04f,
        shadowTintB = 0.10f,
        highlightTintR = 0.12f,
        highlightTintG = 0.05f,
        highlightTintB = -0.06f,
        vignette = 0.22f
    ),
    MOODY_DARK(
        label = "Moody",
        badgeColorHex = 0xFF6366F1.toInt(),
        exposureOffset = -0.18f,
        contrast = 0.30f,
        highlights = -0.25f,
        shadows = -0.12f,
        saturation = -0.28f,
        vibrance = 0.08f,
        temperature = -0.06f,
        fade = 0.08f,
        shadowTintG = 0.02f,
        shadowTintB = 0.05f,
        vignette = 0.38f,
        grain = 0.15f
    ),
    GOLDEN_HOUR(
        label = "Golden",
        badgeColorHex = 0xFFFBBF24.toInt(),
        exposureOffset = 0.06f,
        contrast = 0.14f,
        highlights = -0.15f,
        shadows = 0.18f,
        saturation = 0.16f,
        vibrance = 0.20f,
        temperature = 0.42f,
        tint = 0.08f,
        highlightTintR = 0.10f,
        highlightTintG = 0.06f,
        highlightTintB = -0.06f,
        vignette = 0.16f
    ),
    VIVID_HDR(
        label = "Vivid HDR",
        badgeColorHex = 0xFF10B981.toInt(),
        contrast = 0.22f,
        highlights = -0.32f,
        shadows = 0.32f,
        saturation = 0.24f,
        vibrance = 0.30f,
        vignette = 0.08f
    ),
    LEICA_BW(
        label = "Leica B&W",
        badgeColorHex = 0xFFE2E8F0.toInt(),
        contrast = 0.38f,
        highlights = -0.12f,
        shadows = -0.06f,
        grain = 0.20f,
        vignette = 0.30f,
        grayscale = true
    ),
    KODAK_VINTAGE(
        label = "Kodak 400",
        badgeColorHex = 0xFFFB7185.toInt(),
        contrast = 0.10f,
        highlights = -0.16f,
        shadows = 0.18f,
        saturation = -0.08f,
        temperature = 0.26f,
        tint = 0.04f,
        fade = 0.12f,
        shadowTintR = 0.04f,
        shadowTintG = 0.03f,
        highlightTintR = 0.07f,
        highlightTintG = 0.04f,
        grain = 0.26f,
        vignette = 0.24f
    )
}

data class GradeState(
    var lut: LutPreset = LutPreset.NATURAL,
    var lutIntensity: Float = 0.85f,
    // Fine manual adjustments: -1f .. +1f (0f = neutral)
    var exposure: Float = 0f,
    var contrast: Float = 0f,
    var highlights: Float = 0f,
    var shadows: Float = 0f,
    var saturation: Float = 0f,
    var vibrance: Float = 0f,
    var temperature: Float = 0f,
    var tint: Float = 0f,
    var clarity: Float = 0.12f,
    var vignette: Float = 0f,
    var grain: Float = 0f,

    // Bokeh & Background Color
    var bokehMode: BokehMode = BokehMode.OFF,
    var apertureF: Float = 2.0f,         // f/1.2 (strongest) .. f/16 (off)
    var bgColorMode: BgColorMode = BgColorMode.NATURAL,
    var bgSaturation: Float = 1.0f,      // 0f (B&W bg) .. 1.6f
    var bgBrightness: Float = 1.0f,      // 0.35f (dark studio bg) .. 1.25f
    var focusCenterX: Float = 0.5f,      // normalized 0..1
    var focusCenterY: Float = 0.45f,     // normalized 0..1
    var focusRadius: Float = 0.26f
) {
    /** Blur strength mapped from DSLR aperture stop f/1.2 .. f/16. */
    fun bokehStrength(): Float {
        if (bokehMode == BokehMode.OFF) return 0f
        // Map f/1.2 -> 1.0, f/1.8 -> 0.82, f/2.8 -> 0.62, f/5.6 -> 0.35, f/11+ -> 0.08
        val clamped = apertureF.coerceIn(1.2f, 16f)
        return ((1f / clamped) - (1f / 16f)) / ((1f / 1.2f) - (1f / 16f))
    }

    fun copyFrom(other: GradeState) {
        lut = other.lut
        lutIntensity = other.lutIntensity
        exposure = other.exposure
        contrast = other.contrast
        highlights = other.highlights
        shadows = other.shadows
        saturation = other.saturation
        vibrance = other.vibrance
        temperature = other.temperature
        tint = other.tint
        clarity = other.clarity
        vignette = other.vignette
        grain = other.grain
        bokehMode = other.bokehMode
        apertureF = other.apertureF
        bgColorMode = other.bgColorMode
        bgSaturation = other.bgSaturation
        bgBrightness = other.bgBrightness
        focusCenterX = other.focusCenterX
        focusCenterY = other.focusCenterY
        focusRadius = other.focusRadius
    }

    fun resetColorAdjustments() {
        exposure = 0f
        contrast = 0f
        highlights = 0f
        shadows = 0f
        saturation = 0f
        vibrance = 0f
        temperature = 0f
        tint = 0f
        clarity = 0.12f
        vignette = 0f
        grain = 0f
    }

    fun effectiveExposure() = (exposure + lut.exposureOffset * lutIntensity).coerceIn(-1.5f, 1.5f)
    fun effectiveContrast() = (contrast + lut.contrast * lutIntensity).coerceIn(-1f, 1f)
    fun effectiveHighlights() = (highlights + lut.highlights * lutIntensity).coerceIn(-1f, 1f)
    fun effectiveShadows() = (shadows + lut.shadows * lutIntensity).coerceIn(-1f, 1f)
    fun effectiveSaturation() = (saturation + lut.saturation * lutIntensity).coerceIn(-1f, 1f)
    fun effectiveVibrance() = (vibrance + lut.vibrance * lutIntensity).coerceIn(-1f, 1f)
    fun effectiveTemp() = (temperature + lut.temperature * lutIntensity).coerceIn(-1f, 1f)
    fun effectiveTint() = (tint + lut.tint * lutIntensity).coerceIn(-1f, 1f)
    fun effectiveFade() = (lut.fade * lutIntensity).coerceIn(0f, 0.4f)
    fun effectiveVignette() = (vignette + lut.vignette * lutIntensity).coerceIn(0f, 1f)
    fun effectiveGrain() = (grain + lut.grain * lutIntensity).coerceIn(0f, 1f)
    fun effectiveGrayscale(): Float = if (lut.grayscale) lutIntensity else 0f
}

object CameraStops {
    val isoValues = listOf(0, 50, 100, 200, 400, 800, 1600, 3200) // 0 = AUTO
    val shutterNs = listOf(
        0L,             // AUTO
        250_000L,       // 1/4000
        500_000L,       // 1/2000
        1_000_000L,     // 1/1000
        2_000_000L,     // 1/500
        4_000_000L,     // 1/250
        8_000_000L,     // 1/125
        16_666_667L,    // 1/60
        33_333_333L,    // 1/30
        66_666_667L,    // 1/15
        125_000_000L,   // 1/8
        250_000_000L,   // 1/4
        500_000_000L,   // 1/2
        1_000_000_000L  // 1s
    )
    val apertureStops = listOf(1.2f, 1.4f, 1.8f, 2.0f, 2.8f, 4.0f, 5.6f, 8.0f, 11f, 16f)

    fun formatShutter(ns: Long): String {
        if (ns <= 0L) return "AUTO"
        return if (ns >= 1_000_000_000L) {
            "${ns / 1_000_000_000L}s"
        } else {
            val denom = Math.round(1_000_000_000.0 / ns.toDouble())
            "1/${denom}"
        }
    }

    fun formatAperture(f: Float): String {
        return if (f >= 10f) "f/${f.toInt()}" else String.format("f/%.1f", f)
    }

    fun formatIso(iso: Int): String = if (iso <= 0) "AUTO" else "$iso"
}
