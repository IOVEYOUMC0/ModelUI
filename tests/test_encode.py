"""Format v5 without a GPU: every texture is decoded again and compared with the source model."""

import hashlib
import math
import os
import subprocess
import sys
import tempfile
import unittest
from functools import lru_cache
from pathlib import Path

import numpy as np

import reference
from reference import CORNERS, ROOT, ZOO, Gui, Scene, Tile, cube, keys, skin, swing, turn, zoo

sys.path.insert(0, str(ROOT / "tools"))

import bb  # noqa: E402
import display  # noqa: E402
import encode  # noqa: E402
import ir  # noqa: E402
import perf_models  # noqa: E402

PERF = "static_128", "rig_128x8", "rig_512x64_deep32", "long_256x32_20s", "scale_128x16", "step_128x16", "curves_128x16"
GRID = .011                 # Position error of quantised geometry itself, data units
DENSE = 1.01 / 48           # A pose may be this early or late next to a jump


class Encoded:
    """One encoded model next to its source."""

    def __init__(self, model, options=None, motions=None):
        self.model, self.options = model, options or {}
        self.motions = motions or ir.build_motions(model, self.options)
        self.image, self.report, self.space = encode.encode(model, self.motions, self.options, display.writer(self.options))
        self.tile = Tile(self.image)
        self.owner = self.tile.owners()
        rows = [self.tile.primitive(i) for i in range(self.tile.primitives)]
        self.kind = np.array([r[0] for r in rows])
        self.centre, self.edge = np.array([r[1] for r in rows]), np.array([r[2] for r in rows])

    def data(self, points):
        return (points - self.space["centre"]) * self.space["unit"]

    def decoded(self, k, phase):
        """Corners [T, P, 8, 3] and visibility of all primitives."""
        linear, move, shown = self.tile.pose(k, phase)
        return self.corners(linear[:, self.owner], move[:, self.owner]), shown[:, self.owner]

    def corners(self, linear, move):
        local = self.centre[:, None] + np.where((self.kind == encode.TRIANGLE)[:, None, None],
                                                np.einsum("pab,cb->pca", self.edge, (CORNERS + 1) / 2 * (CORNERS[:, :1] + CORNERS[:, 1:2] < 1)),
                                                np.einsum("pab,cb->pca", self.edge, CORNERS))
        return np.einsum("tpab,pcb->tpca", linear, local) + move[:, :, None]

    @lru_cache
    def source(self):
        """Corners [S, 8, 3] in source space and the bone of every authored surface."""
        out = []
        for q in self.model.cubes:
            lo, hi = np.array(q.lo), np.array(q.hi)
            m = ir.cube_matrix(q)
            out.append((((lo + hi) / 2 + CORNERS * (hi - lo) / 2) @ m[:, :3].T + m[:, 3], q.bone))
        for t in self.model.triangles:
            p = np.array(t.points, float)
            out.append((p[0] + (CORNERS + 1) / 2 * (CORNERS[:, :1] + CORNERS[:, 1:2] < 1) @ np.array([p[1] - p[0], p[2] - p[0], (0, 0, 0)]), t.bone))
        return np.array([p for p, _ in out]), np.array([b for _, b in out])

    def truth(self, k, times):
        points, bone = self.source()
        pose, shown = self.motions[k].sample(times)
        pose = pose[:, bone]
        return self.data(np.einsum("tsab,scb->tsca", pose[..., :3], points) + pose[..., None, :, 3]), shown[:, bone]

    def times(self, k, count=240, seed=0):
        """Random phases, the start and the seams of all windows."""
        clip = self.tile.clip(k)
        seams = np.arange(clip["windows"]) / clip["windows"]
        return np.sort(np.r_[np.random.default_rng(seed).random(count), seams, np.maximum(seams[1:] - 1e-6, 0)])


@lru_cache(None)
def encoded(name):
    if name in ZOO:
        return Encoded(*zoo(name))
    with tempfile.TemporaryDirectory() as folder:
        path = Path(folder) / f"{name}.bbmodel"
        path.write_bytes(perf_models.dump(name))
        return Encoded(bb.load(path, {}))


class WordTest(unittest.TestCase):
    def test_fixed_point(self):
        rng = np.random.default_rng(1)
        v = rng.uniform(-63.99, 63.99, (5000, 3))
        data = encode.vectors(v)
        back = reference.words(data[:, 0].astype(int), data[:, 1].astype(int))
        self.assertLessEqual(np.abs(back - v).max(), 1 / 1024 + 1e-12)
        self.assertEqual(encode.words([-1e9, 1e9, 0]).tolist(), [0, 65535, 32768])
        numbers = np.r_[0, 255, 256, 65535, 65536, (1 << 24) - 1]
        self.assertEqual((encode.texels24(numbers) @ [1, 256, 65536]).tolist(), numbers.tolist())
        with self.assertRaisesRegex(ValueError, "24"):
            encode.texels24([1 << 24])

    def test_quaternions(self):
        rng = np.random.default_rng(2)
        q = rng.normal(size=(4000, 4))
        q = np.r_[q, np.eye(4), -np.eye(4), [[1, 1, 1, 1], [1, -1, 0, 0], [-1, 0, 0, 1]]]
        q /= np.linalg.norm(q, axis=1, keepdims=True)
        m = turn(q)
        self.assertLess(np.abs(encode.matrices(q) - m).max(), 1e-12)
        self.assertLess(np.abs(turn(encode.quaternions(m)) - m).max(), 1e-7)
        hold = rng.random(len(q)) < .5
        data, stored = encode.pack_quaternion(q, hold)
        reader = Tile.__new__(Tile)
        reader.flat = data.reshape(-1, 3).astype(np.int64)
        back, flag = reader.quaternion(2 * np.arange(len(q)))
        self.assertTrue((flag == hold).all())
        self.assertLess(np.abs(back - stored).max(), 1e-12)
        self.assertLess(np.abs(np.linalg.norm(back, axis=1) - 1).max(), 1e-12)
        self.assertLess(np.linalg.norm(turn(back) - m, axis=(1, 2)).max() / math.sqrt(2), 1.6e-4)     # radians


class PoseTest(unittest.TestCase):
    """Decoded poses against direct evaluation, at random times between the samples."""

    def match(self, e, k, phase):
        """Largest corner error over time of every primitive and of every source surface against its best partner."""
        times = phase * e.motions[k].period
        real, seen = e.truth(k, times)
        found, shown = e.decoded(k, phase)
        near_jump = np.zeros(len(times), bool)
        for b in e.motions[k].breaks:
            near_jump |= np.abs(times - b) < DENSE
        # Volume near zero: neither the source nor the shader draws anything.
        volume = np.abs(np.linalg.det(np.stack([real[:, :, 4] - real[:, :, 0], real[:, :, 2] - real[:, :, 0], real[:, :, 1] - real[:, :, 0]], -1)))
        errors, back = np.zeros(len(e.kind)), np.full(real.shape[1], np.inf)
        partner = np.full(len(e.kind), -1)
        for p in range(len(e.kind)):
            t = np.flatnonzero(shown[:, p] & ~near_jump)
            if not len(t):
                continue
            t = t[len(t) // 2]
            gap = np.where(seen[t], np.abs(real[t] - found[t, p]).max((1, 2)), np.inf)
            near = np.flatnonzero(gap < max(.5, 1.01 * gap.min()))
            both = shown[:, p, None] & seen[:, near] & ~near_jump[:, None]
            error = np.where(both, np.abs(real[:, near] - found[:, p, None]).max((2, 3)), 0).max(0)
            errors[p], partner[p] = error.min(), near[np.argmin(error)]
            back[near] = np.minimum(back[near], error)
            if e.kind[p] != encode.TRIANGLE:
                q = partner[p]
                wrong = (shown[:, p] != seen[:, q]) & ~near_jump & (volume[:, q] > volume[:, q].max() * 1e-4)
                self.assertFalse(wrong.any(), (p, times[wrong][:4]))
        return errors, back, partner

    def check(self, name):
        e = encoded(name)
        limit = max(e.report["pose"]["tolerance"], e.report["pose"]["max_error"]) + GRID
        for k, motion in enumerate(e.motions):
            with self.subTest(model=name, motion=motion.name):
                errors, back, _ = self.match(e, k, e.times(k))
                self.assertLess(errors.max(), limit, f"primitive {errors.argmax()}")
                removed = e.report["removed"]
                lost = sum(removed[r] for r in ("enclosed", "duplicate", "transparent"))
                self.assertEqual(len(e.kind) + lost, len(back))
                self.assertLessEqual((back > limit).sum(), lost)

    def test_jumps_never_blend(self):
        """Next to a jump the decoded pose is a true pose of a time at most 1/48 second away."""
        for name in ("steps", "clips", "vanish"):
            e = encoded(name)
            for k, motion in enumerate(e.motions):
                if not motion.breaks:
                    continue
                times = np.unique(np.concatenate([b + np.linspace(-DENSE, DENSE, 23) for b in motion.breaks]))
                times = times[(times > 0) & (times < motion.period)]
                found, shown = e.decoded(k, times / motion.period)
                partner = self.match(e, k, e.times(k))[2]
                for t, points, visible in zip(times, found, shown):
                    around = np.clip(t + np.linspace(-DENSE, DENSE, 61), 0, motion.period)
                    around = np.unique(np.r_[around, [b - 1e-6 for b in motion.breaks if abs(b - t) < DENSE]])
                    real, seen = e.truth(k, around)
                    gap = np.where(seen[:, partner], np.abs(real[:, partner] - points).max((2, 3)), np.inf).min(0)
                    self.assertLess(gap[visible].max(), .2, (name, motion.name, t, gap[visible].argmax()))
                    self.assertTrue((seen[:, partner].any(0) | ~visible).all())
                    self.assertTrue((~seen[:, partner]).any(0)[~visible].all())

    def test_seams(self):
        """Windows and loops join without a jump, unless the motion itself jumps there."""
        for name in ZOO + PERF:
            e = encoded(name)
            for k, motion in enumerate(e.motions):
                clip = e.tile.clip(k)
                if clip["windows"] < 2:
                    continue
                self.assertEqual(clip["mode"], motion.mode)
                if motion.mode == "loop":
                    self.assertEqual(clip["rate"], round(clip["rate"]), name)
                seams = np.arange(1, clip["windows"] + (motion.mode == "loop")) / clip["windows"]
                (a, _), (b, _) = motion.sample(seams * motion.period - 1e-6), motion.sample(seams % 1 * motion.period)
                away = [min(abs(np.r_[motion.breaks, 9e9] - s * motion.period)) > DENSE for s in seams]
                seams = seams[(np.abs(a - b).max((1, 2, 3)) < 1e-3) & away]
                a, shown = e.decoded(k, seams - 1e-7)
                b, after = e.decoded(k, seams % 1)
                use = shown & after
                step = np.abs(a - b).max((2, 3))[use]
                # The poses 1e-7 of a period apart still differ by the motion itself.
                self.assertLess(step.max(initial=0), .02, (name, motion.name))

    def test_final_pose(self):
        """A clip which holds its last pose shows the last key, also after a jump at the very end."""
        e = encoded("clips")
        k = [m.name for m in e.motions].index("sit")
        self.assertEqual(e.motions[k].mode, "hold")
        real, _ = e.truth(k, np.array([e.motions[k].period]))
        found, shown = e.decoded(k, np.array([1.0]))
        self.assertTrue(shown.all())
        gap = np.abs(real[0][None] - found[0][:, None]).max((2, 3)).min(1)
        self.assertLess(gap.max(), .05 + GRID)

    def test_windows_follow_the_keys(self):
        for seconds, times in ((2, np.arange(0, 2, .25)), (6, np.arange(0, 6, .3)), (1.7, [.17, .34, .85]), (30, np.arange(0, 30, .75))):
            clip = encode.Clip(ir.Motion("m", seconds, "loop", lambda t: (np.tile(np.eye(3, 4), (len(t), 1, 1, 1)), np.ones((len(t), 1), bool)),
                                         (), tuple(float(t) for t in times if t)), .5)
            place = np.array(times) * clip.windows / seconds * clip.grid
            self.assertLess(np.abs(place - np.rint(place)).max(), .1, (seconds, clip.windows, clip.grid))
            self.assertGreaterEqual(clip.windows * clip.grid / seconds, 48 - 1e-9)

    def test_loops_fit_the_world_clock(self):
        for seconds in (.37, 2, 7.1, 59, 150):
            e = Encoded(*self.swinging(seconds))
            clip = e.tile.clip(0)
            self.assertEqual(clip["rate"], round(1200 / seconds))
            self.assertLess(abs(clip["rate"] * seconds / 1200 - 1), .031)
            drift = abs(clip["rate"] * seconds / 1200 - 1) > 1e-4
            self.assertEqual(any("循环周期" in w for w in e.report["warnings"]), drift)

    @staticmethod
    def swinging(seconds):
        rng = np.random.default_rng(4)
        track = ir.Track(1, "rotation", keys(swing(rng, seconds, 30)))
        model = ir.Model(bones=[ir.Bone("root"), ir.Bone("arm", 0)], cubes=[cube(rng, i, (4 * i, 0, 0), (4, 5, 6)) for i in range(2)],
                         textures=[skin(1)], clips={"idle": ir.Clip("idle", seconds, "loop", [track])})
        return model, {}


def pose_case(name):
    return lambda self: self.check(name)


for _name in ZOO + PERF:
    setattr(PoseTest, f"test_poses_{_name}", pose_case(_name))


class IndexTest(unittest.TestCase):
    """Every box of the index must contain the interpolated geometry at any time."""

    def outside(self, points, boxes):
        lo, hi = points.min(-2), points.max(-2)
        return max((float(max((a - lo).max(), (hi - b).max())) for a, b in boxes), default=-1)

    def check(self, name):
        e = encoded(name)
        t = e.tile
        members, seen = {}, np.zeros(len(e.kind), int)
        still = e.corners(np.tile(np.eye(3), (1, len(e.kind), 1, 1)), np.zeros((1, len(e.kind), 3)))[0]
        for i in range(t.count):
            lo, hi, root = t.instance(i)
            members[i] = np.flatnonzero(e.owner == i)
            for (count, first), boxes in t.leaves(t.nodes, root, lo, hi):
                seen[first : first + count] += 1
                self.assertLessEqual(self.outside(still[first : first + count], [(lo, hi), *boxes]), 1e-9, (name, i))
        self.assertTrue((seen == 1).all(), name)
        self.assertLessEqual(e.report["index_depth"][0] + e.report["index_depth"][1], encode.STACK)
        for k in range(len(e.motions)):
            clip = t.clip(k)
            phase = e.times(k, 160, 7)
            points, shown = e.decoded(k, phase)
            window = np.minimum((phase * clip["windows"]).astype(int), clip["windows"] - 1)
            proxy = t.head["proxy"]
            for w in np.unique(window):
                base, root, _, _, kind = t.window(clip, w)
                leaves = {index: boxes for (_, index), boxes in t.leaves(base, root, clip["lo"], clip["hi"])}
                use = window == w
                for i, own in members.items():
                    visible = shown[use][:, own[0]]
                    if not visible.any():
                        continue
                    self.assertIn(i, leaves, (name, k, w))
                    self.assertLessEqual(self.outside(points[use][visible][:, own], [(clip["lo"], clip["hi"]), proxy, *leaves[i]]), 1e-9, (name, k, w, i))

    def test_reach(self):
        for name in ZOO + PERF:
            e = encoded(name)
            for k in range(len(e.motions)):
                points, shown = e.decoded(k, e.times(k))
                self.assertLess(np.abs(points[shown]).max(), 60.7, name)    # Words end at 64


def index_case(name):
    return lambda self: self.check(name)


for _name in ZOO + PERF:
    setattr(IndexTest, f"test_boxes_{_name}", index_case(_name))


class PictureTest(unittest.TestCase):
    """The decoded texture and the source model seen by the same ray tracer."""

    def look(self, e, seconds, step=1.5, **options):
        x = np.arange(-44, 45, step) + .013
        return Gui(e.tile, seconds, centre=e.space["centre"], unit=e.space["unit"]).rays(np.stack(np.meshgrid(x, x), -1).reshape(-1, 2))

    def compare(self, e, k, phase, start, ray, clock=0.0):
        motion = e.motions[k]
        a = Scene.posed(e.model, motion, phase * motion.period, encode.THIN / e.space["unit"], clock).trace(start, ray).nearest()
        b = e.tile.scene(k, phase, clock).trace(e.data(start), ray).nearest()
        differ = (a[0] != b[0]) | (np.abs(a[2] - b[2]).max(1) > .01) | (a[4] != b[4])
        same = a[0] & ~differ
        depth = np.abs(a[1][same] * e.space["unit"] - b[1][same])
        return differ, a[0], depth, (a[3][same] * b[3][same]).sum(1)

    def check(self, name):
        e = encoded(name)
        total = wrong = 0
        for k, motion in enumerate(e.motions):
            for phase in (0, .29, .57) if motion.period else (0,):
                while any(abs(phase * motion.period - b) < DENSE for b in motion.breaks):
                    phase += .01
                start, ray = self.look(e, 3 * k + phase)
                differ, hit, depth, facing = self.compare(e, k, phase, start, ray, 3 * k + phase)
                total, wrong = total + hit.sum(), wrong + differ.sum()
                # Grazing hits stretch a pose error along the ray.
                self.assertLess(np.quantile(depth, .98), .2, name)
                self.assertGreater(np.quantile(facing, .01), .9999, name)
        self.assertGreater(total, 100)
        self.assertLess(wrong, .025 * total, f"{name}: {wrong} of {total}")

    def test_culling_is_lossless(self):
        """Dropped faces never change a pixel, from any side."""
        rng = np.random.default_rng(12)
        for name in ("static_128", "scale_128x16", "boxes", "mirror", "deep"):
            source = encoded(name)
            e, full = (Encoded(source.model, {**source.options, "cull": c}) for c in (True, False))
            self.assertEqual(sum(full.report["removed"][r] for r in ("hidden_faces", "enclosed")), 0)
            eye = rng.normal(size=(3000, 3))
            eye /= np.linalg.norm(eye, axis=1, keepdims=True)
            aim = rng.uniform(-40, 40, (3000, 3)) * [1, .8, 1]
            ray = aim - 150 * eye
            for phase in (0, .4):
                a, b = (q.tile.scene(0, phase).trace(150 * eye, ray / np.linalg.norm(ray, axis=1, keepdims=True)).nearest() for q in (e, full))
                self.assertGreater(a[0].sum(), 200)
                same = np.where(a[0], a[1], -1) - np.where(b[0], b[1], -1) < 1e-9
                # Covering boxes may win a tie against the face they hide.
                self.assertTrue((same & (a[0] == b[0])).all(), (name, phase))
            if name == "static_128":
                self.assertGreater(e.report["removed"]["hidden_faces"] + e.report["removed"]["enclosed"], 0)

    def test_covered_faces_are_found(self):
        """A box inside another disappears, touching boxes lose the shared faces only."""
        rng = np.random.default_rng(5)
        cubes = [cube(rng, 0, (0, 0, 0), (8, 8, 8)), cube(rng, 0, (0, 0, 0), (4, 4, 4)), cube(rng, 0, (0, 6, 0), (6, 4, 6)), cube(rng, 0, (0, 0, 9), (4, 4, 4))]
        report = Encoded(ir.Model(bones=[ir.Bone("b")], cubes=cubes, textures=[skin(1)])).report
        self.assertEqual((report["primitives"], report["removed"]["enclosed"], report["removed"]["hidden_faces"]), (3, 1, 1))


def picture_case(name):
    return lambda self: self.check(name)


for _name in ZOO:
    if _name != "coplanar":     # Coplanar faces have no true winner, see test_render.py
        setattr(PictureTest, f"test_picture_{_name}", picture_case(_name))


class OrderTest(unittest.TestCase):
    """Where faces of one part overlap in one plane the later element shows, whatever the index does."""

    def test_later_elements_show(self):
        rng = np.random.default_rng(4)
        for turned in ((0, 0, 0), (0, 0, 33), (17, 40, 8)):
            cubes, tint = [], []
            for i in range(18):
                # All front faces lie at z = 4 before the turn. The depths differ, so the index mixes the order.
                x, y, w, h = *rng.uniform(-10, 6, 2), *rng.uniform(3, 9, 2)
                cubes.append(ir.Cube(str(i), 0, (x, y, 4 - rng.uniform(1, 9)), (x + w, y + h, 4), (0, 0, 0), turned, [ir.Face(i, (0., 0., 4., 4.))] * 6))
                tint.append((6 * i + 5, 255 - 6 * i, 90, 255))
            textures = [ir.Texture(encode.Image.new("RGBA", (4, 4), c)) for c in tint]
            e = Encoded(ir.Model(bones=[ir.Bone("b")], cubes=cubes, textures=textures))
            turn_ = ir.rotation_matrix(turned)
            spot = np.c_[rng.uniform(-10, 14, (900, 2)), np.full(900, 4.)]
            top = np.full(len(spot), -1)
            clear = np.ones(len(spot), bool)
            for i, q in enumerate(cubes):
                away = np.minimum(spot[:, :2] - np.array(q.lo[:2]), np.array(q.hi[:2]) - spot[:, :2]).min(1)
                top[away > 0] = i
                clear &= np.abs(away) > .05
            use = clear & (top >= 0)
            self.assertGreater(use.sum(), 300)
            start, ray = (spot + (0, 0, 50)) @ turn_.T, np.array([0, 0, -1.]) @ turn_.T
            hit = e.tile.scene().trace(e.data(start[use]), np.tile(ray, (use.sum(), 1))).nearest()
            self.assertTrue(hit[0].all())
            shown = (hit[2][:, 0] * 255).round().astype(int)
            wrong = np.flatnonzero(shown != 6 * top[use] + 5)
            self.assertFalse(len(wrong), [(turned, spot[use][k].round(3).tolist(), int(top[use][k]), (int(shown[k]) - 5) / 6) for k in wrong[:5]])
            self.assertFalse(any("重叠的面" in w for w in e.report["warnings"]))

    def front(self, boxes, turned=(0, 0, 0), **options):
        """Numbers of the elements seen at random spots from the front, and what the authored planes say. boxes: x, y, w, h, front, depth."""
        cubes = [ir.Cube(str(i), 0, (x, y, z - d), (x + w, y + h, z), (0, 0, 0), turned, [ir.Face(i, (0., 0., 4., 4.))] * 6) for i, (x, y, w, h, z, d) in enumerate(boxes)]
        textures = [ir.Texture(encode.Image.new("RGBA", (4, 4), (6 * i + 5, 255 - 6 * i, 90, 255))) for i in range(len(cubes))]
        e = Encoded(ir.Model(bones=[ir.Bone("b")], cubes=cubes, textures=textures), options)
        turn_, row = ir.rotation_matrix(turned), np.array(boxes, float)
        spot = np.random.default_rng(7).uniform(row[:, :2].min(0), (row[:, :2] + row[:, 2:4]).max(0), (1500, 2))
        away = np.minimum(spot[:, None] - row[:, :2], row[:, :2] + row[:, 2:4] - spot[:, None]).min(2)
        rank = np.empty(len(row), int)
        rank[np.lexsort((np.arange(len(row)), row[:, 4]))] = np.arange(len(row))      # by plane, then by element
        use = (np.abs(away) > .05).all(1) & (away > 0).any(1)
        best = np.where(away[use] > 0, rank, -1).argmax(1)
        start, ray = np.c_[spot[use], np.full(use.sum(), 50.)] @ turn_.T, np.array([0, 0, -1.]) @ turn_.T
        hit = e.tile.scene().trace(e.data(start), np.tile(ray, (len(start), 1))).nearest()
        self.assertTrue(hit[0].all())
        self.assertFalse(any("重叠的面" in w for w in e.report["warnings"]))
        return ((hit[2][:, 0] * 255).round().astype(int) - 5) / 6, best

    def test_planes_which_almost_meet_keep_their_order(self):
        """A moved face never passes one which lies in front of it, and flat elements follow the same rule."""
        rng = np.random.default_rng(6)
        plate = [(0, 0, 9 + i, 9, 0, 3) for i in range(4)]
        cases = {"decal in front": [(-100, -9, 200, 3, -5, 1), *plate, (2, 2, 4, 4, .01, .02)],
                 "decal in front, first": [(-100, -9, 200, 3, -5, 1), (2, 2, 4, 4, .01, .02), *plate],
                 "flat and last": [*plate, (2, 2, 4, 4, 0, 0)], "flat and first": [(2, 2, 4, 4, 0, 0), *plate[:2]],
                 "flat behind": [(0, 0, 8, 8, 0, 3), (2, 2, 4, 4, -.004, 0)]}
        for i in range(12):
            cases[f"random {i}"] = [(*rng.uniform(-10, 4, 2), *rng.uniform(3, 9, 2), rng.choice([0, 0, .01, .02]), rng.choice([0, 0, 2, 5])) for _ in range(9)]
        for name, boxes in cases.items():
            for turned in ((0, 0, 0), (17, 40, 8)):
                shown, best = self.front(boxes, turned)
                self.assertGreater(len(best), 200)
                self.assertFalse((shown != best).any(), (name, turned, shown[shown != best][:5], best[shown != best][:5]))

    def test_too_many_layers_are_reported(self):
        cubes = [ir.Cube(str(i), 0, (0, 0, 4 - i / 4 - 1), (8, 8, 4), (0, 0, 0), (0, 0, 0), [ir.Face(i, (0., 0., 4., 4.))] * 6) for i in range(20)]
        textures = [ir.Texture(encode.Image.new("RGBA", (4, 4), (9 * i, 80, 80, 255))) for i in range(20)]
        report = Encoded(ir.Model(bones=[ir.Bone("b")], cubes=cubes, textures=textures), {"cull": False}).report
        self.assertTrue(any("重叠的面" in w for w in report["warnings"]))


class LimitTest(unittest.TestCase):
    """Capacity problems name their numbers and never drop anything silently."""

    def refuse(self, pattern, model, options=None, motions=None):
        with self.assertRaisesRegex(ValueError, pattern):
            Encoded(model, options, motions)

    def single(self, **extra):
        rng = np.random.default_rng(8)
        return ir.Model(**{**dict(bones=[ir.Bone("b")], cubes=[cube(rng, 0, (0, 0, 0), (4, 4, 4))], textures=[skin(1)]), **extra})

    def test_errors_name_the_numbers(self):
        noise = np.random.default_rng(1).integers(0, 256, (400, 400, 4), np.uint8)
        noise[..., 3] = 255
        art = [ir.Texture(encode.Image.fromarray(noise, "RGBA"))]
        big = ir.Cube("big", 0, (0, 0, 0), (4, 4, 4), (0, 0, 0), (0, 0, 0), [ir.Face(0, (0., 0., 400., 400.))] * 6)
        self.refuse(r"约 \d{6} 个 texel，超过 256×256.*0\.05", self.single(cubes=[big], textures=art), {"max_size": 256})
        self.assertEqual(Encoded(self.single(cubes=[big], textures=art)).report["size"][0], 512)
        books = [skin(i, frames=2, fps=1) for i in range(4)]
        self.refuse("翻页贴图共 4 张.*3 张", self.single(textures=books))
        still = ir.build_motions(self.single())
        self.refuse("1–16", self.single(), motions=still * 17)
        self.refuse("0 .*不存在|贴图索引 5", self.single(cubes=[ir.Cube("x", 0, (0, 0, 0), (1, 1, 1), (0, 0, 0), (0, 0, 0), [ir.Face(5, (0., 0., 1., 1.))] * 6)]))
        self.refuse("没有可渲染", self.single(cubes=[]))
        self.refuse("没有可见", self.single(textures=[skin(1, holes=1)]))
        for options in ({"tolerance": 0}, {"window": 50}, {"max_size": 100}, {"tolerance": "x"}):
            self.refuse("应|数值", self.single(), options)

    def test_scale_range(self):
        def scaled(value):
            model = self.single(cubes=[cube(np.random.default_rng(1), 0, (0, 0, 0), (4, 4, 4)), cube(np.random.default_rng(2), 1, (2, 0, 0), (2, 1, 1))],
                                bones=[ir.Bone("a"), ir.Bone("b", 0)])
            model.clips["idle"] = ir.Clip("idle", 1.0, "loop", [ir.Track(1, "scale", keys([(0, (1, 1, 1)), (.5, (value, 1, 1)), (1, (1, 1, 1))]))])
            return model
        for value in (7, 30, 300):
            e = Encoded(scaled(value))
            errors, *_ = PoseTest().match(e, 0, e.times(0))
            self.assertLess(errors.max(), .05 + 2 * GRID, value)
        self.refuse("600 倍", scaled(600))

    def test_narrow_faces_keep_their_texel(self):
        """Rounding both edges of a sliver to one texel boundary must not read the next texel."""
        rows = np.zeros((4, 32, 4), np.uint8) + 255
        rows[:, :, 0] = np.arange(32) * 8
        for low, high in ((10.95, 10.99), (10.001, 10.02), (3.97, 3.99), (7.4, 7.41)):
            faces = [ir.Face(0, (low, 0., high, 4.)), ir.Face(0, (high, 0., low, 4.))] * 3
            wide = ir.Cube("wide", 0, (9, 0, 0), (12, 4, 4), (0, 0, 0), (0, 0, 0), [ir.Face(0, (0., 0., 32., 4.))] * 6)
            model = self.single(cubes=[ir.Cube("thin", 0, (0, 0, 0), (4, 4, 4), (0, 0, 0), (0, 0, 0), faces), wide],
                                textures=[ir.Texture(encode.Image.fromarray(rows, "RGBA"))])
            e = Encoded(model)
            start = np.array([[2., 2, 50], [1, 1, 50], [2, 2, -50]])
            ray = np.array([[0., 0, -1], [0, 0, -1], [0, 0, 1]])
            hit = e.tile.scene().trace(e.data(start), ray).nearest()
            self.assertTrue(hit[0].all())
            self.assertEqual((hit[2][:, 0] * 255).round().tolist(), [int(low) * 8.0] * 3, (low, high))

    def test_long_clip_keeps_brief_moves(self):
        """One short jerk inside a long clip still fits the data range."""
        rows = [(0, (0, 0, 0)), (31.2, (0, 0, 0)), (31.35, (0, 40, 0)), (31.5, (0, 0, 0)), (60, (0, 0, 0))]
        model = self.single(bones=[ir.Bone("a"), ir.Bone("b", 0)])
        model.cubes.append(cube(np.random.default_rng(2), 1, (0, 5, 0), (2, 2, 2)))
        model.clips["idle"] = ir.Clip("idle", 60.0, "loop", [ir.Track(1, "position", keys(rows))])
        e = Encoded(model)
        points, shown = e.decoded(0, np.linspace(31.1, 31.6, 200) / 60)
        self.assertLess(np.abs(points).max(), 60.7)
        errors, *_ = PoseTest().match(e, 0, np.linspace(31.1, 31.6, 200) / 60)
        self.assertLess(errors.max(), .05 + 2 * GRID)


class RepeatTest(unittest.TestCase):
    CODE = ("import sys, hashlib; sys.path[:0] = sys.argv[1:3]\nfrom reference import *\nimport display\n"
            "for name in ('shear', 'steps', 'book', 'crowd'):\n    m, o = zoo(name)\n"
            "    im, r, _ = encode.encode(m, ir.build_motions(m, o), o, display.writer(o))\n"
            "    print(name, hashlib.sha256(im.tobytes()).hexdigest(), r['pose'], r['warnings'])")

    def test_same_bytes_in_every_process(self):
        jobs = [subprocess.Popen([sys.executable, "-B", "-X", "utf8", "-c", self.CODE, str(ROOT / "tests"), str(ROOT / "pack")],
                                 env={**os.environ, "PYTHONHASHSEED": str(seed)}, stdout=subprocess.PIPE, text=True, encoding="utf8") for seed in (1, 77)]
        first, second = (job.communicate(timeout=60)[0] for job in jobs)
        self.assertEqual(first, second)
        self.assertEqual(first.count("\n"), 4)
        self.assertIn(hashlib.sha256(encoded("steps").image.tobytes()).hexdigest(), first)


class DisplayTest(unittest.TestCase):
    """Header values of the GUI carriers."""

    def test_header(self):
        options = dict(pitch=-20, yaw=90, spin=6, fov=40, accent="#102030", background=["ff0000", "0000ff"], opacity=.5, border=True, pedestal=False,
                       views={"chest": {"scale": 1.5, "offset": [-20, 10]}}, scale=.8, light={"direction": [0, 0, 2], "ambient": 2})
        head = Encoded(*[zoo("boxes")[0], options]).tile.head
        self.assertEqual((head["pitch"], head["yaw"], head["spin"], head["fov"], head["style"], head["opacity"]), (-20, 64, 6, 40, 5, 128))
        self.assertEqual((head["chest"], head["dialog"]), ((1.5, -20, 10), (.8, 0, 0)))
        self.assertEqual((head["accent"] * 255).round().tolist(), [16, 32, 48])
        self.assertEqual((head["light"], tuple(head["strength"])), ((128, 128, 255), (2, 1, 1)))

    def test_bad_values_are_refused(self):
        for options in (dict(pitch=80), dict(spin=.5), dict(spin=40), dict(fov=120), dict(accent="red"), dict(background="blue"),
                        dict(background=["ffffff"]), dict(background="transparent", opacity=1), dict(border=1), dict(scale=3), dict(views={"grid": {}}),
                        dict(views={"chest": {"offset": [90, 0]}}), dict(offset=[1]), dict(light={"direction": [0, 0, 0]}), dict(light={"rim": 9}),
                        dict(light={"colour": 1})):
            with self.subTest(options=options), self.assertRaises(ValueError):
                display.writer(options)

    def test_framing_covers_the_motion(self):
        for name in ("shear", "crowd"):
            source = encoded(name)
            for options in ({}, {"spin": 0, "yaw": 130, "pitch": 40}):
                e = Encoded(source.model, {**source.options, **options})
                view = Gui(e.tile, 0, centre=e.space["centre"], unit=e.space["unit"])
                points = np.concatenate([e.truth(0, p * e.motions[0].period)[0].reshape(-1, 3) for p in e.times(0, 30)[:, None]]) - e.tile.head["centre"]
                width = height = 0
                for yaw in np.linspace(0, math.tau, 24) if e.tile.head["spin"] else [math.tau * e.tile.head["yaw"] / 255]:
                    view.look(yaw, math.radians(e.tile.head["pitch"]))
                    width, height = max(width, np.abs(points @ view.right).max()), max(height, np.abs(points @ view.up).max())
                width, height = width * e.tile.head["scale"], height * e.tile.head["scale"]
                self.assertLess(width, 37.6, name)
                self.assertLess(height, 31.6, name)
                self.assertGreater(max(width / 37, height / 31), .75, name)     # The fit bounds width and height separately
                self.assertGreaterEqual(e.tile.head["card"][0] + .4, width, name)
                self.assertGreaterEqual(e.tile.head["card"][1] + .4, height, name)


if __name__ == "__main__":
    unittest.main()
