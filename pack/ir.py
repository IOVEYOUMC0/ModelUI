"""Format-neutral scene and vectorised pose evaluation.

Points use Blockbench pixels, +Y up, north = -Z. Angles are degrees applied as Rz·Ry·Rx.
A bone maps source points with T(pivot+offset)·R·S·T(-pivot) inside its parent.
"""

import math
from collections.abc import Callable
from dataclasses import dataclass, field, replace
from functools import cached_property

import numpy as np

from inputs import need, num, vec
from PIL import Image

ZERO = (0.0, 0.0, 0.0)
UNIT = (1.0, 1.0, 1.0)
CHANNELS = ("rotation", "position", "scale", "visible")
MODES = ("loop", "once", "hold")
SNAP = 1e-9   # A time this close below a key already belongs to it
EDGE = 1e-7   # Distance used for limits from the left
FLAT = 1e-8   # Determinants below this hide the geometry
STEP = {"rotation": 1e-2, "position": 1e-3, "scale": 1e-3, "visible": 0.5}  # Smaller jumps are not breaks
LIMIT = 600   # Longest previewed clip in seconds
MAX_MOTIONS = 16


@dataclass
class Texture:
    image: Image.Image  # Full strip. UVs address the first frame
    frames: int = 1
    fps: float = 0
    name: str = ""


@dataclass
class Face:
    texture: int
    uv: tuple
    rotation: int = 0


@dataclass
class Cube:
    name: str
    bone: int
    lo: tuple
    hi: tuple
    pivot: tuple
    rotation: tuple
    faces: list  # east, west, up, down, south, north
    emissive: bool = False


@dataclass
class Triangle:
    name: str
    bone: int
    points: tuple
    uv: tuple
    texture: int
    emissive: bool = False


@dataclass
class Bone:
    name: str
    parent: int = -1
    pivot: tuple = ZERO
    rotation: tuple = ZERO


@dataclass
class Locator:
    name: str
    bone: int
    position: tuple = ZERO
    rotation: tuple = ZERO


@dataclass
class Key:
    """mode describes the segment leaving this key. Values are floats or expressions with at(times, life)."""

    time: float
    pre: tuple
    post: tuple
    mode: str = "linear"  # linear, step, catmullrom, bezier, ease
    ease: tuple = ()      # (curve, "in" | "out" | "inout", argument or None)
    left: tuple = (ZERO, ZERO)   # Arriving bezier handle, time and value offsets per axis
    right: tuple = (ZERO, ZERO)  # Leaving bezier handle


@dataclass
class Clip:
    name: str
    length: float
    mode: str = "loop"
    tracks: list = field(default_factory=list)
    warnings: list = field(default_factory=list)
    error: str = ""         # Reported only when the clip is selected
    attached: bool = False  # Never selected by default


@dataclass
class Layer:
    clip: Clip
    weight: float = 1.0
    mode: str = "add"     # add, override
    speed: float = 1.0
    offset: float = 0.0
    loop: bool = True     # False holds the last pose


@dataclass
class Model:
    bones: list = field(default_factory=list)
    cubes: list = field(default_factory=list)
    triangles: list = field(default_factory=list)
    textures: list = field(default_factory=list)
    locators: list = field(default_factory=list)
    clips: dict = field(default_factory=dict)
    version: str = ""
    warnings: list = field(default_factory=list)
    ambient: list = field(default_factory=list)  # Layers of attachments, present in every motion


@dataclass
class Motion:
    name: str
    period: float
    mode: str
    sample: Callable
    breaks: tuple = ()
    knots: tuple = ()


def warn(sink, text):
    if text not in sink:
        sink.append(text)


# Rotations

def rotation_matrix(angles):
    """[..., 3] degrees to [..., 3, 3], Rz·Ry·Rx."""
    x, y, z = np.moveaxis(np.radians(np.asarray(angles, float)), -1, 0)
    a, b, c, X, Y, Z = np.sin(x), np.sin(y), np.sin(z), np.cos(x), np.cos(y), np.cos(z)
    return np.stack([
        np.stack([Z * Y, Z * b * a - c * X, Z * b * X + c * a], -1),
        np.stack([c * Y, c * b * a + Z * X, c * b * X - Z * a], -1),
        np.stack([-b, Y * a, Y * X], -1)], -2)


def euler(m):
    """Inverse of rotation_matrix(), with the same gimbal rule as three.js."""
    m = np.asarray(m, float)
    s = np.clip(m[..., 2, 0], -1, 1)
    free = np.abs(s) < 0.9999999
    x = np.where(free, np.arctan2(m[..., 2, 1], m[..., 2, 2]), 0)
    z = np.where(free, np.arctan2(m[..., 1, 0], m[..., 0, 0]), np.arctan2(-m[..., 0, 1], m[..., 1, 1]))
    return np.degrees(np.stack([x, -np.arcsin(s), z], -1))


def quaternion(angles):
    """[..., 3] degrees to xyzw."""
    x, y, z = np.moveaxis(np.radians(np.asarray(angles, float)) / 2, -1, 0)
    a, b, c, X, Y, Z = np.sin(x), np.sin(y), np.sin(z), np.cos(x), np.cos(y), np.cos(z)
    return np.stack([a * Y * Z - X * b * c, X * b * Z + a * Y * c, X * Y * c - a * b * Z, X * Y * Z + a * b * c], -1)


def quaternion_matrix(q):
    x, y, z, w = np.moveaxis(np.asarray(q, float), -1, 0)
    return np.stack([
        np.stack([1 - 2 * (y * y + z * z), 2 * (x * y - z * w), 2 * (x * z + y * w)], -1),
        np.stack([2 * (x * y + z * w), 1 - 2 * (x * x + z * z), 2 * (y * z - x * w)], -1),
        np.stack([2 * (x * z - y * w), 2 * (y * z + x * w), 1 - 2 * (x * x + y * y)], -1)], -2)


def slerp(p, q, f):
    d = np.sum(p * q, -1, keepdims=True)
    q, d, f = np.where(d < 0, -q, q), np.minimum(np.abs(d), 1), np.asarray(f, float)[..., None]
    angle = np.arccos(d)
    sine = np.sin(angle)
    near = sine < 1e-6
    safe = np.where(near, 1, sine)
    r = np.where(near, p + (q - p) * f, p * np.sin((1 - f) * angle) / safe + q * np.sin(f * angle) / safe)
    return r / np.linalg.norm(r, axis=-1, keepdims=True)


def frame(m):
    """Rotation part of an affine basis, matching three.js decompose for unsheared input."""
    def unit(v):
        return v / np.maximum(np.linalg.norm(v, axis=-1, keepdims=True), 1e-12)
    x, y = unit(m[..., 0]), m[..., 1]
    x = np.where(np.linalg.det(m)[..., None] < 0, -x, x)
    y = unit(y - x * np.sum(x * y, -1, keepdims=True))
    return np.stack([x, y, np.cross(x, y)], -1)


# Interpolation

def _bounce(t, n):
    return np.minimum.reduce([
        7.5625 * t * t, 30.25 * n * (t - 6 / 11) ** 2 + 1 - n,
        121 * n**2 * (t - 9 / 11) ** 2 + 1 - n**2, 484 * n**3 * (t - 10.5 / 11) ** 2 + 1 - n**3])


# GeckoLib EasingType. The optional argument is overshoot, bounciness or a step count.
CURVES = {
    "linear": lambda t, n: t,
    "sine": lambda t, n: 1 - np.cos(np.pi * t / 2),
    "circ": lambda t, n: 1 - np.sqrt(np.maximum(1 - t * t, 0)),
    "expo": lambda t, n: np.where(t <= 0, 0, 2.0 ** (10 * (t - 1))),
    "quad": lambda t, n: t**2, "cubic": lambda t, n: t**3, "quart": lambda t, n: t**4, "quint": lambda t, n: t**5,
    "back": lambda t, n: t * t * ((1.70158 * n + 1) * t - 1.70158 * n),
    "elastic": lambda t, n: 1 - np.cos(t * np.pi / 2) ** 3 * np.cos(t * n * np.pi),
    "bounce": _bounce,
    "step": lambda t, n: np.minimum(np.floor(t * n + SNAP), n - 1) / n,
}
DEFAULTS = {"bounce": 0.5, "step": 2}


def eased(t, curve, kind="in", argument=None):
    fn = CURVES[curve]
    n = DEFAULTS.get(curve, 1) if argument is None else argument
    if curve == "step":
        n = max(2, int(n))
    if kind == "in":
        return fn(t, n)
    if kind == "out":
        return 1 - fn(1 - t, n)
    return np.where(t < .5, fn(2 * t, n) / 2, 1 - fn(2 - 2 * t, n) / 2)


def catmullrom(a, b, c, d, f):
    return b + 0.5 * f * ((c - a) + f * ((2 * a - 5 * b + 4 * c - d) + f * (-a + 3 * b - 3 * c + d)))


def bezier(f, start, end, right, left, out, into):
    """Blockbench curve. Handles are normalised times in 0–1 and value offsets, solved per axis."""
    lo, hi = np.zeros_like(start), np.ones_like(start)
    f = np.broadcast_to(f, start.shape)
    for _ in range(46):
        s = (lo + hi) / 2
        r = 1 - s
        below = 3 * r * r * s * right + 3 * r * s * s * left + s**3 < f
        lo, hi = np.where(below, s, lo), np.where(below, hi, s)
    s = (lo + hi) / 2
    r = 1 - s
    return r**3 * start + 3 * r * r * s * (start + out) + 3 * r * s * s * (end + into) + s**3 * end


@dataclass(eq=False)
class Track:
    """One bone channel. Values of rotation and position are offsets from the rest pose, scale is a factor."""

    bone: int
    channel: str
    keys: list
    space: str = "local"      # global: see pose()
    quaternion: bool = False  # Spherical interpolation between the key orientations
    wrap: bool = False        # Catmull-Rom tangents continue across the loop
    gain: float = 1.0
    label: str = ""
    root: int = -1            # The bone whose axes a global rotation refers to, -1 for the model

    def __post_init__(self):
        need(self.channel in CHANNELS and self.keys, f"轨道 {self.label} 无效")
        self.keys = sorted(self.keys, key=lambda k: k.time)

    @cached_property
    def _data(self):
        times = np.array([k.time for k in self.keys])
        values, dynamic = [], []
        for side in ("pre", "post"):
            table = np.zeros((len(times), 3))
            live = []
            for i, key in enumerate(self.keys):
                for axis, value in enumerate(getattr(key, side)):
                    if hasattr(value, "at"):
                        live.append((i, axis, value))
                    else:
                        table[i, axis] = value
            values.append(table)
            dynamic.append(live)
        modes = {}
        for i, key in enumerate(self.keys[:-1]):
            if key.mode != "step":
                modes.setdefault((key.mode, *key.ease), []).append(i)
        handles = np.array([[k.left, k.right] for k in self.keys], float)
        split = np.array([k.pre != k.post for k in self.keys])
        return times, values, dynamic, [(mode, np.array(ids)) for mode, ids in modes.items()], handles, split

    @property
    def dynamic(self):
        return any(self._data[2])

    def _value(self, side, index, t, life):
        _, tables, dynamic, *_ = self._data
        out = tables[side][index]
        for i, axis, expr in dynamic[side]:
            use = index == i
            if use.any():
                out[use, axis] = expr.at(t[use], life[use])
        return out

    def sample(self, t, life=None, rest=ZERO):
        """[T] times to [T, 3]. Failed samples are NaN."""
        t = np.atleast_1d(np.asarray(t, float))
        life = t if life is None else np.atleast_1d(np.asarray(life, float))
        times, _, _, modes, handles, split = self._data
        last = len(times) - 1
        at = np.searchsorted(times, t + SNAP, "right") - 1
        out = np.empty((len(t), 3))
        early = at < 0
        if early.any():
            out[early] = self._value(0, np.zeros(early.sum(), int), t[early], life[early])
        if not early.all():
            out[~early] = self._value(1, at[~early], t[~early], life[~early])
        if self.quaternion:
            base = quaternion(rest)
            # Same product as Blockbench, the rest orientation times the animated one.
            turned = quaternion_multiply(base, quaternion(np.where(np.isfinite(out), out, 0)))
            blend = turned.copy()
        for (mode, *ease), ids in modes:
            use = np.flatnonzero(np.isin(at, ids))
            if not len(use):
                continue
            i, x, l = at[use], t[use], life[use]
            span = times[i + 1] - times[i]
            f = np.clip((x - times[i]) / span, 0, 1)[:, None]
            a, b = out[use], self._value(0, i + 1, x, l)
            if self.quaternion:
                blend[use] = slerp(turned[use], quaternion_multiply(base, quaternion(np.nan_to_num(b))), f[:, 0])
                out[use] = np.where(np.isfinite(b), out[use], np.nan)
            elif mode == "catmullrom":
                loop = self.wrap and last >= 2
                before = np.where(i > 0, i - 1, last - 1 if loop else 0)
                after = np.where(i + 2 <= last, i + 2, 1 if loop else last)
                # A key with two values ends the curve, the tangents do not look beyond it.
                before, after = np.where(split[i], i, before), np.where(split[i + 1], i + 1, after)
                out[use] = catmullrom(self._value(1, before, x, l), a, b, self._value(0, after, x, l), f)
            elif mode == "bezier":
                right, left = handles[i, 1], handles[i + 1, 0]
                out[use] = bezier(f, a, b, np.clip(right[:, 0] / span[:, None], 0, 1),
                                  1 + np.clip(left[:, 0] / span[:, None], -1, 0), right[:, 1], left[:, 1])
            else:
                out[use] = a + (b - a) * (eased(f, *ease) if mode == "ease" else f)
        if self.quaternion:
            bad = ~np.isfinite(out).all(-1)
            out = euler(quaternion_matrix(blend)) - np.asarray(rest)
            out[bad] = np.nan
        return out * self.gain

    def jumps(self, length):
        """Local times where the value is discontinuous, plus whether it jumps on wrapping and at the end."""
        fallback = 1.0 if self.channel in ("scale", "visible") else 0.0
        step = STEP[self.channel]

        def value(t):
            v = self.sample(t)
            return np.where(np.isfinite(v).all(-1)[:, None], v, fallback)

        times = self._data[0]
        points = set(times[times > 0].tolist())
        for a, b in zip(self.keys, self.keys[1:]):
            if a.ease and a.ease[0] == "step":
                n = max(2, int(a.ease[2] or 2))
                kinds = {"in": range(1, n), "out": range(1, n), "inout": range(1, 2 * n)}[a.ease[1]]
                total = 2 * n if a.ease[1] == "inout" else n
                points.update(a.time + (b.time - a.time) * k / total for k in kinds)
        found = []
        points = np.array(sorted(points))
        if len(points):
            gap = np.abs(value(points) - value(points - EDGE)).max(-1)
            found = points[gap > step].tolist()
        if self.dynamic and length > 0:
            found += self._hidden_jumps(value, length, step)
        wrap = end = False
        if length > 0:
            left, right, first = value(np.array([length - EDGE, length, 0.0]))
            wrap = bool(np.abs(left - first).max() > step)
            end = bool(np.abs(left - right).max() > step)
        return sorted(t for t in found if t <= length + SNAP or not length), wrap, end

    @staticmethod
    def _hidden_jumps(value, length, step):
        # Conditions and rounding inside expressions. A step keeps its height while its bracket shrinks.
        grid = np.linspace(0, length, int(min(8192, max(64, math.ceil(length * 240)))) + 1)
        gap = np.abs(np.diff(value(grid), axis=0)).max(-1)
        near = np.minimum(np.r_[np.inf, gap[:-1]], np.r_[gap[1:], np.inf])
        at = np.flatnonzero((gap > step) & (gap > 3 * np.where(np.isfinite(near), near, 0)))[:2048]
        if not len(at):
            return []
        lo, hi = grid[at], grid[at + 1]
        low, high = value(lo), value(hi)
        for _ in range(24):
            mid = (lo + hi) / 2
            v = value(mid)
            first = (np.abs(v - low).max(-1) > np.abs(high - v).max(-1))
            hi, high = np.where(first, mid, hi), np.where(first[:, None], v, high)
            lo, low = np.where(first, lo, mid), np.where(first[:, None], low, v)
        return hi[np.abs(high - low).max(-1) > step].tolist()


def quaternion_multiply(p, q):
    ax, ay, az, aw = np.moveaxis(np.asarray(p, float), -1, 0)
    bx, by, bz, bw = np.moveaxis(np.asarray(q, float), -1, 0)
    return np.stack([aw * bx + ax * bw + ay * bz - az * by, aw * by - ax * bz + ay * bw + az * bx,
                     aw * bz + ax * by - ay * bx + az * bw, aw * bw - ax * bx - ay * by - az * bz], -1)


# Pose evaluation

def _clock(layer, t, period):
    """Clip time per sample. The end of the period keeps the last pose, other wraps restart the clip."""
    length = layer.clip.length
    x = t * layer.speed + layer.offset
    if length <= 0:
        return x, np.zeros(len(t), bool)
    if not layer.loop:
        return np.clip(x, 0, length), np.zeros(len(t), bool)
    local = np.maximum(x - np.floor(x / length + SNAP) * length, 0)
    end = (t >= period - SNAP) & (x > SNAP) & (local < length * 1e-8)
    return np.where(end, length, local), end


def pose(model, layers, times, period=0.0, *, warnings=None, ends=frozenset()):
    """Evaluate layered clips. Returns ([T, B, 3, 4], [T, B]).

    Layers add rotation and position in channel space and multiply 1 + (scale - 1) * weight. Override
    layers replace the channels they animate by weight. A bone with any global rotation track keeps
    the world orientation given by its summed Euler angles, rest rotation included. The parent
    rotation is removed (three.js getWorldQuaternion), its scale stays. This is Blockbench rotation_global.
    In an attachment the world is the mount.
    """
    t = np.atleast_1d(np.asarray(times, float))
    count = len(t)
    state = {}

    def slot(bone):
        if bone not in state:
            state[bone] = {"rotation": np.tile(np.asarray(model.bones[bone].rotation, float), (count, 1)),
                           "position": np.zeros((count, 3)), "scale": np.ones((count, 3)),
                           "visible": np.ones(count, bool), "global": None}
        return state[bone]

    for layer in layers:
        x, end = _clock(layer, t, period)
        for track in layer.clip.tracks:
            rest = model.bones[track.bone].rotation
            # At the loop end a jumping track still shows the value from before the jump.
            local = np.where(end, x - EDGE, x) if id(track) in ends else x
            value = track.sample(local, t * layer.speed + layer.offset, rest)
            identity = 1.0 if track.channel in ("scale", "visible") else 0.0
            bad = ~np.isfinite(value).all(-1)
            if bad.any():
                value[bad] = identity
                if warnings is not None:
                    warn(warnings, f"{track.label} 采样失败，该帧使用基础姿态")
            s, w = slot(track.bone), layer.weight
            if track.channel == "visible":
                shown = value[:, 0] > 0.5
                s["visible"] = shown if layer.mode == "override" and w >= .5 else s["visible"] & (shown | (w <= 0))
                continue
            if track.space == "global":
                s["global"] = track.root
            if layer.mode == "override":
                target = value + rest if track.channel == "rotation" else value
                s[track.channel] = s[track.channel] + (target - s[track.channel]) * w
            elif track.channel == "scale":
                s["scale"] = s["scale"] * (1 + (value - 1) * w)
            else:
                s[track.channel] = s[track.channel] + value * w

    world = []
    matrices = np.empty((count, len(model.bones), 3, 4))
    visible = np.empty((count, len(model.bones)), bool)
    for i, bone in enumerate(model.bones):
        s = state.get(i)
        pivot = np.asarray(bone.pivot, float)
        linear = rotation_matrix(s["rotation"] if s else np.asarray(bone.rotation, float)[None])
        shown = s["visible"] if s else np.ones(1, bool)
        if s and s["global"] is not None and bone.parent >= 0:
            if s["global"] >= 0:
                linear = frame(world[s["global"]][0]) @ linear
            linear = np.swapaxes(frame(world[bone.parent][0]), -1, -2) @ linear
        if s:
            linear = linear * s["scale"][:, None, :]
            flat = (np.abs(s["scale"]) < 1e-6).sum(-1) == 1
            if warnings is not None and flat.any() and (count == 1 or (flat[1:] & flat[:-1]).any()):
                warn(warnings, f"骨骼 {bone.name} 有一个方向缩放为 0，期间不显示。需要薄片时请改用 0.001")
        origin = pivot + (s["position"] if s else 0) - linear @ pivot
        if bone.parent >= 0:
            need(bone.parent < i, f"骨骼 {bone.name} 的父骨骼必须在它之前")
            parent, base, above = world[bone.parent]
            linear, origin, shown = parent @ linear, (parent @ origin[..., None])[..., 0] + base, above & shown
        world.append((linear, origin, shown))
        matrices[:, i, :, :3], matrices[:, i, :, 3], visible[:, i] = linear, origin, shown
    a, b, c = (matrices[..., k] for k in range(3))
    det = np.sum(a * np.cross(b, c), -1)
    return matrices, visible & (np.abs(det) > FLAT)


def rest(model):
    """[B, 3, 4] without animation."""
    return pose(model, [], [0.0])[0][0]


def cube_matrix(cube):
    """[3, 4] from the cube's own box space to the bone's source space."""
    m = rotation_matrix(cube.rotation)
    pivot = np.asarray(cube.pivot, float)
    return np.column_stack([m, pivot - m @ pivot])


# Motions

def select_clip(requested, clips):
    if isinstance(requested, list):
        need(0 < len(requested) <= 64 and all(isinstance(v, str) and v for v in requested),
             "animation 列表需要 1–64 个动作名")
        for candidate in requested:
            if candidate == "static" or candidate in clips:
                return candidate
            matches = [k for k in clips if k.lower().split(".")[-1] == candidate.lower()]
            if len(matches) == 1:
                return matches[0]
        raise ValueError(f"未找到动作 {requested}")
    if requested is not None:
        need(isinstance(requested, str) and (requested == "static" or requested in clips),
             f"未找到动作 {requested}，可选 " + "、".join(list(clips)[:10]))
        return requested
    own = [k for k, clip in clips.items() if not clip.attached]
    return next((k for k in own if k.lower() == "idle"),
                next((k for k in own if k.lower().endswith(".idle")), next(iter(own), "static")))


def _blend_layers(model, options):
    rows = options.get("blend", [])
    need(isinstance(rows, list) and len(rows) <= 32, "blend 需要最多 32 项的数组")
    for row in rows:
        known = {"animation", "weight", "mode", "speed", "offset", "loop_mode"}
        need(isinstance(row, dict) and set(row) <= known, "blend 仅支持 " + "、".join(sorted(known)))
        name = row.get("animation")
        need(isinstance(name, str) and name in model.clips, f"blend 未找到动作 {name}")
        layer = Layer(model.clips[name], num(row.get("weight", 1)), row.get("mode", "add"),
                      num(row.get("speed", 1)), num(row.get("offset", 0)), row.get("loop_mode", "loop") == "loop")
        need(abs(layer.weight) <= 10, "blend 的 weight 应在 ±10 内")
        need(layer.mode in ("add", "override"), "blend 的 mode 应为 add 或 override")
        need(0.01 <= layer.speed <= 16 and layer.offset >= 0, "blend 的 speed 应为 0.01–16，offset 不可为负")
        need(row.get("loop_mode", "loop") in ("loop", "hold"), "blend 的 loop_mode 应为 loop 或 hold")
        yield layer


def _layers(model, options, sink, own=False):
    """Resolve one gallery entry to layers, its length in seconds and a display name."""
    if options.get("animation") == "static" and not options.get("blend"):
        return [], 0.0, "static", "loop"
    main = select_clip(options.get("animation"), model.clips)
    extra = options.get("layers", []) if options.get("animation") != "static" else []
    need(isinstance(extra, list) and len(extra) <= 32 and all(isinstance(k, str) and k in model.clips for k in extra),
         "layers 需要最多 32 个现有动作名")
    selected = ([main] if main != "static" else []) + extra
    need(len(set(selected)) == len(selected), "不能叠加重复动作")
    layers = [Layer(model.clips[name]) for name in selected] + list(_blend_layers(model, options))
    window = None
    if "duration" in options:
        window = num(options["duration"])
        need(0.1 <= window <= 60, "duration 应为 0.1–60 秒")
    limit = 3600 if window else LIMIT
    mode = options.get("loop_mode")
    need(mode is None or mode in MODES, "loop_mode 应为 loop、once 或 hold")
    used, period = [], 0.0
    for layer in layers:
        clip = layer.clip
        need(not clip.error, f"{clip.name} · {clip.error}")
        need(0 <= clip.length <= limit, f"{clip.name} 动作长度 {clip.length:g} 秒，需在 0 到 {limit} 秒内")
        hints = list(clip.warnings)
        if mode is None and clip.mode != "loop" and clip.length and not own:
            hints.append("预览将循环播放该动作")
        for hint in hints:
            warn(sink, f"{clip.name} · {hint}" if len(layers) > 1 or own else hint)
        if clip.tracks:
            used.append(layer)
            period = max(period, clip.length / layer.speed)
    if mode is None:
        mode = used[0].clip.mode if own and used else "loop"
    if used and mode != "loop":
        # Clips with an end play once and set the length. Looping layers go on beside them.
        ending = used if len(used) == 1 else [layer for layer in layers[: len(selected)] if layer in used and layer.clip.mode != "loop"]
        for layer in ending:
            layer.loop = False
        period = max((layer.clip.length / layer.speed for layer in ending), default=0) or period
    if period and window:
        period = window
    return used, period, " + ".join(layer.clip.name for layer in used) or "static", mode


def _fit(model, period, mode, window, sink):
    """Repeat the main clip and nudge attachment speeds so both loops close together."""
    lengths = [layer.clip.length / layer.speed for layer in model.ambient]
    if not any(lengths):
        return period, model.ambient
    if not period:
        period = max(lengths)
    turns = 1 if window or mode != "loop" else min(8, max(1, int(LIMIT / period)))

    def miss(n):
        return max(abs(n * period / x - max(1, round(n * period / x))) / max(1, n * period / x) for x in lengths if x)
    best = next((n for n in range(1, turns + 1) if miss(n) < .01), min(range(1, turns + 1), key=miss))
    if mode != "loop" or miss(best) > .1:
        if mode == "loop":
            warn(sink, "挂件动作周期与主动作不成整数比，循环处会有跳变")
        return period, model.ambient
    period *= best
    out = []
    for layer, x in zip(model.ambient, lengths):
        speed = layer.speed * max(1, round(period / x)) * x / period if x else layer.speed
        if abs(speed / layer.speed - 1) > 1e-3:
            warn(sink, f"挂件动作 {layer.clip.name} 调整为 {speed:.3g} 倍速以对齐循环")
        out.append(replace(layer, speed=speed))
    return period, out


def _unroll(layer, points, period):
    """Clip times of a layer as motion times, repeated for every loop inside the period."""
    length = layer.clip.length
    rounds = range(1)
    if layer.loop and length:
        rounds = range(math.floor(layer.offset / length) - 1, math.ceil((period * layer.speed + layer.offset) / length) + 1)
    return {(p + k * length - layer.offset) / layer.speed for k in rounds for p in points}


def _knots(layers, period):
    """Motion times of all keys. Samples placed on them follow linear curves without error."""
    found = set()
    for layer in layers if period else ():
        found |= _unroll(layer, {k.time for t in layer.clip.tracks for k in t.keys if k.time <= layer.clip.length}, period)
    return tuple(sorted({round(t, 6) for t in found if 1e-6 < t < period - 1e-6}))


def _breaks(layers, period, mode):
    """Motion times where some track jumps, and the tracks which jump at the end of their clip."""
    found, ends = set(), set()
    for layer in layers:
        length = layer.clip.length
        for track in layer.clip.tracks:
            points, wrap, end = track.jumps(length)
            if end and mode == "loop":
                ends.add(id(track))
            if not period:
                continue
            if layer.loop and length:
                points = [p for p in points if p < length - SNAP] + ([0.0] if wrap else [])
            found.update(_unroll(layer, points, period))
    last = period + 1e-6 if mode != "loop" else period - 1e-6
    result = []
    for t in sorted(t for t in found if 1e-6 < t < last):
        if not result or t - result[-1] > 1e-6:
            result.append(min(t, period))
    return tuple(result), frozenset(ends)


def build_motion(model, options, sink=None, own=False):
    sink = model.warnings if sink is None else sink
    layers, period, name, mode = _layers(model, options, sink, own)
    period, ambient = _fit(model, period, mode, "duration" in options, sink)
    layers = layers + ambient
    breaks, ends = _breaks(layers, period, mode)

    def sample(times):
        t = np.atleast_1d(np.asarray(times, float))
        if mode != "loop":
            t = np.clip(t, 0, period)
        return pose(model, layers, t, period, warnings=sink, ends=ends)

    return Motion(name, period, mode if period else "loop", sample, breaks, _knots(layers, period))


def build_motions(model, options=None):
    """The gallery motion first, then the clips named by "animations" with their own loop mode."""
    options = options or {}
    first = build_motion(model, options)
    motions = [first]
    extra = options.get("animations")
    if extra is None:
        return motions
    everything = extra == "all"
    if everything:
        extra = [k for k, clip in model.clips.items() if not clip.attached]
    need(isinstance(extra, list) and all(isinstance(v, (str, dict)) for v in extra),
         'animations 需要动作名数组或 "all"')
    seen = {first.name}
    for row in extra:
        row = row if isinstance(row, dict) else {"animation": row}
        known = {"animation", "layers", "blend", "duration", "loop_mode"}
        need(set(row) <= known and isinstance(row.get("animation"), str), "animations 每项需要 animation 名称")
        need(row["animation"] == "static" or row["animation"] in model.clips, f"未找到动作 {row['animation']}")
        if len(row) == 1 and row["animation"] in seen:
            continue
        if len(motions) >= MAX_MOTIONS:
            need(everything, f"单个模型最多 {MAX_MOTIONS} 个动作（含主动作），当前 {len(extra) + 1} 个")
            warn(model.warnings, f"动作超过 {MAX_MOTIONS} 个，未收录 {row['animation']}")
            continue
        base = {"loop_mode": options["loop_mode"]} if "loop_mode" in options else {}
        try:
            motions.append(build_motion(model, {**base, **row}, own=True))
        except ValueError as exc:
            need(everything, str(exc))
            warn(model.warnings, f"未收录 {exc}")
        seen.add(row["animation"])
    return motions


# Attachments

def _child_clip(clip, shift, gain, prefix, root):
    tracks = [replace(t, bone=t.bone + shift, label=f"{prefix}/{t.label}", root=t.root + shift if t.root >= 0 else root,
                      gain=t.gain * (gain if t.channel == "position" else 1)) for t in clip.tracks]
    return replace(clip, name=f"{prefix}/{clip.name}", tracks=tracks, attached=True)


def attach(model, child, to, *, position=ZERO, rotation=ZERO, scale=1, name="", options=None):
    """Mount child below a locator or bone of model. The child's own motion plays in every motion.

    position and rotation are in the mount's axes. The child's origin lands on the mount point.
    """
    spots = [s for s in model.locators if s.name == to]
    kind = "挂点"
    if not spots:
        kind = "骨骼"
        spots = [Locator(b.name, i, b.pivot) for i, b in enumerate(model.bones) if b.name == to]
    need(len(spots) == 1, f"attach 的 {kind} {to} 不存在或重名")
    spot = spots[0]
    factor = vec(scale if isinstance(scale, (list, tuple)) else [scale] * 3)
    need(all(abs(v) <= 64 for v in factor), "attach 的 scale 应在 ±64 内")
    turn = rotation_matrix(spot.rotation)
    mount = tuple(np.asarray(spot.position, float) + turn @ np.asarray(vec(position), float))
    uniform = factor[0] if factor[0] > 0 and len(set(factor)) == 1 else 1.0
    prefix = name or "attachment"
    taken = {b.name for b in model.bones}
    while prefix in taken:
        prefix += "'"

    layers, _, _, _ = _layers(child, options or {}, sink := [])
    model.bones.append(Bone(prefix, spot.bone, mount, tuple(euler(turn @ rotation_matrix(vec(rotation))).tolist())))
    root, shift, skin = len(model.bones) - 1, len(model.bones), len(model.textures)

    def move(p):
        return tuple(float(a * uniform + b) for a, b in zip(p, mount))

    for bone in child.bones:
        model.bones.append(Bone(f"{prefix}/{bone.name}", bone.parent + shift if bone.parent >= 0 else root,
                                move(bone.pivot), bone.rotation))
    for cube in child.cubes:
        faces = [f and replace(f, texture=f.texture + skin) for f in cube.faces]
        model.cubes.append(replace(cube, name=f"{prefix}/{cube.name}", bone=cube.bone + shift, lo=move(cube.lo),
                                   hi=move(cube.hi), pivot=move(cube.pivot), faces=faces))
    for tri in child.triangles:
        model.triangles.append(replace(tri, name=f"{prefix}/{tri.name}", bone=tri.bone + shift,
                                       points=tuple(map(move, tri.points)), texture=tri.texture + skin))
    for spot in child.locators:
        model.locators.append(replace(spot, name=f"{prefix}/{spot.name}", bone=spot.bone + shift,
                                      position=move(spot.position)))
    model.textures += child.textures
    for clip in child.clips.values():
        moved = _child_clip(clip, shift, uniform, prefix, root)
        model.clips[moved.name] = moved
    if uniform == 1 and factor != UNIT:
        fixed = Track(root, "scale", [Key(0.0, factor, factor)], label=f"{prefix}.scale")
        model.ambient.append(Layer(Clip(prefix, 0.0, tracks=[fixed], attached=True)))
    for layer in layers + child.ambient:
        model.ambient.append(replace(layer, clip=_child_clip(layer.clip, shift, uniform, prefix, root)))
    for text in child.warnings + sink:
        warn(model.warnings, f"{prefix} · {text}")
    return model
