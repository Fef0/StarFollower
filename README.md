# StarFollower

Astrophotography camera for Android, built first for the **OnePlus 9 Pro** and designed so other
phones can be added with a single profile entry.

It shoots RAW frames with full manual control and aligns them on the stars. It stacks them with
outlier rejection, keeps the foreground sharp, and develops the result with astro-specific
processing. While you shoot, you watch faint stars appear in a live stack ("Kepler" mode).

## Features

| Area | What it does |
|---|---|
| Capture | Camera2 RAW_SENSOR, manual exposure/ISO/focus, OIS off on a tripod, frame duration matched, lens-shading map requested, RAW images matched to results by sensor timestamp |
| Exposure | NPF rule (pixel pitch + aperture + declination) instead of the 500 rule. Profiles target a **total exposure time** (Astro 4 min, Milky Way 5 min, City Sky 4 min): when frames get shorter (hardware caps, bright sky), more frames are taken. Iterative ETTR calibration on a test frame. Frame count is capped at 300 and by free storage |
| Viewfinder | Laid out like a phone camera: tool bar, 3:4 viewfinder with lens zoom pills (0.6× / 1× / 3.3×), mode carousel, gallery thumbnail, shutter, focus. Auto-exposed night-vision preview (sensor exposure/ISO first, software gain up to 32× and temporal averaging only in the dark), brightness offset, level, grid |
| Sky map | Stars to magnitude ~5, constellation figures and names, Milky Way outline, planets (JPL Keplerian elements), Moon, Milky Way core, horizon and compass points, drawn over the viewfinder from the orientation sensor, location and magnetic declination. Drag sideways to correct compass error, double-tap to reset |
| Background | Captures and processing continue with the screen locked or the app in the background (camera foreground service + wake lock); the notification shows progress and has Stop / dark-frame actions |
| Temperature | Optional cool-down before the first frame (preview off, waits until the battery is below a target, up to a time limit) and a pause above a maximum temperature during capture |
| Focus | Star autofocus: sweeps diopters, minimises the half-flux radius (HFR) of stars. Live HFR readout and graph |
| Tripod | Gyroscope steadiness detection with auto start, countdown, volume-key shutter, bumped-frame rejection |
| Live stack | Quarter-resolution registration and averaging of each frame, auto-stretched while you shoot |
| Calibration | Dark library: capture master darks on demand (Settings → Dark library, single or a full 8-master set) or at the end of a session. Every mode uses the closest master automatically, scaled for exposure, ISO and temperature (dark current doubles every ~6 °C). Hot pixels detected from lights when there is no dark. Camera lens-shading map applied as a flat field |
| Registration | Triangle-asterism matching (astroalign-style), RANSAC, then similarity → affine → quadratic refinement (handles ultra-wide distortion). Falls back to no alignment when there are too few stars |
| Stacking | Band-wise exact robust stacking (mean, median, κ-σ, winsorized σ, max) with bounded memory, frame weighting, and bad-frame rejection (clouds, blur, car lights) |
| High resolution | Optional Bayer drizzle ×1.5 / ×2: each RAW pixel is dropped onto a finer grid in its own colour, using the sub-pixel drift of the sky between frames; outliers rejected against the robust stack, sparse pixels filled from it; ground drizzled unaligned. Developed band by band with the normal result's measurements, so it fits in memory at 48 MP. Saved as an extra `_drizzle.jpg` |
| Foreground | Data-driven sky/ground segmentation from aligned vs. unaligned temporal variance, then blending of the sky stack (aligned) with the ground stack (unaligned) |
| Develop | Malvar–He–Cutler demosaic, camera forward-matrix colour, clipped-highlight handling, polynomial light-pollution removal, background neutralisation, noise-adaptive starlet denoise, colour-preserving STF/arcsinh stretch, star reduction, wavelet sharpening |
| ML | Optional LiteRT models (NPU → GPU → CPU), tiled with feathered overlap: drop a `.tflite` + `.json` into the models folder |
| Modes | Astro, Kepler Deep Stack, Milky Way, City Sky, Star Trails (comet fade, timelapse frames), Moon (lucky imaging), Meteor Watch (streak detection + composite), Night Landscape, Tracker |
| Profiles | Every parameter editable; profiles copy/import as JSON, like GCam configs; reorder the camera's modes in Settings → Camera modes |
| Outputs | JPEG with EXIF, **stacked 16-bit DNG** (with camera colour matrices), 16-bit linear TIFF, optional per-frame DNGs; everything saved to `Pictures/StarFollower` |
| Re-process | Each session keeps its stacked master; re-develop with new settings and export full resolution or DNG |
| Planner | Twilight, Moon phase and rise/set, Milky Way core window, altitude chart, NPF limits per lens |
| Lenses | One entry per lens role; duplicate paths to the same module (logical, physical, hidden IDs) and 2 MP mono/depth helpers are filtered out |
| Sensor lab | Full Camera2 dump of every camera, including hidden IDs and physical sub-cameras; JSON export for adding phones. Sessions can be shared as a report |
| Comfort | Full screen by default (toggle in Settings), red night mode, auto-dim during capture, thermal pause, storage guard, vibration when done |

## OnePlus 9 Pro hardware (research)

| Lens | Sensor | Format | RAW (3rd-party) | Pixel | Equivalent focal length | Aperture | OIS |
|---|---|---|---|---|---|---|---|
| Main | Sony IMX789 (custom) | 1/1.43" effective (1/1.35" full) | 12 MP, 2×2 binned quad-Bayer | 1.12 µm native / 2.24 µm binned | 23 mm | f/1.8 | yes |
| Ultra-wide | Sony IMX766, freeform lens | 1/1.56" | 12.5 MP binned | 1.0 / 2.0 µm | 14 mm | f/2.2 | no |
| Telephoto | 8 MP (OmniVision, unconfirmed) | ~1/4.4" | 8 MP | 1.0 µm | 77 mm (3.3×) | f/2.4 | yes |
| Monochrome | 2 MP | — | usually not exposed | — | — | — | — |

- The SoC is a Snapdragon 888 (Adreno 660 GPU, Hexagon 780 NPU).
- Third-party apps can reach the auxiliary lenses on OxygenOS 12 and later, after a later OTA restored access.
- Full 48/50 MP RAW needs a root module, so the app uses the binned RAW, which also has better per-pixel SNR.
- Camera2 exposure limits for third-party apps differ between vendors and are not documented for this phone. The app reads `SENSOR_INFO_EXPOSURE_TIME_RANGE` at runtime and adapts. Check *Sensor lab* on your phone to see the real values.

## Credits

Star catalogue, constellation figures and Milky Way outline: [d3-celestial](https://github.com/ofrohn/d3-celestial) © 2015 Olaf Frohn, BSD 3-Clause licence (`app/src/main/assets/sky.txt`, converted from its Hipparcos-based data).

## How the astro pipeline works

1. **Light frames.** RAW frames are written to `Android/data/app.starfollower/files/sessions/<id>/frames`, while a quarter-resolution live stack updates the screen.
2. **Calibration.** Each frame gets black level, master dark and hot-pixel repair, then is stored as 16-bit fixed point.
3. **Measure.** The pipeline measures each frame's background, noise and stars (centroid, FWHM). It rejects frames with few stars, blur, bright sky or motion.
4. **Register.** Every frame is aligned to the sharpest frame using triangle invariants, RANSAC verification and least-squares refinement.
5. **Warp.** Frames are warped in the Bayer domain, keeping each colour on its own sub-lattice (Catmull–Rom), so the stack is still RAW and can be saved as a DNG.
6. **Stack.** Stacking works on bands of rows across all frames, which gives exact per-pixel statistics with memory bounded at around 100 MB.
7. **Foreground.** The ground is stacked unaligned and blended in where it is temporally stable.
8. **Flat field.** The lens-shading map is applied, then the result is developed.
9. **Drizzle (optional).** The best ≤ 80 frames are drizzled onto a ×1.5 or ×2 grid in parallel bands, then developed in overlapping bands with the gradient model, background offsets and stretch measured on the normal result.

The whole 12 MP pipeline is tested under a 512 MB JVM heap, the same as the phone's `largeHeap`:

```
SF_HEAVY=1 ./gradlew :app:testDebugUnitTest --tests '*FullResolutionTest*'
```

## Machine learning: research summary and what's used

Smartphone night modes use these techniques:

- **Google Night Sight Astro (Pixel 4 onwards).** Frames of about 16 s, up to 15 of them. Hot pixels are found as outliers against their neighbours, in space and over time. A CNN segments sky from ground (trained on more than 100k labelled images) and the sky is darkened afterwards.
- **Burst denoising (HDR+ style).** The burst is aligned and merged with robust weights. StarFollower's winsorized/κ-σ stacking is the astronomy version of this, and it suits astro because stars are point sources.
- **Learned denoisers.** Restormer, NAFNet and SCUNet for images in general. For astronomy there are self-supervised methods (Noise2Noise, Noise2Self) and the 2025–26 AstroSURE / SADNet / StrCGAN line of work. **StarNet** does star removal.

What the app does today:

- **No-network sky segmentation.** Aligned and unaligned stacks behave differently over time, and that difference separates sky from ground. Unlike an RGB segmentation CNN, it does not degrade at night.
- **Noise-adaptive starlet denoise** with a local noise map, plus the non-negative garrote, which preserves faint stars.
- **Model slot.** `ml/NeuralEnhancer.kt` loads any LiteRT model from `Android/data/app.starfollower/files/models/`. Each model needs a sidecar file:

```json
{ "name": "NAFNet-SIDD (fp16)", "kind": "denoise", "tile": 256, "overlap": 32, "domain": "asinh", "residual": false, "channels": 3 }
```

To convert a PyTorch denoiser, use `ai-edge-torch` (`ai_edge_torch.convert(model.eval(), (torch.randn(1,3,256,256),))`) and transpose to NHWC. Prefer models trained on real camera noise (SIDD) or self-supervised on your own darks/flats. Use `"domain": "asinh"` for models trained on display-referred images.

## Adding a phone

1. Install the app on the phone, open **Settings → Sensor lab → Share JSON**.
2. Add a `DeviceProfile` in `device/DeviceRegistry.kt` with the model codes, lens specs and any quirks (for example `probeHiddenIds` for OEMs that hide auxiliary cameras).
3. Everything else (exposure limits, colour matrices, shading maps, noise model) comes from Camera2 at runtime. Unknown phones already work with a generic profile.

## Build

Requires the Android SDK (compileSdk 37) and JDK 17+ (Android Studio's bundled JBR works).

```
./gradlew :app:assembleDebug      # APKs in app/build/outputs/apk/debug (arm64-v8a for the phone)
./gradlew :app:testDebugUnitTest  # synthetic star-field tests for detection, registration, stacking, pipeline
adb install -r app/build/outputs/apk/debug/app-arm64-v8a-debug.apk
```

If the project lives in a synced folder (OneDrive, Dropbox), add
`starfollower.buildRoot=C:/path/outside/sync` to `~/.gradle/gradle.properties` so build outputs
go there; synced folders lock files mid-build.

## Layout

```
app/src/main/java/app/starfollower/
  processing/  pure-Kotlin astro engine (unit tested on the JVM)
  astro/       ephemerides, planner, NPF rule
  device/      device profiles, camera inventory (hidden / physical cameras)
  camera/      Camera2 controller, night-vision preview
  capture/     capture profiles, session runner, storage, dark library, export
  sensors/     tripod / pointing / thermal
  ml/          LiteRT neural enhancer
  ui/          Compose screens
```
