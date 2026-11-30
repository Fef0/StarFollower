package app.starfollower.capture

import app.starfollower.device.LensRole
import app.starfollower.processing.ForegroundMode
import app.starfollower.processing.StackMethod
import app.starfollower.processing.StretchMode
import app.starfollower.processing.WhiteBalanceMode
import org.json.JSONObject

enum class ShootMode(val label: String) {
    STACK("Stack"),
    TRAILS("Star trails"),
    MOON("Moon / lucky imaging"),
    METEOR("Meteor watch"),
}

enum class ExposurePolicy(val label: String) {
    /** Longest exposure the NPF rule allows for the lens (× factor), capped by the hardware. */
    AUTO_NPF("Auto (NPF rule)"),
    FIXED("Fixed"),
}

enum class DarkPolicy(val label: String) {
    /** Dark library when a close match exists, otherwise hot pixels detected from the light frames. */
    AUTO_HOT_PIXELS("Auto (dark library, else hot-pixel removal)"),
    /** Ask to cover the lens at the end and shoot darks. */
    CAPTURE_AT_END("Capture darks at the end"),
    /** Reuse a matching master dark from the library when available. */
    LIBRARY("Dark library"),
    NONE("None"),
}

enum class FocusPolicy(val label: String) { INFINITY("Infinity stop"), MANUAL("Manual"), KEEP("Keep current") }

/**
 * A capture "profile" — everything about how to shoot and develop, like the community configs
 * for Google Camera ports. Built-ins can be duplicated and edited; profiles export/import as JSON.
 */
data class CaptureProfile(
    val id: String,
    val name: String,
    val description: String,
    val builtIn: Boolean = false,
    val mode: ShootMode = ShootMode.STACK,
    val lens: LensRole = LensRole.MAIN,
    val exposurePolicy: ExposurePolicy = ExposurePolicy.AUTO_NPF,
    val exposureSec: Double = 10.0,
    val npfFactor: Double = 1.0,
    val maxExposureSec: Double = 30.0,
    /** 0 = automatic (lens default + calibration frame). */
    val iso: Int = 0,
    /** Measure the sky on a first test frame and adjust ISO/exposure (ETTR for astro). */
    val autoCalibrate: Boolean = true,
    /** 0 = until stopped (or [maxTotalMinutes]). Ignored when [integrationMinutes] > 0. */
    val frames: Int = 15,
    /**
     * Total integration (light-gathering) time to collect. When > 0 the number of frames is
     * derived from the per-frame exposure actually used, so shorter frames (hardware caps,
     * bright skies) mean more frames rather than less total exposure.
     */
    val integrationMinutes: Double = 0.0,
    val maxTotalMinutes: Double = 60.0,
    val intervalSec: Double = 0.0,
    val startDelaySec: Int = 3,
    val waitForSteady: Boolean = true,
    val darkPolicy: DarkPolicy = DarkPolicy.AUTO_HOT_PIXELS,
    val darkFrames: Int = 8,
    val focus: FocusPolicy = FocusPolicy.INFINITY,
    val manualFocusDiopters: Float = 0f,
    // Stacking.
    val stackMethod: StackMethod = StackMethod.AUTO,
    val kappaLow: Float = 3f,
    val kappaHigh: Float = 2.5f,
    val foreground: ForegroundMode = ForegroundMode.AUTO_MERGE,
    val keepBestFraction: Float = 1f,
    val rejectBadFrames: Boolean = true,
    val lensShadingStrength: Float = 1f,
    val cometFade: Float = 1f,
    val meteorSensitivity: Float = 1f,
    // Development.
    val halfResolution: Boolean = false,
    val whiteBalance: WhiteBalanceMode = WhiteBalanceMode.DAYLIGHT,
    val kelvin: Float = 4800f,
    val gradientRemoval: Boolean = true,
    val gradientDegree: Int = 2,
    val denoiseLuma: Float = 0.8f,
    val denoiseChroma: Float = 1.4f,
    val useMl: Boolean = true,
    val stretchMode: StretchMode = StretchMode.AUTO_STF,
    val targetBackground: Float = 0.14f,
    val saturation: Float = 1.3f,
    val starReduction: Float = 0f,
    val sharpen: Float = 0f,
    val photographicTone: Boolean = false,
    val foregroundBoostStops: Float = 0.5f,
    // Outputs.
    val saveFrameDngs: Boolean = false,
    val saveStackedDng: Boolean = true,
    val saveTiff: Boolean = false,
    val saveTimelapseFrames: Boolean = false,
    val keepRawsForReprocess: Boolean = true,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id); put("name", name); put("description", description); put("builtIn", builtIn)
        put("mode", mode.name); put("lens", lens.name)
        put("exposurePolicy", exposurePolicy.name); put("exposureSec", exposureSec); put("npfFactor", npfFactor)
        put("maxExposureSec", maxExposureSec); put("iso", iso); put("autoCalibrate", autoCalibrate)
        put("frames", frames); put("integrationMinutes", integrationMinutes); put("maxTotalMinutes", maxTotalMinutes); put("intervalSec", intervalSec)
        put("startDelaySec", startDelaySec); put("waitForSteady", waitForSteady)
        put("darkPolicy", darkPolicy.name); put("darkFrames", darkFrames)
        put("focus", focus.name); put("manualFocusDiopters", manualFocusDiopters.toDouble())
        put("stackMethod", stackMethod.name); put("kappaLow", kappaLow.toDouble()); put("kappaHigh", kappaHigh.toDouble())
        put("foreground", foreground.name); put("keepBestFraction", keepBestFraction.toDouble())
        put("rejectBadFrames", rejectBadFrames); put("lensShadingStrength", lensShadingStrength.toDouble())
        put("cometFade", cometFade.toDouble()); put("meteorSensitivity", meteorSensitivity.toDouble())
        put("halfResolution", halfResolution); put("whiteBalance", whiteBalance.name); put("kelvin", kelvin.toDouble())
        put("gradientRemoval", gradientRemoval); put("gradientDegree", gradientDegree)
        put("denoiseLuma", denoiseLuma.toDouble()); put("denoiseChroma", denoiseChroma.toDouble()); put("useMl", useMl)
        put("stretchMode", stretchMode.name); put("targetBackground", targetBackground.toDouble())
        put("saturation", saturation.toDouble()); put("starReduction", starReduction.toDouble())
        put("sharpen", sharpen.toDouble()); put("photographicTone", photographicTone)
        put("foregroundBoostStops", foregroundBoostStops.toDouble())
        put("saveFrameDngs", saveFrameDngs); put("saveStackedDng", saveStackedDng); put("saveTiff", saveTiff)
        put("saveTimelapseFrames", saveTimelapseFrames); put("keepRawsForReprocess", keepRawsForReprocess)
    }

    companion object {
        fun fromJson(o: JSONObject): CaptureProfile {
            val d = CaptureProfile(id = o.optString("id", "custom"), name = o.optString("name", "Custom"), description = o.optString("description", ""))
            fun <E : Enum<E>> en(key: String, def: E, values: Array<E>): E = values.firstOrNull { it.name == o.optString(key) } ?: def
            fun f(key: String, def: Float) = o.optDouble(key, def.toDouble()).toFloat()
            return d.copy(
                builtIn = o.optBoolean("builtIn", false),
                mode = en("mode", d.mode, ShootMode.entries.toTypedArray()),
                lens = en("lens", d.lens, LensRole.entries.toTypedArray()),
                exposurePolicy = en("exposurePolicy", d.exposurePolicy, ExposurePolicy.entries.toTypedArray()),
                exposureSec = o.optDouble("exposureSec", d.exposureSec), npfFactor = o.optDouble("npfFactor", d.npfFactor),
                maxExposureSec = o.optDouble("maxExposureSec", d.maxExposureSec), iso = o.optInt("iso", d.iso),
                autoCalibrate = o.optBoolean("autoCalibrate", d.autoCalibrate),
                frames = o.optInt("frames", d.frames), integrationMinutes = o.optDouble("integrationMinutes", d.integrationMinutes), maxTotalMinutes = o.optDouble("maxTotalMinutes", d.maxTotalMinutes),
                intervalSec = o.optDouble("intervalSec", d.intervalSec), startDelaySec = o.optInt("startDelaySec", d.startDelaySec),
                waitForSteady = o.optBoolean("waitForSteady", d.waitForSteady),
                darkPolicy = en("darkPolicy", d.darkPolicy, DarkPolicy.entries.toTypedArray()), darkFrames = o.optInt("darkFrames", d.darkFrames),
                focus = en("focus", d.focus, FocusPolicy.entries.toTypedArray()), manualFocusDiopters = f("manualFocusDiopters", d.manualFocusDiopters),
                stackMethod = en("stackMethod", d.stackMethod, StackMethod.entries.toTypedArray()),
                kappaLow = f("kappaLow", d.kappaLow), kappaHigh = f("kappaHigh", d.kappaHigh),
                foreground = en("foreground", d.foreground, ForegroundMode.entries.toTypedArray()),
                keepBestFraction = f("keepBestFraction", d.keepBestFraction), rejectBadFrames = o.optBoolean("rejectBadFrames", d.rejectBadFrames),
                lensShadingStrength = f("lensShadingStrength", d.lensShadingStrength), cometFade = f("cometFade", d.cometFade),
                meteorSensitivity = f("meteorSensitivity", d.meteorSensitivity),
                halfResolution = o.optBoolean("halfResolution", d.halfResolution),
                whiteBalance = en("whiteBalance", d.whiteBalance, WhiteBalanceMode.entries.toTypedArray()), kelvin = f("kelvin", d.kelvin),
                gradientRemoval = o.optBoolean("gradientRemoval", d.gradientRemoval), gradientDegree = o.optInt("gradientDegree", d.gradientDegree),
                denoiseLuma = f("denoiseLuma", d.denoiseLuma), denoiseChroma = f("denoiseChroma", d.denoiseChroma), useMl = o.optBoolean("useMl", d.useMl),
                stretchMode = en("stretchMode", d.stretchMode, StretchMode.entries.toTypedArray()),
                targetBackground = f("targetBackground", d.targetBackground), saturation = f("saturation", d.saturation),
                starReduction = f("starReduction", d.starReduction), sharpen = f("sharpen", d.sharpen),
                photographicTone = o.optBoolean("photographicTone", d.photographicTone),
                foregroundBoostStops = f("foregroundBoostStops", d.foregroundBoostStops),
                saveFrameDngs = o.optBoolean("saveFrameDngs", d.saveFrameDngs), saveStackedDng = o.optBoolean("saveStackedDng", d.saveStackedDng),
                saveTiff = o.optBoolean("saveTiff", d.saveTiff), saveTimelapseFrames = o.optBoolean("saveTimelapseFrames", d.saveTimelapseFrames),
                keepRawsForReprocess = o.optBoolean("keepRawsForReprocess", d.keepRawsForReprocess),
            )
        }

        val BUILT_IN: List<CaptureProfile> = listOf(
            CaptureProfile(
                id = "astro", name = "Astro", builtIn = true,
                description = "Night Sight–style astrophotography: 4 minutes of total exposure in frames up to 16 s, stars aligned, foreground kept sharp.",
                exposurePolicy = ExposurePolicy.AUTO_NPF, npfFactor = 1.5, maxExposureSec = 16.0, frames = 15, integrationMinutes = 4.0,
            ),
            CaptureProfile(
                id = "kepler", name = "Kepler Deep Stack", builtIn = true,
                description = "Integrate for as long as you like while watching faint stars emerge live. Darks at the end, winsorized rejection, aggressive stretch.",
                exposurePolicy = ExposurePolicy.AUTO_NPF, npfFactor = 1.0, frames = 0, maxTotalMinutes = 90.0,
                darkPolicy = DarkPolicy.CAPTURE_AT_END, darkFrames = 10, stackMethod = StackMethod.WINSORIZED,
                targetBackground = 0.18f, gradientDegree = 3, denoiseLuma = 1.0f, denoiseChroma = 1.8f,
                starReduction = 0.25f, saturation = 1.45f, saveTiff = true,
            ),
            CaptureProfile(
                id = "milkyway", name = "Milky Way", builtIn = true,
                description = "Ultra-wide for the galactic core with landscape: longer subs, colour boost, foreground lift.",
                lens = LensRole.ULTRAWIDE, exposurePolicy = ExposurePolicy.AUTO_NPF, npfFactor = 1.2, frames = 20, integrationMinutes = 5.0,
                saturation = 1.55f, targetBackground = 0.16f, foregroundBoostStops = 1f, gradientDegree = 2,
            ),
            CaptureProfile(
                id = "city", name = "City Sky", builtIn = true,
                description = "Light-polluted skies: shorter subs, more of them, strong gradient removal and a darker background.",
                exposurePolicy = ExposurePolicy.FIXED, exposureSec = 4.0, frames = 40, integrationMinutes = 4.0, gradientDegree = 3,
                targetBackground = 0.10f, denoiseLuma = 0.9f,
            ),
            CaptureProfile(
                id = "trails", name = "Star Trails", builtIn = true,
                description = "Lighten-stack an unlimited sequence into star trails. Optional comet-style fading and timelapse frames.",
                mode = ShootMode.TRAILS, lens = LensRole.ULTRAWIDE, exposurePolicy = ExposurePolicy.FIXED, exposureSec = 15.0,
                frames = 0, maxTotalMinutes = 240.0, foreground = ForegroundMode.NO_ALIGN, stackMethod = StackMethod.MAX,
                gradientRemoval = false, denoiseLuma = 0.5f, targetBackground = 0.12f, saveTimelapseFrames = true,
            ),
            CaptureProfile(
                id = "moon", name = "Moon", builtIn = true,
                description = "Telephoto lucky imaging: many short frames, keep the sharpest 40 %, align, stack and sharpen.",
                mode = ShootMode.MOON, lens = LensRole.TELEPHOTO, exposurePolicy = ExposurePolicy.FIXED, exposureSec = 1.0 / 250,
                iso = 100, autoCalibrate = true, frames = 60, startDelaySec = 2, darkPolicy = DarkPolicy.NONE,
                foreground = ForegroundMode.SKY_ONLY, keepBestFraction = 0.4f, stackMethod = StackMethod.WINSORIZED,
                gradientRemoval = false, photographicTone = true, sharpen = 1.2f, denoiseLuma = 0.4f, denoiseChroma = 1f,
                lensShadingStrength = 1f, saturation = 1.1f,
            ),
            CaptureProfile(
                id = "meteor", name = "Meteor Watch", builtIn = true,
                description = "Shoots continuously, flags frames containing meteor streaks and composites them over the stacked sky.",
                mode = ShootMode.METEOR, lens = LensRole.ULTRAWIDE, exposurePolicy = ExposurePolicy.FIXED, exposureSec = 8.0,
                frames = 0, maxTotalMinutes = 180.0, saveFrameDngs = false,
            ),
            CaptureProfile(
                id = "landscape", name = "Night Landscape", builtIn = true,
                description = "Twilight and moonlit scenes: natural tone curve instead of an astro stretch, mild stacking.",
                exposurePolicy = ExposurePolicy.FIXED, exposureSec = 2.0, frames = 10, focus = FocusPolicy.KEEP,
                photographicTone = true, gradientRemoval = false, foreground = ForegroundMode.AUTO_MERGE,
                whiteBalance = WhiteBalanceMode.AS_SHOT,
            ),
            CaptureProfile(
                id = "tracker", name = "Tracker / Telescope", builtIn = true,
                description = "On a star tracker or telescope mount: no alignment needed, long subs, deep stretch.",
                exposurePolicy = ExposurePolicy.FIXED, exposureSec = 30.0, maxExposureSec = 120.0, frames = 0,
                foreground = ForegroundMode.SKY_ONLY, darkPolicy = DarkPolicy.CAPTURE_AT_END, targetBackground = 0.2f,
                gradientDegree = 3, starReduction = 0.3f,
            ),
        )
    }
}
