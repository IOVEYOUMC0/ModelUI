"""Recovered examples and outfits against the published tiles, and the performance model generator."""

import base64
import hashlib
import io
import json
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path
from zipfile import ZipFile

import numpy as np
from PIL import Image

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT/"tools"))

sys.path.insert(0, str(ROOT/"pack"))

import bb
import ir
import perf_models
import recover

# Tiles extracted from the last v3 release. The pack in the project root is replaced by every build.
TILES = ROOT/"examples/published-v3-tiles.zip"
MODELS = {"manta": "examples/manta.bbmodel", "lantern": "examples/lantern.bbmodel",
          "aurora": "fashion/aurora/aurora.bbmodel", "sunwing": "fashion/sunwing/sunwing.bbmodel"}


def tile_data(tag):
    with ZipFile(TILES) as archive:
        return next(archive.read(n) for n in archive.namelist() if n.endswith((f"/{tag}_chest.png", f"/wardrobe/{tag}.png")))


def evaluate(doc, frames, bind=None):
    """Independent forward kinematics of a recovered project at its own key times."""
    elements = {e["uuid"]: e for e in doc["elements"]}
    clip = (doc["animations"] or [dict(animators={}, length=0)])[0]
    old = float(doc["meta"]["format_version"]) < 5
    centre, half, turn, faces, parts = [], [], [], [], []

    def visit(node, world, shift, part):
        part = (bind or {}).get(node["name"], part)
        keys = {}
        for key in clip["animators"].get(node["uuid"], {}).get("keyframes", []):
            # Blockbench negates these components when it opens a file from before format 5.0.
            sign = {"position": (-1, 1, 1), "rotation": (-1, -1, 1)}[key["channel"]] if old else (1, 1, 1)
            keys.setdefault(key["channel"], []).append([key["data_points"][0][c]*k for c, k in zip("xyz", sign)])
        pivot = np.array(node["origin"], float)
        local = recover.euler_matrix(np.array(node["rotation"]) + np.array(keys.get("rotation", [[0, 0, 0]]*(frames+1)))[:frames])
        move = np.array(keys.get("position", [[0, 0, 0]]*(frames+1)))[:frames]
        shift = shift + np.einsum("fij,fj->fi", world, pivot + move - local @ pivot)
        world = world @ local
        for child in node["children"]:
            if isinstance(child, dict):
                visit(child, world, shift, part)
                continue
            cube = elements[child]
            low, high = np.array(cube["from"], float), np.array(cube["to"], float)
            assert np.allclose(cube["origin"], (low + high)/2, atol=1e-3)
            basis = world @ recover.euler_matrix(np.array(cube["rotation"], float))
            centre.append(world @ ((low + high)/2) + shift)
            half.append(np.tile((high - low)/2, (frames, 1)))
            turn.append(basis)
            faces.append([None if f["texture"] is None else (*map(float, f["uv"]), f.get("rotation", 0)//90,
                          int(bool(cube.get("light_emission")))) for f in (cube["faces"][s] for s in recover.SIDES)])
            parts.append(None if part is None else recover.PARTS.index(part))

    for node in doc["outliner"]:
        visit(node, np.tile(np.eye(3), (frames, 1, 1)), np.zeros((frames, 3)), None)
    source = doc["textures"][0]["source"].split(",", 1)[1]
    art = Image.new("RGBA", (256, doc["textures"][0]["height"]))
    art.paste(Image.open(io.BytesIO(base64.b64decode(source))), (0, 0))
    m = np.stack(turn, 1)
    # Quaternion from the rotation matrix through its dominant eigenvector.
    k = np.zeros((*m.shape[:2], 4, 4))
    for i in range(3):
        for j in range(3):
            k[..., i, j] = m[..., i, j] + m[..., j, i]
        k[..., i, i] -= np.trace(m, axis1=-2, axis2=-1)
    k[..., 3, 3] = np.trace(m, axis1=-2, axis2=-1)
    for i, (a, b) in enumerate(((2, 1), (0, 2), (1, 0))):
        k[..., i, 3] = k[..., 3, i] = m[..., a, b] - m[..., b, a]
    quat = np.linalg.eigh(k)[1][..., -1]
    return recover.Tile(0, clip["length"], np.stack(centre, 1), np.stack(half, 1), quat, faces, art, parts if bind else None)


class RecoverTest(unittest.TestCase):
    def test_published_tiles_decode(self):
        for tag, cubes, frames in (("courier", 68, 58), ("manta", 34, 48), ("lantern", 38, 48), ("aurora", 37, 40), ("sunwing", 34, 48)):
            tile = recover.decode(io.BytesIO(tile_data(tag)))
            self.assertEqual((len(tile.faces), len(tile.center)), (cubes, frames), tag)
            self.assertLess(np.abs(np.linalg.norm(tile.quat, axis=-1) - 1).max(), 1e-9)
            self.assertEqual(recover.compare(tile, tile)["position"], 0)

    def test_courier_matches_its_source(self):
        # The only published model whose source survived: decoding must return it up to one scale.
        boxes = json.loads((ROOT/"pack/courier.json").read_text("utf-8-sig"))["boxes"]
        tile = recover.decode(io.BytesIO(tile_data("courier")))
        source = [int(sides[0][0]) for sides in tile.faces]  # one swatch texel per source box
        half = np.array([boxes[i][1] for i in source])
        scale = float((tile.half[0]*half).sum()/(half*half).sum())
        self.assertLess(np.abs(tile.half[0]/scale - half).max(), 1e-3)
        colours = [bytes(tile.art.getpixel((i, 0))[:3]).hex().upper() for i in source]
        self.assertEqual(colours, [boxes[i][2].upper() for i in source])

    def test_recovered_projects_match_the_tiles(self):
        for tag, path in MODELS.items():
            with self.subTest(tag):
                doc = json.loads((ROOT/path).read_text("utf-8"))
                data = tile_data(tag)
                origin = doc["meta"]["recovered_from"]
                self.assertEqual(origin["sha256"], hashlib.sha256(data).hexdigest())
                self.assertEqual(doc["meta"]["format_version"], "4.10")
                self.assertIn("recovered", doc["name"])
                tile = recover.decode(io.BytesIO(data))
                bind, scale = None, 1.
                if tile.parts:
                    options = json.loads((ROOT/path).with_name("manifest.json").read_text("utf-8"))
                    self.assertEqual((options["version"], options["id"], options["animation"]), (1, tag, "idle"))
                    bind = options.get("bind") or {doc["outliner"][0]["name"]: options["attach"]}
                model = evaluate(doc, len(tile.center), bind)
                self.assertEqual([a["name"] for a in doc["animations"]], ["idle"])
                self.assertAlmostEqual(model.period, tile.period)
                if not tile.parts:
                    scale = float(np.sort(tile.half.reshape(-1)).sum()/np.sort(model.half.reshape(-1)).sum())
                    low, high = ((t.center.min((0, 1)) + t.center.max((0, 1)))/2 for t in (tile, model))
                    model = model._replace(center=model.center - high + low/scale)
                    shift = np.median(np.sort(tile.center, 1) - np.sort(model.center, 1)*scale, (0, 1))
                    model = model._replace(center=model.center + shift/scale)
                result = recover.compare(tile, model, scale)
                self.assertTrue(result["comparable"])
                self.assertLess(result["corner"], .012, result)
                self.assertLess(result["size"], .003, result)
                self.assertLess(result["angle"], .02, result)
                self.assertEqual((result["faces"], result["art_pixels"], result["hidden"]), (0, 0, 0))
                if tile.parts:
                    self.assertTrue(sorted(model.parts) == sorted(tile.parts))

    def test_the_loader_plays_recovered_projects_the_same_way(self):
        # The renderer's own path: every key time gives the same set of cube centres and sizes.
        for tag, path in MODELS.items():
            with self.subTest(tag):
                doc = json.loads((ROOT/path).read_text("utf-8"))
                keys = round(doc["animations"][0]["length"]*doc["animations"][0]["snapping"])
                expected = evaluate(doc, keys)
                model = bb.load(ROOT/path)
                motion, = ir.build_motions(model)
                bones = motion.sample(np.arange(keys)*motion.period/keys)[0][:, [c.bone for c in model.cubes]]
                local = np.array([ir.cube_matrix(c) for c in model.cubes])
                low, high = (np.array([getattr(c, side) for c in model.cubes], float) for side in ("lo", "hi"))
                centre = np.einsum("cij,cj->ci", local[..., :3], (low + high)/2) + local[..., 3]
                centre = np.einsum("fcij,cj->fci", bones[..., :3], centre) + bones[..., 3]
                axes = np.einsum("fcij,cjk->fcik", bones[..., :3], local[..., :3])*((high - low)/2)[None, :, None]
                self.assertLess(np.abs(centre - expected.center).max(), 1e-3)
                self.assertLess(np.abs(np.linalg.norm(axes, axis=-2) - expected.half).max(), 1e-3)

    def test_cli_writes_marked_projects(self):
        with tempfile.TemporaryDirectory() as folder:
            rows = recover.recover(TILES, folder, ["lantern", "sunwing"])
            self.assertEqual([r[0] for r in rows], ["lantern", "sunwing"])
            for _, path, info in rows:
                doc = json.loads(path.read_text("utf-8"))
                self.assertEqual(len(doc["elements"]), info["cubes"])
                self.assertIn("不是原始工程", doc["meta"]["recovered_from"]["note"])
            self.assertTrue((Path(folder)/"fashion/sunwing/manifest.json").is_file())


class PerfModelTest(unittest.TestCase):
    def test_presets(self):
        for name, preset in perf_models.PRESETS.items():
            with self.subTest(name):
                doc = perf_models.build(name)
                spec = {**perf_models.DEFAULT, **preset}
                self.assertEqual(len(doc["elements"]), spec["cubes"])
                seen, levels = [], []

                def visit(node, level):
                    levels.append(level)
                    for child in node["children"]:
                        seen.append(child) if isinstance(child, str) else visit(child, level+1)

                for node in doc["outliner"]:
                    visit(node, 1)
                self.assertEqual((len(levels), max(levels)), (spec["bones"], spec["depth"]))
                self.assertEqual(sorted(seen), sorted(e["uuid"] for e in doc["elements"]))
                self.assertEqual(len(set(seen)), len(seen))
                clips = doc["animations"]
                self.assertEqual(sum(len(c["animators"]) for c in clips), spec["animated"])
                size = spec["texture"]
                for element in doc["elements"]:
                    for face in element["faces"].values():
                        self.assertTrue(all(0 <= v <= size for v in face["uv"]))
                for clip in clips:
                    for track in clip["animators"].values():
                        self.assertLessEqual(max(k["time"] for k in track["keyframes"]), spec["seconds"])

    def test_curve_coverage(self):
        def modes(name):
            tracks = perf_models.build(name)["animations"][0]["animators"].values()
            return [k for t in tracks for k in t["keyframes"]]

        curves = modes("curves_128x16")
        self.assertLessEqual({"catmullrom", "bezier"}, {k["interpolation"] for k in curves})
        self.assertTrue(any(isinstance(v, str) for k in curves for v in k["data_points"][0].values()))
        scales = [tuple(k["data_points"][0].values()) for k in modes("scale_128x16") if k["channel"] == "scale"]
        self.assertTrue(any(min(s) < 0 for s in scales) and (0, 0, 0) in scales and any(len(set(s)) == 3 for s in scales))
        self.assertIn("step", {k["interpolation"] for k in modes("step_128x16")})

    def test_deterministic(self):
        names = ["rig_128x8", "curves_128x16"]
        with tempfile.TemporaryDirectory() as folder:
            subprocess.run([sys.executable, "-X", "utf8", str(ROOT/"tools/perf_models.py"), "--output", folder, "--only", *names],
                           check=True, capture_output=True)
            index = json.loads((Path(folder)/"index.json").read_text("utf-8"))["models"]
        self.assertEqual([r["id"] for r in index], names)
        self.assertEqual([r["sha256"] for r in index], [hashlib.sha256(perf_models.dump(n)).hexdigest() for n in names])


if __name__ == "__main__":
    unittest.main()
