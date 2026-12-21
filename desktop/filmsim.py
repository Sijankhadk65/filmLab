#!/usr/bin/env python3
"""FilmLab desktop: same film model as the Android app, for DNGs on your laptop.

    python filmsim.py PXL_123.dng --stock portra400_spectral --ev 0 -o out.jpg
    python filmsim.py photo.jpg --stock trix400          # sRGB input also works
    python filmsim.py PXL_123.dng --format 66            # 6x6: square crop, 56 mm of film
    python filmsim.py PXL_123.dng --stock trix400 --exposure-time 8   # shot at 8 s with the film loaded

Pipeline (identical to the phone):
  RAW -> linear scene RGB -> meter -> halation -> emulsion layer exposure
  -> H&D curve (density) -> Poisson grain field (Boolean model, 8x8 subpixel)
  -> enlarger optics blur -> print paper curve -> scan levels -> sRGB
Spectral stocks ("spectral" in stocks.json) use measured data instead
(make_spectral.py): measured curves + DIR couplers -> grain -> optics blur
-> spectral print on measured paper -> D50 view -> sRGB.
"""
import argparse, ctypes, json, math, os, subprocess, sys, time
import numpy as np
import cv2

HERE = os.path.dirname(os.path.abspath(__file__))
STOCKS = os.path.join(HERE, "stocks.json")
if not os.path.exists(STOCKS):
    STOCKS = os.path.join(HERE, "..", "app", "src", "main", "assets", "stocks.json")
ASSETS = os.path.join(HERE, "..", "app", "src", "main", "assets")
LN10 = math.log(10.0)
LOG_MID = math.log10(0.18)

# Film formats, as in the app's FilmFormat.kt (keep the two in step): id -> (name, long mm,
# short mm). The image is cropped (centred, even-aligned) to the format's aspect and treated
# as that much film, so grain, halation and optics scale with the frame. "sensor" is the
# uncropped frame, 36 mm along its long side.
FORMATS = {
    "sensor": ("Sensor", 36.0, 27.0),
    "135": ("35 mm", 36.0, 24.0),
    "half": ("Half frame", 24.0, 18.0),
    "645": ("6x4.5", 56.0, 42.0),
    "66": ("6x6", 56.0, 56.0),
    "67": ("6x7", 70.0, 56.0),
    "69": ("6x9", 84.0, 56.0),
    "xpan": ("Panoramic", 65.0, 24.0),
}


def format_crop(w, h, fmt):
    """(x, y, width, height) of format `fmt` in a w x h image: FilmFormat.crop."""
    if fmt == "sensor":
        return 0, 0, w, h
    _, lm, sm = FORMATS[fmt]
    aspect = lm / sm
    landscape = w >= h
    long_, short = (w, h) if landscape else (h, w)
    cl, cs = long_, short
    if long_ / short > aspect:
        cl = int(short * aspect)
    else:
        cs = int(long_ / aspect)
    cl &= ~1; cs &= ~1
    cw, ch = (cl, cs) if landscape else (cs, cl)
    return ((w - cw) // 2) & ~1, ((h - ch) // 2) & ~1, cw, ch


def format_um_per_px(cw, ch, fmt):
    """Film per pixel for a crop of format `fmt`: FilmFormat.umPerPx."""
    return FORMATS[fmt][1] * 1000.0 / max(cw, ch)


def load_lib():
    so = os.path.join(HERE, "libgrain.so")
    src = os.path.join(HERE, "grain.c")
    if not os.path.exists(so) or os.path.getmtime(so) < os.path.getmtime(src):
        subprocess.check_call(["gcc", "-O3", "-march=native", "-ffast-math", "-fopenmp",
                               "-shared", "-fPIC", src, "-o", so, "-lm"])
    lib = ctypes.CDLL(so)
    lib.grain_layer.restype = ctypes.c_double
    lib.grain_layer.argtypes = [ctypes.c_void_p, ctypes.c_int, ctypes.c_int, ctypes.c_void_p,
                                ctypes.c_float, ctypes.c_float, ctypes.c_uint32]
    return lib


def grain_mu_um(rms, spread):
    """Mean grain radius (um) that gives the published RMS granularity.
    Boolean model, mean-field: sigma_D = log10(e) * sqrt(D ln10 E[a^2] / (E[a] A)),
    with D = 1, A = 48 um circular aperture, log-normal radii (E[a^2]/E[a] = pi mu^2 e^(5 s^2))."""
    s2 = math.log(1 + spread * spread)
    A = math.pi * 24.0 ** 2
    k = 0.4342945 * math.sqrt(LN10 * math.pi * math.exp(5 * s2) / A)
    return (rms / 1000.0) / k


def load_spectral(stock):
    from make_spectral import Model
    with open(os.path.join(ASSETS, stock["spectral"])) as f:
        a = json.load(f)
    return Model(a), a["dir_diffusion_um"]


def logistic(x):
    return 1.0 / (1.0 + np.exp(-x))


# ---------------------------------------------------------------- input
def read_linear(path):
    if path.lower().endswith((".dng", ".nef", ".cr2", ".arw", ".raf", ".rw2")):
        import rawpy
        with rawpy.imread(path) as raw:
            rgb = raw.postprocess(gamma=(1, 1), no_auto_bright=True, output_bps=16,
                                  use_camera_wb=True, output_color=rawpy.ColorSpace.sRGB,
                                  demosaic_algorithm=rawpy.DemosaicAlgorithm.AHD)
        return rgb.astype(np.float32) / 65535.0
    img = cv2.imread(path, cv2.IMREAD_UNCHANGED)
    img = cv2.cvtColor(img, cv2.COLOR_BGR2RGB).astype(np.float32)
    img /= 65535.0 if img.max() > 255 else 255.0
    return np.where(img <= 0.04045, img / 12.92, ((img + 0.055) / 1.055) ** 2.4).astype(np.float32)


def reciprocity_loss_ev(stock, sec):
    """Stops the film loses to reciprocity failure at an exposure of sec seconds (Schwarzschild;
    "reciprocity" in stocks.json), as FilmStock.kt's Reciprocity.lossEv."""
    r = stock.get("reciprocity")
    if not r or sec is None or sec <= r["tc_s"]:
        return 0.0
    return (1.0 - r["p"]) * math.log2(sec / r["tc_s"])


def meter(lin, ev):
    """Centre-weighted log-average metering, like a lab scanner's auto exposure."""
    h, w, _ = lin.shape
    c = lin[int(h * .2):int(h * .8):4, int(w * .2):int(w * .8):4]
    lum = c @ np.array([0.2126, 0.7152, 0.0722], np.float32)
    key = math.exp(float(np.mean(np.log(lum + 1e-4))))
    return 0.18 / max(key, 1e-4) * 2.0 ** ev


# ---------------------------------------------------------------- print fit
def print_fit(stock):
    """Per layer, find the paper offset so a neutral 18% grey prints as 18% grey
    (times the stock's tint) after scan levels: what a lab colour-timer does."""
    pd, pg = stock["print_dmax"], stock["print_gamma"]
    ps = 4.0 * pg / pd
    fog = stock["fog"]
    sens = np.array(stock["sens"], np.float64)
    res = []
    for l in range(3):
        dmax, g = stock["neg_dmax"][l], stock["neg_gamma"][l]
        slope = 4.0 * g / dmax
        e_mid = 0.18 * sens[l].sum()
        d_mid = fog + dmax * logistic(slope * (math.log10(e_mid) - LOG_MID))

        def out(D, c):
            return 10.0 ** (-pd * logistic(ps * (-D - c)))

        target = 0.18 * 2.0 ** stock["tint"][l]
        lo, hi = -1.5, 0.5
        for _ in range(80):
            c = 0.5 * (lo + hi)
            blk, wht = out(fog, c), out(fog + dmax, c)
            v = (out(d_mid, c) - blk) / (wht - blk)
            if v > target: hi = c   # larger c -> brighter? check monotonic below
            else: lo = c
        c = 0.5 * (lo + hi)
        res.append((c, out(fog, c), out(fog + dmax, c)))
    return ps, res


# ---------------------------------------------------------------- pipeline
def develop(lin, stock, ev=0.0, seed=1234, lib=None, verbose=True, frame_px=None, grain_scale=1.0,
            um_per_px=None):
    lib = lib or load_lib()
    h, w, _ = lin.shape
    if um_per_px is None:   # 36 mm along the long side, as the app; frame_px: input is a crop of a wider frame
        um_per_px = 36000.0 / (frame_px or max(w, h))
    t0 = time.time()
    k = meter(lin, ev)
    E = lin * k

    # halation: bright highlights scatter off the film base back into the red layer
    hal = stock["halation"]
    if hal["strength"] > 0:
        q = cv2.resize(E, (max(1, w // 4), max(1, h // 4)), interpolation=cv2.INTER_AREA)
        hl = np.maximum(q @ np.array([0.2126, 0.7152, 0.0722], np.float32) - hal["threshold"], 0)
        sig = hal["radius_um"] / um_per_px / 4.0
        hl = cv2.GaussianBlur(hl, (0, 0), sig)
        hl = cv2.resize(hl, (w, h), interpolation=cv2.INTER_LINEAR)
        E = E + hal["strength"] * hl[..., None] * np.array(hal["tint"], np.float32)

    # emulsion layers -> characteristic curve -> density
    spec = load_spectral(stock) if "spectral" in stock else None
    if spec:
        m, dir_um = spec
        LE = np.log10(np.maximum(np.maximum(E, 0) @ m.A.T, 1e-10))
        d1 = m.lut(LE, m.le, m.curve)
        inhibit = ((m.dmax - d1 if m.positive else d1) @ m.mdir).astype(np.float32)
        inhibit = cv2.GaussianBlur(inhibit, (0, 0), dir_um / um_per_px)   # DIR couplers diffuse
        D = np.maximum(m.lut(LE - inhibit, m.le, m.curve0), 0).astype(np.float32)
    else:
        sens = np.array(stock["sens"], np.float32)
        LE = np.log10(np.maximum(E @ sens.T, 1e-6))
        dmax = np.array(stock["neg_dmax"], np.float32)
        slope = 4.0 * np.array(stock["neg_gamma"], np.float32) / dmax
        D = (stock["fog"] + dmax * logistic(slope * (LE - LOG_MID))).astype(np.float32)

    # grain
    layers = 1 if stock["type"] == "bw" else 3
    T = np.empty_like(D)
    grains = 0.0
    for l in range(layers):
        sp = stock["grain_spread"]
        mu = grain_mu_um(stock["rms_granularity"], sp) * stock["layer_grain"][l] * grain_scale / um_per_px
        Dl = np.ascontiguousarray(D[..., l])
        Tl = np.empty_like(Dl)
        lib.grain_layer(Dl.ctypes.data, w, h, Tl.ctypes.data, mu, sp, seed + 7919 * l)
        T[..., l] = Tl
        grains += float(Dl.sum()) * LN10 / (math.pi * mu * mu * (1 + sp * sp))
    if layers == 1:
        T[..., 1] = T[..., 2] = T[..., 0]

    # enlarger / scanner optics
    T = cv2.GaussianBlur(T, (0, 0), stock["optics_um"] / um_per_px)

    # print
    if spec:
        Dn = -np.log10(np.maximum(T, 1e-6))
        out = np.empty_like(Dn)
        for y in range(0, h, 64):   # spectral sums: (rows x w x 81) per chunk
            out[y:y + 64] = m.print_linear(Dn[y:y + 64].astype(np.float64))
        out = np.clip(out, 0, 1)
        srgb = np.where(out <= 0.0031308, out * 12.92, 1.055 * out ** (1 / 2.4) - 0.055)
        if verbose:
            print(f"  {stock['id']}: {w}x{h}, {grains/1e9:.2f} billion grains, {time.time()-t0:.1f}s")
        return (srgb * 255 + 0.5).astype(np.uint8), grains
    ps, fit = print_fit(stock)
    Dn = -np.log10(np.maximum(T, 1.0 / 512))
    out = np.empty_like(Dn)
    for l in range(3):
        c, blk, wht = fit[l]
        v = 10.0 ** (-stock["print_dmax"] * logistic(ps * (-Dn[..., l] - c)))
        out[..., l] = (v - blk) / (wht - blk)
    lum = out @ np.array([0.2126, 0.7152, 0.0722], np.float32)
    out = lum[..., None] + stock["saturation"] * (out - lum[..., None])
    out = np.clip(out, 0, 1)
    srgb = np.where(out <= 0.0031308, out * 12.92, 1.055 * out ** (1 / 2.4) - 0.055)
    if verbose:
        print(f"  {stock['id']}: {w}x{h}, {grains/1e9:.2f} billion grains, {time.time()-t0:.1f}s")
    return (srgb * 255 + 0.5).astype(np.uint8), grains


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("input")
    ap.add_argument("--stock", default="portra400_spectral")
    ap.add_argument("--ev", type=float, default=0.0)
    ap.add_argument("--seed", type=int, default=1234)
    ap.add_argument("--frame-px", type=int, help="long side of the full 36mm frame in px if input is a crop")
    ap.add_argument("--grain", type=float, default=1.0, help="grain size multiplier")
    ap.add_argument("--format", choices=list(FORMATS),
                    help="film format: crop to its aspect and size the film by it, as the app does")
    ap.add_argument("--exposure-time", type=float, metavar="SEC",
                    help="the shot's exposure time, for a shot taken with --stock loaded as the film: "
                         "develops it with the film's reciprocity failure, as the app does. "
                         "Leave out for shots without a loaded film (no failure)")
    ap.add_argument("-o", "--output")
    a = ap.parse_args()
    stocks = {s["id"]: s for s in json.load(open(STOCKS))["stocks"]}
    if a.stock not in stocks:
        sys.exit("stocks: " + ", ".join(stocks))
    if a.format and a.frame_px:
        sys.exit("--format and --frame-px both set the film size: use one")
    lin = read_linear(a.input)
    um = None
    if a.format:
        x, y, cw, ch = format_crop(lin.shape[1], lin.shape[0], a.format)
        lin = np.ascontiguousarray(lin[y:y + ch, x:x + cw])
        um = format_um_per_px(cw, ch, a.format)
        print(f"{FORMATS[a.format][0]}: {cw}x{ch} px, {um:.2f} um/px")
    ev = a.ev
    loss = reciprocity_loss_ev(stocks[a.stock], a.exposure_time)
    if loss > 0:
        print(f"reciprocity failure at {a.exposure_time:g} s: -{loss:.2f} EV")
        ev -= loss
    img, _ = develop(lin, stocks[a.stock], ev, a.seed, frame_px=a.frame_px, grain_scale=a.grain, um_per_px=um)
    out = a.output or os.path.splitext(a.input)[0] + f"_{a.stock}.jpg"
    cv2.imwrite(out, cv2.cvtColor(img, cv2.COLOR_RGB2BGR), [cv2.IMWRITE_JPEG_QUALITY, 95])
    print("saved", out)


if __name__ == "__main__":
    main()
