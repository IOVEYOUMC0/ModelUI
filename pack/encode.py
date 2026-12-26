"""Encode an ir.Model and its motions as one self-contained RGB data texture (format v5).

Everything is lossless up to the fixed point grid and a stated pose tolerance. Capacity
problems raise an error that names the numbers; nothing is dropped silently.
"""

import math

import numpy as np
from PIL import Image

import bvh
import ir
import backends
from inputs import need, num

MAGIC = (25, 183, 157), (240, 72, 119), (118, 41, 201), (62, 219, 34)
MARK = 0xB7, 0x48
VERSION = 5
HEAD_ROWS = 2
REACH = 60.0            # Largest data-space coordinate. Words cover ±64 in steps of 1/512.
WORD = 63.5             # Largest coordinate or half size in the space of one group, padding excluded
THIN = 0.012            # Minimum half thickness in data units
STACK = 28              # Must match LAB_STACK in trace.glsl. A larger one costs registers in every pixel of plain text
WIDTHS = 64, 128, 256, 512, 1024
RESOLUTIONS = 24, 48, 60, 96, 120, 144, 240, 480    # Targets per window, at least 96 per second
LATE = 2.001            # Targets by which a jump may be late, up to 1/48 second
WRONG = 1e3             # Error of a part shown or hidden at the wrong time
AFFINE = 4096
IDENTITY, RIGID, MATRIX, HIDDEN = 0, 1, 2, 15
BOX, TURNED, TRIANGLE, SHEARED = range(4)
MODES = "loop", "once", "hold"
WINDOWS = 1024
LAYERS = 12             # Overlapping faces in one plane which keep their order
BACKENDS = backends.names()
LIGHTING = "directional", "ambient", "emissive"
TEXTURE_MODES = "loop", "once", "hold"
RASTER_MAGIC = 0xD3A5        # 16-bit signature, lighting and two signed 3-bit offsets
RASTER_BASIS = 0xD3B5        # second face used only to recover the affine CPU pose
RASTER_BLOCK_W, RASTER_BLOCK_H = 4, 6


# Fixed point words

def texels24(values):
    v = np.asarray(values, np.int64)
    need(v.size == 0 or (v.min() >= 0 and v.max() < 1 << 24), "地址超过 24 位范围")
    return np.stack([v & 255, v >> 8 & 255, v >> 16], -1).astype(np.uint8)


def words(values, scale=512):
    return np.clip(np.rint(np.asarray(values, float) * scale) + 32768, 0, 65535).astype(np.int64)


def vectors(values, scale=512):
    """(..., 3) floats to (..., 2, 3) bytes, high bytes first."""
    w = words(values, scale)
    return np.stack([w >> 8, w & 255], -2).astype(np.uint8)


def unwords(w, scale=512):
    return (w - 32768) / scale


def quaternions(m):
    """Rotation matrices (..., 3, 3) to unit quaternions x, y, z, w."""
    a, b, c = m[..., 0, 0], m[..., 1, 1], m[..., 2, 2]
    d = np.stack([1 + a - b - c, 1 - a + b - c, 1 - a - b + c, 1 + a + b + c], -1)
    s = lambda i, j: m[..., i, j] + m[..., j, i]
    t = lambda i, j: m[..., i, j] - m[..., j, i]
    rows = np.stack([
        np.stack([d[..., 0], s(0, 1), s(0, 2), t(2, 1)], -1),
        np.stack([s(0, 1), d[..., 1], s(1, 2), t(0, 2)], -1),
        np.stack([s(0, 2), s(1, 2), d[..., 2], t(1, 0)], -1),
        np.stack([t(2, 1), t(0, 2), t(1, 0), d[..., 3]], -1),
    ], -2)
    q = np.take_along_axis(rows, np.argmax(d, -1)[..., None, None], -2)[..., 0, :]
    return q / np.linalg.norm(q, axis=-1, keepdims=True)


def matrices(q):
    x, y, z, w = np.moveaxis(q, -1, 0)
    return np.stack([
        1 - 2 * (y * y + z * z), 2 * (x * y - z * w), 2 * (x * z + y * w),
        2 * (x * y + z * w), 1 - 2 * (x * x + z * z), 2 * (y * z - x * w),
        2 * (x * z - y * w), 2 * (y * z + x * w), 1 - 2 * (x * x + y * y),
    ], -1).reshape(*q.shape[:-1], 3, 3)


def pack_quaternion(q, hold=False):
    """Smallest three components with 15 bits each, the index of the largest and one flag."""
    q = np.asarray(q, float)
    at = np.argmax(np.abs(q), -1)
    q = q * np.where(np.take_along_axis(q, at[..., None], -1) < 0, -1, 1)
    order = np.array([[1, 2, 3], [0, 2, 3], [0, 1, 3], [0, 1, 2]])[at]
    small = np.take_along_axis(q, order, -1)
    v = np.clip(np.rint(small * 23169) + 16384, 0, 32767).astype(np.int64)
    bits = v[..., 0] | v[..., 1] << 15 | v[..., 2] << 30 | at.astype(np.int64) << 45 | np.asarray(hold, np.int64) << 47
    out = np.stack([np.stack([bits >> 8 * i & 255 for i in (0, 1, 2)], -1),
                    np.stack([bits >> 8 * i & 255 for i in (3, 4, 5)], -1)], -2)
    # Decode exactly like the shader, so errors and bounds use the stored pose.
    part = (v - 16384) / 23169
    big = np.sqrt(np.maximum(0, 1 - (part**2).sum(-1)))
    back = np.empty_like(q)
    np.put_along_axis(back, order, part, -1)
    np.put_along_axis(back, at[..., None], big[..., None], -1)
    return out.astype(np.uint8), back


class Tape:
    """Append-only texel storage. Identical blocks share one address."""

    def __init__(self):
        self.parts, self.size, self.seen, self.saved = [], 0, {}, 0

    def put(self, data, share=False):
        data = np.asarray(data, np.uint8).reshape(-1, 3)
        if share:
            key = data.tobytes()
            if key in self.seen:
                self.saved += len(data)
                return self.seen[key]
            self.seen[key] = self.size
        at = self.size
        self.parts.append(data)
        self.size += len(data)
        return at

    def array(self):
        return np.concatenate(self.parts) if self.parts else np.zeros((0, 3), np.uint8)


# Rest pose and geometry

def rotation(angles):
    x, y, z = np.radians(np.asarray(angles, float))
    cx, cy, cz, sx, sy, sz = math.cos(x), math.cos(y), math.cos(z), math.sin(x), math.sin(y), math.sin(z)
    return np.array([[cz * cy, cz * sy * sx - sz * cx, cz * sy * cx + sz * sx],
                     [sz * cy, sz * sy * sx + cz * cx, sz * sy * cx - cz * sx],
                     [-sy, cy * sx, cy * cx]])


def about(pivot, angles):
    r = rotation(angles)
    p = np.asarray(pivot, float)
    return r, p - r @ p


def rest_pose(bones):
    out = []
    for bone in bones:
        r, t = about(bone.pivot, bone.rotation)
        if bone.parent >= 0:
            pr, pt = out[bone.parent]
            r, t = pr @ r, pr @ t + pt
        out.append((r, t))
    return out


CORNERS = np.array([[x, y, z] for x in (-1, 1) for y in (-1, 1) for z in (-1, 1)], float)


class Prims:
    """Source primitives in rest space: centre plus three half edges, or a triangle."""

    def __init__(self, model):
        rest = rest_pose(model.bones)
        self.bone, self.edge, self.centre, self.source, self.kind = [], [], [], [], []
        for cube in model.cubes:
            r, t = rest[cube.bone]
            cr, ct = about(cube.pivot, cube.rotation)
            lo, hi = np.asarray(cube.lo, float), np.asarray(cube.hi, float)
            self.centre.append(r @ (cr @ ((lo + hi) / 2) + ct) + t)
            scale = getattr(cube, "scale", None)
            self.edge.append(r @ cr @ np.diag((hi - lo) / 2 * (1 if scale is None else np.asarray(scale, float))))
            self.bone.append(cube.bone)
            self.source.append(cube)
            self.kind.append(BOX)
        for tri in getattr(model, "triangles", ()):
            r, t = rest[tri.bone]
            p = np.asarray(tri.points, float) @ r.T + t
            self.centre.append(p[0])
            self.edge.append(np.stack([p[1] - p[0], p[2] - p[0], np.zeros(3)], 1))
            self.bone.append(tri.bone)
            self.source.append(tri)
            self.kind.append(TRIANGLE)
        self.bone, self.kind = np.array(self.bone), np.array(self.kind)
        self.centre, self.edge = np.array(self.centre), np.array(self.edge)

    def points(self, i):
        if self.kind[i] == TRIANGLE:
            return self.centre[i] + np.array([[0, 0, 0], self.edge[i][:, 0], self.edge[i][:, 1]])
        return self.centre[i] + CORNERS @ self.edge[i].T


# Motions

class Clip:
    """One motion sampled on a dense grid inside equal time windows."""

    def __init__(self, motion, seconds):
        self.motion = motion
        self.period = float(motion.period)
        self.rate = self.drift = 0.0
        if not self.period:
            self.windows = self.grid = 1
            self.times = np.zeros((1, 1))
        else:
            loops = 1200 / self.period
            # An integral number of loops per 24000 ticks hides the wrap of GameTime.
            if motion.mode == "loop" and loops >= 1:
                whole = max(1, round(loops))
                if abs(whole / loops - 1) <= 0.03:
                    loops, self.drift = whole, whole / loops - 1
            self.rate = min((1 << 24) - 1, round(loops * 256))
            self.windows, self.grid = self._plan(seconds)
            span = self.period / self.windows
            self.times = span * (np.arange(self.windows)[:, None] + np.linspace(0, 1, self.grid + 1))
            self.times[-1, -1] = self.period
        # Extra targets: just before every jump, and at keys which miss the grid.
        self.jumps = np.array([b for b in motion.breaks if 1e-6 < b <= self.period + 1e-6] if self.period else [], float)
        knots = np.array([k for k in getattr(motion, "knots", ()) if 0 < k < self.period], float)
        place = knots * self.windows * self.grid / (self.period or 1)
        self.marks = np.unique(np.r_[self.jumps - 1e-6, knots[np.abs(place - np.rint(place)) > 2e-3]])
        m, visible = motion.sample(np.r_[self.times.ravel(), self.marks])
        m, visible, size = np.asarray(m, float), np.asarray(visible, bool), self.times.size
        self.pose, self.extra = m[:size].reshape(*self.times.shape, -1, 3, 4), m[size:]
        self.visible, self.seen = visible[:size].reshape(*self.times.shape, -1), visible[size:]

    def window(self, w):
        """Mask of the extra targets, their window positions, and the positions of the jumps."""
        if not self.period:
            return np.zeros(0, bool), np.zeros(0), np.zeros(0)
        place, jumps = (t * self.windows / self.period - w for t in (self.marks, self.jumps))
        here = (place >= 0) & (place < 1)
        return here, place[here], jumps[(jumps > 1e-9) & (jumps < 1 + 1e-9)]

    def _plan(self, seconds):
        """Number of equal windows and targets per window, near the requested length and aligned with the keys.

        Uniform samples follow a kinked curve cheaply only if the kinks lie on them.
        """
        want = max(1, min(WINDOWS, round(self.period / seconds)))
        knots = np.asarray(getattr(self.motion, "knots", ()), float) / self.period
        if not 0 < knots.size <= 20000:
            return want, self._grids(want)[0]
        best = None
        for k in range(max(1, math.ceil(want / 1.8)), min(WINDOWS, math.ceil(want * 1.8)) + 1):
            place = knots * k
            window = np.minimum(place.astype(int), k - 1)
            for grid in self._grids(k)[: 3 if knots.size < 3000 else 1]:
                need_ = np.full(k, 1)
                left = np.ones(knots.size, bool)
                for n in counts(grid)[1:]:
                    np.maximum.at(need_, window[left], n)
                    left = left & (np.abs(place * n - np.rint(place * n)) > 2e-3)
                    if not left.any():
                        break
                cost = (need_ + 1).sum() + 3 * k + abs(k - want) * 1e-3 + k * grid * 1e-4
                if best is None or cost < best[0]:
                    best = cost, k, grid
        return best[1:]

    def _grids(self, windows):
        least = self.period / windows * 96
        return [r for r in RESOLUTIONS if least <= r + 1e-6 and r <= max(60, 2.5 * least)] or [RESOLUTIONS[-1]]


def counts(grid):
    """Sample counts worth trying: a constant, every divisor of half the targets, and all of them."""
    return [0] + [n for n in range(1, grid // 2 + 1) if grid // 2 % n == 0] + [grid] * (grid > 1)


def support(points):
    """The points which can touch a bounding box in some orientation, within about 1 %."""
    if len(points) <= 96:
        return points
    k = np.arange(400) + .5
    z, turn = 1 - 2 * k / 400, k * math.pi * (3 - math.sqrt(5))
    r = np.sqrt(1 - z * z)
    return points[np.unique(np.argmax(points @ np.stack([r * np.cos(turn), r * np.sin(turn), z]), 0))]


def follow(clips, bones):
    """Name bones by their motion relative to the rest pose. Bones which move together get the same name."""
    rest = rest_pose(bones)
    inverse = [(np.linalg.inv(r), t) for r, t in rest]
    count = len(bones)
    signature = [[] for _ in range(count)]
    for clip in clips:
        for pose in (clip.pose, clip.extra):
            for b, (ri, t) in enumerate(inverse):
                pose[..., b, :, :3] = pose[..., b, :, :3] @ ri
                pose[..., b, :, 3] -= (pose[..., b, :, :3] @ t[:, None])[..., 0]
        for b in range(count):
            # Adding zero turns -0 into 0, which would tell equal poses apart.
            signature[b] += [(np.round(pose[..., b, :, :], 7) + 0.0).tobytes() for pose in (clip.pose, clip.extra)]
            signature[b] += [seen[..., b].tobytes() for seen in (clip.visible, clip.seen)]
    return [tuple(map(hash, s)) for s in signature]


def static(clips, bone):
    """The constant transform of a bone which never moves in any clip, else None."""
    first = clips[0].pose[0, 0, bone]
    for clip in clips:
        for pose, visible in ((clip.pose, clip.visible), (clip.extra, clip.seen)):
            if not visible[..., bone].all() or np.abs(pose[..., bone, :, :] - first).max(initial=0) >= 1e-7:
                return None
    return first


def reach(clip, bone, cloud, most):
    """Extent of a moving point cloud over all visible poses, its positions at some of them, and whether it only turns."""
    pose = np.concatenate([clip.pose[..., bone, :, :].reshape(-1, 3, 4), clip.extra[:, bone]])
    pose = pose[np.r_[clip.visible[..., bone].ravel(), clip.seen[:, bone]]]
    if not len(pose):
        return None
    low, high = np.empty((len(pose), 3)), np.empty((len(pose), 3))
    for k in range(0, len(pose), 4096):
        p = pose[k : k + 4096, :, :3] @ cloud.T + pose[k : k + 4096, :, 3:]
        low[k : k + 4096], high[k : k + 4096] = p.min(-1), p.max(-1)
    # The extreme poses always belong to the selection.
    pick = np.unique(np.r_[np.arange(0, len(pose), -(-len(pose) // most)), low.argmin(0), high.argmax(0)])
    some = np.swapaxes(pose[pick, :, :3] @ cloud.T + pose[pick, :, 3:], 1, 2)
    gram = np.swapaxes(pose[..., :3], 1, 2) @ pose[..., :3]
    return low.min(0), high.max(0), some, np.abs(gram - np.eye(3)).max() < 1e-5


class Track:
    """Pose samples of one instance in one window."""

    __slots__ = "kind", "count", "data", "path", "error"

    def __init__(self, kind, count=0, data=None, path=None, error=0.0):
        self.kind, self.count, self.data, self.path, self.error = kind, count, data, path, error

    def bounds(self, corners):
        """Conservative box of these local corners during the window."""
        return sweep(*self.path, corners) if self.path else (corners.min(0), corners.max(0))


def tracks(linear, offset, visible, corners, extra, breaks, tolerance, shift):
    """Fit the fewest uniform samples for every instance of a window.

    linear [I,G+E,3,3], offset [I,G+E,3] in data units, corners [I,8,3] of the local boxes.
    The first G targets form an even grid, the others lie at the positions in extra.
    A map between two affine poses is affine, so its error over a box is largest at a corner.
    """
    count, points = linear.shape[0], linear.shape[1] - len(extra)
    grid = points - 1
    truth = np.einsum("igab,icb->igca", linear, corners) + offset[:, :, None]
    det = np.linalg.det(linear)
    flat = np.abs(det) < 1e-7
    gram = np.einsum("igab,igac->igbc", linear, linear)
    rigid = (np.abs(gram - np.eye(3)).max((1, 2, 3)) < 1e-5) & (det > 0).all(1)
    gone = ~visible | flat
    result = [None] * count
    todo = []
    for i in range(count):
        if gone[i].all():
            result[i] = Track(HIDDEN)
        elif rigid[i] and visible[i].all() and np.abs(linear[i] - np.eye(3)).max() < 1e-7 and np.abs(offset[i] - offset[i, 0]).max() < 1e-7 and np.abs(offset[i, 0]).max() < 1e-7:
            result[i] = Track(IDENTITY)
        else:
            todo.append(i)
    best = {}
    scale = AFFINE >> shift
    every = np.r_[np.arange(points) / max(1, grid), extra]
    for n in counts(grid):
        if not todo:
            break
        ids = np.array(todo)
        at = np.array([0]) if n == 0 else np.arange(n + 1) * (grid // n)
        move = words(offset[ids][:, at])
        T = unwords(move)
        # Every second target is enough while a midpoint remains between all samples.
        see = np.r_[np.arange(0, points, 2 if 0 < n < grid // 2 else 1), np.arange(points, len(every))]
        place, goal, seen, level, size = every[see], truth[ids][:, see], visible[ids][:, see], flat[ids][:, see], np.abs(det[ids][:, see])
        # Position of every target inside the sparse sequence
        j = np.minimum((place * n + 1e-9).astype(int), max(0, n - 1))
        f = place * n - j
        k = np.minimum(j + 1, len(at) - 1)
        solid = rigid[ids]
        quat = quaternions(np.where(solid[:, None, None, None], linear[ids][:, at], np.eye(3)))
        _, q = pack_quaternion(quat)
        M = words(linear[ids][:, at], scale)
        M[..., 2, 2] &= ~1
        A = unwords(M, scale)
        # A collapsed sample stays an ordinary matrix, so scaling to and from zero interpolates.
        thin = np.pad(flat[ids][:, at], ((0, 0), (1, 1)))
        alone = thin[:, 1:-1] & ~thin[:, :-2] & ~thin[:, 2:]
        vis = visible[ids][:, at] | (alone | (np.abs(np.linalg.det(A)) <= 1e-6)) & ~solid[:, None]
        # A jump may show up to one display frame late when it misses the sample grid.
        late, jump, cut = np.zeros(len(place), bool), np.zeros(len(at), bool), np.zeros(len(at), bool)
        for b in breaks if n else ():
            nxt = math.ceil(b * n - 1e-6) / n
            jump[round(nxt * n) - 1] = n * LATE >= grid
            if nxt - b <= LATE / grid:
                late |= (place >= b - 1e-8) & (place < nxt - 1e-8)
                cut[round(nxt * n) - 1] = True

        def miss(hold):
            """Largest corner error per interval [I,S]. hold freezes the intervals at their first sample."""
            w = (np.floor(f) if hold else f)[:, None]
            a, b = q[:, j], q[:, k]
            b = np.where((a * b).sum(-1, keepdims=True) < 0, -b, b)
            r = a * (1 - w) + b * w
            r = matrices(r / np.linalg.norm(r, axis=-1, keepdims=True))
            m = A[:, j] * (1 - w[..., None]) + A[:, k] * w[..., None]
            m = np.where(solid[:, None, None, None], r, m)
            p = np.einsum("igab,icb->igca", m, corners[ids]) + (T[:, j] * (1 - w) + T[:, k] * w)[:, :, None]
            shown = vis[:, np.where(f < 1, j, k)] & (np.abs(np.linalg.det(m)) > 1e-6)
            e = np.where(shown, np.where(~seen & ~level, WRONG, np.abs(p - goal).max((2, 3))),
                         np.where(~seen | (size < 1e-5), 0, WRONG))
            out = np.zeros((len(ids), len(at)))
            for s in range(len(at)):
                # The end sample belongs to the next interval, or to the next window.
                inside = (j == s) & ~late & (place < 1) if n and s < n else place == 1 if n else j == 0
                if inside.any():
                    out[:, s] = e[:, inside].max(1)
            return out

        cell, frozen = miss(False), miss(True)
        if n:
            # Without a jump a frozen interval must also match the pose at its end, which belongs to the next one.
            m = np.where(solid[:, None, None, None], matrices(q), A)
            p = np.einsum("isab,icb->isca", m, corners[ids]) + T[:, :, None]
            still = np.abs(p[:, :-1] - truth[ids][:, at[1:]]).max((2, 3))
            frozen[:, :-1] = np.maximum(frozen[:, :-1], np.where(vis[:, :-1] & vis[:, 1:] & ~cut[:-1], still, 0))
        hold = frozen < cell
        hold[:, :-1] |= ~vis[:, :-1] | ~vis[:, 1:]
        # An equally short freeze before the jump replaces a blend into the next pose.
        worst = np.where(hold, np.where(jump, 0, frozen), cell).max(1)
        for row, i in enumerate(ids):
            score = worst[row]
            if n == grid > 1 and best[i][0] < WRONG:
                # Nothing is measured between these samples. Halving their distance quarters the error of a curve.
                score = max(score, best[i][0] / 4)
            if i in best and best[i][0] <= score and score > tolerance:
                continue
            best[i] = score, n, solid[row], move[row], quat[row], M[row], hold[row], vis[row], T[row], q[row], A[row]
            if score <= tolerance:
                todo.remove(i)
    for i, (score, n, solid, move, quat, M, hold, vis, T, q, A) in best.items():
        if not vis.any():       # Shown for less than the distance of two samples
            result[i] = Track(HIDDEN, error=score)
            continue
        move = np.where(vis[:, None], move, 65535)
        head = np.stack([move >> 8, move & 255], -2)
        if solid:
            body = pack_quaternion(quat, hold)[0]
        else:
            M = M.copy()
            M[..., 2, 2] |= hold
            body = np.stack([M >> 8, M & 255], -3).swapaxes(-3, -2).reshape(len(M), 6, 3)
        result[i] = Track(RIGID if solid else MATRIX, n, np.concatenate([head, body], -2), (T, q if solid else None, A, hold, vis), score)
    return result


def sweep(T, q, A, hold, vis, corners):
    """Bounds of a box along the interpolated path between its samples.

    Matrix interpolation moves points on segments, so the hull of both ends suffices.
    NLERP moves them on arcs of at most the relative angle, which bulge by the sagitta.
    """
    m = matrices(q) if q is not None else A
    p = np.einsum("sab,cb->sca", m, corners) + T[:, None]
    p = p[vis]
    pad = 0.0
    if q is not None and len(q) > 1:
        cosine = np.clip(np.abs((q[:-1] * q[1:]).sum(1)), 0, 1)   # cos(θ/2)
        reach = np.linalg.norm(corners, axis=1).max()
        pad = float((reach * (1 - cosine) * ~hold[:-1]).max())
    return p.min((0, 1)) - pad, p.max((0, 1)) + pad


# Artwork

def region(a, b, size):
    """Source interval sampled by a face edge, and both edges relative to it."""
    if a == b:
        start = min(size - 1, math.floor(a))
        return start, start + 1, 0.5, 0.5
    lo, hi = sorted((a, b))
    e = 2**-14
    start = max(0, math.floor(lo + (hi - lo) * 1e-4 - e))
    stop = min(size, math.floor(hi - (hi - lo) * 1e-4 + e) + 1)
    return start, stop, a - start, b - start


def shelves(sizes, width):
    """First-fit decreasing height. Returns positions and total height, or None."""
    rows, height, where = [], 0, {}
    for key in sorted(sizes, key=lambda k: (-sizes[k][1], -sizes[k][0], k)):
        w, h = sizes[key]
        if w > width:
            return None
        for row in rows:
            if row[0] + w <= width:
                break
        else:
            row = [0, height]
            rows.append(row)
            height += h
        where[key] = row[0], row[1]
        row[0] += w
    return where, height


class Art:
    """Sampled texture regions. Each face keeps its exact source pixels."""

    def __init__(self, textures):
        self.pixels = [np.asarray(t.image.convert("RGBA")) for t in textures]
        self.frames = [max(1, int(getattr(t, "frames", 1) or 1)) for t in textures]
        self.fps = [float(getattr(t, "fps", 0) or 0) for t in textures]
        self.books = [i for i, f in enumerate(self.frames) if f > 1]
        need(len(self.books) <= 3, f"翻页贴图共 {len(self.books)} 张，单个模型最多 3 张")
        self.patches, self.cache, self.use, self.partial = {}, {}, {}, False

    def face(self, texture, uv):
        """Return (patch, u, v, U, V, low alpha, high alpha, translucent)."""
        need(0 <= texture < len(self.pixels), f"贴图索引 {texture} 不存在")
        key = texture, *uv
        if key in self.cache:
            return self.cache[key]
        image = self.pixels[texture]
        h = image.shape[0] // self.frames[texture]
        x, X, a, b = region(uv[0], uv[2], image.shape[1])
        y, Y, c, d = region(uv[1], uv[3], h)
        crop = image[: h * self.frames[texture]].reshape(-1, h, *image.shape[1:])[:, y:Y, x:X]
        alpha = crop[..., 3]
        low, high, soft = int(alpha.min()), int(alpha.max()), bool(((alpha > 0) & (alpha < 255)).any())
        if len(crop) > 1:
            patch = "book", texture     # Frames share one rectangle, see layout
        else:
            patch = "crop", X - x, Y - y, crop.tobytes()
            self.patches[patch] = crop[0]
        box = self.use.setdefault(texture, [x, y, X, Y])
        self.use[texture] = [min(box[0], x), min(box[1], y), max(box[2], X), max(box[3], Y)]
        entry = patch, a, c, b, d, low, high, soft
        self.partial |= soft
        self.cache[key] = entry + ((texture, x, y),)
        return self.cache[key]

    def layout(self, width, pad=0):
        """Pack either every distinct region or whole used rectangles, whichever is smaller."""
        options = []
        used = [t for t in self.books if t in self.use]
        if any(self.use[t][2] - self.use[t][0] > width for t in used):
            return None
        crops = {k: (v.shape[1] + 2 * pad, v.shape[0] + 2 * pad) for k, v in self.patches.items()}
        whole = {("whole", t): (b[2] - b[0] + 2 * pad, b[3] - b[1] + 2 * pad) for t, b in self.use.items() if t not in self.books}
        for wide in (False, True) if used else (False,):
            pages = {t: self.columns(t, width, wide) for t in used}
            books = {("book", t): (c * self.frame(t)[0], -(-self.frames[t] // c) * self.frame(t)[1]) for t, c in pages.items()}
            for mode, sizes in (("regions", crops), ("whole", whole)):
                packed = shelves({**sizes, **books}, width)
                if packed:
                    options.append((packed[1], mode, packed[0], pages))
        return (*min(options, key=lambda o: o[0]), pad) if options else None

    def frame(self, texture):
        """Used size of one flipbook frame."""
        x, y, X, Y = self.use[texture]
        return X - x, Y - y

    def columns(self, texture, width, wide):
        """Frames per row: either the fewest rows, or the fewest empty cells."""
        count = self.frames[texture]
        most = min(count, width // self.frame(texture)[0])
        if wide:
            return -(-count // -(-count // most))
        return min(range(1, most + 1), key=lambda c: (-(-count // c) * c, -c))

    def place(self, layout, entry):
        """Atlas-space offset of a face entry."""
        _, mode, where, _, pad = layout
        patch, *_, (texture, x, y) = entry
        if mode == "regions" and patch[0] != "book":
            return where[patch][0] + pad, where[patch][1] + pad
        a, b = where["book" if patch[0] == "book" else "whole", texture]
        return a + x - self.use[texture][0] + pad, b + y - self.use[texture][1] + pad

    def draw(self, layout, width):
        height, mode, where, pages, pad = layout
        canvas = np.zeros((height, width, 4), np.uint8)
        for key, (x, y) in where.items():
            if key[0] == "book":
                a, b, c, d = self.use[key[1]]
                (w, h), columns = self.frame(key[1]), pages[key[1]]
                tall = self.pixels[key[1]].shape[0] // self.frames[key[1]]
                for k in range(self.frames[key[1]]):
                    top, left = y + pad + k // columns * h, x + pad + k % columns * w
                    canvas[top : top + h, left : left + w] = self.pixels[key[1]][k * tall + b : k * tall + d, a:c]
                continue
            if key[0] == "whole":
                a, b, c, d = self.use[key[1]]
                image = self.pixels[key[1]][b:d, a:c]
            else:
                image = self.patches[key]
            if pad:
                image = np.pad(image, ((pad, pad), (pad, pad), (0, 0)), mode="edge")
            canvas[y:y + image.shape[0], x:x + image.shape[1]] = image
        return canvas


# Lossless culling

def cull(boxes, opaque, faces):
    """Drop faces pressed against or inside an opaque box of the same rigid group.

    boxes [N,2,3] share one orientation. A covered face can only be reached through the
    covering box, whose own outer surface is nearer, so no pixel changes.
    """
    lo, hi = boxes[:, 0], boxes[:, 1]
    solid = np.flatnonzero(opaque)
    hidden = np.zeros((len(boxes), 6), bool)
    if not len(solid):
        return hidden
    e, out = 1e-4, 0.02
    for start in range(0, len(boxes), 256):
        ids = np.arange(start, min(start + 256, len(boxes)))
        a, b = lo[ids][:, None], hi[ids][:, None]
        c, d = lo[solid][None], hi[solid][None]
        spans = (c <= a + e) & (d >= b - e)
        other = ids[:, None] != solid[None]
        for axis in range(3):
            u, v = (axis + 1) % 3, (axis + 2) % 3
            over = spans[..., u] & spans[..., v] & other
            up = over & (c[..., axis] <= b[..., axis] + e) & (d[..., axis] >= b[..., axis] + out)
            down = over & (d[..., axis] >= a[..., axis] - e) & (c[..., axis] <= a[..., axis] - out)
            hidden[ids, 2 * axis] = up.any(1)
            hidden[ids, 2 * axis + 1] = down.any(1)
    return hidden & np.array([[f is not None for f in row] for row in faces])


# Assembly

class Group:
    """Primitives which move together. Their local space is the rest pose around origin, times unit and size."""

    def __init__(self, bones, fixed):
        self.bones, self.fixed = bones, fixed
        self.items, self.seen, self.rigid = [], False, True


def primitive(kind, centre, edge):
    """Classify a transformed primitive. Returns kind, half extents (signed), orientation rows."""
    if kind == TRIANGLE:
        return TRIANGLE, None, None
    size = np.linalg.norm(edge, axis=0)
    thin = np.maximum(size, THIN)
    axes = np.where(size > 1e-9, edge / np.maximum(size, 1e-9), 0)
    for i in range(3):
        if size[i] <= 1e-9:
            axes[:, i] = np.cross(axes[:, (i + 1) % 3], axes[:, (i + 2) % 3])
            norm = np.linalg.norm(axes[:, i])
            need(norm > 1e-6, "方块在两个方向上退化")
            axes[:, i] /= norm
    dots = abs(axes[:, 0] @ axes[:, 1]), abs(axes[:, 1] @ axes[:, 2]), abs(axes[:, 2] @ axes[:, 0])
    if max(dots) < 1e-5:
        sign = np.sign(np.diag(axes))
        if np.abs(np.abs(np.diag(axes)) - 1).max() < 1e-7:
            return BOX, thin * sign, None
        if np.linalg.det(axes) < 0:
            axes = axes * [1, 1, -1]
            thin = thin * [1, 1, -1]
        return TURNED, thin, axes
    # Three slabs. Rows of the inverse are the plane normals over their half distance.
    edge = axes * thin
    rows, size = np.linalg.inv(edge), np.linalg.norm(edge, axis=0)
    # A box flattened across its edges has planes which almost coincide. It keeps the thickness their rounding needs.
    blur = size.max() * (size * np.linalg.norm(rows, axis=1)).max() * 2e-5
    u, s, v = np.linalg.svd(edge)
    rows = np.linalg.inv(u * np.maximum(s, max(THIN, 0.004 * s[0]) if blur > 0.05 else THIN) @ v)
    # Only the ratio of normal and distance counts, so the normal absorbs the rounding of the distance.
    half = np.floor(512 / np.linalg.norm(rows, axis=1)) / 512
    return SHEARED, half, np.rint(rows * half[:, None] * 32000) / 32000


def presentation(options):
    """Validate model-wide lighting and texture timing stored in otherwise unused header texels."""
    lighting = options.get("lighting", "directional")
    if lighting == "flat":
        lighting = "directional"
    need(lighting in LIGHTING, "lighting 应为 directional、ambient 或 emissive")
    backend = options.get("backend", "ray")
    need(backend in BACKENDS, "backend 应为 ray、mesh 或 native")
    clock = options.get("texture_clock", {})
    need(isinstance(clock, dict) and set(clock) <= {"speed", "start", "mode"},
         "texture_clock 仅支持 speed、start 和 mode")
    speed = num(clock.get("speed", 1))
    need(0 <= speed <= 31.875 and abs(speed * 8 - round(speed * 8)) < 1e-7,
         "texture_clock.speed 应为 0–31.875，且步长为 0.125")
    start = num(clock.get("start", 0))
    need(0 <= start <= 1, "texture_clock.start 应为 0–1 的周期相位")
    mode = clock.get("mode", "loop")
    need(mode in TEXTURE_MODES, "texture_clock.mode 应为 loop、once 或 hold")
    return dict(
        lighting=LIGHTING.index(lighting),
        backend=backend,
        texture_mode=TEXTURE_MODES.index(mode),
        texture_speed=round(speed * 8),
        texture_start=round(start * 65535),
        lighting_name=lighting,
        texture_mode_name=mode,
    )


def raster_specs(prims, tape_prims):
    """Rest-pose triangles for the opt-in proxy-mesh backend.

    A carrier quad reads one face descriptor. Its four vertices point at four compact records
    containing a rest position, a packed-atlas coordinate and a face normal.
    """
    specs = []
    for r in tape_prims:
        source = r["source"]
        points = prims.points(source)
        mirrored = np.linalg.det(prims.edge[source]) < 0
        if r["kind"] == TRIANGLE:
            face = r["faces"][0]
            specs.append(dict(
                points=[points[0], points[1], points[2], points[2]],
                uv=[(face, r["uv"][j].tolist()) for j in range(3)] + [(face, r["uv"][0].tolist())],
                triangle=True, source=source, side=0, glow=bool(r["glow"]),
            ))
            continue
        for side, face in enumerate(r["faces"]):
            if face is None:
                continue
            axis, sign = side >> 1, 1 if (side & 1) == 0 else -1
            first, second = (axis + 1) % 3, (axis + 2) % 3
            order = [(-1, -1), (1, -1), (1, 1), (-1, 1)]
            if sign < 0:
                order = [order[0], order[3], order[2], order[1]]
            vertices, samples = [], []
            for low, high in order:
                local = [0, 0, 0]
                local[axis] = sign
                local[first], local[second] = low, high
                corner = 4 * (local[0] > 0) + 2 * (local[1] > 0) + (local[2] > 0)
                vertices.append(points[corner])
                normal = np.zeros(3)
                normal[axis] = sign
                p = np.asarray(local, float)
                if axis == 0:
                    st = np.array([-normal[0] * p[2], -p[1]])
                elif axis == 1:
                    st = np.array([p[0], normal[1] * p[2]])
                else:
                    st = np.array([normal[2] * p[0], -p[1]])
                rot = int(getattr(prims.source[source].faces[side], "rotation", 0)) % 4
                if rot == 1:
                    st = np.array([st[1], -st[0]])
                elif rot == 2:
                    st = -st
                elif rot == 3:
                    st = np.array([-st[1], st[0]])
                samples.append((st + 1) * .5)
            if mirrored:
                vertices.reverse()
                samples.reverse()
            specs.append(dict(points=vertices, uv=[(face, st) for st in samples],
                              triangle=False, source=source, side=side, rotation=rot, glow=bool(r["glow"])))
    return specs


def native_elements(model, prims, specs, limit=1e-5):
    """Fold rest geometry back into exact vanilla elements and one-axis/Euler item rotations."""
    boxes = {}
    for face in specs:
        if face["triangle"]:
            raise ValueError("native 后端不能表示任意三角面")
        boxes.setdefault(face["source"], []).append(face)
    out = []
    for source, faces in sorted(boxes.items()):
        cube = prims.source[source]
        edge = prims.edge[source]
        half = np.linalg.norm(edge, axis=0)
        need(np.all(np.asarray(cube.hi) >= cube.lo), "native 后端不能表示倒置元素")
        need(np.all(half > limit), "native 后端不能表示零厚度或退化元素")
        scale = getattr(cube, "scale", None)
        need(scale is None or np.all(np.asarray(scale) > 0), "native 后端不能表示负缩放")
        axes = edge / half
        angles = ir.euler(axes)
        if np.allclose(axes, rotation(cube.rotation), atol=1e-9, rtol=0):
            angles = np.asarray(cube.rotation, float)
        need(np.linalg.det(axes) > 0 and np.allclose(rotation(angles), axes, atol=limit, rtol=0),
             "native 后端不能精确表示负行列式或剪切")
        pivot = prims.centre[source]
        out.append(dict(source=source, low=pivot-half, high=pivot+half,
                        pivot=pivot, rotation=angles,
                        faces={face["side"]: (face["uv"][0][0], face["rotation"]) for face in faces}))
    return out


def vanilla_json(native, art, layout, width, height, art_y, centre, fit):
    native_model = []
    for element in native:
        low_raw = 8.0 + (element["low"] - centre) * fit
        high_raw = 8.0 + (element["high"] - centre) * fit
        need(np.all(low_raw>=-16.001) and np.all(high_raw<=32.001),"native 元素超出原版 −16–32 范围")
        faces = {}
        names = "east", "west", "up", "down", "south", "north"
        for side, (face, rotation) in element["faces"].items():
            x, y = art.place(layout, face)
            y += art_y
            faces[names[side]] = {
                "uv": [16 * (x + face[1]) / width, 16 * (y + face[2]) / height,
                       16 * (x + face[3]) / width, 16 * (y + face[4]) / height],
                **({"rotation": rotation * 90} if rotation else {}),
            }
        item={"from": low_raw.clip(-16,32).tolist(), "to": high_raw.clip(-16,32).tolist(), "faces": faces}
        if np.any(np.abs(element["rotation"])>1e-9):
            pivot=8.0+(element["pivot"]-centre)*fit
            x,y,z=map(float,element["rotation"])
            item["rotation"]={"origin":pivot.tolist(),"x":x,"y":y,"z":z}
        native_model.append(item)
    return native_model


def native_only(model, motions, options):
    """Static vanilla elements and isolated artwork, without any data tile or spatial index."""
    look = presentation(options)
    need(look["backend"] == "native" and all(m.period == 0 for m in motions), "native 仅支持静态模型")
    need(not model.triangles and not any(c.emissive for c in model.cubes), "native 不能表示三角面或发光面")
    need(not options.get("world", {}).get("stretch") and look["lighting_name"] == "directional",
         "native 需要原版光照且不支持 stretch")
    need(options.get("texture_clock", {}) in ({}, {"speed": 1, "start": 0, "mode": "loop"}),
         "native 不支持独立贴图时钟")
    prims, art = Prims(model), Art(model.textures)
    need(not art.books, "native 后端不能表示翻页动画贴图")
    pose, visible = motions[0].sample(np.zeros(1))
    rest = rest_pose(model.bones)
    specs, points = [], []
    for i, cube in enumerate(model.cubes):
        if not visible[0, cube.bone]:
            continue
        transform = pose[0, cube.bone]
        rotation0, origin0 = rest[cube.bone]
        change = transform[:, :3] @ rotation0.T
        prims.edge[i] = change @ prims.edge[i]
        prims.centre[i] = change @ (prims.centre[i] - origin0) + transform[:, 3]
        for side, face in enumerate(cube.faces):
            if face is None:
                continue
            entry = art.face(face.texture, tuple(map(float, face.uv)))
            specs.append(dict(source=i, triangle=False, side=side, rotation=face.rotation % 4, uv=[(entry, None)]))
        points.append(prims.points(i))
    need(specs, "没有可见的 native 面")
    elements = native_elements(model, prims, specs)
    corners = np.concatenate(points)
    centre = (corners.min(0) + corners.max(0)) / 2
    half = np.abs(corners - centre).max(0)
    for item in elements:
        half = np.maximum(half, np.maximum(centre - item["low"], item["high"] - centre))
    # Two edge-extended texels isolate neighboring islands at the first mip levels.
    choices = []
    for width in (8, 16, 32, *WIDTHS, 2048, 4096):
        layout = art.layout(width, pad=2)
        if layout and layout[0] <= 4096:
            choices.append((layout[0] * width, width, layout))
    need(choices, "native 贴图布局超过 4096")
    _, width, layout = min(choices)
    pixels = art.draw(layout, width)
    shapes = vanilla_json(elements, art, layout, width, len(pixels), 0, centre, 24 / half.max())
    return Image.fromarray(pixels), dict(centre=centre, unit=1., proxy=(-half, half), native_model=dict(elements=shapes))


def encode(model, motions, options=None, display=None):
    """Return (PIL image, report). display is a callable writing header texels, see display.py."""
    options = options or {}
    look = presentation(options)
    if look["backend"] in ("mesh", "native"):
        need(all(m.period == 0 for m in motions), f"{look['backend']} 后端目前只支持静态模型")
    if look["backend"] == "native":
        need(not any(c.emissive for c in model.cubes) and not any(t.emissive for t in getattr(model, "triangles", ())),
             "native 后端会按原版光照渲染，不能保留发光面")
    if look["backend"] in ("mesh", "native"):
        world = options.get("world", {})
        need(isinstance(world, dict) and not world.get("stretch", False),
             f"{look['backend']} 后端暂不支持 world.stretch")
    if look["backend"] == "native":
        need(look["lighting_name"] == "directional", "native 后端使用原版光照，只支持 directional")
        clock = options.get("texture_clock", {})
        need(clock in ({}, {"speed": 1, "start": 0, "mode": "loop"}),
             "native 后端使用原版贴图动画，不能设置 texture_clock")
    need(1 <= len(motions) <= 16, "动作数量应为 1–16")
    prims = Prims(model)
    need(len(prims.bone), "模型没有可渲染的几何")
    tolerance = num(options.get("tolerance", 0.05))
    need(0.002 <= tolerance <= 1, "tolerance 应在 0.002–1 数据单位之间")
    # Short windows keep the boxes of moving parts tight. Long clips trade that for space.
    seconds = num(options.get("window", 0.25 if max(m.period for m in motions) <= 4 else 0.5))
    need(0.1 <= seconds <= 10, "window 应在 0.1–10 秒之间")
    limit = int(num(options.get("max_size", 1024)))
    need(limit in WIDTHS, "max_size 应为 64、128、256、512 或 1024")
    clips = [Clip(m, seconds) for m in motions]
    warnings = list(model.warnings)     # Sampling the motions may have added some

    # Bones without geometry only matter through their children.
    used = sorted(set(prims.bone.tolist()))
    keys = follow(clips, model.bones)
    groups, member = {}, {}
    for b in used:
        fixed = static(clips, b)
        key = "static" if fixed is not None else keys[b]
        group = groups.setdefault(key, Group([], fixed is not None))
        group.bones.append(b)
        member[b] = group, fixed
    for i, b in enumerate(prims.bone.tolist()):
        group, fixed = member[b]
        if fixed is not None:
            prims.centre[i] = fixed[:, :3] @ prims.centre[i] + fixed[:, 3]
            prims.edge[i] = fixed[:, :3] @ prims.edge[i]
        group.items.append(i)
    order = sorted(groups.values(), key=lambda g: (not g.fixed, g.items[0]))
    clouds = [support(np.concatenate([prims.points(i) for i in g.items])) for g in order]

    # Data space covers every pose of every clip.
    low, high = np.full(3, np.inf), np.full(3, -np.inf)
    shapes = []         # Of the first visible clip, for framing
    most = max(60, 8_000_000 // sum(map(len, clouds)))
    for clip in clips:
        frames = []
        for g, cloud in zip(order, clouds):
            found = (cloud.min(0), cloud.max(0), cloud[None], True) if g.fixed else reach(clip, g.bones[0], cloud, most)
            if found is None:
                continue
            low, high = np.minimum(low, found[0]), np.maximum(high, found[1])
            g.seen, g.rigid = True, g.rigid and found[3]
            if not shapes:
                frames.append(found[2])
        shapes = shapes or [frames] * bool(frames)
    need(shapes, "所有动作在全部时刻都不可见")
    centre = (low + high) / 2
    unit = REACH / max(1e-3, float((high - low).max() / 2))
    # A long diagonal part is longer than the box around it, and a part which is always scaled down
    # is larger than it ever appears. Both must fit the words too.
    for g, cloud in zip(order, clouds):
        g.origin = centre if g.fixed else (cloud.min(0) + cloud.max(0)) / 2
        g.extent = max(max(float(np.abs(prims.points(i) - g.origin).max()) for i in g.items),
                       max((float(np.linalg.norm(prims.edge[i], axis=0).max()) for i in g.items if prims.kind[i] != TRIANGLE), default=0), 1e-6)
        if g.seen and g.rigid:
            unit = min(unit, WORD / g.extent)
    for g in order:
        g.size = 1.0 if g.seen and g.rigid else min(1.0, WORD / (g.extent * unit))

    # Geometry per group, relative to its own origin
    art = Art(model.textures)
    art_pad=1 if look["backend"]=="native" else 0
    if look["backend"] == "native":
        need(all(frames == 1 for frames in art.frames), "native 后端不能表示翻页动画贴图")
    tape_prims, sheared, instances, blas = [], [], [], []
    entries, removed = [], {"hidden_faces": 0, "transparent_faces": 0, "enclosed": 0, "duplicate": 0, "transparent": 0}
    boxes_local = []
    depth, crowded = 0, False
    top_limit = math.ceil(math.log2(max(1, len(order))))     # levels the instances may need
    stats = {"box": 0, "rotated": 0, "triangles": 0, "sheared": 0}
    for g in order:
        rows = []
        seen = set()
        for i in g.items:
            source = prims.source[i]
            c = (prims.centre[i] - g.origin) * unit * g.size
            e = prims.edge[i] * unit * g.size
            kind, half, axes = primitive(prims.kind[i], c, e)
            if kind == TRIANGLE:
                uv = np.asarray(source.uv, float)
                box = uv.min(0).tolist() + uv.max(0).tolist()
                item = art.face(source.texture, tuple(box))
                if item[6] < 128 and not item[7]:
                    removed["transparent"] += 1
                    continue
                # Common vertices land on one grid point, so neighbours share their edge exactly.
                p = np.rint((c + np.array([[0, 0, 0], e[:, 0], e[:, 1]])) * 256) / 256
                c, e = p[0], (p - p[0])[[1, 2, 0]].T
                rows.append(dict(kind=kind, c=c, e=e, faces=[item], uv=uv - uv.min(0), rot=[0] * 6, glow=source.emissive, source=i))
                continue
            faces, rots = [], []
            for face in source.faces:
                item = None
                if face is not None:
                    item = art.face(face.texture, tuple(map(float, face.uv)))
                    if item[6] < (13 if item[7] else 128):
                        removed["transparent_faces"] += 1
                        item = None
                faces.append(item)
                rots.append(face.rotation % 4 if face else 0)
            if not any(faces):
                removed["transparent"] += 1
                continue
            core = c, np.linalg.norm(e, axis=0)     # as authored, before snapping and before flat parts get their thickness
            if kind == BOX:
                # Snap both ends, so faces which touch in the source still touch exactly.
                a, b = (np.rint((c + s * np.abs(half)) * 256) / 256 for s in (-1, 1))
                b = np.maximum(b, a + 2 * 6 / 512)
                c, half = (a + b) / 2, (b - a) / 2 * np.sign(half)
            key = (kind, *np.round(c * 512).tolist(), *np.round(half * 512).tolist(),
                   *(np.round(axes, 5).ravel().tolist() if axes is not None else ()),
                   tuple(id(f) if f else 0 for f in faces), tuple(rots), source.emissive)
            if key in seen:
                removed["duplicate"] += 1
                continue
            seen.add(key)
            rows.append(dict(kind=kind, c=c, h=half, core=core, axes=axes, faces=faces, rot=rots, glow=source.emissive, source=i))
        if options.get("cull", True):
            rows = _cull(rows, removed)
        if not rows:
            continue
        if _stack(rows) > LAYERS:
            crowded = True
        g.rows = rows
        lo, hi = zip(*(_bounds(r) for r in rows))
        sequence, nodes, root, d = bvh.build(np.array(lo), np.array(hi), leaf=3, limit=min(bvh.DEPTH, STACK - top_limit))
        depth = max(depth, d)
        first = len(tape_prims)
        base = sum(len(b[0]) for b in blas)
        for k in sequence:
            tape_prims.append(rows[k])
        box = np.min(lo, 0), np.max(hi, 0)
        shifted = [tuple(((kind, index + base) if kind == bvh.NODE else (kind, index), a, b) for (kind, index), a, b in node) for node in nodes]
        blas.append((shifted, box, first))
        instances.append((g, box, (root[0], root[1] + (base if root[0] == bvh.NODE else first))))
        boxes_local.append(box)
    need(instances, "没有可见几何")
    if crowded:
        warnings.append(f"同一平面上重叠的面超过 {LAYERS} 层，更靠后的层不保证显示在上")
    need(len(tape_prims) < 65536, f"图元数 {len(tape_prims)} 超过 65535")
    for r in tape_prims:
        stats[("box", "rotated", "triangles", "sheared")[r["kind"]]] += 1
    specs = raster_specs(prims, tape_prims) if look["backend"] in ("mesh", "native") else []
    mesh = specs if look["backend"] == "mesh" else []
    native = native_elements(model, prims, specs) if look["backend"] == "native" else []

    pieces, trees = subtrees([(i, box, root) for i, (_, box, root) in enumerate(instances)], blas)
    nooks = [np.array([[box[(k >> a) & 1][a] for a in range(3)] for k in range(8)]) for _, box, _ in pieces]

    # Poses, directories and the per-window top level
    poses, clip_rows, window_blocks = Tape(), [], []
    corners = np.array([[[box[(k >> a) & 1][a] for a in range(3)] for k in range(8)] for box in boxes_local])
    largest = max([1.0] + [float(np.abs(p[..., g.bones[0], :, :3]).max(initial=0)) / g.size
                           for c in clips for p in (c.pose, c.extra) for g, *_ in instances if not g.fixed])
    shift = max(0, math.ceil(math.log2(largest / 7.99)))
    need(shift <= 6, f"骨骼缩放 {largest:.0f} 倍超过编码范围")
    worst = 0.0
    samples = 0
    proxy = np.full(3, np.inf), np.full(3, -np.inf)
    for clip in clips:
        lo, hi = np.full(3, np.inf), np.full(3, -np.inf)
        rows = []
        for w in range(clip.windows):
            linear, offset, visible = [], [], []
            here, extra, breaks = clip.window(w)
            size = clip.times.shape[1] + len(extra)
            for g, *_ in instances:
                if g.fixed:
                    linear.append(np.broadcast_to(np.eye(3), (size, 3, 3)))
                    offset.append(np.zeros((size, 3)))
                    visible.append(np.ones(size, bool))
                    continue
                pose = np.r_[clip.pose[w, :, g.bones[0]], clip.extra[here, g.bones[0]]]
                linear.append(pose[:, :, :3] / g.size)
                offset.append((pose[:, :, :3] @ g.origin + pose[:, :, 3] - centre) * unit)
                visible.append(np.r_[clip.visible[w, :, g.bones[0]], clip.seen[here, g.bones[0]]])
            found = tracks(np.array(linear), np.array(offset), np.array(visible), corners, extra, breaks, tolerance, shift)
            worst = max(worst, max(t.error for t in found))
            samples += sum(t.count + 1 for t in found if t.data is not None)
            shown = [i for i, (g, *_) in enumerate(pieces) if found[g].kind != HIDDEN]
            pad = 0.01
            if shown:
                a, b = map(np.array, zip(*(found[pieces[i][0]].bounds(nooks[i]) for i in shown)))
                a, b = a - pad, b + pad
                lo, hi = np.minimum(lo, a.min(0)), np.maximum(hi, b.max(0))
                rows.append((found, shown, a, b))
            else:
                rows.append((found, shown, None, None))
        if not np.isfinite(lo).all():
            lo, hi = np.full(3, -0.1), np.full(3, 0.1)
        lo, hi = np.floor(lo * 512) / 512, np.ceil(hi * 512) / 512
        # Boxes around turned boxes are loose. The geometry itself stays inside REACH.
        lo, hi = np.maximum(lo, -63.9), np.minimum(hi, 63.9)
        proxy = np.minimum(proxy[0], lo), np.maximum(proxy[1], hi)
        clip_rows.append((clip, lo, hi, rows))

    turned = any(r["kind"] != BOX for r in tape_prims)
    stride = 7 if turned else 5
    body = Tape()
    at_prims = body.put(np.zeros((stride * len(tape_prims), 3)))
    at_nodes = body.put(np.concatenate(trees))
    at_instances = body.put(np.concatenate([np.concatenate([
        vectors(box[0]), vectors(box[1]), [[root[1] & 255, root[1] >> 8, root[0]]], [[0, 0, 0]]]) for _, box, root in pieces]))
    at_shear = body.put(np.concatenate([vectors(r["axes"], 32000).reshape(-1, 3) for r in tape_prims if r["kind"] == SHEARED] or [np.zeros((0, 3))]))
    count = len(pieces)
    at_clips = body.put(np.zeros((8 * len(clips), 3)))
    clip_table = []
    top_depth = 0
    at_poses = body.size
    for clip, lo, hi, rows in clip_rows:
        directory = []
        for found, shown, a, b in rows:
            root, base = (bvh.EMPTY, 0), 0
            if shown:
                sequence, nodes, root, d = bvh.build(a, b, leaf=1, limit=STACK - depth)
                top_depth = max(top_depth, d)
                base = body.put(bvh.pack(nodes, lo, hi, lambda k, i: (1, shown[sequence[i]])), share=True) if nodes else 0
                if root[0] != bvh.NODE:
                    root = 1, shown[sequence[root[1]]]
            head = [texels24(base), [root[1] & 255, root[1] >> 8, root[0]]]
            at_track = [body.put(t.data, share=True) if t.data is not None else 0 for t in found]
            for g, *_ in pieces:
                t, at = found[g], at_track[g]
                head += [texels24(at), [t.count & 255, t.count >> 8 | t.kind << 4, 0]]
            directory.append(np.array(head, np.uint8))
        at_dir = body.put(np.concatenate(directory), share=True)
        clip_table.append(np.concatenate([
            texels24([clip.rate]), [[clip.windows & 255, clip.windows >> 8, MODES.index(clip.motion.mode)]],
            texels24([at_dir]), [[0, 0, 0]], vectors(lo), vectors(hi)]))
    motion_texels = body.size - at_poses
    need(depth + top_depth <= STACK, f"空间索引深度 {depth + top_depth} 超过着色器栈")

    # Faces come last: their coordinates depend on the final artwork layout.
    face_size, seen = 0, {}
    for r in tape_prims:
        exists = [f is not None for f in r["faces"]]
        key = (r["kind"] == TRIANGLE, tuple(id(f) if f else 0 for f in r["faces"]), tuple(r["rot"]), bool(r["glow"]),
               r["uv"].tobytes() if r["kind"] == TRIANGLE else b"")
        if key not in seen:
            seen[key] = face_size, r
            face_size += 4 if r["kind"] == TRIANGLE else 1 + 2 * sum(exists)
        r["at"] = seen[key][0]
    at_faces = body.put(np.zeros((face_size, 3)))
    need(face_size < 1 << 18, "面表超过 18 位地址范围")

    choice = None
    for width in WIDTHS:
        if width > limit:
            break
        layout = art.layout(width,art_pad)
        if layout is None:
            continue
        raster_columns = max(1, width // RASTER_BLOCK_W)
        raster_rows = 0 if not mesh else -(-len(mesh) // raster_columns) * RASTER_BLOCK_H
        raster_pad = 0 if not mesh else -body.size % width
        raster_space = 0 if not mesh else raster_pad + raster_rows * width
        height = HEAD_ROWS + -(-(body.size + raster_space) // width) + layout[0] + 1
        if height > limit:
            continue
        # Prefer the smallest area, then the more square shape.
        score = width * height * (1 + 0.02 * abs(math.log2(width / height)))
        if choice is None or score < choice[0]:
            choice = score, width, height, layout
    if choice is None:
        biggest = body.size + min((art.layout(w,art_pad)[0] * w for w in WIDTHS if art.layout(w,art_pad)), default=0)
        raise ValueError(
            f"模型需要约 {biggest} 个 texel，超过 {limit}×{limit}。可提高 max_size，减少动作或缩短时长，"
            f"或显式设置更大的 tolerance（当前 {tolerance:g}）、更长的 window（当前 {seconds:g} 秒）")
    _, width, height, layout = choice
    art_y = height - 1 - layout[0]

    # A mesh face occupies a 4x6 texel block: four descriptor cells in its top-left 2x2,
    # followed by four 2x2 vertex records. Every block starts at a row boundary and is
    # addressed by the UV of the carrier corner, without relying on vertex numbering.
    raster_columns = max(1, width // RASTER_BLOCK_W)
    mesh_body_start = body.size
    if mesh:
        raster_pad = -body.size % width
        if raster_pad:
            body.put(np.zeros((raster_pad, 3)))
        raster_rows = -(-len(mesh) // raster_columns) * RASTER_BLOCK_H
        at_mesh = body.put(np.zeros((raster_rows * width, 3)))
    else:
        at_mesh = 0
    mesh_texels = body.size - mesh_body_start

    # Write primitives and faces
    data = body.array().copy()
    half = (np.asarray(proxy[1], float) - np.asarray(proxy[0], float)) * .5
    if native:
        for item in native:
            half = np.maximum(half, np.maximum(centre - item["low"], item["high"] - centre) * unit)
        proxy = -half, half
    mesh_fit = 24.0 / float(half.max())
    for number, face in enumerate(mesh):
        column, band = number % raster_columns, number // raster_columns
        base = at_mesh + band * RASTER_BLOCK_H * width + column * RASTER_BLOCK_W
        block_x, block_y = column * RASTER_BLOCK_W, HEAD_ROWS + at_mesh // width + band * RASTER_BLOCK_H
        record_offsets = ((0, 2), (2, 2), (0, 4), (2, 4))
        # Descriptor cells in carrier UV order: D00, D10, D11, D01.
        descriptor_cells = ((0, 0), (1, 0), (1, 1), (0, 1))
        face_lighting = 3 if face["glow"] else look["lighting"]
        for vertex, ((dx, dy), (record_dx, record_dy)) in enumerate(zip(descriptor_cells, record_offsets)):
            delta_x, delta_y = record_dx - dx, record_dy - dy
            need(-3 <= delta_x <= 3 and -3 <= delta_y <= 3, "mesh 描述符与记录距离超过 3 位有符号范围")
            code = (RASTER_MAGIC << 8 | face_lighting << 6
                    | ((delta_y + 3) << 3) | (delta_x + 3))
            at_descriptor = base + dy * width + dx
            data[at_descriptor] = (code & 255, code >> 8 & 255, code >> 16)
        # The east face reuses the same 2x2 carrier UV shape as the primary south face.
        # Its four texels carry the raw corner bits, giving the CPU-baked affine pose
        # three independent axes without inspecting driver vertex numbering.
        for dx, dy, corner in ((2, 0, 7), (3, 0, 6), (3, 1, 4), (2, 1, 5)):
            code = RASTER_BASIS << 8 | corner
            at_descriptor = base + dy * width + dx
            data[at_descriptor] = (code & 255, code >> 8 & 255, code >> 16)
        points = np.asarray(face["points"], float)
        normal = np.cross(points[1] - points[0], points[2] - points[0])
        size = float(np.linalg.norm(normal))
        normal = normal / size if size > 1e-9 else np.array([1.0, 0.0, 0.0])
        normal_bytes = np.clip(np.rint(normal * 127) + 128, 0, 255).astype(int)
        for vertex in range(4):
            value = (points[vertex] - centre) * unit
            raw = 8.0 + value * mesh_fit
            need(np.all(raw >= -16.01) and np.all(raw <= 32.01), "mesh 顶点超出原版模型坐标范围")
            word = np.clip(np.rint(raw * 512) + 32768, 0, 65535).astype(int)
            f, sample = face["uv"][vertex]
            atlas_x, atlas_y = art.place(layout, f)
            if face["triangle"]:
                sample_u = atlas_x + f[1] + sample[0]
                sample_v = atlas_y + f[2] + sample[1]
            else:
                sample_u = atlas_x + f[1] + (f[3] - f[1]) * sample[0]
                sample_v = atlas_y + f[2] + (f[4] - f[2]) * sample[1]
            u, v = int(math.floor(sample_u)), int(math.floor(sample_v))
            need(0 <= u < width and 0 <= v < height, "mesh 贴图坐标超出数据图")
            descriptor_x, descriptor_y = block_x + descriptor_cells[vertex][0], block_y + descriptor_cells[vertex][1]
            du, dv = u - descriptor_x, v - descriptor_y
            need(-1024 <= du <= 1023 and -1024 <= dv <= 1023, "mesh 贴图与描述符距离超过 11 位有符号范围")
            u_code, v_code = du + 1024, dv + 1024
            record_x, record_y = block_x + record_offsets[vertex][0], block_y + record_offsets[vertex][1]
            at = (record_y - HEAD_ROWS) * width + record_x
            data[at] = (word[0] >> 8, word[0] & 255, word[1] >> 8)
            data[at + width] = (word[1] & 255, word[2] >> 8, word[2] & 255)
            data[at + 1] = (u_code & 255, v_code & 255, (u_code >> 8 & 7) | (v_code >> 8 & 7) << 3)
            data[at + width + 1] = tuple(int(x) for x in normal_bytes)
    span = max(width, layout[0], 1)
    top_shift = min(4, int(math.log2(4095 / span)))
    exact = 0
    values = [v * 1.0 for _, r in seen.values() for f in r["faces"] if f for v in f[1:5]]
    values += [v + o for _, r in seen.values() if r["kind"] == TRIANGLE for uv in r["uv"].tolist() for v, o in zip(uv, r["faces"][0][1:3])]
    if values:
        fraction = np.array(values)
        for exact in range(top_shift + 1):
            if np.abs(fraction * 2**exact - np.rint(fraction * 2**exact)).max() < 1e-4:
                break
    uv_shift = exact
    uv_error = float(np.abs(np.array(values) * 2**uv_shift - np.rint(np.array(values) * 2**uv_shift)).max() / 2**uv_shift) if values else 0.0

    def coordinates(points):
        rows = []
        for values in zip(*points):
            row = [round(x * 2**uv_shift) for x in values]
            if min(row) == max(row):
                # A sliver stays inside its texel although the next boundary is closer.
                row = [min(x, (math.floor((min(values) + max(values)) / 2) + 1) * 2**uv_shift - 1) for x in row]
            need(min(row) >= 0 and max(row) <= 4095, "UV 超出 12 位范围")
            rows.append(row)
        return [(u & 255, v & 255, u >> 8 | (v >> 8) << 4) for u, v in zip(*rows)]

    book_index = {t: k + 1 for k, t in enumerate(art.books)}
    for offset, r in seen.values():
        out = []
        bits = 0
        opaque = True
        for side, f in enumerate(r["faces"]):
            if f is None:
                continue
            x, y = art.place(layout, f)
            bits |= 1 << side | r["rot"][side] << 6 + 2 * side
            bits |= (f[7] << 21) | (book_index.get(f[8][0], 0) if f[0][0] == "book" else 0) << 19
            opaque &= f[5] >= (255 if f[7] else 128)
            if r["kind"] == TRIANGLE:
                out += coordinates([(x + f[1] + a, y + f[2] + b) for a, b in r["uv"]])
            else:
                out += coordinates([(x + f[1], y + f[2]), (x + f[3], y + f[4])])
        bits |= bool(r["glow"]) << 18 | opaque << 22
        block = np.concatenate([texels24([bits]), np.array(out, np.uint8)])
        data[at_faces + offset : at_faces + offset + len(block)] = block
    shear_at = 0
    for k, r in enumerate(tape_prims):
        at = at_prims + stride * k
        full = r["kind"] != TRIANGLE and all(f is not None and f[5] >= 128 and not f[7] and f[0][0] != "book" for f in r["faces"])
        ref = texels24([r["at"] | r["kind"] << 18 | full << 20])
        if r["kind"] == TRIANGLE:
            block = np.concatenate([vectors(r["c"]), vectors(r["e"][:, 0] / 2), ref, vectors(r["e"][:, 1] / 2)])
        else:
            block = np.concatenate([vectors(r["c"]), vectors(r["h"]), ref])
            if r["kind"] == TURNED:
                block = np.concatenate([block, pack_quaternion(quaternions(r["axes"]))[0]])
            elif r["kind"] == SHEARED:
                block = np.concatenate([block, texels24([at_shear + 6 * shear_at])])
                shear_at += 1
        data[at : at + len(block)] = block
    data[at_clips : at_clips + 8 * len(clips)] = np.concatenate(clip_table)

    # Compose the image
    pixels = np.zeros((height, width, 4), np.uint8)
    pixels[..., 3] = 255
    flat = pixels[HEAD_ROWS:].reshape(-1, 4)
    flat[: len(data), :3] = data
    pixels[art_y : art_y + layout[0]] = art.draw(layout, width)
    head = pixels[0]
    size = int(math.log2(width)), height & 255, height >> 8
    for (y, x, d), magic in zip(((0, 0, 1), (0, width - 1, -1), (height - 1, 0, 1), (height - 1, width - 1, -1)), MAGIC):
        pixels[y, x, :3] = magic
        pixels[y, x + d, :3] = size
    head[2, :3] = VERSION, turned | art.partial << 1, len(clips)
    head[3, :3] = art_y & 255, art_y >> 8, uv_shift
    head[4:9, :3] = texels24([at_prims, at_faces, at_nodes, at_instances, at_clips])
    head[9, :3] = count & 255, count >> 8, stride | shift << 4
    head[21:23, :3], head[23:25, :3] = vectors(proxy[0]), vectors(proxy[1])
    head[31, :3] = look["lighting"], 0x80 | look["texture_mode"], look["texture_speed"]
    head[47, :3] = look["texture_start"] & 255, look["texture_start"] >> 8, 0
    for k, t in enumerate(art.books):
        if t in art.use:
            need(art.fps[t] <= 16777, "翻页贴图帧率超过 24 位千分之一帧率范围")
            head[48 + k, :3] = texels24([round(art.fps[t] * 1000)])
    for k, t in enumerate(art.books):
        if t not in art.use:
            continue
        (w, h), columns = art.frame(t), layout[3][t]
        need(art.frames[t] < 256, "翻页贴图最多 255 帧")
        head[26 + k, :3] = art.frames[t], min(columns, 255), min(255, max(1, round(art.fps[t] * 4)))
        head[44 + k, :3] = w & 255, h & 255, w >> 8 | (h >> 8) << 4
    from world import FACES, corner
    for f in range(6):
        for u in (0, 1):
            for v in (0, 1):
                pixels[v, 32 + 2 * f + u, :3] = MARK[0], MARK[1] | corner(FACES[f], u, v), 4 * f + u + 2 * v
    raster_blocks = []
    for number in range(len(mesh)):
        raster_blocks.append((number % raster_columns * RASTER_BLOCK_W,
                              HEAD_ROWS + at_mesh // width + number // raster_columns * RASTER_BLOCK_H))
    native_model = vanilla_json(native, art, layout, width, height, art_y, centre, unit * mesh_fit)
    space = dict(centre=centre, unit=unit, proxy=proxy, shapes=shapes,
                 raster=dict(faces=len(mesh), blocks=raster_blocks) if mesh else None,
                 native_model=dict(elements=native_model) if native_model else None)
    style = display(head, space, warnings) if display else {}
    for clip in clips:
        if abs(clip.drift) > 1e-4:
            warnings.append(f"动作 {clip.motion.name} 的循环周期调整 {-100 * clip.drift:+.2f}%，使世界时钟回绕时连续")
        elif clip.motion.mode == "loop" and clip.rate % 256 and clip.rate < (1 << 24) - 1:
            warnings.append(f"动作 {clip.motion.name} 的周期 {clip.period:g} 秒不能整除 20 分钟，世界时钟回绕时会跳变一次")
    if look["texture_mode_name"] in ("once", "hold") and look["texture_speed"] and art.books:
        warnings.append("独立贴图时钟每 24000 tick 回绕，once/hold 只在本周期内有效，不是永久结束状态")
    if worst > tolerance:
        warnings.append(f"个别轨道的姿态误差为 {worst:.3f}，高于目标 {tolerance:g}")
    if uv_error > 1e-4:
        warnings.append(f"UV 量化误差最大 {uv_error:.3f} px")
    origin = np.asarray(options.get("world", {}).get("origin", (0, 0, 0)), float)
    block_scale = float(options.get("world", {}).get("scale", 1)) / 16
    report = dict(
        format=model.version, tile_version=VERSION, size=[width, height],
        backend=look["backend"], lighting=look["lighting_name"],
        capabilities=backends.capabilities(look["backend"]), native_elements=len(native_model),
        raster_faces=len(mesh),
        texture_clock=dict(speed=look["texture_speed"] / 8, start=look["texture_start"] / 65535,
                           mode=look["texture_mode_name"]),
        input_cubes=len(model.cubes), input_triangles=len(getattr(model, "triangles", ())),
        primitives=len(tape_prims), kinds={k: v for k, v in stats.items() if v}, removed=removed,
        bones=len(model.bones), tracks=len(instances), instances=count,
        animations=[dict(name=c.motion.name, seconds=c.period,
                         rate=int(c.rate), playback_seconds=307200 / c.rate if c.rate else 0,
                         world_bounds=[((centre + bound / unit - origin) * block_scale).tolist() for bound in (lo, hi)],
                         mode=c.motion.mode, windows=c.windows) for c, lo, hi, _ in clip_rows],
        texels=dict(total=width * height, used=int(len(data) + layout[0] * width), art=layout[0] * width,
                    geometry=int(stride * len(tape_prims) + face_size + mesh_texels), index=sum(map(len, trees)),
                    motion=int(motion_texels), shared=int(body.saved)),
        pose=dict(samples=samples, max_error=round(float(worst), 4), tolerance=tolerance),
        index_depth=[top_depth, depth], unit=unit, display=style, warnings=list(dict.fromkeys(warnings)),
    )
    return Image.fromarray(pixels, "RGBA"), report, space


def subtrees(pieces, blas):
    """Node texels of every piece. The shader decodes child boxes relative to the box of their own instance."""
    nodes = [(n, first) for group, _, first in blas for n in group]
    out, trees, size = [], [np.zeros((0, 3), np.uint8)], 0
    for i, box, root in pieces:
        if root[0] == bvh.NODE:
            below, used = [root[1]], []
            while below:
                used.append(below.pop())
                below += [k for (kind, k), *_ in nodes[used[-1]][0] if kind == bvh.NODE]
            at = {k: size + j for j, k in enumerate(sorted(used))}
            rows = [tuple(((kind, at[k] if kind == bvh.NODE else k + nodes[n][1]), a, b) for (kind, k), a, b in nodes[n][0]) for n in at]
            trees.append(bvh.pack(rows, *box))
            size, root = size + len(at), (bvh.NODE, at[root[1]])
        out.append((i, box, root))
    return out, trees


def _bounds(r):
    # Rounding of centre and size, and of the quaternion or normals at the far corners.
    pad = 0.006 + (2e-4 * np.linalg.norm(r["h"]) if r["kind"] in (TURNED, SHEARED) else 0)
    if r["kind"] == TRIANGLE:
        p = np.array([r["c"], r["c"] + r["e"][:, 0], r["c"] + r["e"][:, 1]])
        return p.min(0) - pad, p.max(0) + pad
    if r["kind"] == BOX:
        ext = np.abs(r["h"])
    elif r["kind"] == TURNED:
        ext = np.abs(r["axes"]) @ np.abs(r["h"])
    else:
        ext = np.abs(np.linalg.inv(r["axes"])) @ np.abs(r["h"])
    return r["c"] - ext - pad, r["c"] + ext + pad


def _families(rows):
    """Boxes of one group which share their orientation."""
    families = {}
    for i, r in enumerate(rows):
        if r["kind"] in (BOX, TURNED):
            key = tuple(np.round(r["axes"], 5).ravel()) if r["kind"] == TURNED else "aligned"
            families.setdefault(key, []).append(i)
    for ids in families.values():
        if len(ids) > 1:
            yield ids, rows[ids[0]]["axes"]


def _stack(rows):
    """Where faces overlap in one plane the later element shows, as in a depth test which lets equal depth pass.

    The index reorders primitives, so the order has to be in the geometry: a face moves out until it lies
    2/512 of a data unit (4/512 when turned), a 30000th of the model, before every face which belongs below it.
    That is more than LAB_TIE. Faces below are those of a lower authored plane and earlier ones of the same plane.
    Returns the largest move in steps.
    """
    most = 0
    for ids, axes in _families(rows):
        turn = np.eye(3) if axes is None else axes
        c, h = np.array([rows[i]["c"] for i in ids]) @ turn, np.array([rows[i]["h"] for i in ids])
        middle, true = (np.array([rows[i]["core"][k] for i in ids]) for k in (0, 1))
        middle = middle @ turn
        size, step = np.abs(h), (2 if axes is None else 4) / 512
        reach = THIN + (LAYERS + 1) * step      # A face cannot get further from its authored plane
        move = np.zeros((len(ids), 3, 2))
        for axis in range(3):
            u, v = (axis + 1) % 3, (axis + 2) % 3
            for k, way in enumerate((1, -1)):
                at = np.array([n for n, i in enumerate(ids) if rows[i]["faces"][2 * axis + (0 if (h[n, axis] >= 0) == (way > 0) else 1)] is not None], int)
                if len(at) < 2:
                    continue
                plane = way * middle[at, axis] + true[at, axis]
                if axes is None:
                    plane = np.rint(plane * 256) / 256
                at, plane = at[np.argsort(plane, kind="stable")], np.sort(plane, kind="stable")
                runs = np.split(np.arange(len(at)), np.flatnonzero(np.diff(plane) > 0.003) + 1)
                order = np.concatenate([np.sort(at[run]) for run in runs])
                start = way * c[order, axis] + size[order, axis]
                place = start.copy()
                for run in runs:
                    first = np.searchsorted(plane, plane[run[0]] - reach)
                    for n in range(max(run[0], first + 1), run[-1] + 1):
                        i, below = order[n], order[first:n]
                        over = place[first:n] + step > place[n] + 1e-9
                        for w in (u, v):
                            over &= size[below, w] + size[i, w] - np.abs(c[below, w] - c[i, w]) > 0.02
                        if over.any():
                            place[n] = place[first:n][over].max() + step
                            steps = math.ceil((place[n] - start[n]) / step - 1e-6)
                            most = max(most, steps)
                            place[n] = min(place[n], start[n] + LAYERS * step)
                move[order, axis, k] = place - start
        for n, i in enumerate(ids):
            if move[n].any():
                grown = size[n] + move[n].sum(1) / 2
                rows[i] = dict(rows[i], c=rows[i]["c"] + turn @ ((move[n, :, 0] - move[n, :, 1]) / 2), h=np.where(h[n] < 0, -grown, grown))
    return most


def _cull(rows, removed):
    drop = set()
    for ids, axes in _families(rows):
        c = np.array([rows[i]["c"] for i in ids]) @ (np.eye(3) if axes is None else axes)
        h = np.abs([rows[i]["h"] for i in ids])
        opaque = np.array([all(f is not None and f[5] >= 128 and not f[7] and f[0][0] != "book" for f in rows[i]["faces"]) for i in ids])
        # Column signs map geometric sides back to authored faces.
        sign = np.sign([rows[i]["h"] for i in ids])
        faces = []
        for i, s in zip(ids, sign):
            f = rows[i]["faces"]
            faces.append([f[2 * a + (0 if s[a] * d > 0 else 1)] for a in range(3) for d in (1, -1)])
        hidden = cull(np.stack([c - h, c + h], 1), opaque, faces)
        for row, i, s in zip(hidden, ids, sign):
            if not row.any():
                continue
            f = list(rows[i]["faces"])
            for a in range(3):
                for k, d in enumerate((1, -1)):
                    if row[2 * a + k]:
                        f[2 * a + (0 if s[a] * d > 0 else 1)] = None
            if any(f):
                rows[i] = dict(rows[i], faces=f)
                removed["hidden_faces"] += int(row.sum())
            else:
                drop.add(i)
                removed["enclosed"] += 1
    return [r for i, r in enumerate(rows) if i not in drop]
