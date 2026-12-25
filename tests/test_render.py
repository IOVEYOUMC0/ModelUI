"""The real patched vanilla shaders on the GPU against the CPU ray tracer, in both carriers.

Needs the offscreen bench of tools/bench (LWJGL runtime, 26.3 client jar, a JDK and OpenGL 4.5).
"""

import math
import sys
import tempfile
import unittest
from dataclasses import replace
from pathlib import Path

import numpy as np
from PIL import Image

from reference import ROOT, ZOO, Gui, Scene, Tile, zoo

sys.path[:0] = [str(ROOT / "tools/bench")]

import display  # noqa: E402
import encode  # noqa: E402
import gl  # noqa: E402
import ir  # noqa: E402
import level  # noqa: E402
import make_pack  # noqa: E402
import world  # noqa: E402

EDGE = .004                 # Share of hit pixels which may differ, at least 3 per image
ATLAS = 1024
PLAIN = {"background": "transparent"}
SIZE = 128, 96              # World images
FOV = 60
JITTER = [(math.cos(a) * r, math.sin(a) * r) for r in (.2, .45) for a in np.arange(8) * math.pi / 4]


def missing():
    """Why the bench cannot run here, or None."""
    for path, name in ((gl.RUNTIMES / "1.21.11/runtime.json", "LWJGL 运行库"), (gl.JAR, "26.3 客户端"), (gl.JAVA / "javac.exe", "JDK")):
        if not path.is_file() and not path.with_suffix("").is_file():
            return f"缺少{name} {path}"
    return None


def inward(vertices):
    """Normals as vanilla bakes them: from the real winding of a quad, which faces into the proxy."""
    v = np.array(vertices, float).reshape(6, 4, -1)
    p = v[..., :3]
    n = np.cross(p[:, 1] - p[:, 0], p[:, 2] - p[:, 0])
    n *= np.sign((n * (p.mean((0, 1)) - p.mean(1))).sum(1))[:, None]
    v[..., -3:] = (n / np.linalg.norm(n, axis=1, keepdims=True))[:, None]
    return v.ravel().tolist()


class Subject:
    """One encoded model with its sprite place, source scene and item definition."""

    def __init__(self, name, model, options, glow):
        if glow:        # Unlit surfaces show their exact texture colour
            model = replace(model, cubes=[replace(c, emissive=True) for c in model.cubes], triangles=[replace(t, emissive=True) for t in model.triangles])
        self.name, self.model, self.options = name, model, {**PLAIN, **options}
        self.motions = ir.build_motions(model, self.options)
        self.image, self.report, self.space = encode.encode(model, self.motions, self.options, display.writer(self.options))
        self.tile = Tile(self.image)
        self.unit = self.space["unit"]
        self.assets, _ = world.assets(name, self.image.size, self.space, self.options)

    def scene(self, seconds, k=0, phase=None):
        motion = self.motions[k]
        if phase is None:
            phase = seconds * self.tile.clip(k)["rate"] / 1200 % 1
        return Scene.posed(self.model, motion, phase * motion.period, encode.THIN / self.unit, seconds)


class Bench:
    """Collects every image of the module, then renders them in one GL process."""

    subjects, jobs, checks, images, depths = {}, [], {}, {}, {}

    @classmethod
    def subject(cls, name, glow=True, **options):
        key = f"{name}{'' if glow else '_lit'}{'_' + '_'.join(options) if options else ''}"
        if key not in cls.subjects:
            model, base = zoo(name)
            cls.subjects[key] = Subject(key, model, {**base, **options}, glow)
        return cls.subjects[key]

    @classmethod
    def place(cls):
        """Sprites side by side with foreign pixels between them, like the vanilla atlas."""
        atlas = np.random.default_rng(1).integers(0, 256, (ATLAS, ATLAS, 4), np.uint8)
        atlas[-8:, -8:] = 255
        x = y = 16
        row = 0
        for s in sorted(cls.subjects.values(), key=lambda s: -s.image.height):
            w, h = s.image.size
            if x + w > ATLAS - 16:
                x, y, row = 16, y + row + 16, 0
            assert y + h < ATLAS - 16, "atlas"
            atlas[y : y + h, x : x + w] = np.asarray(s.image)
            s.place = x, y, w, h
            x, row = x + w + 16, max(row, h)
        return Image.fromarray(atlas, "RGBA")

    @classmethod
    def gui(cls, name, subject, seconds, tag, at=(0, -1), size=(90, 90), scale=1):
        cls.jobs.append((name, "text", size, lambda: gl.quad(*at, 8, 8, subject.uv(), [c / 255 for c in tag] + [1]), gl.gui_blocks(size[0] / scale, size[1] / scale, seconds), {}))

    @classmethod
    def level(cls, name, items, eye, yaw=0, pitch=0, seconds=0.0, boxes=(), program="item", **lens):
        """items: (subject, position, options of level.proxy)."""
        def vertices():
            out = []
            for s, position, options in items:
                out += inward(level.proxy(s.assets, s.name, (ATLAS, ATLAS), s.place, np.subtract(position, eye), **options))
            for lo, hi in boxes:
                out += level.box(np.subtract(lo, eye), np.subtract(hi, eye), (1, 1, 1, 1), ((ATLAS - 4) / ATLAS,) * 2)
            return out
        blocks = level.blocks(*SIZE, seconds, yaw, pitch, **{"fov": FOV, **lens})
        attributes = gl.ITEM if program == "item" else {"0": "Position", "1": "Color", "2": "UV0"}
        cls.jobs.append((name, program, SIZE, vertices, blocks, dict(attributes=attributes, depth=True, blend=False)))

    @classmethod
    def render(cls, work):
        for path, source in make_pack.shader_sources(gl.JAR, ROOT / "pack/shaders"):
            target = work / "pack" / path
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_text(source, "utf8")
        pack = gl.Pack(work / "pack")
        programs = {"text": pack.program("text", ("IS_GUI",)), "item": pack.program("item", ("ALPHA_CUTOUT 0.1",)),
                    "rendertype_outline": pack.program("rendertype_outline", ())}
        cls.place().save(work / "atlas.png")
        Image.new("RGBA", (16, 16), (255,) * 4).save(work / "white.png")
        jobs = []
        for name, program, size, vertices, blocks, options in cls.jobs:
            samplers = {"Sampler0": "atlas", "Sampler1": "white", "Sampler2": "white"}
            draw = gl.draw(program, vertices(), samplers, blocks, **{"blend": False, **options})
            jobs.append(dict(name=name, width=size[0], height=size[1], draws=[draw], want_depth=program == "item"))
        _, cls.images, cls.depths = gl.run(programs, {"atlas": work / "atlas.png", "white": work / "white.png"}, jobs, work / "gl")


Subject.uv = lambda s: (s.place[0] / ATLAS, s.place[1] / ATLAS, (s.place[0] + s.place[2]) / ATLAS, (s.place[1] + s.place[3]) / ATLAS)


def pixels(size):
    x, y = np.meshgrid(np.arange(size[0]) + .5, np.arange(size[1]) + .5)
    return np.stack([x.ravel(), y.ravel()], -1)


def card(points, area=(0, 0, 90, 90), size=(90, 90)):
    """Image pixels to GUI pixels from the card centre, y up."""
    x, y, w, h = area
    return (points - (x + w / 2, y + h / 2)) * (size[0] / w, -size[1] / h)


class Camera:
    """The level camera of tools/bench/level.py, in blocks from the viewer."""

    def __init__(self, yaw=0, pitch=0, fov=FOV, near=.05, far=1024, ortho=0):
        self.turn, self.near, self.far, self.ortho = level.rotation(yaw, pitch), near, far, ortho
        self.focal = 1 / math.tan(math.radians(fov) / 2)

    def rays(self, points):
        x, y = points[:, 0] / SIZE[0] * 2 - 1, 1 - points[:, 1] / SIZE[1] * 2
        aspect = SIZE[0] / SIZE[1]
        if self.ortho:
            start = np.stack([x * self.ortho * aspect / 2, y * self.ortho / 2, np.full(len(x), 500.)], -1)
            return start @ self.turn, np.broadcast_to([0, 0, -1.], start.shape) @ self.turn
        ray = np.stack([x * aspect / self.focal, y / self.focal, np.full(len(x), -1.)], -1)
        return np.zeros(ray.shape), ray @ self.turn

    def distance(self, depth):
        """Depth buffer value to distance along the view axis."""
        return self.near * self.far / (depth * (self.far - self.near) + self.near)


def to_model(point, yaw=0, scale=1):
    """Blocks from an ItemDisplay to source pixels, for places and directions."""
    y = math.radians(yaw)
    turn = np.array([[math.cos(y), 0, math.sin(y)], [0, 1, 0], [-math.sin(y), 0, math.cos(y)]])
    return point @ turn * 16 / scale


@unittest.skipIf(missing(), missing())
class Rendered(unittest.TestCase):
    """The plan_* methods declare all images of a class, so its GL process starts once."""

    @classmethod
    def setUpClass(cls):
        Bench.jobs, Bench.subjects = [], {}
        for name in sorted(n for n in dir(cls) if n.startswith("plan_")):
            getattr(cls, name)()
        with tempfile.TemporaryDirectory(prefix="modelui-render-", ignore_cleanup_errors=True) as folder:
            try:
                Bench.render(Path(folder))
            except RuntimeError as error:
                if "context unavailable" in str(error) or "glfwInit" in str(error):
                    raise unittest.SkipTest("没有可用的 OpenGL 4.5 上下文") from error
                raise

    # Comparison

    def compare(self, name, size, look, scene, blend=False, shade=None, mask=None, depth=None, slack=0, choose=None, allowed=EDGE):
        """look maps image points to rays in source pixels. A pixel may match any point up to half a pixel away.

        choose marks the acceptable hits of a ray, by default the first one and all others in its plane.
        depth turns the depth buffer into ray parameters, slack is the tolerance across a surface in source pixels.
        """
        image = Bench.images[name].reshape(-1, 4) / 255
        points = pixels(size)
        measured = None if depth is None else depth(Bench.depths[name].reshape(-1))
        shown = image[:, 3] > 0
        rgb = image[:, :3] * image[:, 3:] if blend else image[:, :3]

        def right(at, offset):
            start, ray = look(points[at] + offset)
            hits = scene.trace(start, ray)
            if blend:
                colour, alpha = hits.blend(*([lambda h: shade(h, ray)] if shade else []))
                hit = alpha >= .1
                return hit, np.where(hit, np.abs(colour - rgb[at]).max(1) < .02, ~shown[at])
            use = hits.tied(ray, .02) if choose is None else choose(hits, at)
            colour = np.minimum(shade(hits, ray) if shade else hits.colour[:, :3], 1)
            good = use & (np.abs(colour - rgb[at][hits.ray]).max(1) < (.02 if shade else .008))
            if measured is not None:
                away = np.abs(hits.t - measured[at][hits.ray])
                across = np.abs((hits.normal * ray[hits.ray]).sum(1))
                good &= away * across < slack + 3e-4 * hits.t * np.linalg.norm(ray, axis=1)[hits.ray]
            hit, fine = np.zeros(len(at), bool), np.zeros(len(at), bool)
            hit[hits.ray[use]] = True
            fine[hits.ray[good]] = True
            return hit, np.where(hit, fine & shown[at], ~shown[at])

        bad = np.arange(len(points)) if mask is None else np.flatnonzero(mask)
        for k, offset in enumerate([(0, 0), *JITTER]):
            hit, good = right(bad, np.array(offset))
            if not k:
                total = hit.sum()
            bad = bad[~good]
            if not len(bad):
                break
        self.assertGreater(total, 60, name)
        self.assertLessEqual(len(bad), max(3, allowed * total), f"{name}: {len(bad)} of {total}, first at {points[bad[:4]].tolist()}")
        return total

    def view(self, subject, seconds, panel="dialog"):
        return Gui(subject.tile, seconds, panel, subject.space["centre"], subject.unit)


class GuiTest(Rendered):
    """Text glyphs in every GUI carrier."""

    MOMENTS = .37, 911.283

    @classmethod
    def plan_gui(cls):
        for name in ZOO:
            for t in cls.MOMENTS:
                Bench.gui(f"gui_{name}_{t}", Bench.subject(name), t, (5, 0, 0))
        for t in cls.MOMENTS:
            Bench.gui(f"gui_lens_{t}", Bench.subject("crowd", fov=50), t, (5, 0, 0))
        for name in ("shear", "mirror", "mesh"):
            Bench.gui(f"lit_{name}", Bench.subject(name, False), .37, (5, 0, 0))
        for clip in range(5):
            Bench.gui(f"clip_{clip}", Bench.subject("clips"), .5, (5, clip, 0))
            Bench.gui(f"late_{clip}", Bench.subject("clips"), 731.4, (5, clip, 0))

    def check_gui(self, name, key, seconds, subject, k=0, **options):
        camera = self.view(subject, seconds)
        return self.compare(name, (90, 90), lambda p: camera.rays(card(p)), subject.scene(seconds, k), **options)

    def test_gui_models(self):
        for name in ZOO:
            for t in self.MOMENTS:
                if name != "coplanar":
                    with self.subTest(model=name, seconds=t):
                        subject = Bench.subject(name)
                        self.check_gui(f"gui_{name}_{t}", name, t, subject, blend=name == "glass")

    def test_gui_perspective(self):
        for t in self.MOMENTS:
            self.check_gui(f"gui_lens_{t}", "lens", t, Bench.subject("crowd", fov=50))

    def test_gui_light(self):
        """Normals of stretched, mirrored and two-sided surfaces reach the studio light."""
        for name in ("shear", "mirror", "mesh"):
            subject = Bench.subject(name, False)
            head = subject.tile.head
            shade = self.view(subject, .37).shade(head["accent"], head["light"], head["strength"])
            self.check_gui(f"lit_{name}", name, .37, subject, shade=shade)

    def test_gui_clips(self):
        """G selects the clip, larger numbers fall back to the last one."""
        subject = Bench.subject("clips")
        for k in range(5):
            self.check_gui(f"clip_{k}", "clips", .5, subject, k)
            # A GUI tag has no start time, so once and hold clips repeat instead of standing still for 20 minutes.
            self.check_gui(f"late_{k}", "clips", 731.4, subject, k)

    # Instance tags: clip, turn, tilt, size, speed and spin chosen by the server.

    FREE = dict(
        plain=("zoo", {}), left=("zoo", dict(yaw=11)), behind=("zoo", dict(yaw=32, pitch=8)), above=("zoo", dict(yaw=5, pitch=15)),
        below=("zoo", dict(yaw=59, pitch=1)), small=("zoo", dict(zoom=3)), large=("zoo", dict(yaw=40, zoom=11)), spun=("zoo", dict(yaw=7, spin=1)),
        lens=("lens", dict(yaw=22, pitch=12, zoom=6)), glass=("glass", dict(yaw=50, pitch=10)),
        **{f"clip_{k}_{v}": ("clips", dict(clip=k, speed=v, yaw=3)) for k, v in ((0, 1), (1, 2), (2, 3), (3, 4), (1, 5), (2, 6), (0, 7), (9, 0))},
        all_bits=("clips", dict(clip=15, yaw=63, pitch=15, zoom=15, speed=7, spin=1)))
    SPEEDS = 1, .25, .5, .75, 1.5, 2, 3, 0

    @staticmethod
    def instance(clip=0, yaw=0, pitch=0, zoom=8, speed=0, spin=0):
        rgb = 1 << 22 | clip | yaw << 4 | pitch << 10 | zoom << 14 | speed << 18 | spin << 21
        return rgb >> 16, rgb >> 8 & 255, rgb & 255

    @classmethod
    def free_subject(cls, model):
        return Bench.subject("crowd", fov=50) if model == "lens" else Bench.subject("boxes" if model == "zoo" else model)

    @classmethod
    def plan_instances(cls):
        for name, (model, options) in cls.FREE.items():
            Bench.gui(f"free_{name}", cls.free_subject(model), 7.3, cls.instance(**options))

    def test_instance_tags(self):
        """Every field against the reference camera. Pitch 0 keeps the angle of the model, bits next to each other stay apart."""
        for name, (model, options) in self.FREE.items():
            with self.subTest(name):
                subject = self.free_subject(model)
                camera, head = self.view(subject, 7.3), subject.tile.head
                turn = options.get("yaw", 0) / 64 + (7.3 / (head["spin"] or 8) if options.get("spin") else 0)
                tilt = options.get("pitch", 0)
                camera.look(math.tau * turn, math.radians((tilt - 8) * 10 if tilt else head["pitch"]))
                camera.zoom *= 2 ** ((options.get("zoom", 8) - 8) / 4)
                scene = subject.scene(7.3 * self.SPEEDS[options.get("speed", 0)], min(options.get("clip", 0), len(subject.motions) - 1))
                self.compare(f"free_{name}", (90, 90), lambda p: camera.rays(card(p)), scene, blend=model == "glass")

    # Card rectangles of all carriers

    AREAS = (1, 0, (-36, 12, 162, 90)), (2, 0, (0, 1, 90, 90)), (3, 0, (0, 12, 36, 36)), (3, 4, (0, 48, 36, 36)), (3, 1, (0, 12, 54, 72)), (4, 0, (0, 19, 54, 54))

    @classmethod
    def plan_areas(cls):
        for kind, flags, _ in cls.AREAS:
            Bench.gui(f"area_{kind}_{flags}", Bench.subject("boxes", background="204060"), 5., (kind, flags, 0), (60, 20), (200, 140))

    def test_card_areas(self):
        """The backdrop fills exactly the documented rectangle, whatever the size of the glyph."""
        subject = Bench.subject("boxes", background="204060")
        for kind, flags, (x, y, w, h) in self.AREAS:
            shown = Bench.images[f"area_{kind}_{flags}"][..., 3] > 0
            expected = np.zeros((140, 200), bool)
            expected[20 + y : 20 + y + h, 60 + x : 60 + x + w] = True
            self.assertTrue((shown == expected).all(), (kind, flags))
            if kind in (1, 2):
                camera = self.view(subject, 5., "chest" if kind == 1 else "dialog")
                look = lambda p, area=(60 + x, 20 + y, w, h): camera.rays(card(p, area, (w, h)))
                hit = subject.scene(5.).trace(*look(pixels((200, 140)))).nearest()[0]
                self.compare(f"area_{kind}_{flags}", (200, 140), look, subject.scene(5.), mask=hit & expected.ravel())

    # Camera anchors: the ruler, the action bar and the slider

    RULER = [(row, turn, angle, zoom) for row, turn, angle, zoom in ((118, 1, 5, 4), (100, 1, 23, 4), (136, 1, 0, 9), (109, 1, 7, 20), (118, 0, 3, 4), (127, 0, 3, 30))]
    SLIDER = (32, 0, 6, 4), (24, 0, 6, 0), (56, 0, 20, 7), (20, 0, 23, 4), (68, 1, 12, 16), (22, 1, 0, 4)
    STEPS = {32: -4, 24: -3, 26: -2, 18: -1, 56: 0, 68: 1, 50: 2, 12: 3, 20: 4, 22: -4}
    WINDOW = 320, 240
    # The client lays out with ceil(width / scale) and projects with width / scale.
    WINDOWS = (961, 720, 3), (962, 720, 3), (959, 720, 3), (641, 480, 2), (963, 480, 4)

    @classmethod
    def plan_cameras(cls):
        subject = Bench.subject("mirror")
        for i, (top, turn, angle, zoom) in enumerate(cls.RULER):
            Bench.gui(f"ruler_{i}", subject, 3.3, (41, 128 | 32 * turn | angle, zoom), (240, top - 1), cls.WINDOW)
        for i, top in enumerate((154.5, 80)):
            Bench.gui(f"away_{i}", subject, 3.3, (41, 160, 4), (240, top - 1), cls.WINDOW)
        Bench.gui("bar", subject, 3.3, (42, 128 | 17, 6), (150, 170), cls.WINDOW)
        for i, (width, fine, angle, zoom) in enumerate(cls.SLIDER):
            Bench.gui(f"slider_{i}", subject, 3.3, (43, 128 | 32 * fine | angle, zoom), (160 - width, 150), cls.WINDOW)
        for w, h, scale in cls.WINDOWS:
            for width in cls.STEPS:
                Bench.gui(f"slider_{w}_{width}", subject, 3.3, (43, 128 | 4, 4), (math.ceil(w / scale) // 2 - width, 100), (w, h), scale)

    def check_camera(self, name, centre, span, turn, zoom, visible=None, size=WINDOW, scale=1):
        subject = Bench.subject("mirror")
        camera = self.view(subject, 3.3)
        camera.look(math.tau * turn, math.radians(subject.tile.head["pitch"]))
        camera.zoom *= zoom
        x, y = centre[0] - span[0] / 2, centre[1] - span[1] / 2
        points = pixels(size) / scale
        inside = (np.abs(points - centre) < np.array(span) / 2 - 1).all(1)
        if visible:
            inside &= points[:, 1] < visible
        # The left edge of the ruler carries its pointer, a slider its strip.
        self.compare(name, size, lambda p: camera.rays(card(p / scale, (x, y, *span), (90, 90))), subject.scene(3.3), mask=inside, allowed=2 * EDGE)

    def test_ruler(self):
        for i, (top, turn, angle, zoom) in enumerate(self.RULER):
            delta = (118 - top) / 18
            wave = (zoom + (0 if turn else delta)) % 32
            self.check_camera(f"ruler_{i}", (178, 122), (154, 154), (angle + (delta if turn else 0)) / 24, .6 + .1 * (16 - abs(wave - 16)))
        for i in range(2):
            self.assertFalse(Bench.images[f"away_{i}"][..., 3].any())

    def test_action_bar(self):
        self.check_camera("bar", (160, 92), (144, 144), 17 / 24, 1.2)

    def test_slider(self):
        """Every corner derives the same step from the label width, also with the uniform font."""
        for i, (width, fine, angle, zoom) in enumerate(self.SLIDER):
            top = 151
            self.check_camera(f"slider_{i}", (160, top - 84), (100, 100), (angle + self.STEPS[width] * (1 if fine else 3)) / 24, .6 + .1 * zoom, top - 84 + 50)
            strip = Bench.images[f"slider_{i}"][top - 84 + 56 : top - 84 + 74, 32:288, 3]
            self.assertTrue((strip > 0).all(), i)

    def test_slider_in_uneven_windows(self):
        """Windows whose width is no multiple of the GUI scale."""
        for w, h, scale in self.WINDOWS:
            for width, step in self.STEPS.items():
                with self.subTest(window=(w, h, scale), step=step):
                    self.check_camera(f"slider_{w}_{width}", (w / scale / 2, 101 - 84), (100, 100), (4 + 3 * step) / 24, 1., 101 - 84 + 50, (w, h), scale)


class WorldTest(Rendered):
    """Item displays in the level pass."""

    VIEWS = {"front": ((.3, .9, 3.4), 180, 6), "close": ((.9, 1.2, .9), 140, 24), "above": ((.1, 3.6, .4), 170, 80), "below": ((-1.2, -.8, 1.6), -145, -32)}

    @classmethod
    def plan_world(cls):
        for name in ZOO:
            for view, (eye, yaw, pitch) in cls.VIEWS.items():
                Bench.level(f"world_{name}_{view}", [(Bench.subject(name), (0, 0, 0), {})], eye, yaw, pitch, 1.77)
        for name in ("shear", "mirror", "mesh"):
            Bench.level(f"world_lit_{name}", [(Bench.subject(name, False), (0, 0, 0), {})], *cls.VIEWS["front"], 1.77)
        s = Bench.subject("limbs")
        Bench.level("world_turned", [(s, (.5, .2, -1), dict(yaw=37, scale=1.7))], (0, 1, 3), 180, 4, 1.77)
        Bench.level("world_inside", [(s, (0, 0, 0), dict(scale=4))], (.2, 1.6, .5), 70, 5, 1.77)
        Bench.level("world_far", [(s, (0, 0, 0), {})], (3, 14, 60), 177, 13, 1.77, fov=5)
        Bench.level("world_flat", [(s, (0, 0, 0), {})], (2, 2, 2), 135, 30, 1.77, ortho=2.6)
        Bench.level("world_offset", [(Bench.subject("limbs", world={"scale": 2, "origin": [3, 8, -5]}), (0, 0, 0), {})], *cls.VIEWS["front"], 1.77)
        Bench.level("world_pair", [(s, (-.4, 0, 0), {}), (Bench.subject("shear"), (.2, 0, .1), {})], *cls.VIEWS["front"], 1.77, boxes=[((-.2, 0, -.2), (.2, 1, .2))])

    def check_world(self, name, subject, eye, yaw, pitch, seconds=1.77, k=0, phase=None, move=None, zoom=1, base=(0, 0, 0), lens=None, **options):
        move = {"position": (0, 0, 0), **(move or {})}
        lens = Camera(yaw, pitch, **(lens or {}))
        scale = move.get("scale", 1) * zoom

        def look(points):
            start, ray = lens.rays(points)
            place = dict(yaw=move.get("yaw", 0), scale=scale)
            # One unit of t is one block along the view axis.
            return to_model(start + eye - move["position"], **place) + base, to_model(ray, **place)

        return self.compare(name, SIZE, look, subject.scene(seconds, k, phase),
                            depth=None if lens.ortho else lens.distance, slack=.08 / subject.unit, **options)

    def test_world_models(self):
        """Hit mask, colour and depth of every kind of content from four sides."""
        for name in ZOO:
            for view, at in self.VIEWS.items():
                if name not in ("coplanar", "glass"):
                    with self.subTest(model=name, view=view):
                        self.check_world(f"world_{name}_{view}", Bench.subject(name), *at)

    def test_world_light(self):
        light = level.blocks(*SIZE)["Lighting"]
        lamps = np.array([light[:3], light[4:7]])
        shade = lambda hits, ray: np.where(hits.glow[:, None], 1, np.minimum(1, .4 + .6 * np.maximum(0, hits.normal @ lamps.T).sum(1))[:, None]) * hits.colour[:, :3]
        for name in ("shear", "mirror", "mesh"):
            self.check_world(f"world_lit_{name}", Bench.subject(name, False), *self.VIEWS["front"], shade=shade)

    def test_world_placement(self):
        s = Bench.subject("limbs")
        self.check_world("world_turned", s, (0, 1, 3), 180, 4, move=dict(position=(.5, .2, -1), yaw=37, scale=1.7))
        self.check_world("world_inside", s, (.2, 1.6, .5), 70, 5, move=dict(scale=4))
        self.check_world("world_far", s, (3, 14, 60), 177, 13, lens=dict(fov=5))
        self.check_world("world_flat", s, (2, 2, 2), 135, 30, lens=dict(ortho=2.6))
        self.check_world("world_offset", Bench.subject("limbs", world={"scale": 2, "origin": [3, 8, -5]}), *self.VIEWS["front"], zoom=2, base=(3, 8, -5))

    def test_world_occlusion(self):
        """Two models and a block share one depth buffer."""
        lens = Camera(*self.VIEWS["front"][1:])
        eye = np.array(self.VIEWS["front"][0])
        start, ray = lens.rays(pixels(SIZE))
        distance, colour = np.full(len(ray), np.inf), np.zeros((len(ray), 3))
        lo, hi = np.array([-.2, 0, -.2]), np.array([.2, 1, .2])
        with np.errstate(divide="ignore", invalid="ignore"):
            a, b = (lo - eye) / ray, (hi - eye) / ray
        near, far = np.minimum(a, b).max(1), np.maximum(a, b).min(1)
        distance = np.where((near <= far) & (near > 0), near, np.inf)
        owner = np.where(np.isfinite(distance), 0, -1)
        for i, (name, x, z) in enumerate((("limbs", -.4, 0), ("shear", .2, .1))):
            hit, t, c, *_ = Bench.subject(name).scene(1.77).trace(to_model(eye - (x, 0, z)), ray * 16).nearest()
            nearer = hit & (t < distance)
            distance[nearer], colour[nearer], owner[nearer] = t[nearer], c[nearer, :3], i + 1
        image, depth = Bench.images["world_pair"].reshape(-1, 4) / 255, Bench.depths["world_pair"].ravel()
        self.assertTrue(all((owner == i).sum() > 100 for i in range(3)))
        shown = image[:, 3] > 0
        wrong = shown != (owner >= 0)
        wrong |= shown & (owner >= 0) & (np.abs(lens.distance(depth) - np.where(owner < 0, 0, distance)) > .02)
        wrong |= (owner > 0) & (np.abs(image[:, :3] - colour).max(1) > .008)
        # Silhouettes and texel edges, without a neighbourhood check
        self.assertLess(wrong.sum(), .04 * (owner >= 0).sum())

    def test_world_dither(self):
        """The depth buffer keeps one surface per pixel: the first whose summed coverage passes the 4x4 pattern."""
        bayer = np.array([0, 8, 2, 10, 12, 4, 14, 6, 3, 11, 1, 9, 15, 7, 13, 5])
        x, y = np.meshgrid(np.arange(SIZE[0]), np.arange(SIZE[1])[::-1])
        cut = (bayer[(x & 3) + 4 * (y & 3)] + .5).ravel() / 16

        def choose(hits, at):
            first = np.searchsorted(hits.ray, hits.ray)
            clear = np.concatenate([[0], np.cumsum(np.log(np.maximum(1 - hits.colour[:, 3], 1e-9)))])
            cover = 1 - np.exp(clear[1:] - clear[first])
            open_ = cover >= cut[at][hits.ray] - 1e-6
            passed = np.concatenate([[0], np.cumsum(open_)])
            return open_ & (passed[1:] - passed[first] == 1)

        for view, at in self.VIEWS.items():
            self.check_world(f"world_glass_{view}", Bench.subject("glass"), *at, choose=choose)

    GLOW = "limbs", "shear", "mesh", "vanish"

    @classmethod
    def plan_outline(cls):
        for name in cls.GLOW:
            for view, (eye, yaw, pitch) in cls.VIEWS.items():
                Bench.level(f"outline_{name}_{view}", [(Bench.subject(name), (0, 0, 0), dict(tag_color=(1, .5, 0, 1)))], eye, yaw, pitch, 1.77, program="rendertype_outline")

    def test_world_outline(self):
        """The glowing outline has the silhouette of the model, not of its box, in the glow colour."""
        for name in self.GLOW:
            for view in self.VIEWS:
                glow, model = (Bench.images[f"{kind}_{name}_{view}"] for kind in ("outline", "world"))
                self.assertLessEqual(((glow[..., 3] > 0) != (model[..., 3] > 0)).sum(), 2, (name, view))
                self.assertTrue((np.abs(glow[glow[..., 3] > 0][:, :3].astype(int) - (255, 128, 0)) < 2).all())

    # Clock

    TICKS = ((0, 0, 0, 0, 37.5), (100, 1, 0, 0, 108.4), (100, 1, 0, 0, 160), (100, 2, 0, 0, 119), (100, 2, 0, 0, 300), (23990, 1, 1, 1, 13.3), (5, 3, 5, 0, 777.7),
             (12000, 2, 0, 3, 11999.5), (100, 1, 0, 2, 5000), (100, 1, 0, 3, 5000), (9999, 0, 7, 0, 555), (32767, 2, 7, 0, 555), (0, 15, 0, 0, 40))

    @classmethod
    def plan_clock(cls):
        for i, (start, clip, speed, mode, tick) in enumerate(cls.TICKS):
            Bench.level(f"clock_{i}", [(Bench.subject("clips"), (0, 0, 0), dict(tag_color=level.tint(start, clip, speed, mode)))], *cls.VIEWS["front"], tick / 20)

    def test_world_clock(self):
        """Start tick, clip, speed and mode of the 24 bit tag, also across the 24000 tick wrap."""
        subject = Bench.subject("clips")
        for i, (start, clip, speed, mode, tick) in enumerate(self.TICKS):
            k = min(clip, len(subject.motions) - 1)
            motion = subject.motions[k]
            factor = [1, .25, .5, .75, 1.5, 2, 3, 0][speed]
            kind = [motion.mode, "loop", "once", "hold"][mode]
            age = (tick - start) % 24000
            if kind != "loop" and age > 23976:
                age = 0         # The client clock may still be just before the start
            x = age * subject.tile.clip(k)["rate"] / 24000 * factor if factor else start / 32767
            phase = x % 1 if kind == "loop" else x if x < 1 else {"once": 0, "hold": 1}[kind]
            with self.subTest(job=i, clip=motion.name, phase=round(phase, 4)):
                self.check_world(f"clock_{i}", subject, *self.VIEWS["front"], k=k, phase=phase)

    # Coplanar faces

    TURNS = np.arange(12) / 12

    @classmethod
    def plan_coated(cls):
        for yaw in (0, 5, 20):
            s = Bench.subject("coated", yaw=yaw, pitch=0)
            Bench.gui(f"coated_{yaw}", s, 0, (5, 0, 0))
            Bench.level(f"coated_world_{yaw}", [(s, (0, 0, 0), {})], (3 * math.sin(math.radians(yaw)), .5, 3 * math.cos(math.radians(yaw))), 180 - yaw, 0)

    def test_surface_right_behind_glass(self):
        """The layered loops start again closer than the step between stacked faces."""
        for yaw in (0, 5, 20):
            for name in (f"coated_{yaw}", f"coated_world_{yaw}"):
                image = Bench.images[name].astype(int)
                h, w = image.shape[:2]
                middle = image[h // 2 - 8 : h // 2 + 8, w // 2 - 8 : w // 2 + 8].reshape(-1, 4)
                self.assertTrue((middle[:, 3] > 250).all(), name)
                self.assertLess(middle[:, 2].max(), 40, name)
                self.assertGreater(middle[:, 0].mean(), 50, name)
                self.assertGreater(middle[:, 1].mean(), 50, name)

    @classmethod
    def plan_coplanar(cls):
        s = Bench.subject("coplanar")
        for i, t in enumerate(cls.TURNS):
            Bench.gui(f"tie_{i}", s, 24.05 * t, (5, 0, 0))
            Bench.level(f"tie_world_{i}", [(s, (0, 0, 0), {})], (2.6 * math.sin(6.28 * t), .9 + .3 * t, 2.6 * math.cos(6.28 * t)), 180 - 360 * t, 8, 24.05 * t)

    def test_coplanar_faces_keep_their_winner(self):
        """Overlapping faces in one plane never flicker: the later element wins at every time and from every side."""
        s = Bench.subject("coplanar")
        colours = np.array([[250, 60, 60], [60, 250, 60], [60, 60, 250]])
        votes = {}
        for i, t in enumerate(self.TURNS):
            seconds = 24.05 * t
            camera, scene = self.view(s, seconds), s.scene(seconds)
            eye = np.array([2.6 * math.sin(6.28 * t), .9 + .3 * t, 2.6 * math.cos(6.28 * t)])
            start, ray = Camera(180 - 360 * t, 8).rays(pixels(SIZE))
            for image, (start, ray) in ((Bench.images[f"tie_{i}"], camera.rays(card(pixels((90, 90))))),
                                        (Bench.images[f"tie_world_{i}"], (to_model(start + eye), ray * 16))):
                hits = scene.trace(start, ray)
                image = image.reshape(-1, 4)
                length = np.linalg.norm(ray, axis=1)
                first = np.searchsorted(hits.ray, hits.ray)
                slope = np.abs((hits.normal * ray[hits.ray]).sum(1))
                level_ = (hits.t - hits.t[first]) * slope < 1e-6 * length[hits.ray]
                for r in np.unique(hits.ray[level_ & (first != np.arange(len(first)))]):
                    group = tuple(sorted(set(hits.item[level_ & (hits.ray == r)].tolist())))
                    if len(group) > 1 and image[r, 3]:
                        gap = np.abs(colours - image[r, :3]).max(1)
                        if gap.min() < 4:
                            key = group, tuple(np.round(hits.normal[first[np.searchsorted(hits.ray, r)]] @ np.eye(3), 1)) if group[0] < 3 else group
                            votes.setdefault(key, np.zeros(3, int))[gap.argmin()] += 1
        self.assertGreater(sum(v.sum() for v in votes.values()), 2000)
        for key, v in votes.items():
            if v.sum() > 20:
                self.assertGreaterEqual(v[max(key[0]) % 3] / v.sum(), .98, (key, v.tolist()))


if __name__ == "__main__":
    unittest.main()
