"""Bilinear sampling with pixel centres at integer coordinates, NumPy only."""
import numpy as np


def bilinear(img: np.ndarray, x: np.ndarray, y: np.ndarray, fill: float | None = None) -> np.ndarray:
    """Values of img (h, w) or (h, w, c) at (x, y). Positions outside the pixel centres give `fill`, or the edge value if None."""
    img = np.asarray(img)
    h, w = img.shape[:2]
    x, y = np.asarray(x, dtype=np.float64), np.asarray(y, dtype=np.float64)
    xc, yc = np.clip(x, 0, w - 1), np.clip(y, 0, h - 1)
    x0 = np.minimum(xc.astype(np.int64), max(w - 2, 0))
    y0 = np.minimum(yc.astype(np.int64), max(h - 2, 0))
    x1, y1 = np.minimum(x0 + 1, w - 1), np.minimum(y0 + 1, h - 1)
    tx, ty = xc - x0, yc - y0
    if img.ndim == 3:
        tx, ty = tx[..., None], ty[..., None]
    top = img[y0, x0] * (1 - tx) + img[y0, x1] * tx
    bottom = img[y1, x0] * (1 - tx) + img[y1, x1] * tx
    out = top * (1 - ty) + bottom * ty
    if fill is not None:
        out[(x < 0) | (x > w - 1) | (y < 0) | (y > h - 1)] = fill
    return out
