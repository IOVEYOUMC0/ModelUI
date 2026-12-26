"""Staging contract for models exported by optional third-party plugins."""

import json
import base64
import io
import tempfile
import unittest
from pathlib import Path

import bb
import external
from PIL import Image


ROOT = Path(__file__).resolve().parent.parent


class ExternalImportTest(unittest.TestCase):
    def test_example_is_staged_and_validated(self):
        with tempfile.TemporaryDirectory() as temp:
            output = Path(temp)
            result = external.stage(
                ROOT / "examples/manta.bbmodel",
                output,
                model_id="external_manta",
                name="External Manta",
                animations="all",
            )
            settings = json.loads(result.settings.read_text("utf8"))
            self.assertEqual(result.primary, "idle")
            self.assertEqual(result.animations, ())
            self.assertEqual(settings["id"], "external_manta")
            self.assertEqual(settings["file"], "external_manta.bbmodel")
            self.assertNotIn("animation_file", settings)
            model = bb.load(result.model, settings)
            self.assertIn("idle", model.clips)

    def test_different_existing_files_need_explicit_force(self):
        with tempfile.TemporaryDirectory() as temp:
            output = Path(temp)
            external.stage(ROOT / "examples/manta.bbmodel", output,
                           model_id="collision", name="First")
            with self.assertRaisesRegex(ValueError, "--force"):
                external.stage(ROOT / "examples/manta.bbmodel", output,
                               model_id="collision", name="Second")
            self.assertEqual(json.loads((output / "collision.ui.json").read_text("utf8"))["name"], "First")
            result = external.stage(ROOT / "examples/manta.bbmodel", output,
                                    model_id="collision", name="Second", force=True)
            self.assertEqual(json.loads(result.settings.read_text("utf8"))["name"], "Second")

    def test_explicit_selection_and_action_limit(self):
        names = ["idle", "walk", *(f"pose_{index}" for index in range(18))]
        selected, skipped = external._extensions("idle", names, "all")
        self.assertEqual(len(selected), 15)
        self.assertEqual(selected[0], "walk")
        self.assertEqual(skipped, ["pose_14", "pose_15", "pose_16", "pose_17"])
        with self.assertRaisesRegex(ValueError, "最多选择 16"):
            external._extensions("idle", names, ",".join(names[1:]))
        with self.assertRaisesRegex(ValueError, "未找到主动作"):
            external._primary("missing", names)

    def test_invalid_id_does_not_write(self):
        with tempfile.TemporaryDirectory() as temp:
            output = Path(temp)
            with self.assertRaisesRegex(ValueError, "模型 ID"):
                external.stage(ROOT / "examples/manta.bbmodel", output, model_id="Bad/ID")
            self.assertEqual(list(output.iterdir()), [])

    def test_local_texture_and_metadata_are_staged(self):
        source = json.loads((ROOT / "examples/manta.bbmodel").read_text("utf-8-sig"))
        encoded = source["textures"][0]["source"].split(",", 1)[1]
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            origin = root / "export"
            texture = origin / "textures/manta.png"
            texture.parent.mkdir(parents=True)
            texture.write_bytes(base64.b64decode(encoded))
            texture.with_name(texture.name + ".mcmeta").write_text(
                json.dumps({"animation": {"frametime": 1, "frames": [0]}}), "utf8")
            source["textures"][0]["source"] = "textures/manta.png"
            model = origin / "model.bbmodel"
            model.write_text(json.dumps(source), "utf8")

            output = root / "models"
            result = external.stage(model, output, model_id="local_texture")
            self.assertTrue((output / "textures/local_texture/textures/manta.png").is_file())
            self.assertTrue((output / "textures/local_texture/textures/manta.png.mcmeta").is_file())
            self.assertIn("idle", bb.load(result.model).clips)
            old = (output / "textures/local_texture/textures/manta.png").read_bytes()
            with Image.open(texture) as source_image:
                changed = source_image.convert("RGBA")
            changed.putpixel((0, 0), (14, 25, 36, 255))
            changed.save(texture)
            external.stage(model, output, model_id="another", force=True)
            self.assertEqual((output / "textures/local_texture/textures/manta.png").read_bytes(), old)
            self.assertNotEqual((output / "textures/another/textures/manta.png").read_bytes(), old)

    def test_rollback_after_model_replacement(self):
        from unittest.mock import patch
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            source = ROOT / "examples/manta.bbmodel"
            external.stage(source, root, model_id="swap")
            before = {p.name: p.read_bytes() for p in root.iterdir()}
            replace = Path.replace
            def fail(path, dest):
                if path.name == "swap.ui.json" and path.parent.name.startswith(".modelui-import-"):
                    raise PermissionError("busy")
                return replace(path, dest)
            with patch.object(Path, "replace", fail), self.assertRaises(PermissionError):
                external.stage(source, root, model_id="swap", name="other", force=True)
            self.assertEqual({p.name: p.read_bytes() for p in root.iterdir()}, before)

    def test_gecko_sidecar_is_copied_and_selected(self):
        sidecar = {
            "format_version": "1.8.0",
            "animations": {
                "idle": {"animation_length": 1, "bones": {}},
                "parallel0": {"animation_length": 2, "bones": {}},
                "parallel1": {"animation_length": 3, "bones": {}},
            },
        }
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            source = root / "gecko.json"
            source.write_text(json.dumps(sidecar), "utf8")
            output = root / "models"
            result = external.stage(
                ROOT / "examples/manta.bbmodel",
                output,
                model_id="sidecar",
                animation_file=source,
                animation="parallel0",
                animations="idle,parallel1",
            )
            settings = json.loads(result.settings.read_text("utf8"))
            self.assertEqual(settings["animation"], "parallel0")
            self.assertEqual(settings["animations"], ["idle", "parallel1"])
            self.assertEqual(settings["animation_file"], "sidecar.animations.json")
            self.assertTrue(result.animation_file.is_file())
            self.assertEqual(result.animations, ("idle", "parallel1"))

    def test_fixed_molang_parameters_are_baked(self):
        with tempfile.TemporaryDirectory() as temp:
            output = Path(temp)
            result = external.stage(
                ROOT / "examples/manta.bbmodel",
                output,
                model_id="healthy",
                parameters={"query.health": 20, "query.is_sleeping": 0},
                tolerance=.02,
                window=.2,
            )
            settings = json.loads(result.settings.read_text("utf8"))
            self.assertEqual(settings["molang"], {"query.health": 20.0, "query.is_sleeping": 0.0})
            self.assertEqual((settings["tolerance"], settings["window"]), (.02, .2))


if __name__ == "__main__":
    unittest.main()
