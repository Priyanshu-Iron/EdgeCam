"""Colour conversions and CIEDE2000 for the benchmark (M7 spec 7.3), from the published definitions only.

sRGB: IEC 61966-2-1. Display P3: SMPTE EG 432-1 primaries with the D65 white and the sRGB curve. Bradford: ICC specification.
CIEDE2000: Sharma, Wu and Dalal 2005, Color Research and Application 30(1), equations 1 to 22.
"""
import numpy as np

D65_WHITE = (0.95047, 1.0, 1.08883)
D50_WHITE = (0.96422, 1.0, 0.82521)
SRGB_TO_XYZ = np.array([[0.4124564, 0.3575761, 0.1804375], [0.2126729, 0.7151522, 0.0721750], [0.0193339, 0.1191920, 0.9503041]])


def _rgb_to_xyz(primaries_xy, white) -> np.ndarray:
    """Matrix whose columns are the primaries, scaled so that RGB (1, 1, 1) is the white."""
    columns = np.array([[x / y, 1.0, (1 - x - y) / y] for x, y in primaries_xy]).T
    return columns * np.linalg.solve(columns, white)


# Built from the primaries rather than typed in, so that P3 white and sRGB white are the same XYZ. Rounded tables made for
# a slightly different D65 (0.95046, 1, 1.08906) differ from it by up to 2e-4.
P3_TO_XYZ = _rgb_to_xyz([(0.680, 0.320), (0.265, 0.690), (0.150, 0.060)], D65_WHITE)
RGB_TO_XYZ = {"srgb": SRGB_TO_XYZ, "display-p3": P3_TO_XYZ}
BRADFORD_D65_TO_D50 = np.array([[1.0478112, 0.0228866, -0.0501270], [0.0295424, 0.9904844, -0.0170491], [-0.0092345, 0.0150436, 0.7521316]])

CHECKER_REFERENCE = "X-Rite ColorChecker Classic, post-November-2014 formulation, D50 2 degree"
# Patches 1 to 24, row by row from dark skin to black. Compared value by value with X-Rite's own CGATS file "ColorChecker24 -
# November2014 edition and newer" at https://babelcolor.com/index_htm_files/ColorChecker24_After_Nov2014.txt (2026-12-22).
CHECKER_LAB_D50 = [
    (37.54, 14.37, 14.92), (64.66, 19.27, 17.50), (49.32, -3.82, -22.54), (43.46, -12.74, 22.72), (54.94, 9.61, -24.79), (70.48, -32.26, -0.37),
    (62.73, 35.83, 56.50), (39.43, 10.75, -45.17), (50.57, 48.64, 16.67), (30.10, 22.54, -20.87), (71.77, -24.13, 58.19), (71.51, 18.24, 67.37),
    (28.37, 15.42, -49.80), (54.38, -39.72, 32.27), (42.43, 51.05, 28.62), (81.80, 2.67, 80.41), (50.63, 51.28, -14.12), (49.57, -29.71, -28.32),
    (95.19, -1.03, 2.93), (81.29, -0.57, 0.44), (66.89, -0.75, -0.06), (50.76, -0.13, 0.14), (35.63, -0.46, -0.48), (20.64, 0.07, -0.46),
]

_EPSILON, _KAPPA = 216 / 24389, 24389 / 27
_LINEAR_LIMIT = 0.04045 / 12.92  # the decoder's own breakpoint, so that encode inverts decode exactly


def _float(v) -> np.ndarray:
    v = np.asarray(v)
    return v if np.issubdtype(v.dtype, np.floating) else v.astype(np.float64)


def srgb_decode(v) -> np.ndarray:
    v = _float(v)
    return np.where(v <= 0.04045, v / 12.92, (np.maximum(v, 0.04045) + 0.055) ** 2.4 / 1.055**2.4)


def srgb_encode(v) -> np.ndarray:
    v = _float(v)
    return np.where(v <= _LINEAR_LIMIT, v * 12.92, 1.055 * np.maximum(v, _LINEAR_LIMIT) ** (1 / 2.4) - 0.055)


def _matrix(space: str) -> np.ndarray:
    if space not in RGB_TO_XYZ:
        raise ValueError(f"unknown colour space {space!r}")
    return RGB_TO_XYZ[space]


def linear_to_xyz(rgb, space: str = "srgb") -> np.ndarray:
    return np.asarray(rgb, dtype=np.float64) @ _matrix(space).T


def xyz_to_linear(xyz, space: str = "srgb") -> np.ndarray:
    return np.asarray(xyz, dtype=np.float64) @ np.linalg.inv(_matrix(space)).T


def bradford_d65_to_d50(xyz) -> np.ndarray:
    return np.asarray(xyz, dtype=np.float64) @ BRADFORD_D65_TO_D50.T


def bradford_d50_to_d65(xyz) -> np.ndarray:
    return np.asarray(xyz, dtype=np.float64) @ np.linalg.inv(BRADFORD_D65_TO_D50).T


def xyz_to_lab(xyz, white=D50_WHITE) -> np.ndarray:
    t = np.asarray(xyz, dtype=np.float64) / np.asarray(white)
    f = np.where(t > _EPSILON, np.cbrt(t), (_KAPPA * t + 16) / 116)
    return np.stack([116 * f[..., 1] - 16, 500 * (f[..., 0] - f[..., 1]), 200 * (f[..., 1] - f[..., 2])], axis=-1)


def lab_to_xyz(lab, white=D50_WHITE) -> np.ndarray:
    lab = np.asarray(lab, dtype=np.float64)
    fy = (lab[..., 0] + 16) / 116
    f = np.stack([fy + lab[..., 1] / 500, fy, fy - lab[..., 2] / 200], axis=-1)
    return np.where(f**3 > _EPSILON, f**3, (116 * f - 16) / _KAPPA) * np.asarray(white)


def linear_to_lab_d50(rgb, space: str = "srgb") -> np.ndarray:
    return xyz_to_lab(bradford_d65_to_d50(linear_to_xyz(rgb, space)))


def _terms(lab1, lab2, kl, kc, kh):
    """The three weighted differences (lightness, chroma, hue) and the rotation factor R_T."""
    lab1, lab2 = np.broadcast_arrays(np.asarray(lab1, dtype=np.float64), np.asarray(lab2, dtype=np.float64))
    l1, a1, b1 = np.moveaxis(lab1, -1, 0)
    l2, a2, b2 = np.moveaxis(lab2, -1, 0)
    c_mean7 = ((np.hypot(a1, b1) + np.hypot(a2, b2)) / 2) ** 7
    g = 0.5 * (1 - np.sqrt(c_mean7 / (c_mean7 + 25.0**7)))
    a1, a2 = (1 + g) * a1, (1 + g) * a2
    c1, c2 = np.hypot(a1, b1), np.hypot(a2, b2)
    h1, h2 = (np.where((a == 0) & (b == 0), 0.0, np.degrees(np.arctan2(b, a)) % 360) for a, b in ((a1, b1), (a2, b2)))
    grey = c1 * c2 == 0
    dh = h2 - h1
    dh = np.where(dh > 180, dh - 360, np.where(dh < -180, dh + 360, dh))
    dh = np.where(grey, 0.0, dh)
    d_hue = 2 * np.sqrt(c1 * c2) * np.sin(np.radians(dh / 2))
    total = h1 + h2
    h = np.where(np.abs(h1 - h2) <= 180, total / 2, np.where(total < 360, (total + 360) / 2, (total - 360) / 2))
    h = np.where(grey, total, h)
    t = (1 - 0.17 * np.cos(np.radians(h - 30)) + 0.24 * np.cos(np.radians(2 * h)) + 0.32 * np.cos(np.radians(3 * h + 6))
         - 0.20 * np.cos(np.radians(4 * h - 63)))
    c, l50 = (c1 + c2) / 2, ((l1 + l2) / 2 - 50) ** 2
    s_l = 1 + 0.015 * l50 / np.sqrt(20 + l50)
    s_c, s_h = 1 + 0.045 * c, 1 + 0.015 * c * t
    r_c = 2 * np.sqrt(c**7 / (c**7 + 25.0**7))
    r_t = -np.sin(np.radians(60 * np.exp(-(((h - 275) / 25) ** 2)))) * r_c
    return (l2 - l1) / (kl * s_l), (c2 - c1) / (kc * s_c), d_hue / (kh * s_h), r_t


def ciede2000(lab1, lab2, kl: float = 1.0, kc: float = 1.0, kh: float = 1.0) -> np.ndarray:
    l, c, h, r = _terms(lab1, lab2, kl, kc, kh)
    return np.sqrt(np.maximum(l * l + c * c + h * h + r * c * h, 0))


def ciede2000_chroma(lab1, lab2) -> np.ndarray:
    """CIEDE2000 without its lightness term."""
    a, b = (np.array(v, dtype=np.float64) for v in (lab1, lab2))
    _, c, h, r = _terms(a, b, 1.0, 1.0, 1.0)
    return np.sqrt(np.maximum(c * c + h * h + r * c * h, 0))


def checker_reference_y() -> np.ndarray:
    return lab_to_xyz(CHECKER_LAB_D50)[:, 1]
