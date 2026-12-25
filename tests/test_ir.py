"""Scene parsing and pose evaluation: analytic checks, no game files needed."""

import base64
import io
import json
import math
import sys
import tempfile
import unittest
from pathlib import Path

import numpy as np
from PIL import Image

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / "pack"))

import bb  # noqa: E402
import gecko  # noqa: E402
import ir  # noqa: E402
import molang  # noqa: E402
import wardrobe  # noqa: E402
from ir import Bone, Clip, Key, Layer, Locator, Model, Track  # noqa: E402

SIDES = ("north", "east", "south", "west", "up", "down")


def png(width=16, height=16):
    buf = io.BytesIO()
    im = Image.new("RGBA", (width, height))
    im.putdata([(x * 7 % 256, y * 5 % 256, (x ^ y) % 256, 255) for y in range(height) for x in range(width)])
    im.save(buf, "PNG")
    return buf.getvalue()


def texture(width=16, height=16, **extra):
    data = "data:image/png;base64," + base64.b64encode(png(width, height)).decode()
    return {"uuid": "t", "name": "t.png", "source": data, "uv_width": 16, "uv_height": 16, **extra}


def cube(uid="c", **extra):
    return {"uuid": uid, "name": uid, "type": "cube", "from": [0, 0, 0], "to": [2, 4, 6], "origin": [0, 0, 0],
            "rotation": [0, 0, 0], "faces": {s: {"uv": [0, 0, 8, 4], "texture": 0} for s in SIDES}, **extra}


def project(elements=None, outliner=None, groups=(), animations=(), version="5.0", textures=None, **extra):
    elements = [cube()] if elements is None else elements
    if outliner is None:
        outliner = [{"uuid": "g", "children": [e["uuid"] for e in elements]}]
        groups = groups or [{"uuid": "g", "name": "body", "origin": [1, 2, 3], "rotation": [0, 0, 0]}]
    return {"meta": {"format_version": version, "model_format": "free"}, "resolution": {"width": 16, "height": 16},
            "elements": elements, "groups": list(groups), "outliner": outliner,
            "textures": textures or [texture()], "animations": list(animations), **extra}


def frame(channel, time, x, y=0, z=0, mode="linear", post=None, **extra):
    points = [dict(zip("xyz", (x, y, z)))] + ([dict(zip("xyz", post))] if post else [])
    return {"channel": channel, "time": time, "interpolation": mode, "data_points": points, **extra}


def clip(*frames, name="idle", length=1, loop="loop", uid="g", **extra):
    return {"name": name, "length": length, "loop": loop,
            "animators": {uid: {"name": "body", "type": "bone", "keyframes": list(frames), **extra}}}


def points(matrices, p):
    return np.einsum("...ij,j->...i", matrices[..., :3], np.asarray(p, float)) + matrices[..., 3]


def track(channel, *keys, bone=0, **extra):
    return Track(bone, channel, [k if isinstance(k, Key) else Key(k[0], k[1], k[1], *k[2:]) for k in keys], **extra)


class Folder(unittest.TestCase):
    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.dir = Path(folder.name)

    def write(self, name, doc):
        path = self.dir / name
        path.write_bytes(doc if isinstance(doc, bytes) else json.dumps(doc).encode())
        return path

    def load(self, doc, options=None, name="m.bbmodel"):
        return bb.load(self.write(name, doc), options)

    def motion(self, doc, options=None):
        model = self.load(doc, options)
        return model, ir.build_motions(model, options)[0]


class Rotations(unittest.TestCase):
    def test_matrix_quaternion_and_euler_agree(self):
        angles = np.random.default_rng(1).uniform(-170, 170, (200, 3))
        x, y, z = np.radians(angles[0])
        rx = np.array([[1, 0, 0], [0, math.cos(x), -math.sin(x)], [0, math.sin(x), math.cos(x)]])
        ry = np.array([[math.cos(y), 0, math.sin(y)], [0, 1, 0], [-math.sin(y), 0, math.cos(y)]])
        rz = np.array([[math.cos(z), -math.sin(z), 0], [math.sin(z), math.cos(z), 0], [0, 0, 1]])
        m = ir.rotation_matrix(angles)
        np.testing.assert_allclose(m[0], rz @ ry @ rx, atol=1e-12)
        np.testing.assert_allclose(ir.quaternion_matrix(ir.quaternion(angles)), m, atol=1e-12)
        np.testing.assert_allclose(ir.rotation_matrix(ir.euler(m)), m, atol=1e-9)
        lock = ir.rotation_matrix([20, 90, 50])
        np.testing.assert_allclose(ir.rotation_matrix(ir.euler(lock)), lock, atol=1e-6)

    def test_slerp_is_constant_speed(self):
        a, b = ir.quaternion([0, 0, 0]), ir.quaternion([0, 0, 120])
        q = ir.slerp(np.tile(a, (5, 1)), np.tile(-b, (5, 1)), np.linspace(0, 1, 5))
        np.testing.assert_allclose(ir.euler(ir.quaternion_matrix(q))[:, 2], [0, 30, 60, 90, 120], atol=1e-9)


class Curves(unittest.TestCase):
    t = np.linspace(0, 1, 101)

    def value(self, *keys, **extra):
        return track("position", *keys, **extra).sample(self.t)[:, 0]

    def test_linear_step_and_outside(self):
        t = track("position", (1, (2, 4, 6)), (3, (4, 0, 6), "step"), (5, (9, 9, 9)))
        np.testing.assert_allclose(t.sample([0, 1, 2, 3, 4.999, 5, 8]),
                                   [[2, 4, 6], [2, 4, 6], [3, 2, 6], [4, 0, 6], [4, 0, 6], [9, 9, 9], [9, 9, 9]])

    def test_pre_and_post_values(self):
        t = track("position", Key(0, (1, 1, 1), (2, 2, 2)), Key(1, (4, 4, 4), (0, 0, 0)))
        np.testing.assert_allclose(t.sample([-1, 0, .5, 1 - 1e-6, 1])[:, 0], [1, 2, 3, 4, 0], atol=1e-5)
        self.assertEqual(t.jumps(1), ([1.0], True, True))

    def test_catmullrom_uniform_and_wrapped(self):
        keys = [(i, (v, 0, 0), "catmullrom") for i, v in enumerate((0, 2, 1, 5, 0))]
        got = track("position", *keys).sample([.5, 1.5, 3.5])[:, 0]
        v = [0, 0, 2, 1, 5, 0, 0]

        def mid(i):
            a, b, c, d = v[i:i + 4]
            return (-a + 9 * b + 9 * c - d) / 16
        np.testing.assert_allclose(got, [mid(0), mid(1), mid(3)])
        # A looping clip uses the second last and the second key as outer neighbours.
        got = track("position", *keys, wrap=True).sample([.5, 3.5])[:, 0]
        np.testing.assert_allclose(got, [(-5 + 9 * 0 + 9 * 2 - 1) / 16, (-1 + 9 * 5 + 9 * 0 - 2) / 16])

    def test_bezier_matches_sampled_curve(self):
        right, left = ((.3, .9, 5), (2, 0, 0)), ((-.5, -.2, -9), (-1, 4, 0))
        t = track("position", Key(0, (0, 0, 0), (0, 0, 0), "bezier", right=right), Key(1, (1, 1, 1), (1, 1, 1), left=left))
        got = t.sample(self.t)
        s = np.linspace(0, 1, 20001)[:, None]
        d, u = np.clip(right[0], 0, 1), np.clip(left[0], -1, 0)
        x = 3 * (1 - s)**2 * s * d + 3 * (1 - s) * s * s * (1 + u) + s**3
        y = 3 * (1 - s)**2 * s * np.array(right[1]) + 3 * (1 - s) * s * s * (1 + np.array(left[1])) + s**3
        for axis in range(3):
            np.testing.assert_allclose(got[:, axis], np.interp(self.t, x[:, axis], y[:, axis]), atol=2e-4)
        third = ((1 / 3,) * 3, (1 / 3,) * 3)
        flat = track("position", Key(0, (0,) * 3, (0,) * 3, "bezier", right=third),
                     Key(1, (1,) * 3, (1,) * 3, left=((-1 / 3,) * 3, (-1 / 3,) * 3)))
        np.testing.assert_allclose(flat.sample(self.t)[:, 0], self.t, atol=1e-9)

    def test_gecko_easings_and_arguments(self):
        t = self.t
        ease = ir.eased
        for curve in ir.CURVES:
            for kind in ("in", "out", "inout"):
                got = ease(np.array([0.0, 1.0]), curve, kind)
                if curve not in ("step", "bounce"):
                    np.testing.assert_allclose(got, [0, 1], atol=1e-3)
        np.testing.assert_allclose(ease(t, "quad", "out"), 1 - (1 - t)**2)
        np.testing.assert_allclose(ease(t, "cubic", "inout")[[25, 75]], [.0625, .9375])
        np.testing.assert_allclose(ease(t, "back", "in", 2), t * t * ((2 * 1.70158 + 1) * t - 2 * 1.70158))
        np.testing.assert_allclose(ease(t, "elastic", "in", 3), 1 - np.cos(t * np.pi / 2)**3 * np.cos(3 * np.pi * t))
        n, x = .3, .7
        self.assertAlmostEqual(float(ease(x, "bounce", "in", n)), min(
            121 / 16 * x * x, 121 / 4 * n * (x - 6 / 11)**2 + 1 - n, 121 * n * n * (x - 9 / 11)**2 + 1 - n * n,
            484 * n**3 * (x - 10.5 / 11)**2 + 1 - n**3))
        np.testing.assert_allclose(ease(np.array([0, .24, .25, .6, .99, 1]), "step", "in", 4), [0, 0, .25, .5, .75, .75])
        steps = track("position", (0, (0, 0, 0), "ease", ("step", "in", 4)), (2, (4, 0, 0)))
        self.assertEqual(steps.jumps(4)[0], [.5, 1, 1.5, 2])

    def test_gecko_keys(self):
        scope = {"params": {}, "shared": {}, "speeds": []}
        keys = gecko.keyframes("rotation", {
            "0": [0, 0, 0], "1": {"vector": [10, 20, 30], "easing": "easeInBack", "easingArgs": [2]},
            "2": {"vector": [0, 0, 0], "lerp_mode": "step"}, "3": {"pre": [1, 1, 1], "post": [2, 2, 2]},
            "4": {"vector": [0, 0, 0], "easing": "step"}}, scope, notes := [])
        self.assertEqual([(k.mode, k.ease) for k in keys], [
            ("ease", ("back", "in", 2.0)), ("linear", ()), ("step", ()), ("ease", ("step", "in", None)), ("linear", ())])
        self.assertEqual((keys[1].post, keys[3].pre, keys[3].post), ((-10, -20, 30), (-1, -1, 1), (-2, -2, 2)))
        self.assertEqual(notes, [])


class Poses(unittest.TestCase):
    def model(self, *bones):
        return Model(bones=list(bones))

    def run_pose(self, model, *tracks, times=(0.0,), length=1.0):
        return ir.pose(model, [Layer(Clip("a", length, tracks=list(tracks)))], np.array(times), length)

    def test_hierarchy_with_shear_and_mirror(self):
        model = self.model(Bone("a", -1, (1, 2, 3), (10, 20, 30)), Bone("b", 0, (4, 0, 1), (0, 45, 0)))
        m, shown = self.run_pose(model, track("scale", (0, (2, 1, -.5))), track("position", (0, (1, 0, 0)), bone=1),
                                 track("rotation", (0, (0, 0, 90)), bone=1))

        def local(pivot, angles, offset, scale):
            basis = ir.rotation_matrix(angles) @ np.diag(scale)
            return lambda p: np.add(pivot, offset) + basis @ np.subtract(p, pivot)
        outer = local((1, 2, 3), (10, 20, 30), (0, 0, 0), (2, 1, -.5))
        inner = local((4, 0, 1), (0, 45, 90), (1, 0, 0), (1, 1, 1))
        for p in ((0, 0, 0), (1, 5, -3)):
            np.testing.assert_allclose(points(m[0, 1], p), outer(inner(p)), atol=1e-12)
        self.assertLess(np.linalg.det(m[0, 1, :, :3]), 0)
        self.assertTrue(shown.all())

    def test_zero_scale_and_visibility_inherit(self):
        model = self.model(Bone("a"), Bone("b", 0), Bone("c", 1))
        m, shown = self.run_pose(model, track("scale", (0, (1, 1, 1)), (1, (1, 0, 1)), bone=1),
                                 track("visible", (0, (1,) * 3, "step"), (.5, (0,) * 3, "step"), (.75, (1,) * 3)),
                                 times=(0, .5, .8, 1))
        self.assertEqual(shown.tolist(), [[True] * 3, [False] * 3, [True] * 3, [True, False, False]])
        self.assertTrue(np.isfinite(m).all())

    def test_global_rotation_ignores_parent_orientation(self):
        rest = (0, 30, 0)
        model = self.model(Bone("a", -1, (0, 0, 0), (0, 0, 40)), Bone("b", 0, (5, 0, 0), rest))
        parent = track("rotation", (0, (0, 0, 0)), (1, (70, 10, 0)))
        turn = track("rotation", (0, (0, 0, 0)), (1, (0, 60, 0)), bone=1, space="global")
        big = track("scale", (0, (2, 2, 2)))
        m, _ = self.run_pose(model, parent, turn, big, times=(0, .5, 1))
        for k, f in enumerate((0, .5, 1)):
            np.testing.assert_allclose(m[k, 1, :, :3] / 2, ir.rotation_matrix([0, 30 + 60 * f, 0]), atol=1e-12)
        # The pivot still follows the parent.
        np.testing.assert_allclose(points(m[2, 1], (5, 0, 0)), points(m[2, 0], (5, 0, 0)), atol=1e-12)

    def test_quaternion_track_keeps_rest_orientation(self):
        rest = np.array([20, 0, 10.])
        model = self.model(Bone("a", -1, (0, 0, 0), tuple(rest)))
        a, b = np.array([0, 0, 0.]), np.array([0, 170, 60.])
        m, _ = self.run_pose(model, track("rotation", (0, tuple(a)), (1, tuple(b)), quaternion=True), times=(0, .4, 1))
        base = ir.rotation_matrix(rest)
        want = ir.quaternion_matrix(ir.slerp(ir.quaternion(a)[None], ir.quaternion(b)[None], np.array([.4])))
        for k, r in enumerate((np.eye(3), want[0], ir.rotation_matrix(b))):
            np.testing.assert_allclose(m[k, 0, :, :3], base @ r, atol=1e-9)

    def test_layers_and_blend_modes(self):
        model = self.model(Bone("a", -1, (0, 0, 0), (0, 0, 10)))
        model.clips = {
            "main": Clip("main", 1, tracks=[track("rotation", (0, (0, 0, 20))), track("scale", (0, (2, 2, 2)))]),
            "extra": Clip("extra", .5, tracks=[track("rotation", (0, (0, 0, 0)), (.5, (0, 0, 40))),
                                               track("scale", (0, (3, 1, 1)))])}

        def angle(options, t):
            m = ir.build_motions(model, {"animation": "main", **options})[0].sample(np.array([t]))[0][0, 0, :, :3]
            size = np.linalg.norm(m, axis=0)
            return round(math.degrees(math.atan2(m[1, 0], m[0, 0])), 6), size.round(6).tolist()
        self.assertEqual(angle({}, .25), (30, [2, 2, 2]))
        self.assertEqual(angle({"layers": ["extra"]}, .75), (50, [6, 2, 2]))
        self.assertEqual(angle({"blend": [{"animation": "extra", "weight": .5}]}, .25), (40, [4, 2, 2]))
        self.assertEqual(angle({"blend": [{"animation": "extra", "mode": "override"}]}, .25), (30, [3, 1, 1]))
        self.assertEqual(angle({"blend": [{"animation": "extra", "mode": "override", "weight": .5}]}, .25),
                         (30, [2.5, 1.5, 1.5]))
        self.assertEqual(angle({"blend": [{"animation": "extra", "speed": .5, "offset": .125}]}, .25)[0], 50)
        motion = ir.build_motions(model, {"animation": "main", "layers": ["extra"]})[0]
        self.assertEqual(motion.breaks, (.5,))  # The shorter layer restarts inside the period
        with self.assertRaisesRegex(ValueError, "blend"):
            ir.build_motions(model, {"blend": [{"animation": "none"}]})

    def test_breaks_and_loop_end(self):
        model = self.model(Bone("a"))
        model.clips = {"a": Clip("a", 2, "once", [track("position", (0, (0, 0, 0), "step"), (1, (5, 0, 0), "step"),
                                                        (1.5, (5, 0, 0)), (2, (5, 0, 0)))]),
                       "b": Clip("b", 1, "hold", [track("position", (0, (0, 0, 0), "step"), (1, (7, 0, 0)))])}
        self.assertEqual(ir.build_motions(model, {"animation": "a"})[0].breaks, (1.0,))
        loop = ir.build_motions(model, {"animation": "b"})[0]
        self.assertEqual((loop.mode, loop.breaks, loop.sample(np.array([1.0]))[0][0, 0, 0, 3]), ("loop", (), 0))
        hold = ir.build_motions(model, {"animation": "b", "loop_mode": "hold"})[0]
        self.assertEqual((hold.mode, hold.breaks, hold.sample(np.array([1.0, 9]))[0][:, 0, 0, 3].tolist()),
                         ("hold", (1.0,), [7, 7]))

    def test_expression_jumps_are_found(self):
        expr = molang.component("q.anim_time < 0.3 ? 0 : 5 + math.sin(q.anim_time*90)", {})
        t = track("position", (0, (expr, 0, 0)))
        self.assertEqual([round(v, 6) for v in t.jumps(1)[0]], [.3])
        smooth = track("rotation", (0, (molang.component("math.sin(q.anim_time*3600)*90", {}), 0, 0)))
        self.assertEqual(smooth.jumps(1)[0], [])

    def test_motion_list(self):
        model = self.model(Bone("a"))
        for name, mode in (("idle", "loop"), ("hit", "once"), ("die", "hold")):
            model.clips[name] = Clip(name, 1, mode, [track("rotation", (0, (0, 0, 0)), (1, (0, 0, 9)))])
        got = ir.build_motions(model, {"animations": "all"})
        self.assertEqual([(m.name, m.mode) for m in got], [("idle", "loop"), ("hit", "once"), ("die", "hold")])
        got = ir.build_motions(model, {"animation": "hit", "animations": ["die", {"animation": "idle", "duration": 3}]})
        self.assertEqual([(m.name, m.mode, m.period) for m in got], [("hit", "loop", 1), ("die", "hold", 1), ("idle", "loop", 3)])
        self.assertIn("预览将循环播放该动作", model.warnings)
        self.assertEqual(ir.build_motions(model, {"animation": "static"})[0].period, 0)
        with self.assertRaisesRegex(ValueError, "未找到动作"):
            ir.build_motions(model, {"animations": ["nope"]})
        model.clips["bad"] = Clip("bad", 0, error="坏数据")
        ir.build_motions(model)
        with self.assertRaisesRegex(ValueError, "坏数据"):
            ir.build_motions(model, {"animation": "bad"})


class Expressions(unittest.TestCase):
    def run_expr(self, text, t=0.0, params=None, **extra):
        value = molang.component(text, params or {}, **extra)
        return value if isinstance(value, float) else value.at(t)

    def test_vector_equals_scalar(self):
        t = np.linspace(0, 3, 61)
        for text in ("math.sin(q.anim_time*90)*2+1", "q.anim_time > 1 && q.anim_time < 2 ? 3 : -q.anim_time",
                     "t.a = q.anim_time*2; v.b = t.a % 1.5; return v.b * v.b;", "math.ease_in_out_back(0, 4, q.life_time/3)",
                     "math.lerprotate(10, 350, q.anim_time/3) + math.min_angle(q.anim_time*400)", "!(q.anim_time>1) || 0",
                     "math.ease_out_bounce(1,2,q.anim_time/3)+math.ease_in_elastic(0,1,q.anim_time/3)", "q.time_stamp"):
            expr = molang.component(text, {})
            np.testing.assert_allclose(expr.at(t), [expr.at(float(x)) for x in t], atol=1e-12, err_msg=text)

    def test_functions_and_constants(self):
        for text, want in {"1+2*3": 7, "-2*3": -6, "(1+2)*3": 9, "math.round(2.5)": 3, "math.copy_sign(3,-2)": -3,
                           "math.sign(-4)": -1, "math.inverse_lerp(2,6,3)": .25, "math.hermite_blend(0.5)": .5,
                           "math.ease_in_quad(0,10,0.5)": 2.5, "math.ease_out_quad(0,10,0.5)": 7.5, "v.x ?? 4": 4,
                           "(v.x ?? 4) + v.k": 9, "v.k ?? 4": 5, "query.delta_time": .05, "math.mod(7,4)": 3,
                           "math.clamp(9,0,5)": 5, "1 ? 2 : 3": 2, "0 ? 2": 0, "": 0}.items():
            self.assertAlmostEqual(self.run_expr(text, params={"variable.k": 5.0}), want, msg=text)

    def test_random_is_repeatable(self):
        notes = []
        a = [self.run_expr("math.random(2,4)", params={"#seed": s}, notes=notes) for s in (0, 0, 1)]
        self.assertEqual(a[0], a[1])
        self.assertNotEqual(a[0], a[2])
        self.assertTrue(all(2 <= v <= 4 for v in a) and len(notes) == 1)
        self.assertIn(self.run_expr("math.random_integer(1,3)"), (1, 2, 3))
        self.assertTrue(5 <= self.run_expr("math.die_roll_integer(5,1,6)") <= 30)

    def test_failures_are_local(self):
        t = np.array([0, .5, 1, 2])
        got = molang.component("1/(q.anim_time-1)", {}).at(t)
        self.assertEqual(np.isnan(got).tolist(), [False, False, True, False])
        safe = molang.component("q.anim_time==1 ? 7 : 1/(q.anim_time-1)", {}).at(t)
        np.testing.assert_allclose(safe, [-1, -2, 7, 1])
        model = Model(bones=[Bone("a")], clips={"idle": Clip("idle", 2, tracks=[
            track("scale", (0, (molang.component("math.sqrt(q.anim_time-1)", {}), 2, 2)), label="s")])})
        m, _ = ir.build_motions(model)[0].sample(np.array([0, 2.]))
        np.testing.assert_allclose(m[:, 0, 0, 0], [1, 1])
        np.testing.assert_allclose(m[:, 0, 1, 1], [1, 2])
        self.assertTrue(any("采样失败" in w for w in model.warnings))

    def test_limits(self):
        for text in ("loop(10,{v.x=1})", "math.sin(1,2)", "query.foo", "1+", "(" * 40 + "1" + ")" * 40, "1+" * 600 + "1",
                     "this", "1 2", "math.nope(1)", "'a'==1", "q.x = 1; 2", "1/0", "math.die_roll(9999,0,1)"):
            with self.assertRaisesRegex(ValueError, "Molang", msg=text):
                molang.component(text, {})
        deep = {}
        molang.component("v.a0 = q.anim_time;", {}, deep)
        for i in range(60):
            molang.component(f"v.a{i + 1} = v.a{i} + v.a{i} - v.a{i};", {}, deep)
        self.assertAlmostEqual(molang.component("v.a60", {}, deep).at(2.0), 2)

    def test_shared_variables(self):
        data = {"loop": True, "animation_length": 1, "bones": {
            "a": {"rotation": ["v.w = math.sin(q.anim_time*90); return v.w*10;", 0, 0], "position": ["v.w*2", "v.none", 0]},
            "b": {"position": ["v.w*2", 0, 0]}}}
        out = gecko.clip(data, "x", {"a": [0], "b": [1]}, {}, {})
        self.assertEqual([(t.bone, t.channel) for t in out.tracks], [(0, "rotation"), (1, "position")])
        self.assertAlmostEqual(out.tracks[1].sample([1.0])[0, 0], -2)
        self.assertTrue(any("v.none" in w for w in out.warnings))


class Blockbench(Folder):
    def test_cube_faces_and_rest_pose(self):
        el = cube(inflate=.5, rotation=[0, 90, 0], light_emission=15)
        el["faces"]["up"] = {"uv": [4, 2, 0, 0], "texture": 0, "rotation": 270}
        el["faces"]["down"]["texture"] = None
        model, motion = self.motion(project([el], textures=[texture(32, 32)]))
        c = model.cubes[0]
        self.assertEqual((c.lo, c.hi, c.emissive, model.bones[c.bone].name), ((-.5, -.5, -.5), (2.5, 4.5, 6.5), True, "body"))
        self.assertEqual((c.faces[0].uv, c.faces[2].uv, c.faces[2].rotation, c.faces[3]), ((0, 0, 16, 8), (8, 4, 0, 0), 3, None))
        np.testing.assert_allclose(points(ir.cube_matrix(c), (0, 0, 6)), (6, 0, 0), atol=1e-12)
        self.assertEqual((motion.period, motion.mode, motion.name), (0, "loop", "static"))
        self.assertTrue(motion.sample(np.zeros(1))[1].all())

    def test_keyframe_signs_follow_format_version(self):
        frames = [frame("rotation", 0, 10, 20, 30), frame("position", 0, 1, 2, 3)]
        for version, options, rotation, position in (("5.0", {}, (10, 20, 30), (1, 2, 3)),
                                                     ("4.10", {}, (-10, -20, 30), (-1, 2, 3)),
                                                     ("4.10", {"raw_keyframes": True}, (10, 20, 30), (1, 2, 3))):
            model = self.load(project(animations=[clip(*frames)], version=version), options)
            got = {t.channel: t.sample([0.0])[0].tolist() for t in model.clips["idle"].tracks}
            self.assertEqual(got, {"rotation": list(rotation), "position": list(position)})

    def test_visibility_setting(self):
        """Keys from the settings hide a bone with everything below it, and switch at their exact time."""
        groups = [{"uuid": "g", "name": "body", "origin": [0, 0, 0], "rotation": [0, 0, 0]}, {"uuid": "h", "name": "hat", "origin": [0, 0, 0], "rotation": [0, 0, 0]}]
        doc = project([cube("c"), cube("d")], [{"uuid": "g", "children": ["c", {"uuid": "h", "children": ["d"]}]}], groups, [clip(frame("rotation", 0, 5))])
        model = self.load(doc, {"visibility": {"idle": {"body": {"0.75": False, "0": True}, "hat": {"0": False, "0.25": True}}}})
        motion = ir.build_motion(model, {"animation": "idle"})
        shown = motion.sample(np.array([0, .2499, .25, .7499, .75, .9]))[1]
        names = [b.name for b in model.bones]
        self.assertEqual(shown[:, names.index("body")].tolist(), [True] * 4 + [False] * 2)
        self.assertEqual(shown[:, names.index("hat")].tolist(), [False, False, True, True, False, False])
        self.assertEqual([round(t, 6) for t in motion.breaks if 0 < t < 1], [.25, .75])
        for pattern, rows in {"未找到动作": {"run": {}}, "不存在或重名": {"idle": {"arm": {"0": True}}}, "true/false": {"idle": {"hat": {"0": 1}}},
                              "0–1 秒": {"idle": {"hat": {"2": True}}}, "数值": {"idle": {"hat": {"x": True}}}}.items():
            with self.subTest(pattern), self.assertRaisesRegex(ValueError, pattern):
                self.load(doc, {"visibility": rows})

    def test_settings_of_other_formats_are_reported(self):
        self.assertTrue(any("texture 只用于" in w for w in self.load(project(), {"texture": "x.png"}).warnings))

    def test_segments_bezier_and_pre_post(self):
        self.assertEqual([bb.segment(a, b, False) for a, b in (
            ("linear", "step"), ("step", "bezier"), ("linear", "catmullrom"), ("bezier", "step"), ("linear", "bezier"))],
            ["linear", "step", "catmullrom", "bezier", "bezier"])
        frames = [frame("position", 0, 0, mode="bezier", bezier_right_time=[.4] * 3, bezier_right_value=[3, 0, 0],
                        bezier_left_time=[-.1] * 3, bezier_left_value=[0] * 3), frame("position", 1, 2, post=(5, 0, 0))]
        model = self.load(project(animations=[clip(*frames)]))
        t = model.clips["idle"].tracks[0]
        s = .5
        x, y = 3 * .125 * .4 + 3 * .125 + .125, 3 * .125 * 3 + 3 * .125 * 2 + .125 * 2
        np.testing.assert_allclose(t.sample([x])[0, 0], y, atol=1e-9)
        self.assertEqual((s, t.sample([1.0])[0, 0]), (.5, 5))
        flipped = self.load(project(animations=[clip(*frames)], version="4.9")).clips["idle"].tracks[0]
        np.testing.assert_allclose(flipped.sample([x])[0, 0], -y, atol=1e-9)

    def test_global_and_quaternion_flags(self):
        model = self.load(project(animations=[clip(frame("position", 0, 1), rotation_global=True),
                                              clip(frame("rotation", 0, 1), name="q", quaternion_interpolation=True)]))
        self.assertEqual({(t.channel, t.space) for t in model.clips["idle"].tracks}, {("position", "local"), ("rotation", "global")})
        self.assertTrue(model.clips["q"].tracks[0].quaternion)

    def test_rescale_and_stretch(self):
        el = cube(rotation=[0, 0, 45], origin=[1, 2, 0], rescale=True, stretch=[1, 2, 1], **{"from": [0, 0, 0], "to": [2, 4, 2]})
        c = self.load(project([el])).cubes[0]
        k = math.sqrt(2)
        np.testing.assert_allclose((c.lo, c.hi), ((1 - k, 2 - 4 * k, 0), (1 + k, 2 + 4 * k, 2)), atol=1e-12)

    def test_mesh_conversion(self):
        mesh = {"uuid": "m", "name": "leaf", "type": "mesh", "origin": [5, 0, 0], "rotation": [0, 0, 90],
                "vertices": {"a": [0, 0, 0], "b": [2, 0, 0], "c": [2, 2, 0], "d": [0, 2, 0], "e": [0, 0, 4]},
                "faces": {"quad": {"vertices": ["a", "c", "b", "d"], "texture": 0,
                                   "uv": {"a": [0, 0], "b": [8, 0], "c": [8, 8], "d": [0, 20]}},
                          "tri": {"vertices": ["a", "b", "e"], "texture": 0, "uv": {k: [1, 1] for k in "abe"}},
                          "edge": {"vertices": ["a", "b"], "texture": 0}, "bare": {"vertices": ["a", "b", "e"], "texture": False}}}
        model = self.load(project([mesh], textures=[texture(32, 32)]))
        self.assertEqual((len(model.triangles), len(model.cubes)), (3, 0))
        area = 0
        for tri in model.triangles[:2]:
            p = np.array(tri.points)
            area += np.linalg.norm(np.cross(p[1] - p[0], p[2] - p[0])) / 2
            self.assertEqual(tri.bone, 0)
            for q, uv in zip(tri.points, tri.uv):
                x, y = round(q[1]), round(5 - q[0])  # Undo the rest rotation
                self.assertEqual(uv, {(0, 0): (0, 0), (2, 0): (16, 0), (2, 2): (16, 16), (0, 2): (0, 32)}[x, y])
        self.assertAlmostEqual(area, 4)  # Crossed quad order was repaired
        self.assertTrue(any("没有贴图" in w for w in model.warnings) and any("越界" in w for w in model.warnings))

    def armature(self, weights):
        mesh = {"uuid": "mesh01", "name": "skin", "type": "mesh", "origin": [0, 0, 0], "rotation": [0, 0, 0],
                "vertices": {"a": [0, 6, 0], "b": [1, 6, 0], "c": [0, 7, 0]},
                "faces": {"f": {"vertices": ["a", "b", "c"], "texture": 0, "uv": {k: [0, 0] for k in "abc"}}}}
        bones = [{"uuid": "b1", "name": "low", "type": "armature_bone", "origin": [0, 4, 0], "rotation": [0, 0, 90],
                  "vertex_weights": weights[0]},
                 {"uuid": "b2", "name": "high", "type": "armature_bone", "origin": [0, 2, 0], "rotation": [0, 0, 0],
                  "vertex_weights": weights[1]}]
        return project([{"uuid": "arm", "name": "arm", "type": "armature"}, *bones, mesh], [
            {"uuid": "arm", "children": [{"uuid": "b1", "children": [{"uuid": "b2", "children": []}]}, "mesh01"]}],
            animations=[clip(frame("rotation", 0, 0, 0, 90), uid="b2")])

    def test_rigid_armature_and_blended_weights(self):
        model, motion = self.motion(self.armature(({}, {"mesh01:a": 1, "b": .5, "c": 1})))
        tri = model.triangles[0]
        self.assertEqual(model.bones[tri.bone].name, "high")
        np.testing.assert_allclose(points(ir.rest(model)[tri.bone], tri.points[1]), (1, 6, 0), atol=1e-12)
        # Bone "high" rests at (-2, 4, 0) in model space and turns by 90 degrees around it.
        got = points(motion.sample(np.zeros(1))[0][0, tri.bone], tri.points[1])
        np.testing.assert_allclose(got, (-4, 7, 0), atol=1e-9)
        for weights in (({"a": .5}, {"a": .5, "b": 1, "c": 1}), ({"a": 1}, {"b": 1, "c": 1})):
            with self.assertRaisesRegex(ValueError, "skin"):
                self.load(self.armature(weights))

    def test_locators_and_unsupported_elements(self):
        spot = {"uuid": "l", "name": "tip", "type": "locator", "position": [1, 2, 3], "rotation": [0, 90, 0]}
        model = self.load(project([cube(), spot]))
        self.assertEqual((model.locators, model.warnings), ([Locator("tip", 0, (1, 2, 3), (0, 90, 0))], []))
        with self.assertRaisesRegex(ValueError, "spline 元素 rope"):
            self.load(project([cube(), {"uuid": "s", "name": "rope", "type": "spline"}]))
        turned = cube()
        turned["faces"]["up"]["rotation"] = 45
        with self.assertRaisesRegex(ValueError, "90°"):
            self.load(project([turned]))

    def test_hidden_parts_and_missing_bones(self):
        groups = [{"uuid": "g", "name": "body", "origin": [0, 0, 0]}, {"uuid": "h", "name": "off", "visibility": False}]
        tree = [{"uuid": "g", "children": ["c", {"uuid": "h", "children": ["d"]}]}]
        doc = project([cube(), cube("d")], tree, groups, [clip(frame("rotation", 0, 5), uid="h"),
                                                          clip(frame("rotation", 0, 5), uid="lost", name="x")])
        doc["animations"][1]["animators"]["lost"]["name"] = "lost"
        model = self.load(doc)
        self.assertEqual((len(model.cubes), model.clips["idle"].warnings, model.clips["x"].tracks), (1, [], []))
        self.assertTrue(any("lost" in w for w in model.clips["x"].warnings))

    def test_flipbook_textures(self):
        t = self.load(project(textures=[texture(16, 48, fps=5)])).textures[0]
        self.assertEqual((t.frames, t.fps, t.image.size), (3, 5, (16, 48)))
        doc = project(textures=[texture(32, 128, frame_time=4, frame_order_type="back_and_forth")])
        doc["textures"][0]["uv_height"] = 8
        doc["meta"]["model_format"] = "free"
        model = self.load(doc)
        self.assertEqual((model.textures[0].frames, model.textures[0].fps), (14, 5))
        self.assertEqual(model.cubes[0].faces[0].uv, (0, 0, 16, 8))
        plain = {**texture(), "source": "", "name": "strip.png"}
        self.write("strip.png", png(16, 64))
        self.write("strip.png.mcmeta", {"animation": {"frametime": 2, "frames": [3, {"index": 0, "time": 4}]}})
        t = self.load(project(textures=[plain])).textures[0]
        self.assertEqual((t.frames, t.fps), (3, 10))
        source = Image.open(self.dir / "strip.png").convert("RGBA")
        self.assertEqual(t.image.crop((0, 0, 16, 16)).tobytes(), source.crop((0, 48, 16, 64)).tobytes())

    def test_variable_placeholders(self):
        doc = project(animations=[clip(frame("position", 0, "v.speed + q.bob"))])
        doc["animation_variable_placeholders"] = "v.speed = 3\nquery.bob = math.sin(q.anim_time*90)\n"
        model = self.load(doc, {"molang": {"variable.speed": 4}})
        self.assertAlmostEqual(model.clips["idle"].tracks[0].sample([1.0])[0, 0], 5)


class Bedrock(Folder):
    def test_geometry_and_animation(self):
        self.write("pet.png", png(16, 16))
        self.write("pet.animation.json", {"animations": {"animation.pet.idle": {
            "loop": "hold_on_last_frame", "bones": {"tail": {"rotation": {"0": [0, 0, 0], "1": [90, 0, 0]}}, "none": {}}}}})
        path = self.write("pet.geo.json", {"format_version": "1.12.0", "minecraft:geometry": [{
            "description": {"identifier": "geometry.pet", "texture_width": 16, "texture_height": 16}, "bones": [
                {"name": "tail", "parent": "body", "pivot": [2, 1, 0], "locators": {"end": [2, 1, 9]}},
                {"name": "body", "pivot": [0, 0, 0], "cubes": [{"origin": [1, 0, 0], "size": [2, 3, 4], "uv": [0, 0]}]}]}]})
        model = bb.load(path, {})
        self.assertEqual((model.cubes[0].lo, model.cubes[0].hi), ((-3, 0, 0), (-1, 3, 4)))
        self.assertEqual([b.name for b in model.bones], ["body", "tail"])
        self.assertEqual(model.locators[0], Locator("end", 1, (-2, 1, 9), (0, 0, 0)))
        motion = ir.build_motions(model, {"loop_mode": "hold"})[0]
        end = points(motion.sample(np.array([5.0]))[0][0, 1], (-2, 1, 9))
        np.testing.assert_allclose(end, (-2, 10, 0), atol=1e-9)
        self.assertEqual((motion.period, motion.mode, model.clips["animation.pet.idle"].mode), (1, "hold", "hold"))
        self.assertTrue(any("none" in w for w in model.warnings))


class Courier(unittest.TestCase):
    def test_motion_matches_its_formula(self):
        model = bb.load(ROOT / "pack/courier.json")
        motion = ir.build_motions(model)[0]
        times = np.linspace(0, 2.4, 25)
        m, shown = motion.sample(times)
        self.assertEqual((motion.period, motion.breaks, len(model.cubes), shown.all()), (2.4, (), 68, True))
        for t, row in zip(times, m):
            beat = t * math.tau / 2.4
            swing, bob = .39 + .44 * math.sin(2 * beat), .32 * math.sin(beat)
            np.testing.assert_allclose(points(row[0], (1, 2, 3)), (1, 2 + bob, 3), atol=1e-12)
            for bone, sign in ((1, -1), (2, 1)):
                c, s = math.cos(sign * swing), math.sin(sign * swing)
                x, y = 7 * sign - 3 * sign, .25 + .5
                want = (3 * sign + c * x - s * y, -.5 + bob + s * x + c * y, -.6)
                np.testing.assert_allclose(points(row[bone], (7 * sign, .25, -.6)), want, atol=1e-12)


class Attachments(Folder):
    def test_child_keeps_moving_on_its_mount(self):
        spot = {"uuid": "l", "name": "hand", "type": "locator", "position": [4, 0, 0], "rotation": [0, 0, 90]}
        host = project([cube(), spot], animations=[clip(frame("rotation", 0, 0), frame("rotation", 1, 0, 0, 90))])
        child = project([cube("k", **{"from": [0, 0, 0], "to": [1, 1, 1]})],
                        animations=[clip(frame("position", 0, 0), frame("position", 2, 0, 4), length=2)])
        self.write("sword.bbmodel", child)
        options = {"attach": [{"file": "sword.bbmodel", "to": "hand", "position": [1, 0, 0], "scale": 2}]}
        model, motion = self.motion(host, options)
        self.assertEqual([b.name for b in model.bones], ["body", "sword", "sword/body"])
        self.assertEqual((len(model.textures), model.cubes[1].faces[0].texture, list(model.clips)), (2, 1, ["idle", "sword/idle"]))
        self.assertEqual(motion.period, 2)  # Two host cycles for one of the child
        lo = model.cubes[1].lo
        m = motion.sample(np.array([0, 1.5]))[0]
        # The mount is at (4, 1, 0): the offset runs along the locator's rotated X axis.
        np.testing.assert_allclose(points(m[0, 2], lo), (4, 1, 0), atol=1e-9)
        # After 1.5 s the child is 3*2 up its own axis, the host half through its second turn around (1, 2, 3).
        local, pivot = np.array([4 - 6, 1, 0]), np.array([1, 2, 3])
        np.testing.assert_allclose(points(m[1, 2], lo), pivot + ir.rotation_matrix([0, 0, 45]) @ (local - pivot), atol=1e-9)
        static = ir.build_motions(model, {"animation": "static"})[0]
        self.assertEqual((static.name, static.period), ("static", 2))
        with self.assertRaisesRegex(ValueError, "不存在"):
            self.load(host, {"attach": [{"file": "sword.bbmodel", "to": "foot"}]})

    def test_uneven_scale_uses_the_mount_bone(self):
        self.write("k.bbmodel", project([cube("k")]))
        model, motion = self.motion(project(), {"attach": [{"file": "k.bbmodel", "to": "body", "scale": [1, 2, -1]}]})
        m = motion.sample(np.zeros(1))[0][0]
        self.assertEqual(motion.period, 0)
        np.testing.assert_allclose(points(m[model.cubes[1].bone], model.cubes[1].hi), (1 + 2, 2 + 8, 3 - 6), atol=1e-9)

    def test_speed_is_fitted_to_the_host(self):
        host = Model(bones=[Bone("a")], clips={"idle": Clip("idle", 1, tracks=[track("rotation", (0, (0, 0, 0)), (1, (0, 9, 0)))])})
        child = Model(bones=[Bone("b")], clips={"idle": Clip("idle", 1.02, tracks=[track("rotation", (0, (0, 0, 0)), (1.02, (0, 9, 0)))])})
        motion = ir.build_motions(ir.attach(host, child, "a", name="k"))[0]
        self.assertEqual((motion.period, motion.breaks), (1, ()))
        self.assertTrue(any("倍速" in w for w in host.warnings))


class Wardrobe(Folder):
    def decode(self, data):
        px = Image.open(io.BytesIO(data)).load()

        def vector(k):
            a, b = px[k % 256, k // 256], px[(k + 1) % 256, (k + 1) // 256]
            return np.array([(a[i] * 256 + b[i] - 32768) / 512 for i in range(3)])
        return px, vector

    def test_tile_round_trip(self):
        path = self.write("cap.bbmodel", project(animations=[clip(frame("rotation", 0, 0), frame("rotation", 1, 0, 0, 90))]))
        data, meta = wardrobe.convert(path, {"attach": "head", "animation": "idle", "fps": 4, "scale": 2, "offset": [1, 0, 0]})
        px, vector = self.decode(data)
        self.assertEqual((px[0, 0][:3], px[1, 0][:3]), wardrobe.MAGIC)
        self.assertEqual((meta["frames"], meta["cubes"], meta["bindings"], meta["animation"]), (4, 1, {"head": 1}, "idle"))
        start = wardrobe.HEADER + wardrobe.FACE_STRIDE
        for f in range(4):
            k = start + f * (wardrobe.BOUNDS + wardrobe.POSE_STRIDE) + wardrobe.BOUNDS
            pivot = np.array([1, 2, 3])
            want = pivot + ir.rotation_matrix([0, 0, 22.5 * f]) @ (np.array([1, 2, 3]) - pivot)
            np.testing.assert_allclose(vector(k), want * 2 + [1, 0, 0], atol=1 / 512)
            np.testing.assert_allclose(vector(k + 2), (2, 4, 6), atol=1 / 512)
            np.testing.assert_allclose(vector(k + 4)[2] / 63, math.sin(math.radians(11.25 * f)), atol=1e-4)

    def test_quaternion_and_bindings(self):
        for angles in np.random.default_rng(2).uniform(-180, 180, (50, 3)):
            m = ir.rotation_matrix(angles)
            np.testing.assert_allclose(ir.quaternion_matrix(wardrobe.quaternion(m.T.tolist())), m, atol=1e-9)
        model = self.load(project())
        self.assertEqual(wardrobe.bindings(model, {"bind": {"body": "left_arm"}}), ["left_arm"])
        with self.assertRaisesRegex(ValueError, "不存在"):
            wardrobe.bindings(model, {"bind": {"wing": "body"}})

    def test_mirrored_scale_is_rejected(self):
        path = self.write("cap.bbmodel", project(animations=[clip(frame("scale", 0, -1, 1, 1))]))
        with self.assertRaisesRegex(ValueError, "镜像"):
            wardrobe.convert(path, {"attach": "head", "animation": "idle"})


if __name__ == "__main__":
    unittest.main()
