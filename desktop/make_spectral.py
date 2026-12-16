#!/usr/bin/env python3
"""Bake a spectral film + print-paper pair into a compact asset for FilmLab.

    python make_spectral.py DATA_DIR kodak_portra_400 kodak_portra_endura \
        -o ../app/src/main/assets/spectral/kodak_portra_400.json
    python make_spectral.py DATA_DIR kodak_ektachrome_100 \
        -o ../app/src/main/assets/spectral/kodak_ektachrome_100.json   # slide: no paper

DATA_DIR is spektrafilm's src/spektrafilm/data
(https://github.com/andreavolpato/spektrafilm). It reads profiles/<film>.json,
profiles/<paper>.json and filters/heat_absorbing/schott/KG3.csv. The profiles are by Andrea Volpato,
licensed CC BY-SA 4.0, so the asset written here is too (see the "license" field and
app/src/main/assets/spectral/LICENSE-spektrafilm.txt).

Needs numpy and colour-science (CIE 1931 2-degree observer, D-illuminants,
Mallett-Yuksel 2019 sRGB basis spectra, CAT02). The phone never runs this: it reads the
precomputed products below and only does per-pixel sums.

The model, per pixel (see README "Spectral stocks"):
  1. layer exposure  E = A * linear_sRGB          A = film sensitivity x (Mallett basis x D55)
  2. DIR couplers    logE' = logE - blur(D(logE) * Mdir); D = curve0(logE')
  3. grain           (unchanged Boolean model on the per-layer density)
  4. print           paper_raw_j = sum_l W_j(l) 10^-(sum_k D_k dye_k(l) + base(l))
                     W = lamp x KG3 x dichroic C/M/Y x paper sensitivity / geomean(mid-grey)
  5. paper           Dp = paper_curve(log10 paper_raw)
  6. view            rgb = sum_l V(l) 10^-(sum_j Dp_j pdye_j(l) + pbase(l))
                     V = D50 x CIE 1931 CMFs, then CAT02 D50->D65 and XYZ->linear sRGB
"""
import argparse
import json
import math
import os

import numpy as np

WL = np.arange(380.0, 780.1, 5.0)          # 81 samples, same grid as spektrafilm
MIDGRAY = 0.184                             # spektrafilm's mid-grey reference

# spektrafilm DIR coupler gammas for negative film (params_builder._apply_film_specifics;
# donor row, receiver column).
DIR_SAME = (0.336, 0.319, 0.273)
DIR_R_TO_GB = (0.353, 0.302)
DIR_G_TO_RB = (0.154, 0.353)
DIR_B_TO_RG = (0.168, 0.226)
# ... and for positive (reversal) film, where they act on the developed silver.
DIR_POSITIVE = ((0.12, 0.08, 0.06), (0.12, 0.06), (0.08, 0.06), (0.06, 0.06))
DIR_DIFFUSION_UM = 20.0
ENLARGER_K = 3400.0                         # tungsten-halogen enlarger lamp
# spektrafilm's "custom" dichroic C, M, Y filters: erf edges (nm) and transition widths
DICHROIC_EDGES = (516.0, 500.0, 610.0, 607.0)
DICHROIC_TRANSITIONS = (12.0, 8.0, 8.0, 8.0)


def load_profile(d, name):
    with open(os.path.join(d, "profiles", name + ".json")) as f:
        p = json.load(f)
    data = p["data"]
    assert np.allclose(data["wavelengths"], WL), "profile is not on the 380-780/5 nm grid"
    return p


def arr(x):
    return np.nan_to_num(np.asarray(x, dtype=np.float64))


def resample(sd):
    """colour SpectralDistribution(s) -> values on WL (linear interpolation, no SciPy)."""
    w = np.asarray(sd.wavelengths, dtype=np.float64)
    v = np.asarray(sd.values, dtype=np.float64)
    if v.ndim == 1:
        return np.interp(WL, w, v)
    return np.stack([np.interp(WL, w, v[:, i]) for i in range(v.shape[1])], axis=1)


def norm_mean(x):
    """spektrafilm normalises every illuminant to mean 1 over the grid."""
    return x / np.mean(x)


def blackbody(t):
    lam = WL * 1e-9
    h, c, k = 6.62607015e-34, 2.99792458e8, 1.380649e-23
    return 2 * h * c * c / lam ** 5 / (np.exp(h * c / (lam * k * t)) - 1)


def kg3(d):
    t = np.loadtxt(os.path.join(d, "filters", "heat_absorbing", "schott", "KG3.csv"), delimiter=",")
    t = t[np.unique(t[:, 0], return_index=True)[1]]
    return np.clip(np.interp(WL, t[:, 0], t[:, 1]), 0.0, 1.0)


def dichroics():
    """spektrafilm create_combined_dichroic_filter: columns C, M, Y transmittance."""
    erf = np.vectorize(math.erf)
    e, t = DICHROIC_EDGES, DICHROIC_TRANSITIONS
    f = np.zeros((WL.size, 3))
    f[:, 2] = erf((WL - e[0]) / t[0])
    f[:, 1] = np.where(WL <= 550, -erf((WL - e[1]) / t[1]), erf((WL - e[2]) / t[2]))
    f[:, 0] = -erf((WL - e[3]) / t[3])
    return f / 2 + 0.5


def enlarger(lamp, filters, cc):
    """Kodak CC units: 100 = density 1.0. cc is C, M, Y."""
    trans = 10.0 ** (-np.asarray(cc, dtype=np.float64) / 100.0)
    return lamp * np.prod(1 - (1 - filters) * (1 - trans), axis=1)


def cdf_model(x, model):
    """spektrafilm 'cdfs' density model: per channel, a sum of normal CDFs."""
    c = np.asarray(model["centers"]); a = np.asarray(model["amplitudes"]); s = np.asarray(model["sigmas"])
    out = np.zeros((x.size, 3))
    erf = np.vectorize(math.erf)
    for ch in range(3):
        for i in range(c.shape[1]):
            out[:, ch] += a[ch, i] * 0.5 * (1 + erf((x - c[ch, i]) / s[ch, i] / math.sqrt(2)))
    return out


def dir_matrix(positive=False):
    same, r_gb, g_rb, b_rg = DIR_POSITIVE if positive else (DIR_SAME, DIR_R_TO_GB, DIR_G_TO_RB, DIR_B_TO_RG)
    m = np.diag(same).astype(np.float64)
    m[0, 1], m[0, 2] = r_gb
    m[1, 0], m[1, 2] = g_rb
    m[2, 0], m[2, 1] = b_rg
    return m


def curves_before_couplers(curves, le, m, positive=False):
    """spektrafilm compute_density_curves_before_dir_couplers. In positive film the
    inhibitor comes from the first-developer silver, i.e. max density - dye density."""
    silver = curves.max(axis=0) - curves if positive else curves
    le0 = le[:, None] - silver @ m
    if positive:
        return np.stack([-np.interp(le, le0[:, i], -curves[:, i]) for i in range(3)], axis=1)
    return np.stack([np.interp(le, le0[:, i], curves[:, i]) for i in range(3)], axis=1)


class Model:
    """CPU reference of the phone's spectral path (no grain, no spatial effects)."""

    def __init__(self, a):
        self.A = np.asarray(a["exposure_matrix"])
        self.le = np.linspace(*a["log_exposure"])
        self.curve = np.asarray(a["neg_curves"]); self.curve0 = np.asarray(a["neg_curves0"])
        self.mdir = np.asarray(a["dir_matrix"])
        s = np.asarray(a["spectra"])                    # 81 x 16
        self.ndye, self.nbase = s[:, 0:3], s[:, 3]
        self.W = s[:, 4:7]
        self.pdye, self.pbase = s[:, 8:11], s[:, 11]
        self.V = s[:, 12:15]
        self.ple = np.linspace(*a["paper_log_exposure"])
        self.pcurve = np.asarray(a["paper_curves"])
        self.positive = bool(a.get("positive", False))   # reversal film: viewed directly
        self.dmax = self.curve.max(axis=0)

    @staticmethod
    def lut(x, grid, table):
        return np.stack([np.interp(x[..., i], grid, table[:, i]) for i in range(3)], axis=-1)

    def negative(self, log_e):
        d = self.lut(log_e, self.le, self.curve)
        silver = self.dmax - d if self.positive else d
        return self.lut(log_e - silver @ self.mdir, self.le, self.curve0)

    def paper_log_raw(self, d):
        spec = d @ self.ndye.T + self.nbase
        return np.log10(np.maximum((10.0 ** -spec) @ self.W, 1e-10))

    def view(self, dp):
        spec = dp @ self.pdye.T + self.pbase
        return (10.0 ** -spec) @ self.V

    def print_linear(self, d):
        if self.positive:   # a slide: its own dyes (in the paper columns) on a lightbox
            return self.view(d)
        return self.view(self.lut(self.paper_log_raw(d), self.ple, self.pcurve))

    def render(self, lin_srgb):
        e = np.maximum(lin_srgb @ self.A.T, 1e-10)
        return self.print_linear(self.negative(np.log10(e)))


def illuminant(colour, name):
    """spektrafilm standard_illuminant names: CIE illuminants, plus T = incandescent (tungsten)."""
    if name == "T":
        return colour.SDS_LIGHT_SOURCES["Incandescent"]
    return colour.SDS_ILLUMINANTS[name]


def view_weights(colour, illuminant_name):
    """D50 (or other) x CIE 1931 CMFs -> XYZ (Y of the illuminant = 1) -> CAT02 -> linear sRGB."""
    cmfs = resample(colour.MSDS_CMFS["CIE 1931 2 Degree Standard Observer"])
    view_ill = norm_mean(resample(illuminant(colour, illuminant_name)))
    xyz_w = (view_ill @ cmfs) / (view_ill @ cmfs[:, 1])
    srgb = colour.RGB_COLOURSPACES["sRGB"]
    cat = colour.adaptation.matrix_chromatic_adaptation_VonKries(
        xyz_w, colour.xy_to_XYZ(srgb.whitepoint), transform="CAT02")
    to_rgb = srgb.matrix_XYZ_to_RGB @ cat
    return (view_ill[:, None] * cmfs) / (view_ill @ cmfs[:, 1]) @ to_rgb.T


def film_part(colour, film):
    """Exposure matrix, curves and couplers: shared by negative and positive film."""
    fd = film["data"]
    positive = film["info"]["type"] == "positive"
    # Mallett 2019 basis lit by the film's reference illuminant
    ref = norm_mean(resample(illuminant(colour, film["info"]["reference_illuminant"])))
    basis = resample(colour.recovery.MSDS_BASIS_FUNCTIONS_sRGB_MALLETT2019)
    sens = 10.0 ** arr(fd["log_sensitivity"])
    a = (basis * ref[:, None]).T @ sens                    # rgb x layer
    mid = (ref * MIDGRAY) @ sens
    exposure_matrix = (a / mid[1]).T                        # layer x rgb, mid-grey green = 1
    # curves min-subtracted, as spektrafilm develops them
    le = np.asarray(fd["log_exposure"], dtype=np.float64)
    curves = arr(fd["density_curves"]); curves -= curves.min(axis=0)
    mdir = dir_matrix(positive)
    curves0 = curves_before_couplers(curves, le, mdir, positive)
    return {
        "exposure_matrix": exposure_matrix.tolist(),
        "log_exposure": [float(le[0]), float(le[-1]), int(le.size)],
        "neg_curves": curves.tolist(), "neg_curves0": curves0.tolist(),
        "dir_matrix": mdir.tolist(), "dir_diffusion_um": DIR_DIFFUSION_UM,
    }, exposure_matrix


def build_positive(film):
    """Reversal film: no print. The slide's own dyes + base, viewed under its illuminant.
    Spectra keep the negative layout: film dye in the 'paper' columns, print weights 0."""
    import colour
    base, exposure_matrix = film_part(colour, film)
    fd = film["data"]
    n = base["log_exposure"][2]
    base.update(positive=True,
                paper_log_exposure=base["log_exposure"], paper_curves=np.zeros((n, 3)).tolist())
    dye, dbase = arr(fd["channel_density"]), arr(fd["base_density"])
    V = view_weights(colour, film["info"]["viewing_illuminant"])
    z = np.zeros_like(WL)
    spectra = np.column_stack([dye, dbase, z, z, z, z, dye, dbase, V, z])
    out = dict(base, spectra=spectra.tolist())
    m = Model(out)
    out["mid_grey_print"] = m.print_linear(m.negative(np.log10(exposure_matrix @ np.full(3, MIDGRAY)))).tolist()
    return out


def build(film, paper, heat_filter, tint=(0.0, 0.0, 0.0), filters_my=None):
    import colour

    fd, pd = film["data"], paper["data"]

    base, exposure_matrix = film_part(colour, film)

    # 3. print: lamp x KG3 x dichroic filters x paper sensitivity
    lamp = norm_mean(blackbody(ENLARGER_K)) * heat_filter
    filters = dichroics()
    psens = 10.0 ** arr(pd["log_sensitivity"])
    ple = np.asarray(pd["log_exposure"], dtype=np.float64)
    pcurves = cdf_model(ple, pd["density_curves_model"])

    V = view_weights(colour, paper["info"]["viewing_illuminant"])
    base.update({
        "paper_log_exposure": [float(ple[0]), float(ple[-1]), int(ple.size)],
        "paper_curves": pcurves.tolist(),
    })
    ndye, nbase = arr(fd["channel_density"]), arr(fd["base_density"])
    pdye, pbase = arr(pd["channel_density"]), arr(pd["base_density"])

    def asset(cc):
        light = enlarger(lamp, filters, cc)
        W = light[:, None] * psens
        if d_mid is not None:   # normalise print exposure: mid-grey geomean = 1
            W = W / np.exp(np.mean(np.log((10.0 ** -(d_mid @ ndye.T + nbase)) @ W)))
        z = np.zeros_like(WL)
        spectra = np.column_stack([ndye, nbase, W, z, pdye, pbase, V, z])
        return dict(base, spectra=spectra.tolist())

    # mid-grey negative density (couplers are neutral on a grey by construction)
    d_mid = None
    d_mid = Model(asset((0, 0, 0))).negative(np.log10(exposure_matrix @ np.full(3, MIDGRAY)))
    target = np.asarray(tint, dtype=np.float64)

    # Neutral filtration: solve the M and Y filters (C = 0) so mid-grey prints neutral
    # (x 2^tint), as a printer does with a grey card. Exposure stays geomean-normalised.
    def f(my):
        rgb = Model(asset((0.0, my[0], my[1]))).print_linear(d_mid)
        r = np.log2(rgb) - np.mean(np.log2(rgb)) - (target - target.mean())
        return np.array([r[0], r[2]])
    my = np.array([50.0, 50.0])
    for _ in range(0 if filters_my is not None else 30):
        r = f(my)
        if np.max(np.abs(r)) < 1e-9:
            break
        J = np.column_stack([(f(my + e) - r) / 1e-3 for e in np.eye(2) * 1e-3])
        my -= np.linalg.solve(J, r)
    if filters_my is not None:
        my = np.asarray(filters_my, dtype=np.float64)
    out = asset((0.0, my[0], my[1]))
    out["enlarger_filters_cmy"] = [0.0, float(my[0]), float(my[1])]
    out["mid_grey_print"] = Model(out).print_linear(d_mid).tolist()
    return out


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("data", help="spektrafilm src/spektrafilm/data")
    ap.add_argument("film")
    ap.add_argument("paper", nargs="?", help="print paper (leave out for positive/slide film)")
    ap.add_argument("-o", "--out", required=True)
    ap.add_argument("--filters", nargs=2, type=float, metavar=("M", "Y"),
                    help="enlarger M and Y filters (Kodak CC) instead of solving for a neutral "
                         "mid-grey, e.g. spektrafilm's neutral_print_filters.json values")
    a = ap.parse_args()
    film = load_profile(a.data, a.film)
    if film["info"]["type"] == "positive":
        asset = build_positive(film)
        head = {
            "_doc": "Baked by desktop/make_spectral.py. Positive (slide) film, viewed directly: "
                    "spectra columns as for negatives, with the film's dye C,M,Y | base in the "
                    "paper columns, print weights 0. Wavelengths 380-780 nm, 5 nm.",
            "film": film["info"]["name"], "paper": None,
            "source": "https://github.com/andreavolpato/spektrafilm",
            "copyright": film["metadata"]["copyright"],
            "license": "CC BY-SA 4.0. Derived from spektrafilm profiles by Andrea Volpato "
                       "(%s, profile version %s). Changes: baked into exposure matrix "
                       "(Mallett 2019 basis under %s), min-subtracted positive curves and "
                       "pre-coupler curves (spektrafilm positive-film DIR coupler matrix, acting "
                       "on silver = max density - dye density), view weights %s x CIE 1931 "
                       "2-degree with CAT02 to sRGB. Full text: LICENSE-spektrafilm.txt."
                       % (a.film, film["metadata"]["version"], film["info"]["reference_illuminant"],
                          film["info"]["viewing_illuminant"]),
        }
        return write(a.out, head, asset, "mid-grey slide (linear sRGB): %s" % np.round(asset["mid_grey_print"], 4))
    if not a.paper:
        ap.error("negative film needs a print paper")
    paper = load_profile(a.data, a.paper)
    asset = build(film, paper, kg3(a.data), filters_my=a.filters)
    head = {
        "_doc": "Baked by desktop/make_spectral.py. See its docstring for the model. "
                "spectra columns: neg dye C,M,Y | neg base | print weight R,G,B | 0 | "
                "paper dye C,M,Y | paper base | view weight R,G,B (linear sRGB) | 0. "
                "Wavelengths 380-780 nm, 5 nm.",
        "film": film["info"]["name"], "paper": paper["info"]["name"],
        "source": "https://github.com/andreavolpato/spektrafilm",
        "copyright": film["metadata"]["copyright"],
        "license": "CC BY-SA 4.0. Derived from spektrafilm profiles by Andrea Volpato "
                   "(%s, %s, profile version %s). Changes: baked into exposure matrix "
                   "(Mallett 2019 basis under %s), min-subtracted negative curves and "
                   "pre-coupler curves (spektrafilm negative-film DIR coupler matrix), paper curves "
                   "evaluated from the fitted CDF model, enlarger %d K black body x Schott KG3 x "
                   "spektrafilm dichroic filters at M %.1f Y %.1f (solved for a neutral "
                   "mid-grey), view weights D50 x CIE 1931 2-degree with CAT02 to sRGB. "
                   "Full text: LICENSE-spektrafilm.txt."
                   % (a.film, a.paper, film["metadata"]["version"],
                      film["info"]["reference_illuminant"], ENLARGER_K,
                      asset["enlarger_filters_cmy"][1], asset["enlarger_filters_cmy"][2]),
    }
    write(a.out, head, asset, "filters C/M/Y %s mid-grey print (linear sRGB): %s"
          % (np.round(asset["enlarger_filters_cmy"], 2), np.round(asset["mid_grey_print"], 4)))


def write(path, head, asset, summary):
    head.update(asset)
    os.makedirs(os.path.dirname(os.path.abspath(path)), exist_ok=True)
    with open(path, "w") as f:
        json.dump(head, f, separators=(",", ":"))
        f.write("\n")
    print("wrote", path, summary)


if __name__ == "__main__":
    main()
