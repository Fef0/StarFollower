package app.starfollower.device

import android.os.Build

/**
 * Known devices. To add a phone: add a [DeviceProfile] here (start from the Sensor Lab JSON
 * export of that phone) — everything else adapts from Camera2 at runtime. Unknown phones get a
 * generic profile built purely from Camera2 characteristics.
 */
object DeviceRegistry {

    val ONEPLUS_9_PRO = DeviceProfile(
        id = "oneplus-9-pro",
        displayName = "OnePlus 9 Pro",
        manufacturer = "OnePlus",
        models = setOf("LE2120", "LE2121", "LE2123", "LE2125", "LE2127"),
        codenames = setOf("lemonadep", "OnePlus9Pro", "OnePlus9ProTMO"),
        soc = "Qualcomm Snapdragon 888 (Adreno 660, Hexagon 780)",
        lenses = listOf(
            LensSpec(
                role = LensRole.MAIN,
                sensor = "Sony IMX789 (custom, co-developed with OnePlus)",
                opticalFormat = "1/1.43\" effective (1/1.35\" full array, 16:11)",
                nativeMegapixels = 48.0, rawMegapixels = 12.0,
                nativePixelUm = 1.12, rawPixelUm = 2.24,
                equivFocalMm = 23.0, fNumber = 1.8, ois = true, quadBayer = true,
                astroIsoRange = 800..3200, defaultAstroIso = 1600,
                notes = "Quad-Bayer, 2×2 binned RAW for third-party apps (full 48 MP RAW needs a root " +
                    "module on OxygenOS 13). 12-bit DOL-HDR capable. 7P lens, OIS+EIS. Best astro lens.",
            ),
            LensSpec(
                role = LensRole.ULTRAWIDE,
                sensor = "Sony IMX766",
                opticalFormat = "1/1.56\"",
                nativeMegapixels = 50.0, rawMegapixels = 12.5,
                nativePixelUm = 1.0, rawPixelUm = 2.0,
                equivFocalMm = 14.0, fNumber = 2.2, ois = false, quadBayer = true,
                astroIsoRange = 1600..6400, defaultAstroIso = 3200,
                notes = "Freeform lens (very low distortion at the edges). Wide field for the Milky Way: " +
                    "allows the longest single exposures before trailing.",
            ),
            LensSpec(
                role = LensRole.TELEPHOTO,
                sensor = "8 MP (OmniVision, unconfirmed)",
                opticalFormat = "~1/4.4\"",
                nativeMegapixels = 8.0, rawMegapixels = 8.0,
                nativePixelUm = 1.0, rawPixelUm = 1.0,
                equivFocalMm = 77.0, fNumber = 2.4, ois = true,
                astroIsoRange = 100..800, defaultAstroIso = 200,
                notes = "3.3× optical. Small pixels: use for the Moon and bright planets, not deep sky.",
            ),
            LensSpec(
                role = LensRole.MONO,
                sensor = "2 MP monochrome",
                opticalFormat = "—",
                nativeMegapixels = 2.0, rawMegapixels = 2.0,
                nativePixelUm = 1.75, rawPixelUm = 1.75,
                equivFocalMm = 23.0, fNumber = 2.4, ois = false,
                notes = "Used by the stock app for B&W; usually not exposed to third-party apps.",
            ),
        ),
        quirks = DeviceQuirks(
            probeHiddenIds = 0..9,
            disableOisOnTripod = true,
            previewMaxExposureNs = 250_000_000L,
            setFrameDuration = true,
            settleFrames = 1,
        ),
        notes = "Hasselblad-tuned colour in the stock app only; RAW is untouched sensor data. " +
            "Aux lenses accessible to third-party apps on OxygenOS 12+ (after a later OTA restored them).",
    )

    val all: List<DeviceProfile> = listOf(ONEPLUS_9_PRO)

    fun current(): DeviceProfile? = match(Build.MODEL, Build.DEVICE, Build.PRODUCT)

    fun match(model: String?, device: String?, product: String?): DeviceProfile? = all.firstOrNull { p ->
        (model != null && p.models.any { it.equals(model, true) }) ||
            (device != null && p.codenames.any { it.equals(device, true) }) ||
            (product != null && p.codenames.any { product.contains(it, true) })
    }

    /** Fallback quirks for unknown phones: be conservative, probe a few hidden IDs anyway. */
    val GENERIC_QUIRKS = DeviceQuirks(probeHiddenIds = 0..7)
}
