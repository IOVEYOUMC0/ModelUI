"""Building, validating and publishing galleries. A stub client jar stands in for the game."""

import base64
import contextlib
import io
import json
import shutil
import tempfile
import unittest
import warnings
import zlib
from pathlib import Path
from unittest import mock
from zipfile import BadZipFile, ZipFile

import numpy as np
from PIL import Image

from reference import ROOT, Tile

import bb  # noqa: E402  (reference puts the pack folder on the path)
import make_pack  # noqa: E402
from make_pack import ARTIFACTS, CATALOG, CORE, FONT, INCLUDE, MANIFEST, MODULE, PACK, REPORT, SPRITES  # noqa: E402

BROKEN = ValueError, KeyError, BadZipFile, OSError, TypeError
DECLARED = """layout(location=0) in vec3 Position;
layout(location=1) in vec4 Color;
layout(location=2) in vec2 UV0;
"""
VARYINGS = "layout(location=0) {0} float sphericalVertexDistance;\nlayout(location=1) {0} float cylindricalVertexDistance;\n"
STUB = {        # the smallest shaders with the interface of 26.3
    "text.vsh": f"#version 330\n{DECLARED}layout(location=3) out vec2 texCoord0;\nvoid main() {{\n    texCoord0 = UV0;\n}}\n",
    "text.fsh": "#version 330\nuniform sampler2D Sampler0;\nlayout(location=3) in vec2 texCoord0;\nlayout(location=0) out vec4 fragColor;\nvoid main() {}\n",
    "item.vsh": f"#version 330\n{DECLARED}layout(location=6) in vec3 Normal;\n{VARYINGS.format('out')}layout(location=2) out vec4 vertexColor;\n"
                "layout(location=5) out vec2 texCoord0;\nvoid main() {}\n",
    "item.fsh": f"#version 330\nuniform sampler2D Sampler0;\n{VARYINGS.format('in')}layout(location=2) in vec4 vertexColor;\nlayout(location=3) in vec4 lightMapColor;\n"
                "layout(location=4) in vec4 overlayColor;\nlayout(location=5) in vec2 texCoord0;\nlayout(location=0) out vec4 fragColor;\nvoid main() {}\n",
    "rendertype_outline.vsh": f"#version 330\n{DECLARED}layout(location=0) out vec4 vertexColor;\nvoid main() {{}}\n",
    "rendertype_outline.fsh": "#version 330\nuniform sampler2D Sampler0;\nlayout(location=0) in vec4 vertexColor;\nlayout(location=0) out vec4 fragColor;\nvoid main() {}\n",
}
STUB_INCLUDES = {
    "globals": "uniform Globals { float GameTime; };",
    "projection": "uniform Projection { mat4 ProjMat; };",
    "dynamictransforms": "uniform DynamicTransforms { mat4 ModelViewMat; vec4 ColorModulator; };",
    "light": "uniform Lighting { vec3 Light0_Direction; vec3 Light1_Direction; };\nvec4 minecraft_mix_light(vec3 a,vec3 b,vec3 n,vec4 c) { return c; }",
    "fog": "uniform Fog { vec4 FogColor; float FogEnvironmentalStart; float FogEnvironmentalEnd; float FogRenderDistanceStart; float FogRenderDistanceEnd; };\n"
           "vec4 apply_fog(vec4 c,float a,float b,float d,float e,float f,float g,vec4 h) { return c; }\n"
           "float fog_spherical_distance(vec3 p) { return 0.; }\nfloat fog_cylindrical_distance(vec3 p) { return 0.; }",
}


def stub_jar(path, version="26.3", major=97, **core):
    with ZipFile(path, "w") as jar:
        jar.writestr("version.json", json.dumps({"id": version, "pack_version": {"resource_major": major}}))
        for name, source in {**STUB, **core}.items():
            jar.writestr(CORE + name, source)
        for name, source in STUB_INCLUDES.items():
            jar.writestr(f"assets/minecraft/shaders/include/{name}.glsl", f"#ifndef MINECRAFT_{name.upper()}_GLSL\n#define MINECRAFT_{name.upper()}_GLSL\n{source}\n#endif\n")
    return path


def project(seed=0, **element):
    """A Blockbench 4.x project with one cube and an embedded 4x4 texture."""
    buffer = io.BytesIO()
    pixels = np.random.default_rng(seed).integers(0, 256, (4, 4, 4), np.uint8)
    pixels[..., 3] = 255
    Image.fromarray(pixels, "RGBA").save(buffer, "PNG")
    cube = {"name": "cube", "type": "cube", "uuid": "c", "from": [-4, 0, -4], "to": [4, 3 + seed % 7, 4], "origin": [0, 0, 0],
            "faces": {side: {"uv": [0, 0, 4, 4], "texture": 0} for side in ("north", "south", "east", "west", "up", "down")}, **element}
    return {"meta": {"format_version": "4.10", "model_format": "free"}, "resolution": {"width": 4, "height": 4}, "elements": [cube],
            "outliner": ["c"], "animations": [],
            "textures": [{"name": "t.png", "uuid": "t", "source": "data:image/png;base64," + base64.b64encode(buffer.getvalue()).decode()}]}


def spin(channel="rotation", interpolation="linear", **point):
    points = [{"x": 0, "y": 0, "z": 0}, {"x": 0, "y": 90, "z": 0, **point}]
    return [{"name": "idle", "uuid": "a", "loop": "loop", "length": 1, "animators": {"g": {"name": "g", "type": "bone", "keyframes": [
        {"channel": channel, "time": t, "interpolation": interpolation, "data_points": [p], "uuid": str(t)} for t, p in enumerate(points)]}}}]


def rigged(**extra):
    return {**project(), "outliner": [{"name": "g", "uuid": "g", "origin": [0, 0, 0], "children": ["c"]}], **extra}


class Workspace(unittest.TestCase):
    """A temporary checkout: shaders, gallery and optionally the examples."""

    examples = False

    @classmethod
    def setUpClass(cls):
        folder = tempfile.TemporaryDirectory(prefix="modelui-pack-", ignore_cleanup_errors=True)
        cls.addClassCleanup(folder.cleanup)
        cls.root = Path(folder.name) / "checkout"
        shutil.copytree(ROOT / "pack/shaders", cls.root / "pack/shaders")
        cls.jar = stub_jar(Path(folder.name) / "client.jar")
        if cls.examples:
            for name in ("examples", "fashion"):
                shutil.copytree(ROOT / name, cls.root / name)
            for name in ("gallery.json", "courier.json"):
                shutil.copy(ROOT / "pack" / name, cls.root / "pack" / name)
        else:
            (cls.root / "pack/gallery.json").write_text("[]", "utf8")

    def setUp(self):
        self.output = Path(tempfile.mkdtemp(dir=self.root.parent))

    def models(self, files):
        folder = self.root / "models"
        shutil.rmtree(folder, ignore_errors=True)
        folder.mkdir()
        for name, doc in files.items():
            (folder / name).write_text(json.dumps(doc) if isinstance(doc, (dict, list)) else doc, "utf8")

    def build(self, output=None, **extra):
        text = io.StringIO()
        with contextlib.redirect_stdout(text):
            make_pack.build(self.root, output=output or self.output, **{"jar": self.jar, **extra})
        return text.getvalue()

    def refuse(self, pattern, files=None):
        if files is not None:
            self.models(files)
        with self.assertRaisesRegex(ValueError, pattern):
            self.build()
        self.assertEqual([p.name for p in self.output.iterdir() if p.name not in ARTIFACTS], [])


class GalleryTest(Workspace):
    """The published gallery of this repository."""

    examples = True

    @classmethod
    def setUpClass(cls):
        super().setUpClass()
        cls.good = cls.root.parent / "good"
        with contextlib.redirect_stdout(io.StringIO()):
            make_pack.build(cls.root, output=cls.good, jar=cls.jar)
        cls.reports = json.loads((cls.good / REPORT).read_text("utf8"))
        cls.rows = json.loads((ROOT / "pack/gallery.json").read_text("utf-8-sig"))

    def test_artifacts_are_valid(self):
        make_pack.validate_artifacts(self.good)
        self.assertEqual(sorted(p.name for p in self.good.iterdir()), sorted(ARTIFACTS))
        with ZipFile(self.good / PACK) as pack:
            for name in make_pack.INCLUDES:
                self.assertEqual(pack.read(f"{INCLUDE}{name}.glsl").decode(), (ROOT / f"pack/shaders/{name}.glsl").read_text("utf8"))
            for row in self.reports[: len(self.rows)]:
                tile = Tile(Image.open(io.BytesIO(pack.read(f"{SPRITES}{row['id']}.png"))))
                self.assertEqual((tile.count, tile.primitives, len(row["animations"])), (row["instances"], row["primitives"], tile.head["clips"]))

    def test_catalogue_columns(self):
        lines = (self.good / CATALOG).read_text("utf8").splitlines()
        models, outfits = lines[: len(self.rows)], lines[len(self.rows):]
        for line, row, report in zip(models, self.rows, self.reports):
            tag, name, sprite, clips, height, seconds, modes = line.split("\t")
            self.assertEqual((tag, name, sprite), (row["id"], row["name"], f"modelui:item/{row['id']}"))
            self.assertEqual(clips.split(","), [a["name"] for a in report["animations"]])
            self.assertEqual([float(value) for value in seconds.split(",")],
                             [a["playback_seconds"] for a in report["animations"]])
            self.assertEqual(modes.split(","), [a["mode"] for a in report["animations"]])
            low, high = report["world_bounds"]
            self.assertAlmostEqual(float(height), high[1] - low[1], 3)
        manifests = sorted(p.parent.name for p in (ROOT / "fashion").glob("*/manifest.json"))
        self.assertEqual(sorted(line.split("\t")[1] for line in outfits), manifests)
        for line in outfits:
            mark, _, _, code = line.split("\t")
            self.assertEqual(mark, "#outfit")
            int(code, 16)

    def test_same_bytes_again(self):
        self.build()
        self.assertEqual((self.output / PACK).read_bytes(), (self.good / PACK).read_bytes())
        self.assertEqual((self.output / CATALOG).read_bytes(), (self.good / CATALOG).read_bytes())

    def tamper(self, change):
        """change edits {name: bytes} of the pack. Returning a list of pairs allows duplicates."""
        folder = Path(tempfile.mkdtemp(dir=self.root.parent))
        for name in ARTIFACTS:
            shutil.copy(self.good / name, folder / name)
        with ZipFile(self.good / PACK) as pack:
            files = {n: pack.read(n) for n in pack.namelist()}
        result = change(files, folder)
        with warnings.catch_warnings(), ZipFile(folder / PACK, "w") as pack:
            warnings.simplefilter("ignore")
            for name, data in result or files.items():
                pack.writestr(name, data)
        return folder

    def test_tampering_is_found(self):
        tag = self.rows[1]["id"]
        sprite, item = f"{SPRITES}{tag}.png", f"assets/modelui/items/{tag}.json"

        def pixels(x, y, value, channel=slice(0, 3)):
            def change(files, _):
                image = np.array(Image.open(io.BytesIO(files[sprite])))
                image[y, x, channel] = value
                files[sprite] = make_pack.png(Image.fromarray(image, "RGBA"))
            return change

        def edit(name, old, new):
            def change(files, _):
                self.assertIn(old, files[name])
                files[name] = files[name].replace(old, new, 1)
            return change

        def report(change):
            def run(_, folder):
                rows = json.loads((folder / REPORT).read_text("utf8"))
                change(rows)
                (folder / REPORT).write_text(json.dumps(rows), "utf8")
            return run

        def catalogue(old, new):
            def run(_, folder):
                text = (folder / CATALOG).read_text("utf8")
                self.assertIn(old, text)
                (folder / CATALOG).write_text(text.replace(old, new, 1), "utf8")
            return run

        def small(files, _):
            files[sprite] = make_pack.png(Image.open(io.BytesIO(files[sprite])).crop((0, 0, 64, 32)))

        def module(change):
            def run(_, folder):
                with ZipFile(folder / MODULE) as pack:
                    files = {n: pack.read(n) for n in pack.namelist()}
                change(files)
                with ZipFile(folder / MODULE, "w") as pack:
                    for name, data in files.items():
                        pack.writestr(name, data)
            return run

        outfit = next(r for r in self.reports if r.get("kind") == "outfit")["id"]
        cases = {
            "corner": pixels(0, 0, 7), "last corner": pixels(-1, -1, 7), "format version": pixels(2, 0, 4, 0), "clip count": pixels(2, 0, 9, 2),
            "instance count": pixels(9, 0, 255, 0), "transparent data": pixels(20, 5, 0, 3), "picture size": small,
            "not a picture": lambda files, _: files.update({sprite: b"no"}),
            "missing picture": lambda files, _: files.pop(sprite) and None, "missing model": lambda files, _: files.pop(item.replace("items", "models/item")) and None,
            "missing include": lambda files, _: files.pop(INCLUDE + "trace.glsl") and None, "empty include": lambda files, _: files.update({INCLUDE + "trace.glsl": b" "}),
            "shader entry": edit(CORE + "item.vsh", b"#include <modelui:entry_item_vertex.glsl>", b""),
            "double entry": edit(CORE + "text.vsh", b"#include <modelui:entry_text_vertex.glsl>", b"#include <modelui:entry_text_vertex.glsl>\n#include <modelui:entry_text_vertex.glsl>"),
            "protocol": edit(MANIFEST, b'"1.0"', b'"0.0"'), "changed include": edit(INCLUDE + "trace.glsl", b"float", b"mediump float"),
            "other sprite": edit(item, f"modelui:item/{tag}".encode(), b"modelui:item/other"), "pack format": edit("pack.mcmeta", b"97", b"96"),
            "spaces": edit(FONT + "space.json", b"-84", b"-83"), "outfit": lambda files, _: files.pop(f"assets/modelui/textures/wardrobe/{outfit}.png") and None,
            "extra file": lambda files, _: files.update({"assets/x.txt": b"x"}), "duplicate file": lambda files, _: [*files.items(), (sprite, files[sprite])],
            "module file lost": module(lambda files: files.pop(INCLUDE + "pose.glsl")), "module model": module(lambda files: files.update({sprite: b"x"})),
            "module vanilla": module(lambda files: files.pop("modelui/vanilla/core/text.vsh")), "module extra": module(lambda files: files.update({CORE + "text.vsh": b"x"})),
            "report order": report(lambda rows: rows.reverse()), "report size": report(lambda rows: rows[1].update(size=[64, 64])),
            "report name": report(lambda rows: rows[1].update(name="x")), "report row lost": report(lambda rows: rows.pop(1)),
            "catalogue name": catalogue(self.rows[1]["name"], "别名"), "catalogue sprite": catalogue(f"modelui:item/{tag}", "modelui:item/x"),
            "catalogue outfit": catalogue("#outfit", "#other"),
        }
        make_pack.validate_artifacts(self.tamper(lambda files, _: None))
        for name, change in cases.items():
            with self.subTest(name), self.assertRaises(BROKEN):
                make_pack.validate_artifacts(self.tamper(change))

    def test_damaged_archive(self):
        folder = self.tamper(lambda files, _: None)
        data = bytearray((self.good / PACK).read_bytes())
        data[len(data) // 2] ^= 255
        for damaged in (data, data[: len(data) // 2]):
            (folder / PACK).write_bytes(damaged)
            with self.assertRaises((*BROKEN, zlib.error)):
                make_pack.validate_artifacts(folder)

    def test_real_client(self):
        """All patch points exist in the installed 26.3 jar."""
        try:
            jar = make_pack.find_client(ROOT)
        except ValueError as error:
            self.skipTest(str(error))
        core = {name: source for name, source in make_pack.shader_sources(jar, ROOT / "pack/shaders") if name.startswith(CORE)}
        self.assertEqual(len(core), 6)
        for name, text in core.items():
            stage = "vertex" if name.endswith(".vsh") else "fragment"
            carrier = Path(name).stem.removeprefix("rendertype_")
            self.assertEqual(text.count(f"#include <modelui:entry_{carrier}_{stage}.glsl>"), 1)


class ImportTest(Workspace):
    """User models in models/."""

    def test_many_models(self):
        """The number of models is only limited by the atlas."""
        count = 150
        self.models({f"m{i:03}.bbmodel": project(i) for i in range(count)})
        self.build()
        make_pack.validate_artifacts(self.output)
        lines = (self.output / CATALOG).read_text("utf8").splitlines()
        self.assertEqual([line.split("\t")[0] for line in lines], [f"m{i:03}" for i in range(count)])
        with ZipFile(self.output / PACK) as pack:
            pictures = {pack.read(f"{SPRITES}m{i:03}.png") for i in range(count)}
            self.assertEqual(len(pictures), count)
            self.assertLess(max(map(len, pictures)), 4096)

    def test_names_and_settings(self):
        self.models({"Pet One.bbmodel": project(), "Pet One.ui.json": {"name": "一号", "yaw": 90, "fps": 30, "ywa": 5}, "b.bbmodel": project(1),
                     "b.ui.json": {"id": "second"}})
        text = self.build()
        second, first = json.loads((self.output / REPORT).read_text("utf8"))    # By file name
        self.assertEqual((second["id"], second["name"], first["name"]), ("second", "b", "一号"))
        self.assertRegex(first["id"], r"^bb_[0-9a-f]{10}$")
        self.assertTrue(any("ywa" in w for w in first["warnings"]) and any("fps" in w for w in first["warnings"]))
        self.assertIn("ywa", text)

    def test_cache_invalidates_one_input_and_keeps_output_order(self):
        self.models({"first.bbmodel": project(), "second.bbmodel": project(1)})
        models = make_pack.catalog_entries(make_pack.make_catalog(self.root))
        cache = self.root / "cache"
        first = list(make_pack.compile_gallery(self.root, models, cache, 2))
        second = list(make_pack.compile_gallery(self.root, models, cache, 1))
        self.assertTrue(all(r[-1] == "cache" for _, r in second))
        self.assertEqual([r[0] for _, r in first], [r[0] for _, r in second])
        (self.root / "models/first.bbmodel").write_text(json.dumps(project(2)), "utf8")
        third = list(make_pack.compile_gallery(self.root, models, cache, 2))
        self.assertEqual([m.tag for m, r in third if r[-1] != "cache"], ["first"])

    def test_failure_keeps_the_old_artifacts(self):
        self.models({"good.bbmodel": project()})
        self.build()
        before = {name: (self.output / name).read_bytes() for name in ARTIFACTS}
        self.refuse("bad.bbmodel → ", {"good.bbmodel": project(3), "bad.bbmodel": {**project(), "textures": []}})
        self.refuse("Expecting|JSON", {"bad.bbmodel": "{"})
        self.assertEqual({name: (self.output / name).read_bytes() for name in ARTIFACTS}, before)

    def test_receipt_failure_restores_all_artifacts(self):
        self.models({"good.bbmodel": project()})
        self.build(receipt=True)
        before = {p.name: p.read_bytes() for p in self.output.iterdir()}
        self.assertEqual(set(before), {*ARTIFACTS, "build.json"})
        self.models({"good.bbmodel": project(5)})
        replace = Path.replace

        def refuse(path, target):
            if Path(target) == self.output / "build.json":
                raise PermissionError(13, "receipt in use")
            return replace(path, target)

        with mock.patch.object(Path, "replace", refuse), self.assertRaises(PermissionError):
            self.build(receipt=True)
        self.assertEqual({p.name: p.read_bytes() for p in self.output.iterdir()}, before)

    def test_refused_replacement_is_undone(self):
        """Windows may refuse to replace a file which is open. Then all three stay as they were."""
        self.models({"good.bbmodel": project()})
        self.build()
        before = {name: (self.output / name).read_bytes() for name in ARTIFACTS}
        self.models({"good.bbmodel": project(5)})
        replace = Path.replace

        def refuse(path, target):
            if Path(target) == self.output / REPORT and path.parent.name != "previous":
                raise PermissionError(13, "in use")
            return replace(path, target)

        with mock.patch.object(Path, "replace", refuse), self.assertRaises(PermissionError):
            self.build()
        self.assertEqual({name: (self.output / name).read_bytes() for name in ARTIFACTS}, before)
        fresh = self.root.parent / "fresh"
        with mock.patch.object(Path, "replace", lambda path, target: refuse(path, self.output / REPORT) if Path(target).name == REPORT else replace(path, target)), \
                self.assertRaises(PermissionError):
            self.build(fresh)
        self.assertEqual(list(fresh.iterdir()), [])

    def test_gallery_errors(self):
        for pattern, files in {
            "至少一款": {}, "重复": {"a.bbmodel": project(), "A.geo.json": {}}, "ID 无效": {"a.bbmodel": project(), "a.ui.json": {"id": "a b"}},
            "1–24": {"a.bbmodel": project(), "a.ui.json": {"name": "x" * 25}}, "JSON 对象": {"a.bbmodel": project(), "a.ui.json": []},
            "字符串": {"a.bbmodel": project(), "a.ui.json": {"name": 3}},
        }.items():
            with self.subTest(pattern):
                self.refuse(pattern, files)

    def test_unsupported_content_is_named(self):
        mesh = {"name": "m", "type": "mesh", "uuid": "c", "vertices": {"a": [0, 0, 0], "b": [1, 0, 0], "d": [0, 1, 0]},
                "faces": {"f": {"vertices": ["a", "b", "x"], "uv": {}, "texture": 0}}}
        faces = {"north": {"uv": [0, 0, 4, 4], "texture": 0, "rotation": 45}}
        cases = {
            "m.bbmodel → .*4.x 或 5.x": {**project(), "meta": {"format_version": "3.6"}}, "模型为空": {**project(), "elements": []},
            "面旋转仅支持 90°": project(faces=faces), "不支持 .*元素": project(type="spline"), "不存在的顶点": {**project(), "elements": [mesh]},
            "不支持插值": rigged(animations=spin(interpolation="wobble")), "贴图索引不存在": project(faces={"north": {"uv": [0, 0, 4, 4], "texture": 7}}),
            "找不到 PNG": {**project(), "textures": [{"name": "gone.png", "uuid": "t", "path": "gone.png"}]},
        }
        for pattern, doc in cases.items():
            with self.subTest(pattern):
                self.refuse(pattern, {"m.bbmodel": doc})
        for pattern, options in {"没有动作|找不到动作|动作": {"animation": "fly"}, "tolerance": {"tolerance": 9}, "window": {"window": 99}, "max_size": {"max_size": 300},
                                 "world": {"world": {"size": 2}}, "world.scale": {"world": {"scale": 0}}, "pitch|俯角": {"pitch": 90}}.items():
            with self.subTest(pattern):
                self.refuse(pattern, {"m.bbmodel": rigged(animations=spin()), "m.ui.json": options})

    def test_capacity_is_named(self):
        noise = np.random.default_rng(3).integers(0, 256, (300, 300, 4), np.uint8)
        noise[..., 3] = 255
        buffer = io.BytesIO()
        Image.fromarray(noise, "RGBA").save(buffer, "PNG")
        doc = {**project(), "resolution": {"width": 300, "height": 300}}
        doc["textures"][0]["source"] = "data:image/png;base64," + base64.b64encode(buffer.getvalue()).decode()
        for face in doc["elements"][0]["faces"].values():
            face["uv"] = [0, 0, 300, 300]
        self.refuse(r"m.bbmodel → .*\d{5} 个 texel，超过 256×256", {"m.bbmodel": doc, "m.ui.json": {"max_size": 256}})

    def test_client_version(self):
        self.models({"m.bbmodel": project()})
        for jar in (stub_jar(self.output / "old.jar", "26.2"), stub_jar(self.output / "changed.jar", **{"item.fsh": "void main(){}"})):
            with self.assertRaisesRegex(ValueError, "26.3"):
                self.build(self.output / "out", jar=jar)
            self.assertEqual(list((self.output / "out").iterdir()), [])
        with self.assertRaisesRegex(ValueError, "找不到客户端"):
            self.build(jar=self.output / "none.jar")


if __name__ == "__main__":
    unittest.main()
