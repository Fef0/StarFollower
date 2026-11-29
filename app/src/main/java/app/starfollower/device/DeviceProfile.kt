package app.starfollower.device

enum class LensRole(val label: String) {
    MAIN("Main"), ULTRAWIDE("Ultra-wide"), TELEPHOTO("Telephoto"), MONO("Mono/depth"), FRONT("Front"), UNKNOWN("Other")
}

/**
 * Researched hardware facts about one camera module. Anything Camera2 reports at runtime wins
 * over these values; they fill the gaps Camera2 does not cover (sensor model, native pixel pitch,
 * quad-Bayer binning, real-world astro behaviour) and seed sensible defaults.
 */
data class LensSpec(
    val role: LensRole,
    val sensor: String,
    val opticalFormat: String,
    val nativeMegapixels: Double,
    /** Megapixels of the RAW_SENSOR stream third-party apps receive (binned on quad-Bayer). */
    val rawMegapixels: Double,
    val nativePixelUm: Double,
    /** Effective pixel pitch of the RAW stream (2×2 binned on quad-Bayer). */
    val rawPixelUm: Double,
    val equivFocalMm: Double,
    val fNumber: Double,
    val ois: Boolean,
    val quadBayer: Boolean = false,
    /** ISO range that gives the best SNR per unit time for long exposures on this sensor. */
    val astroIsoRange: IntRange = 800..3200,
    val defaultAstroIso: Int = 1600,
    val notes: String = "",
)

/** Device-level quirks the camera layer must respect. */
data class DeviceQuirks(
    /** Probe camera IDs not listed by CameraManager (OnePlus/Oppo expose aux lenses this way). */
    val probeHiddenIds: IntRange? = null,
    /** Turn OIS off for tripod exposures (OIS drifts and smears stars during long exposures). */
    val disableOisOnTripod: Boolean = true,
    /** Max preview exposure that keeps the viewfinder usable. */
    val previewMaxExposureNs: Long = 250_000_000L,
    /** Some HALs fail long exposures unless FRAME_DURATION ≥ EXPOSURE_TIME is set explicitly. */
    val setFrameDuration: Boolean = true,
    /** Extra settle frames after changing exposure (some HALs apply new settings late). */
    val settleFrames: Int = 1,
)

data class DeviceProfile(
    val id: String,
    val displayName: String,
    val manufacturer: String,
    /** Build.MODEL values. */
    val models: Set<String>,
    /** Build.DEVICE / Build.PRODUCT codenames. */
    val codenames: Set<String>,
    val soc: String,
    val lenses: List<LensSpec>,
    val quirks: DeviceQuirks = DeviceQuirks(),
    val notes: String = "",
) {
    fun lens(role: LensRole) = lenses.firstOrNull { it.role == role }
}
