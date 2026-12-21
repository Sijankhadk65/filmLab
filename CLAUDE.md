# FilmLab: context for Claude sessions

Android app (Kotlin, minSdk 29, target/compile 34) for a **Pixel 7 Pro**. It captures one
Camera2 `RAW_SENSOR` frame and develops it on the GPU with a physically based
silver-halide film simulation (OpenGL ES 3.1 compute). Read `README.md` for the model.

## Rules (from the owner, do not relax)

- **Ask before changing** the grain algorithm, the stock parameters (`stocks.json`), or the
  colour pipeline (normalize → demosaic/CCM → expose → print, plus `FilmStock.printFit`).
  Don't change the film model to make something compile or run.
- `desktop/grain.c` is a **line-for-line twin** of `app/src/main/assets/shaders/grain.comp`.
  Change both in the same commit.
- `stocks.json` is shared by the app and the desktop tool. There are two copies:
  `app/src/main/assets/stocks.json` and `desktop/stocks.json`. `filmsim.py` prefers the
  desktop one and only falls back to the app's if it's missing. Keep them **byte-identical**
  (check with `diff -q`).
- Shaders must pass `glslangValidator` (ES 310 compute).
- Commit after each working step with a clear message, then push to `origin main`.

## Build, install, debug

```bash
./gradlew assembleDebug              # Gradle 8.7 wrapper, AGP 8.5.2, Kotlin 1.9.24, JDK 17+ (21 works)
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb logcat -s FilmLab:V AndroidRuntime:E
```

- `local.properties` (git-ignored) needs `sdk.dir=$ANDROID_HOME`.
- The app writes **no logcat output**: all status and errors go to the `status` TextView.
  On the camera screen that is a small pill over the viewfinder: notes fade after 2.5 s
  (alpha 0 but still in the tree), errors stay.
  To read it headlessly: `adb shell uiautomator dump /sdcard/ui.xml` and grep
  `com.sijan.filmlab:id/status`.
  The camera screen's live meter line keeps changing, so a dump there may print
  "could not get idle state" and return a stale tree. Dump again after a second.
- Output goes to `/sdcard/Pictures/FilmLab/` as `FILM_<stamp>.dng` and `FILM_<stamp>_<stock>.jpg`.
  `<stamp>` is `yyyyMMdd_HHmmss_SSS`, which is also the negative id.
- **Owner decision (2026-12-16): after a successful develop, the source is deleted.** That's
  the negative `.raw` and the DNG. Only the JPEG stays, and a shot develops once. `Lab` does
  this only after the JPEG is saved and `markDeveloped` succeeded; otherwise it keeps the source.
- `CameraController` callbacks can arrive after `close()` (screen left while the camera is
  opening or configuring). Everything checks the `closed` flag, closing runs on the camera
  thread, and `shutdown` waits for a pending open so the device can't leak. Keep it that way:
  a late `onConfigured` used to crash the app.
- Inspect negatives with `adb shell run-as com.sijan.filmlab ls -la files/negatives`.
- Why negatives are not re-read from the DNG: `RawFrame` needs the Camera2 dynamic
  black level, WB gains, CCM and lens-shading map. `DngCreator` stores lens shading as a
  GainMap opcode, and the other values don't round-trip exactly. Parsing the DNG would change
  the colour pipeline's inputs.
- Baseline (2026-12-16, Pixel 7 Pro): first capture with Portra 400 ran in about 36 s and
  made 21.2 billion grains. No GL errors.
- Spectral baseline (2026-12-16, Pixel 7 Pro): Portra 400 spectral, -1 EV, developed in
  25 s with 10.5 billion grains. No GL errors. Ektar 100 spectral: 56 s, 29.2 billion grains (finer grain
  means more grains). E100 spectral (slide): 87 s, 60.6 billion grains. In a slide the
  dark areas are the dense ones, so dark scenes make the most grains and develop slowest.
- **Owner decision (2026-12-17): grain scales with the real film size of the format.** A shot
  carries a `FilmFormat` (`FilmFormat.kt`: Sensor 4:3, 135, half frame, 645, 6×6, 6×7, 6×9,
  XPan). The negative and DNG keep the whole sensor; the develop uploads only the centred,
  even-aligned crop and uses `umPerPx = format long side (µm) / crop long side (px)`, so
  grain, halation, DIR diffusion and optics are sized for that much film. "Sensor" is the old
  behaviour (uncropped, 36 mm wide) and what negatives without a `format` read as. The
  lens-shading lookup is offset on the CPU (`uShadingBias`), not in the shader. Larger formats
  use 64 px grain tiles (`umPerPx > 12`): scheduling only, `grain.comp` is unchanged.
  `desktop/filmsim.py --format <id>` does the same (`FORMATS`, `format_crop`,
  `format_um_per_px` mirror `FilmFormat.kt`: keep them in step). Without `--format` the whole
  image is 36 mm along its long side, as in the app (owner decision 2026-12-17; it used to be
  the width, which made portrait DNGs, turned upright by rawpy, ~25% finer-grained).
- **Owner decision (2026-12-19): loading a film fixes the ISO, and the shot develops only as that
  stock.** The Film pill on the camera screen loads a stock (`CaptureSettings.film`). The ISO is
  then manual at its box speed (`"iso"` in `stocks.json`, owner-approved; `FilmStock.iso`, not
  used by the model), snapped to the lens's ISO steps in `MainActivity.sanitize`, and the ISO
  control is locked. The negative records `film`; `DevelopActivity` fixes the stock dial on it.
  "None" (and negatives without `film`) keep the free stock choice. Long times are used as
  metered (no cap); the meter shows times slower than 1/30 s (`SLOW_NS`) in red.
- **Owner decision (2026-12-21): a loaded film never clips the sensor if it can help it, and
  an ND filter (set by hand, not automatic) goes on the film.** Amends 2026-12-19: the ISO shown
  and metered is still the film's, but `Plan.sensorIso` (what the capture uses) drops below it
  by the shot's offset over auto, so the RAW gets no more than auto (down to the sensor's
  minimum ISO, 47 on the Pixel's main lens). The develop meters the RAW itself and applies
  `captureEv`, so this changes only noise and clipping. The ND pill (next to Film; whole stops,
  Off to `ND_MAX` = 10, `CaptureSettings.ndStops`) asks the meter for 2^nd times the light, and
  `captureEv` is the film's exposure through it. The ND is virtual: the sensor gets the
  unfiltered light, so it can absorb only log2(film ISO / minimum ISO) stops (about 4 for
  CineStill 800, 2 for Gold 200, 1 for Ektar 100); past that `Plan.sensorOverEv` > 0 and the
  meter line's "ND n" turns red (the RAW may clip). Only with a film loaded; unloading the film
  resets it; no ND with flash (flash shots keep the sensor at the film's ISO). An automatic ND
  was tried first and replaced by this at the owner's request. Found in a sunny test:
  CineStill 800T at ISO 800 shot at 1/8085 s, +0.8 to +1.6 EV over, sky clipped in the RAW,
  halation over the whole frame. Tested 2026-12-21 (Pixel 7 Pro, dim room): CineStill at 1/4 s
  manual, film +4.99 EV, sensor ISO 47, 0.000% clipped.
- **Owner decision (2026-12-21): reciprocity failure, only for shots taken with the film loaded.**
  `"reciprocity": {"tc_s", "p"}` per stock (owner-approved values, sources in `_doc`;
  E100 and the colour negatives are estimates): Schwarzschild, loss `(1−p)·log2(t/tc_s)` stops
  past `tc_s` (`Reciprocity` in `FilmStock.kt`). `CameraController.plan()` returns a `Plan`:
  with a film loaded and the shutter on auto, the metered time becomes `tc_s·(t/tc_s)^(1/p)`,
  then snaps to `SHUTTER_STEPS` (any ISO-priority time snaps). `offsetEv` is the sensor's
  offset (the negative's `captureEv`); `filmEv` is that less the loss, and is what the meter
  scale and viewfinder show. The negative stores `exposureNs`; the develop meters with
  `ev + captureEv − RawFrame.reciprocityLossEv(stock)`, which is 0 unless `film == stock.id`
  and the time is known. `filmsim.py --exposure-time SEC` does the same (a DNG doesn't
  record the loaded film). Colour shifts and development changes are not modelled.
- **Owner decision (2026-12-21): the meter counts the post-RAW boost and meters dark scenes
  from RAW frames.** Measured on the phone: the Pixel's AE applies positive EV compensation
  and, past the sensor's top analog ISO (744 on the main lens) at its longest preview frame
  (1/15 s, the AE fps ranges are 15–30), gain *after* the sensor (`postRawSensitivityBoost`,
  up to 16×), and keeps dim scenes deliberately dark (a dark room converged at ISO 744, 1/15,
  6.4× boost, preview nearly black). So: in manual the viewfinder's compensation is clamped to
  ≤ 0 and `meterRef` is read only from frames with compensation ≤ 0; the boost is counted in
  `meterRef`; and at the analog limit (`viewfinderAtLimit`) the meter takes hidden RAW
  metering frames (`meterWithFrame`/`measure`: ISO 744, time adapted up to 2 s, one per
  1.5 s, measured with `RawFrame.meterKey`, the develop's meter). `METER_KEY = 0.063` is the
  key of a RAW frame at the meter's 0 EV, measured on an evenly lit, unboosted scene;
  calibrate where the viewfinder isn't boosting. Too dark even at 2 s: `MeterSource.LOW`, and
  the meter line shows "LO". A shot waits for a metering frame in flight (`afterMetering`).
  Dark-room test: frames read steadily (±0.1 stop); CineStill metered 6.7 s, wanted ~12 s,
  shot 8 s (the main lens's limit, 8.3 s), film −0.43 EV as the meter scale showed.
- **Owner decision (2026-12-21): flash in manual exposure syncs at a fixed 1/60 with TTL-style
  pre-flash metering.** `plan()`: ISO manual + flash + shutter auto → `SYNC_S` (1/60), offsets
  are the background's. At the shutter, `preflash()` takes a RAW frame at the shot's ISO/time
  with `FLASH_MODE_SINGLE` at full power, subtracts the ambient key the meter expects, and sets
  the shot's flash level (`android.flash.strengthLevel`, Android 15, looked up by name since
  compileSdk is 34; 51 levels on the Pixel 7 Pro) for `METER_KEY·2^ev`; clipping → one retry
  at 1/8 power. Light ∝ (level/max)^`FLASH_GAMMA` (0.86, measured: levels 4/10/25 gave
  0.89/0.87/0.83). A manual-flash shot's `captureEv` is measured from its own RAW
  (`log2(meterKey/METER_KEY)`). Measured: the LED stays lit for the whole exposure (its light
  ∝ time from 1/250 to 1/15), so 1/60 at ISO 800 full power reaches ~1 m; the owner chose the
  fixed 1/60 over stretching the time toward 1/15. Tests: EV 0 → +0.01, −2 → −1.94, −1 → −0.96.
  Auto exposure with flash is unchanged (the Pixel's AE precapture).
- Format baseline (2026-12-17, Pixel 7 Pro): 6×6, Cine 800T spectral, indoor: 107 s,
  45.3 billion grains, 3072×3072. No GL errors.

## Architecture (`app/src/main/java/com/sijan/filmlab/`)

| File | Role |
|---|---|
| `MainActivity.kt` | Camera screen, **capture only**: viewfinder, centred shutter (DNG plus negative), last-shot thumbnail with a shot-count badge (tap: Darkroom, long press: latest shot), and the capture controls (lens, focus, WB, ISO, shutter, EV, flash: a row of captions; format, film and grid are pills over the top of the viewfinder, and one dial whose step 0 is AUTO for all but EV and film, where it is None). The camera is shut down in `onPause`, so it never runs behind the darkroom screens. |
| `Dials.kt` | Custom views: `FrameOverlayView` (format mask and grid over the viewfinder; `frameRect` also crops the thumbnail), `DialView`, a camera-style command dial (a curved drum scale under a fixed index mark; drag or fling, snaps and ticks haptically per step, a tap beside the mark moves one step, optional AUTO slot at step 0 set apart by a wider gap). Used for every camera and Develop setting. `ExposureMeterView` is the viewfinder-style −3…+3 exposure scale. |
| `CaptureSettings.kt` | Immutable capture settings, saved in SharedPreferences `camera`, plus the 1/3-stop ISO and shutter scales and the AWB preset list. |
| `Lab.kt` | Process-wide singleton. It owns the GPU thread (with `GpuFilmLab`), the `io` executor (every `Negatives` call, in order, so `markDeveloped` can't run before `save`), the in-memory `cached` last frame, and the **one** develop `Job` at a time. Activities register as `Lab.Listener` in onResume/onPause. A develop survives leaving the screen that started it. |
| `DarkroomActivity.kt` | Gallery: a `GridView` of every shot, undeveloped or developed (cover = latest develop preview, else the viewfinder thumb), with a job banner and per-tile progress. Long-press starts multi-select. Delete calls `Lab.deleteShots`, which removes the negative files plus the DNG and all JPEGs found in MediaStore by name prefix (`Saver.find`). Files the app no longer owns (e.g. after uninstall/reinstall) go through `MediaStore.createDeleteRequest`. |
| `DevelopActivity.kt` | One negative: preview, stock/EV/grain dials (remembered in SharedPreferences `develop`; the stock dial shows `Lab.shortName`s like "Portra 400") and a Develop pill (`DevelopButton` in `Dials.kt`: it shrinks into a progress ring with the percent while developing). A shot taken on a loaded film has the stock dial fixed (dimmed) on that stock. Tapping the preview opens the full JPEG via `ACTION_VIEW`. Once the negative is gone (developed), the controls are hidden. |
| `CameraController.kt` | Camera2 RAW session on its own handler thread for one `Lens`: preview to `TextureView`, `capture()` → `(Image, CaptureResult, Shot)`, where the result is the shooting sensor's own. `Lens.list` finds every RAW camera. On the Pixel the back lenses are hidden physical cameras of logical camera `0`, reached with `OutputConfiguration.setPhysicalCameraId` and `setPhysicalCameraKey`. Crops of one lens (the 2× and 10× modes) are kept only when they are at least 1.5× longer. The dial shows 35 mm-equivalent focal lengths (by the diagonal). Changing lens reopens the camera only after `shutdown(then)` reports the old device fully closed. The viewfinder always runs AE, with AE compensation set to the shot's offset from auto (`viewfinderComp`), so it previews the shot's brightness; in manual it re-aims when the light changes (`followExposure`). Its ISO × time without the compensation is `meterRef` (read only from settled AE, or once a second), and `plan()` derives a manual shot's other value from it (ISO or shutter priority) plus its offset from auto, in stops. Flash in AE runs a precapture trigger first, with a 2 s fallback. |
| `RawFrame.kt` | Bayer buffer and calibration (black/white, WB gains, CCM, lens-shading map, CFA shift), `captureEv`, and the centre-weighted log meter (`meterScale(ev)`). Develop meters with `ev + captureEv`. **Owner decision (2026-12-16):** capture exposure carries through to the develop, so a shot 1 stop under auto develops 1 stop darker. Negatives without `captureEv` read as 0. |
| `GpuFilmLab.kt` | Off-screen EGL pbuffer context and the 7-pass compute pipeline. **Single-threaded**: create and use it on the darkroom thread only. |
| `FilmStock.kt` | Parses `stocks.json`, solves grain radius from RMS granularity (`grainMuUm`, `grainParams`), and does print colour timing (`printFit`). A stock with `"spectral"` gets a `Spectral` and skips the parametric fields. |
| `Spectral.kt` | Loads a baked spectral asset (`assets/spectral/*.json`, made by `desktop/make_spectral.py` from spektrafilm profiles): exposure matrix, curve texture (rows: negative, negative before DIR couplers, paper), DIR matrix, and an SSBO of 81 wavelength samples. |
| `Negatives.kt` | Develop-later store in `filesDir/negatives/`: `<id>.raw` (Bayer buffer, byte-exact), `<id>.json` (all `RawFrame` calibration, floats stored as doubles so they round-trip bit-exactly, `captureEv`, `format`, `film` (stock id of the loaded film, absent if none), plus a `developed` list of `{stock, ev, grain, uri, at}`; the first negatives stored bare stock-id strings and are still read), `<id>.jpg` (viewfinder thumbnail), `<id>.dev.jpg` (1080 px preview of the latest develop). The JSON is written last and marks the negative complete. |
| `Saver.kt` | DNG (via `DngCreator`) and JPEG into MediaStore `Pictures/FilmLab`, named `<id>.dng` / `<id>_<stock>.jpg`. The DNG is written to memory first and its colour profile (ColorMatrix1/2, ForwardMatrix1/2, CameraCalibration1/2) replaced with the shot's own `COLOR_CORRECTION_TRANSFORM` (`shotProfile`): the Pixel's static profile is a placeholder (plain sRGB/XYZ matrices), so LibRaw and `filmsim.py` rendered camera RGB as sRGB. Checked: LibRaw then reads the negative's CCM to 0.3%. Skipped when the transform is missing or the identity (S26 Ultra RAW stills). DNGs from before 2026-12-21 still have the placeholder. |

### GPU pipeline (`GpuFilmLab.develop`, shaders in `app/src/main/assets/shaders/`)

1. `normalize.comp`: R16UI raw → R32F mosaic (black/white, WB gains, lens shading)
2. `demosaic.comp`: Malvar-He-Cutler 5×5 + CCM → linear sRGB, RGBA16F `texA`
3. `halation.comp`: ¼-res threshold → `blur.comp` (separable Gaussian, 2 dispatches)
4. `expose.comp`: spectral sensitivity matrix + H&D curves → density `texB`. It also writes
   per-workgroup expected grain counts to an SSBO (binding 3), which are summed on the CPU
   for the "billion grains" figure.
5. `grain.comp`: Boolean-model grain, **tiled 128×128 with `glFinish` per tile** so the
   GPU watchdog never trips → `texA`
6. `blur.comp`: enlarger/scanner optics
7. `print.comp`: paper curve, colour timing, scan levels, sRGB → RGBA8 → `glReadPixels`

Spectral stocks (`stock.spectral != null`) replace step 4 with `expose_spectral.comp`
(log exposure + DIR inhibitor) → `blur.comp` (inhibitor, `dir_diffusion_um`) → `couple.comp`
(final density + grain-count SSBO), and step 7 with `print_spectral.comp` (spectral sums over
the SSBO at binding 4). Textures swap roles there: density ends up in `texA` and grain writes
`texB`. The parametric path is unchanged.

`checkGl(stage)` runs after each stage and throws `GL error 0x… in <stage>`, which shows up in
the status text.

Units: `umPerPx = 36000 µm / width`, so all stock sizes in `stocks.json` are µm on a 36 mm frame.

## Desktop tool (`desktop/`)

`filmsim.py` is the same model on CPU. It compiles `grain.c` into `libgrain.so`
(gcc + OpenMP) on first run and reads DNGs via rawpy. For spectral stocks it imports
`make_spectral.Model` and reads the asset from `app/src/main/assets/spectral/` (one copy).

`make_spectral.py` bakes spectral assets from spektrafilm's `src/spektrafilm/data`
(needs numpy + colour-science). That data is **CC BY-SA 4.0** (Andrea Volpato): keep
`assets/spectral/LICENSE-spektrafilm.txt` and the asset's `license` field, and record any
change to the baking there. The owner chose this source on 2026-12-16.

## History

- The Kotlin code was written without an SDK. It compiled cleanly on the first real build
  (2026-12-16) with no source changes.
