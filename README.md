# FilmLab

Shoots **true RAW** on a Pixel 7 Pro and develops it like real film. It uses a physical
model of silver-halide grains, not a noise overlay.

## What happens when you press the shutter

1. **Capture.** Camera2 grabs one `RAW_SENSOR` frame from the main camera (4080×3072
   Bayer, 10-bit). HDR+, Night Sight, tone mapping, denoise and sharpening all stay out of
   it. The untouched data is saved as a **DNG** in `Pictures/FilmLab`, and the exact frame
   (Bayer data plus calibration) is kept in app storage as a **negative**. Nothing is
   developed yet: you develop it later from the Darkroom. **Once it's developed, the
   negative and the DNG are deleted**, and only the developed JPEG stays.
2. **Normalize.** Applies the sensor's black and white levels, lens-shading gains and
   white-balance gains. That's calibration only; none of Google's "look" gets in.
3. **Demosaic.** Malvar-He-Cutler 5×5, then the sensor's colour matrix to linear sRGB.
4. **Meter.** Centre-weighted log average, like a lab scanner (adjust with the EV slider).
   The capture exposure carries through: a shot taken 1 stop under auto (EV compensation,
   or manual ISO/shutter) develops 1 stop darker. Auto shots develop as before.
5. **Halation.** Bright highlights are blurred and fed back into the red-sensitive layer,
   the way light reflects off the film base. That's where CineStill's red glow comes from.
6. **Expose the emulsion.** Linear light goes through the stock's spectral-sensitivity
   matrix into the red, green and blue layers, then through each layer's H&D
   (characteristic) curve to get developed density.
7. **Grain.** This is the silver. Each layer is a Boolean model: Poisson-distributed,
   log-normal-sized grains whose density follows Nutting's law
   (`λ = D·ln10 / πE[r²]`), so the expected transmittance is exactly `10^-D`.
   - Grain size isn't guessed. It's **solved from each stock's published RMS
     granularity**. The radii come out at 0.2–0.4 µm, which is the size of real
     silver-halide crystals.
   - A full frame works out to roughly **10–35 billion grains**, depending on stock and
     exposure. Every grain gets its position and size from a hash of its cell, so none of
     them are stored. Each pixel rebuilds the grains that touch it.
   - Grains bigger than an 8×8 sub-pixel grid are rasterized exactly. Smaller ones add
     their clipped area to a Poisson mean-field term.
8. **Enlarger / scanner optics.** A small Gaussian blur on transmittance.
9. **Print.** The negative's transmittance exposes a paper curve. Each layer is
   colour-timed so 18% grey prints as 18% grey (plus the stock's tint). Scan levels and
   sRGB encoding come last, and the result is saved as a JPEG.

Everything after the capture runs as OpenGL ES 3.1 compute shaders on the Tensor G2 GPU
(`app/src/main/assets/shaders`). The grain pass is tiled so the GPU watchdog never
trips. Expect roughly **20–60 s per frame**, which is the real work of billions of grains.

## Camera controls

The row under the viewfinder sets how the next shot is taken. Tap a control to open its
dial. Drag or flick the dial under the index mark; it clicks at each step, and a tap left
or right of the mark moves one step. Focus, WB, ISO and shutter dials start with an AUTO
position; there the readout shows what the camera is choosing (for example
"Auto · ISO 397"). Flash toggles. Settings are remembered. The line above the controls is the viewfinder meter:
the ISO and shutter the next shot will use, and a −3…+3 scale with a marker at its
exposure relative to auto.

| Control | Auto | Manual |
|---|---|---|
| Focus | continuous AF | lens distance, ∞ to the closest focus |
| WB | auto white balance | camera presets: Daylight, Cloudy, Shade, Twilight, Tungsten, fluorescent |
| ISO | from auto exposure | 1/3-stop ISO; the shutter follows (ISO priority) |
| Shutter | from auto exposure | 1/3-stop speeds up to 30 s; the ISO follows (shutter priority) |
| EV | exposure compensation ±3 in 1/3 stops; used unless ISO and shutter are both manual | |
| Flash | off | on: the Pixel's own pre-flash metering in auto exposure; in manual (a loaded film), sync at 1/60 and a TTL-style pre-flash that sets the flash power |

**Film** (the pill beside the format, over the viewfinder) loads a stock, like setting a
film camera's film-speed dial. The ISO is fixed at the stock's box speed (`iso` in
`stocks.json`, for example 400 for Portra 400), so the meter picks the shutter for that film,
and the shot can only be developed as that stock. "None" leaves the ISO free and the stock
is chosen in Develop, as before. In dim light a slow film asks for long times: the camera
uses them, and the meter shows any time slower than 1/30 s in red. If a stock's speed is
outside what the lens's sensor can do, the sensor uses the nearest ISO it has; the exposure
is still metered for it.

The metered time is read off the shutter dial: it snaps to the nearest 1/3-stop speed.
A loaded film also has **reciprocity failure** (`reciprocity` in `stocks.json`, fitted to
the makers' datasheets: Schwarzschild's law past a threshold time). On long exposures the
film loses speed, so the meter lengthens the time to make up for it (Tri-X metered at 10 s
shoots about 49 s, as Kodak's table says), and the develop takes the loss back off. A
manual long time is used as set, and the meter's scale shows the film under by the loss;
it develops that way too. Shots without a loaded film have no reciprocity failure.

With ISO or shutter manual, the shot's settings are computed from the viewfinder's auto
exposure. The meter line shows what the shot will use and how many stops that is from auto,
and the negative records it as `captureEv`. White balance needs nothing extra: the RAW
pipeline already uses the shot's own white-balance gains.

The viewfinder is only a meter while the sensor can follow the scene. In the dark the Pixel's
auto exposure stops at the sensor's top analog ISO and 1/15 s, then adds gain after the sensor
and keeps the scene dark on purpose, like night. From there the meter reads hidden RAW
**metering frames** instead (at most one every 1.5 s, up to 2 s long), measured with the
develop's own centre-weighted meter. So in a dark room it asks for seconds, not 1/15. If even
a 2 s frame is too dark to read, the meter line shows **LO**: the scene needs at least that time.

**Flash in manual exposure** (a loaded film, or manual ISO) works like a film camera's TTL
flash. With the shutter on auto the time is the sync speed, **1/60**, and the meter scale shows
the background at that speed. Pressing the shutter fires a hidden pre-flash frame; the flash's
own share of it sets the flash power (51 levels) for the shot to land on the meter's exposure
plus any EV compensation. The negative records the exposure the shot really got, measured
from its RAW, so a subject the flash can't reach develops underexposed. The Pixel's LED stays
lit for the whole exposure (it isn't a pulse), so at 1/60 and ISO 800 full power reaches about
1 m. A manual shutter time is used as set, to drag the shutter on purpose.

## Stocks (`app/src/main/assets/stocks.json`)

| id | look | RMS granularity |
|---|---|---|
| portra400_spectral | soft, warm colour negative (default) | 11 |
| portra160_spectral | softer, finer Portra | 9 (est.) |
| portra800_spectral | grainier, warmer Portra | 15 (est.) |
| gold200_spectral | warm, saturated consumer negative | 12 (est.) |
| ultramax400_spectral | like Gold, a bit less warm, more grain | 14 (est.) |
| ektar100_spectral | saturated, finest grain (slowest to develop) | 6 |
| cine800t_spectral | Vision3 500T without remjet: tungsten, strong red halation | 14 |
| e100_spectral | Ektachrome slide, viewed directly (no print) | 8 |
| slide50 | contrasty, vivid slide | 8 |
| tmax100 | very fine, even B&W | 8 |
| tmax400 | fine B&W, smoother than Tri-X | 10 |
| trix400 | classic B&W | 17 |
| delta3200 | heavy B&W grain | 30 |

The `_spectral` stocks use measured Kodak data (see below). The others are still
parametric (hand-tuned) until they get measured data.

"est." means Kodak publishes only a Print Grain Index for that film, so the RMS value is
an estimate. All sizes are in micrometres on a 36 mm frame, so you can add your own stock
by editing the JSON. The phone app and the desktop tool read the same file.

### Spectral stocks

Parametric stocks use a hand-tuned 3x3 sensitivity matrix, one S-curve per layer and a
generic paper. A stock with a `"spectral"` asset uses measured data instead:

1. **Exposure:** the film's three spectral sensitivity curves, integrated against an
   sRGB-to-spectrum basis (Mallett and Yuksel 2019) lit by D55, give the layer exposures.
2. **Negative:** Kodak's per-layer characteristic curves, with DIR couplers. The density
   each layer forms releases inhibitors that lower the exposure of itself and the other
   layers after diffusing about 20 um. That gives film's colour inter-image effects and edge
   sharpening, while a grey still lands on the measured curves.
3. **Grain:** the same Boolean model as every other stock.
4. **Print:** per wavelength (380 to 780 nm, 5 nm), an enlarger lamp (3400 K, KG3 heat
   filter, dichroic M/Y filters solved so mid-grey prints neutral) shines through the
   negative's dye spectra and orange mask onto the paper's measured sensitivities. The
   paper's curves give its dye amounts, and its dye spectra viewed under D50 through the
   CIE 1931 observer give the final sRGB.
5. **Slide film** (Ektachrome) has no print. Its couplers act on the first-developer silver
   (max density minus dye density), and the film's own dyes and base are viewed under D50.

`desktop/make_spectral.py` bakes this from [spektrafilm](https://github.com/andreavolpato/spektrafilm)
profiles (Kodak Portra 160/400/800, Gold 200, UltraMax 400, Ektar 100, and Vision3 500T
for CineStill 800T, all printed on Portra Endura paper, plus Ektachrome 100, a slide viewed
directly) into
`app/src/main/assets/spectral/*.json`, so the phone only does per-pixel sums. That data is
by Andrea Volpato under **CC BY-SA 4.0** (see `assets/spectral/LICENSE-spektrafilm.txt`;
each asset's `license` field lists the changes). It stays CC BY-SA if you redistribute it.

Checked against spektrafilm's own regression data for Portra 400 (grey ramp, spatial and
random effects off): the negative density matches exactly. The print is within 0.04 in sRGB (about 0.01 on
average): mid-grey is exactly neutral, highlights are slightly brighter and warmer, and
deep shadows are slightly magenta. Not modelled: spektrafilm's newer spectral upsampling
(Hanatos 2025), the long tail of DIR diffusion, print glare and gamut compression.

To bake another stock, get spektrafilm and run:

```bash
uv sync --project desktop     # once: desktop/.venv with numpy, opencv, rawpy, colour-science
uv run --project desktop python desktop/make_spectral.py SPEKTRAFILM/src/spektrafilm/data kodak_portra_400 kodak_portra_endura \
    -o app/src/main/assets/spectral/kodak_portra_400.json
```

Then add a stock entry with `"spectral": "spectral/<file>.json"`.

## Build and install

1. Install **Android Studio** (Koala or newer) and open this `FilmLab` folder.
2. Let it sync. It downloads Gradle 8.7 and the Android SDK 34, and creates the
   wrapper JAR.
3. On the Pixel: Settings → About phone → tap *Build number* 7 times. Then Developer
   options → *USB debugging* on.
4. Plug the phone in and press **Run ▶**.

On the phone:
- **Camera screen: shoot.** You get a DNG and a stored negative in about a second. The
  thumbnail next to the shutter opens the last shot. **Darkroom** opens the gallery.
- **Darkroom** is a grid of every picture: undeveloped negatives and developed photos.
  Tap one to open it. **Long-press to start selecting**, tap more (or **All**), then
  **Delete**. That removes everything for those pictures: negative, DNG and developed
  JPEGs. Each undeveloped negative takes about 25 MB of app storage.
- **Develop screen:** pick a stock, EV and grain and press **Develop**. It remembers your
  last settings. Each negative develops once, because its source is deleted afterwards.
  After that the screen just shows the photo. Tap it to open the full-size JPEG.
- One develop runs at a time and keeps going if you leave its screen. The Darkroom shows
  its progress. The camera is closed whenever you're not on the camera screen.
- **Grain size** scales the crystal radius (1.0× is the calibrated stock).

## Desktop tool (`desktop/`)

It's the same model, run on CPU in C with OpenMP, for camera raws (DNG, ARW, NEF, CR2, RAF,
RW2, read with rawpy/LibRaw) or any photo:

```bash
uv sync --project desktop     # once: desktop/.venv from desktop/pyproject.toml + uv.lock
uv run --project desktop python desktop/filmsim.py PXL_20261216.dng --stock portra400_spectral --ev 0.3
uv run --project desktop python desktop/filmsim.py photo.jpg --stock trix400 --grain 1.5
uv run --project desktop python desktop/filmsim.py PXL_20261216.dng --format 66   # 6x6: square crop, as 56 mm of film
```

`--format` takes the app's film formats (`sensor`, `135`, `half`, `645`, `66`, `67`, `69`,
`xpan`): the image is cropped to the format's aspect and treated as that much film, so grain,
halation and optics scale with the frame. A small image at a large format puts a lot of film
in each pixel and develops slowly. Without `--format` the whole image is 36 mm along its long side, as on the phone (a full-frame
camera's raw is then at its real size).

`grain.c` is a line-for-line twin of `grain.comp`. It compiles itself on first run and
needs `gcc`. On Windows, use WSL.

## Files

```
app/src/main/java/com/sijan/filmlab/
  CameraController.kt   Camera2 RAW session
  RawFrame.kt           Bayer data + calibration metadata, meter
  GpuFilmLab.kt         EGL context + 7-pass compute pipeline
  FilmStock.kt          stock model, grain-size solver, print colour timing
  Spectral.kt           measured film/paper data for spectral stocks
  Negatives.kt          kept negatives (exact RawFrame on disk) for developing later
  Saver.kt              DNG + JPEG to MediaStore
  Lab.kt                app-wide darkroom: GPU thread, develop job, negative store
  MainActivity.kt       camera screen (capture only) and its controls
  CaptureSettings.kt    focus/WB/ISO/shutter/EV/flash settings, saved in prefs
  Dials.kt              command dial and exposure meter views
  DarkroomActivity.kt   gallery of negatives
  DevelopActivity.kt    develop one negative (stock, EV, grain)
app/src/main/assets/shaders/*.comp
app/src/main/assets/spectral/   baked spectral stocks (CC BY-SA 4.0) + license
desktop/filmsim.py, grain.c, make_spectral.py
```
