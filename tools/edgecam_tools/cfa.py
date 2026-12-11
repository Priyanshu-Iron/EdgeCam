"""CFA helpers. Position = 2 * (row % 2) + (col % 2); arrays are in CFA position order."""
from pathlib import Path

import numpy as np

PATTERNS = ("RGGB", "GRBG", "GBRG", "BGGR")


def colour_at(cfa: str, position: int) -> str:
    if cfa not in PATTERNS:
        raise ValueError(f"unknown CFA pattern {cfa!r}")
    return cfa[position]


def android_to_cfa_position(cfa: str) -> list[int]:
    """Android order is (R, G_even, G_odd, B); G_even is the green on row 0. Returns the CFA position of each."""
    if cfa not in PATTERNS:
        raise ValueError(f"unknown CFA pattern {cfa!r}")
    r = cfa.index("R")
    b = cfa.index("B")
    greens = [p for p in range(4) if cfa[p] == "G"]
    g_even = next(p for p in greens if p < 2)
    g_odd = next(p for p in greens if p >= 2)
    return [r, g_even, g_odd, b]


def split_planes(frame: np.ndarray) -> np.ndarray:
    frame = np.asarray(frame)
    return np.stack([frame[p // 2::2, p % 2::2] for p in range(4)])


def frame_black(entry: dict) -> np.ndarray:
    values = entry.get("dynamicBlackLevel")
    if values is None:
        values = entry["blackLevel"]
    return np.asarray(values, dtype=np.float64)


def read_hal_shading(path: Path, cfa: str, map_width: int = 17, map_height: int = 13) -> np.ndarray:
    data = np.fromfile(path, dtype=np.float32)
    if data.size != map_height * map_width * 4:
        raise ValueError(f"{path}: expected {map_height * map_width * 4} floats, found {data.size}")
    data = data.reshape(map_height, map_width, 4)
    out = np.empty_like(data)
    for i, pos in enumerate(android_to_cfa_position(cfa)):
        out[..., pos] = data[..., i]
    return out
