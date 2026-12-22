"""4-connected components of a boolean mask, NumPy only: union-find over horizontal runs."""
import numpy as np


def label(mask: np.ndarray) -> tuple[np.ndarray, int]:
    """(labels, count): labels is int32 with 0 outside the mask and 1..count per component, numbered in raster order of first pixel."""
    mask = np.asarray(mask, dtype=bool)
    h, w = mask.shape
    padded = np.zeros((h, w + 2), dtype=np.int8)
    padded[:, 1:-1] = mask
    d = np.diff(padded, axis=1)
    rows, start = np.nonzero(d == 1)
    end = np.nonzero(d == -1)[1]  # exclusive; same row order as the starts
    n = rows.size
    labels = np.zeros((h, w), dtype=np.int32)
    if n == 0:
        return labels, 0
    # Runs i and j of neighbouring rows touch when start_i < end_j and start_j < end_i. On the key row * (w + 1) + column
    # the runs of the whole image are sorted, so every run's partners in the row above are one contiguous range.
    key = w + 1
    s_key, e_key = rows * key + start, rows * key + end
    first = np.searchsorted(e_key, s_key - key, side="right")
    last = np.searchsorted(s_key, e_key - key, side="left")
    parent = list(range(n))

    def find(i):
        while parent[i] != i:
            parent[i] = parent[parent[i]]
            i = parent[i]
        return i

    for i in np.flatnonzero(last > first):
        a = find(int(i))
        for j in range(int(first[i]), int(last[i])):
            b = find(j)
            if a != b:
                a, b = min(a, b), max(a, b)
                parent[b] = a
    roots = np.array([find(i) for i in range(n)])
    unique, inverse = np.unique(roots, return_inverse=True)
    labels[mask] = np.repeat(inverse + 1, end - start)
    return labels, int(unique.size)
