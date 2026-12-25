"""Independent checks of format v5: a numpy ray tracer over the source model and a texture decoder.

Scene.posed() takes ir.Model and ir.Motion and never looks at encoded data. Tile follows
the packed format and shader contract. Only magic numbers and enumerations come from pack/encode.py.
"""

import math
import sys
from pathlib import Path

import numpy as np
from PIL import Image

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / "pack"))

import encode  # noqa: E402
import ir  # noqa: E402
from ir import rotation_matrix  # noqa: E402

# Authored faces as seen from outside: normal, direction of rising U, direction of rising V.
SIDES = np.array([
    [(1, 0, 0), (0, 0, -1), (0, -1, 0)], [(-1, 0, 0), (0, 0, 1), (0, -1, 0)],
    [(0, 1, 0), (1, 0, 0), (0, 0, 1)], [(0, -1, 0), (1, 0, 0), (0, 0, -1)],
    [(0, 0, 1), (1, 0, 0), (0, -1, 0)], [(0, 0, -1), (-1, 0, 0), (0, -1, 0)]], float)
CORNERS = np.array([[x, y, z] for x in (-1, 1) for y in (-1, 1) for z in (-1, 1)], float)
SOFT, HARD = 13, 128        # Smallest visible alpha of blended and of cut-out artwork


class Hits:
    """Surface points along rays, sorted by ray and distance."""

    def __init__(self, count, ray, t, colour, normal, glow, item):
        order = np.lexsort((t, ray))
        self.count = count
        self.ray, self.t, self.colour, self.normal, self.glow, self.item = (
            a[order] for a in (ray, t, colour, normal, glow, item))

    def nearest(self):
        """Per ray: hit mask, distance, RGBA 0-1, normal, glow, source index."""
        ray, at = np.unique(self.ray, return_index=True)
        mask = np.zeros(self.count, bool)
        mask[ray] = True
        out = [mask]
        for source, blank in ((self.t, np.inf), (self.colour, 0), (self.normal, 0), (self.glow, 0), (self.item, -1)):
            full = np.full((self.count, *source.shape[1:]), blank, source.dtype)
            full[ray] = source[at]
            out.append(full)
        return out

    def tied(self, ray, margin):
        """Hits which share the plane of the first hit of their ray. Nothing in a model says which one wins."""
        first = np.searchsorted(self.ray, self.ray)
        depth = np.abs((self.normal * ray[self.ray]).sum(1))
        return (self.t - self.t[first]) * np.maximum(depth, depth[first]) < margin

    def blend(self, shade=lambda hits: hits.colour[:, :3]):
        """Front to back composition over nothing. Returns premultiplied RGB and alpha."""
        rgb, through = np.zeros((self.count, 3)), np.ones(self.count)
        colour = np.minimum(shade(self), 1)
        level = np.arange(len(self.ray)) - np.searchsorted(self.ray, self.ray)
        for k in range(int(level.max(initial=-1)) + 1):
            use = level == k
            ray, a = self.ray[use], self.colour[use, 3]
            rgb[ray] += (through[ray] * a)[:, None] * colour[use]
            through[ray] *= 1 - a
        return rgb, 1 - through


class Scene:
    """Boxes (centre, columns of signed half edges) and triangles with their artwork."""

    def __init__(self, images):
        self.images = images            # (RGBA array, x and y of the shown frame, frame height, blended)
        self.centre, self.edge, self.face, self.glow, self.item = [], [], [], [], []
        self.points, self.uv, self.skin, self.lit, self.name = [], [], [], [], []

    def box(self, centre, edge, faces, glow, item):
        """faces: six (image, (u, v, U, V), quarter turns) or None."""
        self.centre.append(centre)
        self.edge.append(edge)
        self.face.append([(-1, 0, 0, 0, 0, 0) if f is None else (f[0], *f[1], f[2]) for f in faces])
        self.glow.append(glow)
        self.item.append(item)

    def triangle(self, points, uv, image, glow, item):
        self.points.append(points)
        self.uv.append(uv)
        self.skin.append(image)
        self.lit.append(glow)
        self.name.append(item)

    @classmethod
    def posed(cls, model, motion=None, time=0.0, thin=0.0, clock=None, glow=False):
        """The authored model in source pixels. thin is the smallest half thickness of a box."""
        pose, shown = motion.sample(np.array([time])) if motion else (np.tile(np.eye(3, 4), (1, len(model.bones), 1, 1)),
                                                                      np.ones((1, len(model.bones)), bool))
        images = []
        for t in model.textures:
            pixels, frames = np.asarray(t.image.convert("RGBA")), max(1, t.frames)
            height = pixels.shape[0] // frames
            step = max(1, round(t.fps * 4)) / 4
            images.append((pixels, 0, height * (int((time if clock is None else clock) * step) % frames), height, True))
        out = cls(images)
        for i, cube in enumerate(model.cubes):
            m = pose[0, cube.bone]
            if not shown[0, cube.bone]:
                continue
            turn, pivot = rotation_matrix(cube.rotation), np.asarray(cube.pivot, float)
            lo, hi = np.asarray(cube.lo, float), np.asarray(cube.hi, float)
            frame = m[:, :3] @ turn
            half = (hi - lo) / 2
            least = thin / np.maximum(np.linalg.norm(frame, axis=0), 1e-12)
            half = np.where(half < 0, -1, 1) * np.maximum(np.maximum(np.abs(half), least), 1e-9)
            centre = m[:, :3] @ (turn @ ((lo + hi) / 2 - pivot) + pivot) + m[:, 3]
            out.box(centre, frame * half, [f and (f.texture, f.uv, f.rotation) for f in cube.faces], glow or cube.emissive, i)
        for i, tri in enumerate(model.triangles):
            if shown[0, tri.bone]:
                m = pose[0, tri.bone]
                out.triangle(np.asarray(tri.points, float) @ m[:, :3].T + m[:, 3], np.asarray(tri.uv, float), tri.texture,
                             glow or tri.emissive, len(model.cubes) + i)
        return out

    def paint(self, image, u, v):
        """RGBA 0-1 and visibility of texels at source coordinates of the first frame."""
        colour = np.zeros((len(u), 4))
        for i in np.unique(image):
            use = image == i
            pixels, column, row, height, soft = self.images[i]
            x = np.clip(np.floor(u[use]).astype(int) + column, 0, pixels.shape[1] - 1)
            y = np.clip(np.floor(v[use]).astype(int), 0, height - 1) + row
            c = pixels[y, x].astype(float)
            c[c[:, 3] < (SOFT if soft else HARD), 3] = 0
            if not soft:
                c[c[:, 3] > 0, 3] = 255
            colour[use] = c / 255
        return colour, colour[:, 3] > 0

    def trace(self, start, ray, near=0.0):
        """All visible surface points beyond near. start and ray are [N, 3], ray need not be normalised."""
        start, ray = np.broadcast_arrays(np.asarray(start, float), np.asarray(ray, float))
        found = []
        if self.centre:
            c, edge = np.array(self.centre), np.array(self.edge)
            back, face = np.linalg.inv(edge), np.array(self.face)
            step = max(1, 1_500_000 // len(c))
            for k in range(0, len(ray), step):
                q = np.einsum("pij,npj->npi", back, start[k : k + step, None] - c)
                d = np.einsum("pij,nj->npi", back, ray[k : k + step])
                d = np.where(np.abs(d) < 1e-12, 1e-12, d)
                a, b = (-1 - q) / d, (1 - q) / d
                low, high = np.minimum(a, b), np.maximum(a, b)
                enter, leave = low.max(-1), high.min(-1)
                for end, plane, t in ((0, low, enter), (1, high, leave)):
                    n, p = np.nonzero((enter <= leave) & (t > near))
                    s = t[n, p]
                    axis = np.argmax(plane[n, p], -1) if end == 0 else np.argmin(plane[n, p], -1)
                    towards = d[n, p, axis] > 0
                    side = 2 * axis + (towards if end == 0 else ~towards)
                    at = q[n, p] + d[n, p] * s[:, None]
                    st = np.stack([(at * SIDES[side, 1]).sum(1), (at * SIDES[side, 2]).sum(1)], 1)
                    image, u, v, U, V, turn = np.moveaxis(face[p, side], -1, 0)
                    for r in (1, 2, 3):   # a clockwise quarter turn shows texture (t, -s) at face point (s, t)
                        st = np.where((turn >= r)[:, None], np.stack([st[:, 1], -st[:, 0]], 1), st)
                    f = np.clip(st / 2 + .5, 1e-4, 1 - 1e-4)
                    ok = image >= 0
                    colour = np.zeros((len(n), 4))
                    colour[ok], seen = self.paint(image[ok].astype(int), (u + (U - u) * f[:, 0])[ok], (v + (V - v) * f[:, 1])[ok])
                    ok[ok] = seen
                    normal = back[p, axis] * np.where(side % 2, -1, 1)[:, None]
                    found.append((n[ok] + k, s[ok], colour[ok], (normal / np.linalg.norm(normal, axis=1, keepdims=True))[ok],
                                  np.array(self.glow, bool)[p[ok]], np.array(self.item)[p[ok]]))
        if self.points:
            p, uv = np.array(self.points), np.array(self.uv)
            e, g = p[:, 1] - p[:, 0], p[:, 2] - p[:, 0]
            normal = np.cross(e, g)
            step = max(1, 1_500_000 // len(p))
            for k in range(0, len(ray), step):
                d = ray[k : k + step, None]
                q = start[k : k + step, None] - p[:, 0]
                det = -(d * normal).sum(-1)
                det = np.where(np.abs(det) < 1e-12, np.nan, det)
                w = np.cross(q, d)
                x, y, t = (w * g).sum(-1) / det, -(w * e).sum(-1) / det, (q * normal).sum(-1) / det
                with np.errstate(invalid="ignore"):
                    n, i = np.nonzero((x >= 0) & (y >= 0) & (x + y <= 1) & (t > near))
                a, b, s = x[n, i], y[n, i], t[n, i]
                at = uv[i, 0] * (1 - a - b)[:, None] + uv[i, 1] * a[:, None] + uv[i, 2] * b[:, None]
                colour, ok = self.paint(np.array(self.skin)[i], at[:, 0] - 1e-6 * (at[:, 0] >= uv[i, :, 0].max(1)),
                                        at[:, 1] - 1e-6 * (at[:, 1] >= uv[i, :, 1].max(1)))
                facing = normal[i] / np.linalg.norm(normal[i], axis=1, keepdims=True)
                facing *= -np.sign((facing * ray[k : k + step][n]).sum(1))[:, None]
                found.append((n[ok] + k, s[ok], colour[ok], facing[ok], np.array(self.lit, bool)[i[ok]], np.array(self.name)[i[ok]]))
        columns = zip(*found) if found else (np.zeros(0, int), np.zeros(0), np.zeros((0, 4)), np.zeros((0, 3)), np.zeros(0, bool), np.zeros(0, int))
        return Hits(len(ray), *(np.concatenate(c) if found else c for c in columns))


# Carriers

class Gui:
    """Orthographic or perspective card camera, in source pixels. Takes only the view from the header."""

    def __init__(self, tile, seconds=0.0, panel="dialog", centre=None, unit=None):
        head = tile.head
        yaw = math.tau * (head["yaw"] / 255 + (seconds / head["spin"] if head["spin"] else 0))
        self.look(yaw, math.radians(head["pitch"]))
        self.zoom, x, y = head[panel]
        self.shift = np.array([x, 2 - y], float)
        self.unit = unit
        self.centre = centre + head["centre"] / unit
        self.scale = head["scale"] * unit            # GUI pixels per source pixel
        self.fov = head["fov"]

    def look(self, yaw, pitch):
        self.eye = np.array([math.sin(yaw) * math.cos(pitch), math.sin(pitch), math.cos(yaw) * math.cos(pitch)])
        self.right = np.array([math.cos(yaw), 0, -math.sin(yaw)])
        self.up = np.cross(self.eye, self.right)

    def rays(self, points):
        """points [N, 2] in GUI pixels from the card centre, y up."""
        p = (np.asarray(points, float) - self.shift) / self.zoom / self.scale
        across = p[:, :1] * self.right + p[:, 1:] * self.up
        if not self.fov:
            far = 1000 / self.unit
            return self.centre + across + self.eye * far, np.broadcast_to(-self.eye, across.shape)
        distance = 45 / math.tan(math.radians(self.fov) / 2) / self.scale
        ray = across - self.eye * distance
        return self.centre + self.eye * distance, ray / np.linalg.norm(ray, axis=1, keepdims=True)

    def shade(self, accent, light=(0, 0, 0), strength=(1, 1, 1)):
        """The studio light of gui_fragment.glsl, for one Hits object and its rays."""
        lamp = self.up * 1.15 - self.right * .62 + self.eye * .78
        if any(light):
            v = np.array(light) - 128
            lamp = self.right * v[0] + self.up * v[1] + self.eye * v[2]
        lamp = lamp / np.linalg.norm(lamp)

        def apply(hits, ray):
            facing = np.clip(1 + (hits.normal * ray[hits.ray]).sum(1), 0, 1) ** 3
            lit = np.maximum(0, hits.normal @ lamp)[:, None]
            colour = hits.colour[:, :3] * (np.array([.64, .66, .71]) * strength[0] + np.array([.55, .53, .49]) * lit * strength[1])
            colour = colour + np.asarray(accent) * .14 * facing[:, None] * strength[2]
            return np.where(hits.glow[:, None], hits.colour[:, :3], colour)
        return apply


# Decoder

def words(high, low):
    return (high * 256 + low - 32768) / 512


def turn(q):
    """Unit quaternions x, y, z, w to matrices by rotating the basis vectors."""
    v, w = q[..., None, :3], q[..., None, 3:]
    basis = np.broadcast_to(np.eye(3), (*q.shape[:-1], 3, 3))
    return np.swapaxes(basis + 2 * np.cross(v, np.cross(v, basis) + w * basis), -1, -2)


class Tile:
    """A finished data texture read back in double precision."""

    def __init__(self, image):
        self.pixels = np.asarray(image)
        self.height, self.width = self.pixels.shape[:2]
        self.flat = self.pixels[2:, :, :3].reshape(-1, 3).astype(np.int64)
        row = self.pixels[0, :, :3].astype(np.int64)
        whole = lambda n: int(row[n] @ [1, 256, 65536])
        vector = lambda n: words(row[n], row[n + 1])
        size = (int(math.log2(self.width)), self.height & 255, self.height >> 8)
        modern_texture = bool(int(row[31, 1]) & 128)
        for (y, x), magic in zip(((0, 0), (0, -1), (-1, 0), (-1, -1)), encode.MAGIC):
            assert tuple(self.pixels[y, x, :3]) == magic, "corner magic"
            assert tuple(self.pixels[y, x + (1 if x == 0 else -1), :3]) == size, "corner size"
        assert row[2, 0] == encode.VERSION and (self.pixels[2 : row[3, 0] | row[3, 1] << 8, :, 3] == 255).all()
        self.head = dict(
            flags=int(row[2, 1]), clips=int(row[2, 2]), art=int(row[3, 0] | row[3, 1] << 8), uv_shift=int(row[3, 2]),
            accent=row[10] / 255, style=int(row[13, 0]), opacity=int(row[13, 1]), pitch=int(row[13, 2]) - 90,
            yaw=int(row[14, 0]), spin=row[14, 1] / 10, fov=int(row[14, 2]),
            chest=(row[15, 0] / 100, int(row[15, 1]) - 128, int(row[15, 2]) - 128),
            dialog=(row[16, 0] / 100, int(row[16, 1]) - 128, int(row[16, 2]) - 128),
            centre=vector(17), scale=whole(19) / 65536, card=row[20, :2] / 4, proxy=(vector(21), vector(23)),
            light=tuple(map(int, row[29])), strength=tuple(row[30] / 100),
            books=[(int(a), int(b),
                    (int(row[48 + k] @ [1, 256, 65536]) / 1000 if modern_texture else c / 4),
                    int(x | (z & 15) << 8), int(y | (z >> 4) << 8))
                   for k, ((a, b, c), (x, y, z)) in enumerate(zip(row[26:29], row[44:47]))],
            texture=dict(modern=modern_texture, mode=int(row[31, 1]) & 127, speed=int(row[31, 2]) / 8,
                         start=int(row[47, 0] | row[47, 1] << 8) / 65535))
        self.prims, self.table, self.nodes, self.items, self.motions = map(whole, range(4, 9))
        self.count = int(row[9, 0] | row[9, 1] << 8)
        self.stride, self.shift = int(row[9, 2] & 15), int(row[9, 2] >> 4)
        self.primitives = (self.nodes - self.prims) // self.stride    # The index follows the primitives directly

    def int(self, n):
        return self.flat[n] @ [1, 256, 65536]

    def texture_pages(self, game_time):
        """Flipbook pages selected by the modern shader clock from GameTime days."""
        clock = self.head["texture"]
        modern = clock["modern"]
        mode, speed, start = (clock["mode"], clock["speed"], clock["start"]) if modern else (0, 1.0, 0.0)
        pages = []
        for frames, _, fps, _, _ in self.head["books"]:
            frame = game_time * 1200 * fps * speed + start * frames
            if not frames:
                page = 0
            elif mode == 0:
                page = int(max(0, frame) % frames)
            elif frame < 0:
                page = 0
            elif frame >= frames:
                page = 0 if mode == 1 else frames - 1
            else:
                page = int(frame)
            pages.append(page)
        return pages

    def vec(self, n):
        n = np.asarray(n)
        return words(self.flat[n], self.flat[n + 1])

    def reference(self, n):
        """(type, index)"""
        a, b, kind = self.flat[n]
        return int(kind), int(a | b << 8)

    def instance(self, i):
        at = self.items + 6 * i
        return self.vec(at), self.vec(at + 2), self.reference(at + 4)

    def clip(self, k):
        at = self.motions + 8 * k
        windows, mode = self.flat[at + 1, 0] | self.flat[at + 1, 1] << 8, self.flat[at + 1, 2]
        return dict(rate=self.int(at) / 256, windows=int(windows), mode=encode.MODES[mode], directory=int(self.int(at + 2)),
                    lo=self.vec(at + 4), hi=self.vec(at + 6))

    def window(self, clip, w):
        """Top level node base, root reference and per instance (address, intervals, kind)."""
        at = clip["directory"] + w * (2 + 2 * self.count)
        rows = at + 2 + 2 * np.arange(self.count)
        info = self.flat[rows + 1]
        return int(self.int(at)), self.reference(at + 1), self.int(rows), info[:, 0] | (info[:, 1] & 15) << 8, info[:, 1] >> 4

    def quaternion(self, n):
        a, b = self.flat[n], self.flat[n + 1]
        bits = sum(v << 8 * k for k, v in enumerate((*np.moveaxis(a, -1, 0), *np.moveaxis(b, -1, 0))))
        part = np.stack([(bits >> 15 * k & 32767) - 16384 for k in range(3)], -1) / 23169
        largest = bits >> 45 & 3
        out = np.empty((*np.shape(bits), 4))
        big = np.sqrt(np.maximum(0, 1 - (part**2).sum(-1)))
        for k in range(4):
            use = largest == k
            out[use] = np.insert(part[use], k, big[use], -1)
        return out, (bits >> 47 & 1).astype(bool)

    def track(self, address, count, kind, x):
        """Pose of one track at window positions x in [0, 1]. Returns (matrix, offset, visible)."""
        x = np.asarray(x, float)
        size = len(x)
        if kind in (encode.IDENTITY, encode.HIDDEN):
            return np.tile(np.eye(3), (size, 1, 1)), np.zeros((size, 3)), np.full(size, kind == encode.IDENTITY)
        stride = 4 if kind == encode.RIGID else 8
        i = np.clip((x * count).astype(int), 0, max(0, count - 1))
        f = x * count - i if count else np.zeros(size)
        a = address + stride * i
        b = a + stride * (count > 0)
        shown = ~(self.flat[np.where(f < 1, a, b)] == 255).all(-1)
        if kind == encode.RIGID:
            (p, hold), (q, _) = self.quaternion(a + 2), self.quaternion(b + 2)
            f = np.where(hold, np.floor(f), f)[:, None]   # 1 only at the end of a clip which holds
            q = np.where((p * q).sum(-1, keepdims=True) < 0, -q, q)
            r = p * (1 - f) + q * f
            linear = turn(r / np.linalg.norm(r, axis=-1, keepdims=True))
        else:
            f = np.where(self.flat[a + 7, 2] & 1, np.floor(f), f)[:, None]
            rows = [np.stack([self.vec(n + k) for k in (2, 4, 6)], -2) for n in (a, b)]
            linear = (rows[0] * (1 - f[..., None]) + rows[1] * f[..., None]) * 2.0**self.shift / 8
            shown &= np.abs(np.linalg.det(linear)) > 1e-6
        return linear, self.vec(a) * (1 - f) + self.vec(b) * f, shown

    def pose(self, k, phase):
        """Instance poses of clip k at phases in [0, 1): ([T, I, 3, 3], [T, I, 3], [T, I])."""
        clip = self.clip(k)
        place = np.atleast_1d(np.asarray(phase, float)) * clip["windows"]
        window = np.minimum(place.astype(int), clip["windows"] - 1)
        linear, move = np.empty((len(place), self.count, 3, 3)), np.empty((len(place), self.count, 3))
        shown = np.empty((len(place), self.count), bool)
        for w in np.unique(window):
            use = np.flatnonzero(window == w)
            _, _, address, count, kind = self.window(clip, w)
            done = {}
            for i, key in enumerate(zip(address.tolist(), count.tolist(), kind.tolist())):
                if key not in done:
                    done[key] = self.track(*key, place[use] - w)
                linear[use, i], move[use, i], shown[use, i] = done[key]
        return linear, move, shown

    def children(self, base, index, lo, hi):
        """Two (reference, lo, hi) of one node whose boxes are relative to [lo, hi]."""
        step = (hi - lo) / 255
        for at in (base + 6 * index, base + 6 * index + 3):
            yield self.reference(at + 2), lo + self.flat[at] * step, lo + self.flat[at + 1] * step

    def leaves(self, base, root, lo, hi):
        """Every (leaf reference, enclosing boxes) below a root."""
        stack, out = [(root, ())], []
        while stack:
            (kind, index), boxes = stack.pop()
            if kind == 255:
                continue
            if kind:
                out.append(((kind, index), boxes))
                continue
            stack += [(ref, (*boxes, (a, b))) for ref, a, b in self.children(base, index, lo, hi)]
        return out

    def depth(self, base, root, lo, hi):
        return max((len(b) for _, b in self.leaves(base, root, lo, hi)), default=0)

    def primitive(self, i):
        """(type, centre, half edges or triangle edges as columns, face address, opaque)"""
        at = self.prims + self.stride * i
        ref = int(self.int(at + 4))
        kind, centre, half = ref >> 18 & 3, self.vec(at), self.vec(at + 2)
        if kind == encode.BOX:
            edge = np.diag(half)
        elif kind == encode.TURNED:
            edge = turn(self.quaternion(at + 5)[0]) * half
        elif kind == encode.TRIANGLE:
            edge = 2 * np.stack([half, self.vec(at + 5), np.zeros(3)], 1)
        else:
            n = self.int(at + 5)
            rows = np.stack([self.vec(n + 2 * k) for k in range(3)]) * 512 / 32000
            edge = np.linalg.inv(rows / half[:, None])
        return kind, centre, edge, self.table + (ref & 262143), bool(ref >> 20 & 1)

    def coordinate(self, n):
        a, b, c = self.flat[n]
        return np.array([a | (c & 15) << 8, b | (c >> 4) << 8]) / 2**self.head["uv_shift"]

    def faces(self, at, triangle=False):
        """Flags and rectangles of one face table entry, in artwork pixels."""
        head = int(self.int(at))
        out = dict(glow=bool(head >> 18 & 1), book=head >> 19 & 3, soft=bool(head >> 21 & 1), opaque=bool(head >> 22 & 1))
        if triangle:
            out["uv"] = np.array([self.coordinate(at + 1 + k) for k in range(3)])
            return out
        out["sides"], n = [], at + 1
        for side in range(6):
            if head >> side & 1:
                out["sides"].append((*self.coordinate(n), *self.coordinate(n + 1), head >> 6 + 2 * side & 3))
                n += 2
            else:
                out["sides"].append(None)
        return out

    def owners(self):
        """Instance of every primitive."""
        out = np.full(self.primitives, -1)
        for i in range(self.count):
            lo, hi, root = self.instance(i)
            for (count, first), _ in self.leaves(self.nodes, root, lo, hi):
                assert (out[first : first + count] == -1).all(), "primitive in two leaves"
                out[first : first + count] = i
        return out

    def scene(self, k=0, phase=0.0, clock=0.0):
        """The decoded geometry in data space at one time, for the same tracer."""
        art = self.pixels[self.head["art"] : -1]
        images = []
        for frames, columns, fps, width, height in [(1, 1, 0, 0, 0)] + self.head["books"]:
            page = int(clock * fps) % max(1, frames)
            x, y = page % max(1, columns) * width, page // max(1, columns) * height
            images += [(art, x, y, len(art) - y, soft) for soft in (False, True)]
        out = Scene(images)
        linear, move, shown = (a[0] for a in self.pose(k, [phase]))
        for p, i in enumerate(self.owners()):
            if i < 0 or not shown[i]:
                continue
            kind, centre, edge, at, _ = self.primitive(p)
            face = self.faces(at, kind == encode.TRIANGLE)
            image = 2 * face["book"] + face["soft"]
            centre, edge = linear[i] @ centre + move[i], linear[i] @ edge
            if kind == encode.TRIANGLE:
                out.triangle(np.array([centre, centre + edge[:, 0], centre + edge[:, 1]]), face["uv"], image, face["glow"], p)
            else:
                out.box(centre, edge, [f and (image, f[:4], f[4]) for f in face["sides"]], face["glow"], p)
        return out


# Test models

def skin(seed, size=32, cell=4, holes=0.0, glass=0.0, frames=1, fps=0.0):
    """Flat random cells. holes and glass are the shares of invisible and half transparent ones."""
    rng = np.random.default_rng(seed)
    cells = rng.integers(40, 256, (size // cell * frames, size // cell, 4))
    pick = rng.random(cells.shape[:2])
    cells[..., 3] = np.where(pick < holes, 0, np.where(pick < holes + glass, 128, 255))
    return ir.Texture(Image.fromarray(cells.repeat(cell, 0).repeat(cell, 1).astype(np.uint8), "RGBA"), frames, fps)


def cube(rng, bone, centre, size, turn=(0, 0, 0), pivot=None, texture=0, span=32, missing=0.0, glow=False, cell=4):
    """A box with random cell-aligned face rectangles, flips and quarter turns."""
    faces = []
    for _ in range(6):
        a, b = (np.sort(rng.choice(span // cell + 1, 2, replace=False)) * cell for _ in range(2))
        u, v = (p[::-1] if rng.random() < .4 else p for p in (a, b))
        faces.append(None if rng.random() < missing else
                     ir.Face(texture, (float(u[0]), float(v[0]), float(u[1]), float(v[1])), int(rng.integers(4))))
    c, h = np.asarray(centre, float), np.asarray(size, float) / 2
    return ir.Cube(f"cube{bone}", bone, tuple(c - h), tuple(c + h), tuple(c if pivot is None else pivot), tuple(turn), faces, glow)


def keys(rows, mode="linear"):
    """Rows of (time, value) or (time, value before, value after)."""
    return [ir.Key(float(r[0]), tuple(map(float, r[1])), tuple(map(float, r[-1])), mode) for r in rows]


def swing(rng, seconds, amplitude, count=8):
    """A loop of random angles."""
    values = rng.uniform(-amplitude, amplitude, (count, 3))
    return [(seconds * i / count, values[i % count]) for i in range(count + 1)]


def scatter(rng, bone, middle, spread, count, **options):
    turns = [0, 0, 0, 22.5, 45, -30, 17]
    return [cube(rng, bone, np.asarray(middle) + np.round(rng.uniform(-spread, spread, 3) * 4) / 4, np.round(rng.uniform(1, 6, 3) * 4) / 4,
                 [rng.choice(turns) if k == bone % 3 else 0 for k in range(3)], **options) for _ in range(count)]


def zoo(name):
    """(ir.Model, options) covering one kind of content each. All are deterministic."""
    rng = np.random.default_rng(sum(map(ord, name)))
    bones, cubes, triangles, textures, tracks, clips = [ir.Bone("root")], [], [], [skin(3, holes=.12)], [], {}
    length, options = 2.0, {}

    def bone(parent, pivot, turn=(0, 0, 0)):
        bones.append(ir.Bone(f"b{len(bones)}", parent, tuple(map(float, pivot)), turn))
        return len(bones) - 1

    def track(at, channel, rows, mode="linear"):
        tracks.append(ir.Track(at, channel, keys(rows, mode), label=f"{name}.{at}.{channel}"))

    if name == "boxes":
        length = 0.0
        cubes = scatter(rng, 0, (0, 10, 0), 9, 40, missing=.1)
        cubes += [cube(rng, 0, (0, 10, 0), (22, 0, 6)), cube(rng, 0, (4, 4, 4), (0, 9, 5), (0, 45, 0))]     # sheets
        cubes += [cube(rng, 0, (0, 10, 0), (2, 2, 2)), cube(rng, 0, (0, 21, 0), (3, 2, 3), glow=True)]
    elif name in ("limbs", "crowd"):
        # Few moving parts with many boxes, and many parts with few boxes
        limbs, each = (3, 40) if name == "limbs" else (80, 2)
        for i in range(limbs):
            way = np.array([math.cos(i * 2.4), i / limbs - .5, math.sin(i * 2.4)]) * (6 if limbs == 3 else 12)
            b = bone(0, way)
            cubes += scatter(rng, b, way * 1.5, 3 if limbs > 3 else 7, each)
            track(b, "rotation", swing(rng, length, 25))
    elif name == "deep":
        b = 0
        for i in range(32):
            b = bone(b, (0, 1.5 * i, 0), (0, 5, 0))
            cubes.append(cube(rng, b, (0, 1.5 * i + .75, 0), (4 - i / 12, 1.5, 3), (0, 11 * i, 0)))
            track(b, "rotation", swing(rng, length, 5))
    elif name == "shear":
        a = bone(0, (0, 8, 0))
        b = bone(a, (5, 8, 0), (0, 0, 20))
        c = bone(b, (9, 8, 3))
        track(a, "scale", [(0, (1, 1, 1)), (.5, (1.6, .6, 1.1)), (1.25, (.55, 1.5, .8)), (2, (1, 1, 1))])
        track(b, "rotation", swing(rng, length, 50))
        track(c, "rotation", swing(rng, length, 35, 5))
        cubes = sum((scatter(rng, at, bones[at].pivot, 4, 8) for at in (a, b, c)), [])
    elif name == "slanted":
        # A constant stretch under a turned child bakes into parallelepipeds.
        a = bone(0, (0, 8, 0))
        b = bone(a, (3, 8, 0), (0, 25, 40))
        track(a, "scale", [(0, (1.7, .6, 1.2))])
        cubes = scatter(rng, a, (0, 8, 0), 5, 8) + scatter(rng, b, (3, 8, 0), 6, 14) + [cube(rng, b, (0, 9, 3), (8, 0, 5), (30, 0, 0))]
        spare = bone(0, (0, 20, 0))
        cubes.append(cube(rng, spare, (0, 20, 0), (5, 3, 4)))
        track(spare, "rotation", swing(rng, length, 60))
    elif name == "mirror":
        a, b = bone(0, (6, 8, 0)), bone(0, (-6, 8, 0))
        track(a, "scale", [(0, (-1, 1, 1))])
        track(b, "scale", [(0, (1, -1, 1))])
        track(b, "rotation", swing(rng, length, 70))
        cubes = scatter(rng, a, (8, 8, 0), 4, 8) + scatter(rng, b, (-6, 8, 0), 4, 8)
        for i in range(8):      # negative sizes mirror a box in place
            q = cube(rng, 0, rng.uniform(-6, 6, 3) + (0, 14, 0), rng.uniform(2, 6, 3), (0, 25 * (i % 3), 0))
            lo, hi = np.array(q.lo), np.array(q.hi)
            flip = np.array([i & 1, i >> 1 & 1, i >> 2 & 1], bool)
            q.lo, q.hi = tuple(np.where(flip, hi, lo)), tuple(np.where(flip, lo, hi))
            cubes.append(q)
    elif name == "vanish":
        rows = ([(0, (1, 1, 1)), (.6, (0, 0, 0)), (1, (0, 0, 0)), (1.5, (1.3, 1.3, 1.3)), (2, (1, 1, 1))],
                [(0, (1, 1, 1)), (1, (-1, 1, 1)), (2, (1, 1, 1))], [(0, (1, 1, 1)), (.7, (1, 0, 1)), (1.4, (1, 1, 1)), (2, (1, 1, 1))])
        for i, row in enumerate(rows):
            b = bone(0, (9 * i - 9, 8, 0), (0, 15 * i, 10 * i))
            track(b, "scale", row)
            track(b, "rotation", swing(rng, length, 20))
            cubes += scatter(rng, b, bones[b].pivot, 3, 5)
        b = bone(0, (0, 18, 0))
        track(b, "visible", [(0, (1, 1, 1)), (.45, (0, 0, 0)), (1.31, (1, 1, 1)), (1.7, (0, 0, 0))], "step")
        track(b, "position", [(0, (0, 0, 0)), (1, (6, 0, 0)), (2, (0, 0, 0))])
        cubes += scatter(rng, b, (0, 18, 0), 3, 5) + scatter(rng, 0, (0, 0, 0), 3, 3)
    elif name == "steps":
        for i, times in enumerate(((0, .5, 1, 1.5), (0, .317, .9, 1.63), (0, .25, 1.25))):
            b = bone(0, (9 * i - 9, 8, 0))
            track(b, "rotation", [(t, rng.uniform(-60, 60, 3)) for t in times], "step")
            track(b, "position", [(t, (0, 4 * rng.random(), 0)) for t in times[::2]], "step")
            cubes += scatter(rng, b, bones[b].pivot, 3, 6)
        b = bone(0, (0, 18, 0))     # ramps which end in a jump
        track(b, "position", [(0, (0, 0, 0)), (.7, (6, 0, 0), (-6, 0, 0)), (1.37, (0, 0, 0), (0, 4, 0)), (2, (0, 0, 0))])
        cubes += scatter(rng, b, (0, 18, 0), 3, 5)
    elif name == "mesh":
        b = bone(0, (0, 10, 0))
        track(b, "rotation", swing(rng, length, 60))
        for i in range(60):
            p = rng.uniform(-9, 9, 3) + (0, 10, 0)
            points = p + rng.uniform(-6, 6, (3, 3))
            triangles.append(ir.Triangle("mesh", b if i % 2 else 0, tuple(map(tuple, points)), tuple(map(tuple, rng.integers(0, 9, (3, 2)) * 4.)), 0, i % 7 == 0))
        cubes = scatter(rng, b, (0, 10, 0), 6, 6)
    elif name == "glass":
        textures = [skin(5, glass=.6), skin(6)]
        b = bone(0, (0, 8, 0))
        track(b, "rotation", swing(rng, length, 40))
        cubes = [cube(rng, b, (0, 8, 0), (12, 10, 12)), cube(rng, b, (0, 8, 0), (5, 5, 5), (0, 30, 0), texture=1),
                 cube(rng, 0, (0, 1, 0), (18, 1, 18), texture=1)]
    elif name == "book":
        textures = [skin(7, holes=.1, frames=5, fps=4), skin(8), skin(9, frames=7, fps=10)]
        cubes = [cube(rng, 0, (9 * i - 9, 8, 0), (7, 7, 7), (0, 20 * i, 0), texture=i) for i in range(3)]
        points = (-10, 14, 0), (10, 14, 2), (0, 22, 0)
        triangles = [ir.Triangle("flag", 0, points, ((0., 0.), (32., 0.), (16., 32.)), 2, False)]
        length = 0.0
    elif name == "clips":
        a, b = bone(0, (-6, 8, 0)), bone(0, (6, 8, 0))
        cubes = scatter(rng, a, bones[a].pivot, 4, 6) + scatter(rng, b, bones[b].pivot, 4, 6) + scatter(rng, 0, (0, 0, 0), 5, 4)
        for i, (label, seconds, mode) in enumerate((("idle", 2.0, "loop"), ("attack", .8, "once"), ("sit", 1.3, "hold"), ("spin", 7.1, "loop"))):
            rows = swing(rng, seconds, 40, 5)
            if mode == "hold":
                rows[-1] = (seconds, rows[-1][1] + 50)          # ends with a jump
                rows[-2] = (rows[-2][0], rows[-2][1])
            part = [ir.Track(a if i % 2 else b, "rotation", keys(rows, "step" if mode == "hold" else "linear"), label=label)]
            part.append(ir.Track(b, "position", keys([(0, (0, 0, 0)), (seconds / 2, (0, 5, 0)), (seconds, (0, 0, 0))]), label=label))
            clips[label] = ir.Clip(label, seconds, mode, part)
        options = {"animation": "idle", "animations": ["attack", "sit", "spin", "static"]}
    elif name == "coplanar":
        # Every pair shares outer planes and overlaps in them.
        for i, turn in enumerate(((0, 0, 0), (0, 0, 0), (0, 33, 0), (20, 0, 41))):
            b = bone(0, (12 * i - 18, 8, 0))
            for k in range(3):
                cubes.append(cube(rng, b, (12 * i - 18 + k - 1, 8 + k / 2, 0), (6, 7, 6), turn, bones[b].pivot, k))
            if i:
                track(b, "rotation", swing(rng, length, 30))
        textures = [ir.Texture(Image.new("RGBA", (32, 32), c)) for c in ((250, 60, 60, 255), (60, 250, 60, 255), (60, 60, 250, 255))]
    elif name == "coated":
        # Glass whose front lies in the front of a solid box. Only that front is red, so a skipped surface shows blue.
        faces = [ir.Face(0, (0., 0., 4., 4.))] * 4 + [ir.Face(1, (0., 0., 4., 4.)), ir.Face(0, (0., 0., 4., 4.))]
        cubes = [ir.Cube("solid", 0, (-8, 0, -8), (8, 16, 8), (0, 0, 0), (0, 0, 0), faces),
                 ir.Cube("glass", 0, (-6, 2, -6), (6, 14, 8), (0, 0, 0), (0, 0, 0), [ir.Face(2, (0., 0., 4., 4.))] * 6)]
        textures = [ir.Texture(Image.new("RGBA", (4, 4), c)) for c in ((0, 0, 250, 255), (250, 0, 0, 255), (0, 250, 0, 128))]
    else:
        raise ValueError(name)
    if tracks:
        clips["idle"] = ir.Clip("idle", length, "loop", tracks)
    return ir.Model(bones=bones, cubes=cubes, triangles=triangles, textures=textures, clips=clips, version="test"), options


ZOO = ("boxes", "limbs", "crowd", "deep", "shear", "slanted", "mirror", "vanish", "steps", "mesh", "glass", "book", "clips", "coplanar")
