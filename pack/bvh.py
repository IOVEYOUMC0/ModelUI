"""Binary bounding volume hierarchies with 8-bit conservative child boxes."""

import math

import numpy as np

NODE = 0        # Reference type of an inner node. Leaves store their count, 255 is empty.
EMPTY = 255
DEPTH = 18      # No tree gets deeper, so the shader stack stays bounded. Median splits take over in time.


def _split(lo, hi, ids, leaf, deep):
    """Surface area sweep over all three axes. Returns None when a leaf is cheaper."""
    n = len(ids)
    if n <= 1:
        return None
    a, b = lo[ids], hi[ids]
    mid = a + b
    if deep:
        axis = int(np.argmax(np.ptp(mid, axis=0)))
        order = ids[np.argsort(mid[:, axis], kind="stable")]
        return None if n <= leaf else (order[: n // 2], order[n // 2 :])

    def area(x, y):
        d = y - x
        return d[..., 0] * d[..., 1] + d[..., 1] * d[..., 2] + d[..., 2] * d[..., 0]

    best = None
    count = np.arange(1, n)
    for axis in range(3):
        order = np.argsort(mid[:, axis], kind="stable")
        p, q = a[order], b[order]
        left = area(np.minimum.accumulate(p), np.maximum.accumulate(q))[:-1]
        right = area(np.minimum.accumulate(p[::-1]), np.maximum.accumulate(q[::-1]))[::-1][1:]
        cost = left * count + right * (n - count)
        k = int(np.argmin(cost))
        if best is None or cost[k] < best[0]:
            best = cost[k], order, k + 1
    whole = area(a.min(0), b.max(0))
    # One node visit costs about as many fetches as one box test.
    if n <= leaf and whole * n <= best[0] + 1.2 * whole:
        return None
    order = ids[best[1]]
    return order[: best[2]], order[best[2] :]


def build(lo, hi, leaf=3, limit=DEPTH):
    """Return (order, nodes, root, depth). A reference is (type, index). The depth keeps to limit up to leaf << limit boxes."""
    lo, hi = np.asarray(lo, float), np.asarray(hi, float)
    order, nodes, depth = [], [], 0

    def visit(ids, level):
        nonlocal depth
        depth = max(depth, level)
        parts = _split(lo, hi, ids, leaf, level + math.ceil(math.log2(max(1, len(ids) / leaf))) >= limit)
        if parts is None:
            start = len(order)
            order.extend(ids.tolist())
            return len(ids), start
        at = len(nodes)
        nodes.append(None)
        nodes[at] = tuple((visit(part, level + 1), lo[part].min(0), hi[part].max(0)) for part in parts)
        return NODE, at

    root = visit(np.arange(len(lo)), 0)
    return order, nodes, root, depth


def pack(nodes, low, high, leaf=lambda kind, index: (kind, index)):
    """Six RGB texels per node. Boxes round outwards relative to [low, high]."""
    out = np.zeros((len(nodes), 6, 3), np.uint8)
    if not len(nodes):
        return out.reshape(-1, 3)
    step = (np.asarray(high) - low) / 255
    for i, children in enumerate(nodes):
        for j, ((kind, index), a, b) in enumerate(children):
            if kind != NODE:
                kind, index = leaf(kind, index)
            out[i, 3 * j] = np.clip(np.floor((a - low) / step - 1e-4), 0, 255)
            out[i, 3 * j + 1] = np.clip(np.ceil((b - low) / step + 1e-4), 0, 255)
            out[i, 3 * j + 2] = index & 255, index >> 8, kind
    return out.reshape(-1, 3)
