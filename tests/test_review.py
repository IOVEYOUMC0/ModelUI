"""Regression tests for defects found by an independent review. Every test fails on the code it was written against."""

import io
import unittest
import warnings

import numpy as np
from PIL import Image

import test_encode
import test_ir
from reference import Scene, cube, keys, skin
from test_encode import Encoded

import bvh
import encode
import gecko
import ir
import molang
import wardrobe
from ir import Bone, Clip, Cube, Face, Key, Track

FACES = [Face(0, (0., 0., 4., 4.))] * 6


def model(bones, cubes, *tracks, length=2.0, mode="loop"):
    m = ir.Model(bones=bones, cubes=cubes, textures=[skin(1)])
    if tracks:
        m.clips["idle"] = Clip("idle", length, mode, list(tracks))
    return m


def track(bone, channel, *rows, mode="linear", **extra):
    return Track(bone, channel, keys(rows, mode), **extra)


def error(e, k=0, phase=None):
    """Largest corner error in data units."""
    if phase is None:
        phase = e.times(k) if e.motions[k].period else np.zeros(1)
    errors, back, _ = test_encode.PoseTest().match(e, k, phase)
    return max(errors.max(), back.max())


class Geometry(unittest.TestCase):
    def index(self, e):
        """All boxes of both trees enclose what they hold."""
        test = test_encode.IndexTest()
        before, test_encode.encoded = test_encode.encoded, lambda name: e
        try:
            test.check("review")
        finally:
            test_encode.encoded = before

    def test_long_parts_keep_their_length(self):
        """A turned rod is longer than the box around it, which used to leave the word range and cut the rod."""
        rng = np.random.default_rng(1)
        rows = (0, (0, 0, 40)), (1, (0, 0, 50)), (2, (0, 0, 40))
        for name, turn, tracks in ("static", (0, 0, 45), ()), ("diagonal", (0, 35, 45), ()), ("swinging", (0, 0, 0), [track(0, "rotation", *rows)]):
            with self.subTest(name):
                e = Encoded(model([Bone("b")], [cube(rng, 0, (0, 0, 0), (100, 2, 2), turn)], *tracks))
                self.assertAlmostEqual(2 * np.linalg.norm(e.edge[0][:, 0]) / e.space["unit"], 100, delta=.05)
                self.assertLess(error(e), .06)
                self.index(e)

    def test_parts_which_are_always_small(self):
        rng = np.random.default_rng(1)
        for a, b in (.1, .2), (.02, .03):
            with self.subTest(a):
                grow = track(0, "scale", (0, (a,) * 3), (1, (b,) * 3), (2, (a,) * 3))
                e = Encoded(model([Bone("b")], [cube(rng, 0, (0, 0, 0), (20, 20, 20)), cube(rng, 0, (0, 20, 0), (5, 5, 5))], grow))
                self.assertLess(error(e), .06)

    def test_sheared_plates_stay_visible(self):
        """Strong shear brings two planes of a thin plate closer than one word step."""
        rng = np.random.default_rng(3)
        for k in 3, 8, 12:
            with self.subTest(k):
                m = model([Bone("r"), Bone("a", 0), Bone("b", 1, (0, 0, 0), (0, 0, 45))],
                          [cube(rng, 0, (0, 20, 0), (6, 6, 6)), cube(rng, 2, (0, 0, 0), (20, .006, 20))], track(1, "scale", (0, (k, 1 / k, 1))))
                e = Encoded(m)
                plate = int(np.flatnonzero(e.kind == encode.SHEARED)[0])
                start = np.random.default_rng(1).uniform(-20, 20, (3000, 3)) * [1, 0, 1] + [0, 60, 0]
                ray = np.tile([0., -1, 0], (3000, 1))
                with np.errstate(all="ignore"):
                    hit = e.tile.scene().trace(start, ray).nearest()
                    want = Scene.posed(m, e.motions[0], 0, encode.THIN / e.space["unit"]).trace(start / e.space["unit"] + e.space["centre"], ray).nearest()
                self.assertGreater((want[0] & (want[5] == 1)).mean(), .2)
                self.assertLess(((hit[0] & (hit[5] == plate)) != (want[0] & (want[5] == 1))).mean(), .005)

    def test_squashed_boxes_keep_their_outline(self):
        rng = np.random.default_rng(3)
        for k in .02, .001, .0003:
            for turn in 10, 45:
                with self.subTest(k=k, turn=turn):
                    e = Encoded(model([Bone("r"), Bone("a", 0), Bone("b", 1, (0, 0, 0), (0, 0, turn))],
                                      [cube(rng, 0, (0, 30, 0), (6, 6, 6)), cube(rng, 2, (0, 0, 0), (20, 20, 20))], track(1, "scale", (0, (1, k, 1)))))
                    self.assertLess(error(e), .25)
                    self.index(e)

    def test_equal_boxes_do_not_deepen_the_tree(self):
        for n in 2, 7, 2000, 5000:
            low, high = np.zeros((n, 3)), np.ones((n, 3))
            self.assertLessEqual(bvh.build(low, high)[3], bvh.DEPTH)
            self.assertLessEqual(bvh.build(low, high, leaf=1, limit=14)[3], 14)
        # Parts which spin round one centre share their boxes too.
        bones, cubes, tracks = [Bone("r")], [], []
        for b in range(1, 201):
            bones.append(Bone(f"b{b}", 0))
            cubes += [Cube("c", b, (-5, -5, -5), (5, 5, 5), (0, 0, 0), (0, (b + k) * .013, 0), FACES) for k in range(200 if b == 1 else 1)]
            tracks.append(track(b, "rotation", (0, (0, b, 0)), (1, (0, b + 90., 0)), (2, (0, b + 180., 0))))
        e = Encoded(model(bones, cubes, *tracks))
        self.assertEqual(e.report["primitives"], 399)
        self.assertLessEqual(sum(e.report["index_depth"]), encode.STACK)


class Tracks(unittest.TestCase):
    def pair(self, *tracks, length=2.0, mode="loop"):
        rng = np.random.default_rng(1)
        return model([Bone("r"), Bone("b", 0)], [cube(rng, 0, (0, 0, 0), (10, 2, 10)), cube(rng, 1, (0, 8, 0), (4, 4, 4))],
                     *tracks, length=length, mode=mode)

    def test_short_move_in_a_long_clip(self):
        """The extent of a long clip used to come from every sixth pose or fewer."""
        width, peak = .5, 300.263
        e = Encoded(self.pair(track(1, "position", (0, (0, 0, 0)), (peak - width / 2, (0, 0, 0)), (peak, (0, 60, 0)),
                                    (peak + width / 2, (0, 0, 0)), (600, (0, 0, 0))), length=600.0))
        found, shown = e.decoded(0, np.linspace(peak - .4, peak + .4, 300) / 600)
        self.assertLess(np.abs(found[shown]).max(), encode.REACH + .1)
        self.assertLess(e.report["pose"]["max_error"], 2)

    def test_rigid_children_share_the_track_of_their_parent(self):
        rng = np.random.default_rng(3)
        bones, cubes = [Bone("r"), Bone("a", 0, (3, 4, 5))], [cube(rng, 1, (3, 4, 5), (4, 4, 4))]
        for i in range(12):
            bones.append(Bone(f"c{i}", 1 + (i > 3) * i, tuple(rng.uniform(-5, 5, 3)), tuple(rng.choice([0, 0, 22.5, 30, 45, 90], 3))))
            cubes.append(cube(rng, i + 2, bones[-1].pivot, (2, 2, 2)))
        for channel, top in ("rotation", (0, 90, 0)), ("position", (0, 9, 0)):
            e = Encoded(model(bones, cubes, track(1, channel, (0, (0, 0, 0)), (1, top), (2, (0, 0, 0)))))
            self.assertEqual(e.report["tracks"], 1, channel)

    def test_messages_from_sampling_reach_the_report(self):
        wrong = molang.component("math.sqrt(q.anim_time-1)", {})
        m = self.pair(Track(1, "position", [Key(0., (wrong, 0., 0.), (wrong, 0., 0.))], label="idle.b.position"))
        with warnings.catch_warnings():
            warnings.simplefilter("ignore")
            self.assertIn("采样失败", " ".join(Encoded(m).report["warnings"]))

    def test_freeze_before_the_next_key_is_measured(self):
        """A frozen pose used to count as exact although nothing between the two samples was compared."""
        e = Encoded(self.pair(track(1, "position", (0, (4, -4, -5)), (.151, (4, -4, -5)), (.419, (-60, 70, -20)), (1, (4, -4, -5))), length=1.0))
        self.assertLess(error(e, phase=np.linspace(.14, .2, 200)), 1.5 * e.report["pose"]["max_error"] + .05)

    def test_flash_between_two_samples(self):
        """Shown so briefly that no sample sees it. Its empty track had no bounds and stopped the encoder."""
        e = Encoded(self.pair(track(1, "visible", (0, (0, 0, 0)), (.503, (1, 1, 1)), (.506, (0, 0, 0)), mode="step"), length=1.0))
        self.assertEqual(e.decoded(0, np.array([0, .25, .75]))[1].sum(1).tolist(), [1, 1, 1])

    def test_part_hidden_at_the_end_of_a_window(self):
        """The hidden end sample counted as wrong for every sample count, so the whole window froze."""
        e = Encoded(self.pair(track(1, "visible", (0, (1, 1, 1)), (.25, (0, 0, 0)), (.45, (1, 1, 1)), mode="step"),
                              track(1, "rotation", (0, (0, 0, 0)), (.5, (0, 80, 0)), (1, (0, 0, 0))), length=1.0))
        self.assertLess(e.report["pose"]["max_error"], .051)
        self.assertLess(error(e), .1)

    def test_loop_which_does_not_divide_the_clock(self):
        turn = track(1, "rotation", (0, (0, 0, 0)), (250, (0, 90, 0)), (500, (0, 0, 0)))
        self.assertIn("20 分钟", " ".join(Encoded(self.pair(turn, length=500.0)).report["warnings"]))


class Motions(unittest.TestCase):
    def test_layers_do_not_repeat_a_motion_which_ends(self):
        rng = np.random.default_rng(3)
        for mode in "once", "hold":
            m = model([Bone("r"), Bone("a", 0), Bone("b", 0)], [cube(rng, b, (0, 9 * b, 0), (4, 4, 4)) for b in (1, 2)])
            m.clips["attack"] = Clip("attack", 1., mode, [track(1, "position", (0, (0, 0, 0)), (.5, (5, 0, 0)), (1, (1, 0, 0)))])
            m.clips["idle"] = Clip("idle", 2.5, "loop", [track(2, "position", (0, (0, 0, 0)), (1.25, (0, 3, 0)), (2.5, (0, 0, 0)))])
            motion = ir.build_motions(m, {"animation": "idle", "animations": [{"animation": "attack", "layers": ["idle"]}]})[1]
            self.assertEqual((motion.mode, motion.period), (mode, 1))
            pose = motion.sample(np.array([0, .5, .75]))[0]
            np.testing.assert_allclose(pose[:, 1, 0, 3], [0, 5, 3], atol=1e-9)
            np.testing.assert_allclose(pose[:, 2, 1, 3], [0, 1.2, 1.8], atol=1e-9)

    def test_global_rotation_in_an_attachment_follows_its_mount(self):
        rng = np.random.default_rng(3)
        for space in "local", "global":
            child = model([Bone("r"), Bone("w", 0, (4, 0, 0))], [cube(rng, 1, (6, 0, 0), (4, 1, 1))],
                          track(1, "rotation", (0, (0, 0, 0)), (1, (0, 0, 30)), (2, (0, 0, 0)), space=space))
            parent = model([Bone("r"), Bone("hand", 0, (0, 10, 0))], [cube(rng, 0, (0, 5, 0), (4, 4, 4))])
            ir.attach(parent, child, "hand", rotation=(0, 90, 0))
            pose = ir.build_motions(parent)[0].sample(np.array([0.]))[0]
            at = [b.name for b in parent.bones].index("attachment/w")
            np.testing.assert_allclose(pose[0, at, :, :3], encode.rotation((0, 90, 0)), atol=1e-9)

    def test_catmullrom_beside_a_key_with_two_values(self):
        """Blockbench leaves out the neighbour behind such a key. Values from its getCatmullromLerp."""
        rows = [(0, (0, 0, 0)), (1, (1, 0, 0)), (2, (4, 0, 0), (-4, 0, 0)), (3, (0, 0, 0))]
        t = Track(0, "position", keys(rows, "catmullrom"))
        np.testing.assert_allclose(t.sample(np.array([1, 1.5]))[:, 0], [1, 2.5625], atol=1e-6)

    def test_zero_scale_on_one_axis_is_reported(self):
        rng = np.random.default_rng(1)
        for k in 0, .001:
            m = model([Bone("r"), Bone("b", 0, (0, 8, 0))], [cube(rng, 0, (0, 0, 0), (10, 2, 10)), cube(rng, 1, (0, 8, 0), (4, 4, 4))],
                      track(1, "scale", (0, (1, k, 1))))
            e = Encoded(m)
            self.assertEqual(any("0.001" in w for w in e.report["warnings"]), k == 0)
            self.assertEqual(e.decoded(0, np.zeros(1))[1].tolist(), [[True, k > 0]])

    def test_deep_variables_are_refused(self):
        text = ["v.a0 = q.anim_time"] + [f"v.a{i + 1} = {'(' * 7}v.a{i}{'+1)' * 7}" for i in range(240)]
        with warnings.catch_warnings():
            warnings.simplefilter("ignore")
            with self.assertRaises(ValueError):
                molang.component("v.a240", {}, molang.placeholders("\n".join(text), {}))


class Files(test_ir.Folder):
    def test_box_uv_of_decimal_sizes(self):
        """5.6 - 2.6 is a little less than 3."""
        self.assertLess(5.6 - 2.6, 3)
        element = {k: v for k, v in test_ir.cube(box_uv=True, uv_offset=[0, 0], to=[5.6, 5.6, 5.6]).items() if k != "faces"}
        element["from"] = [2.6, 2.6, 2.6]
        m = self.load(test_ir.project([element]))
        want = gecko.box_uv([0, 0], [3, 3, 3], False)
        self.assertEqual(sorted(tuple(f.uv) for f in m.cubes[0].faces), sorted(tuple(map(float, f["uv"])) for f in want.values()))

    def test_broken_clip_matters_only_when_selected(self):
        good = test_ir.clip(test_ir.frame("position", 0, 1), test_ir.frame("position", 1, 2))
        for broken in {"animators": []}, {"animators": {"g": []}}, {"animators": {"g": {"name": "body", "type": "bone", "keyframes": [7]}}}:
            with self.subTest(broken):
                doc = test_ir.project(animations=[good, {"name": "bad", "length": 1, "loop": "loop", **broken}])
                m = self.load(doc)
                self.assertEqual(ir.build_motions(m, {"animation": "idle"})[0].period, 1)
                if m.clips["bad"].error:
                    with self.assertRaises(ValueError):
                        ir.build_motions(m, {"animation": "bad"})

    def test_smooth_key_behind_the_end_does_not_lengthen_the_clip(self):
        """Blockbench keeps the declared length. Such a key only shapes the curve before the end."""
        rows = (0, 0), (.5, 4), (1, 0), (1.25, 4)
        for length, want in (1, 1), (0, 1.25):
            m = self.load(test_ir.project(animations=[test_ir.clip(*(test_ir.frame("position", t, x, mode="catmullrom") for t, x in rows), length=length)]))
            self.assertEqual(ir.build_motions(m)[0].period, want)
            frames = {str(t): {"post": [x, 0, 0], "lerp_mode": "catmullrom"} for t, x in rows}
            data = {"loop": True, "bones": {"arm": {"position": frames}}, **({"animation_length": length} if length else {})}
            self.assertEqual(gecko.clip(data, "idle", {"arm": [0]}, {}, {}).length, want)

    def test_very_short_outfit_clip(self):
        """The shader divides by the length in hundredths of a second."""
        path = self.write("cap.bbmodel", test_ir.project(animations=[test_ir.clip(
            test_ir.frame("rotation", 0, 0), test_ir.frame("rotation", .004, 90), length=.004)]))
        data, _ = wardrobe.convert(path, {"attach": "head", "animation": "idle"})
        frames, low, high = Image.open(io.BytesIO(data)).getpixel((3, 0))[:3]
        self.assertGreater(frames, 1)
        self.assertGreater(low + 256 * high, 0)


if __name__ == "__main__":
    unittest.main()
