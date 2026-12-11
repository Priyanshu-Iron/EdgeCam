import contextlib
import json
import logging
import struct
from pathlib import Path

import numpy as np
import tifffile

CFA_PHOTOMETRIC = 32803
OPCODE_LIST_2 = 51009
GAIN_MAP_OPCODE_ID = 9


def load_manifest(folder: Path) -> dict:
    return json.loads((Path(folder) / "burst.json").read_text())


def _pages(tif):
    """Every IFD, with SubIFDs after their parent."""
    for page in tif.pages:
        yield page
        yield from _sub_pages(page)


def _sub_pages(page):
    for sub in getattr(page, "pages", None) or []:
        if hasattr(sub, "tags"):
            yield sub
            yield from _sub_pages(sub)


@contextlib.contextmanager
def _quiet_tifffile():
    """Real phone DNGs carry Orientation=9, which tifffile logs a warning for on every tag read."""
    logger = logging.getLogger("tifffile")
    previous = logger.level
    logger.setLevel(logging.ERROR)
    try:
        yield
    finally:
        logger.setLevel(previous)


def read_dng(path: Path) -> np.ndarray:
    """uint16 (height, width): the IFD or SubIFD with CFA photometric, else the largest."""
    with _quiet_tifffile(), tifffile.TiffFile(str(path)) as tif:
        pages = list(_pages(tif))
        cfa = [p for p in pages if int(p.photometric) == CFA_PHOTOMETRIC]
        chosen = cfa[0] if cfa else max(pages, key=lambda p: int(np.prod(p.shape)))
        return np.ascontiguousarray(chosen.asarray()).astype(np.uint16, copy=False)


def _opcode_ids(data: bytes):
    count = struct.unpack_from(">I", data, 0)[0]
    offset = 4
    for _ in range(count):
        opcode_id, _version, _flags, size = struct.unpack_from(">IIII", data, offset)
        yield opcode_id
        offset += 16 + size


def has_gain_map(path: Path) -> bool:
    """True if OpcodeList2 (tag 51009) contains opcode ID 9 (GainMap)."""
    with _quiet_tifffile(), tifffile.TiffFile(str(path)) as tif:
        for page in _pages(tif):
            tag = page.tags.get(OPCODE_LIST_2)
            if tag is None:
                continue
            value = tag.value
            data = value if isinstance(value, (bytes, bytearray)) else bytes(bytearray(int(v) & 0xFF for v in value))
            try:
                if GAIN_MAP_OPCODE_ID in _opcode_ids(data):
                    return True
            except struct.error:
                continue
    return False


def centre_origin(width: int, height: int, size: int) -> tuple:
    return ((width - size) // 2) & ~1, ((height - size) // 2) & ~1


def planes(frame: np.ndarray, x: int, y: int, w: int, h: int) -> list:
    """Four planes in CFA position order (0,0), (0,1), (1,0), (1,1): (row, column) parity. Same as RawStats.patchPlanes."""
    patch = np.asarray(frame)[y:y + h, x:x + w].astype(np.int64)
    return [patch[r::2, c::2][: h // 2, : w // 2].copy() for r in (0, 1) for c in (0, 1)]
