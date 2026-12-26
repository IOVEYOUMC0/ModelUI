"""Presentation policies and the opt-in native-mesh prototype."""

import contextlib
import io
import json
import shutil
import tempfile
import unittest
from pathlib import Path
from zipfile import ZipFile

import numpy as np
from PIL import Image

import encode
import backends
import composer
import ir
import make_pack
import native_dynamic
import world
from reference import Tile


def cube(scene=None, emissive=False):
    pixels = np.arange(4 * 4 * 4, dtype=np.uint8).reshape(4, 4, 4)
    pixels[..., 3] = 255
    texture = ir.Texture(Image.fromarray(pixels, "RGBA"))
    faces = [ir.Face(0, (0, 0, 4, 4)) for _ in range(6)]
    model = ir.Model(
        bones=[ir.Bone("root")],
        cubes=[ir.Cube("cube", 0, (-2, -2, -2), (2, 2, 2), (0, 0, 0), (0, 0, 0), faces, emissive)],
        textures=[texture],
    )
    options = {"backend": scene} if scene in ("mesh", "native") else {}
    return model, ir.build_motions(model, options), options


def record(pixels, x, y):
    at = pixels[y, x, :3].astype(int)
    value = at[0] | at[1] << 8 | at[2] << 16
    assert value >> 8 == encode.RASTER_MAGIC
    lighting, dx, dy = (value >> 6) & 3, (value & 7) - 3, ((value >> 3) & 7) - 3
    x, y = x + dx, y + dy
    a, b, c, d = (pixels[y + row, x + column, :3].astype(int)
                  for row, column in ((0, 0), (0, 1), (1, 0), (1, 1)))
    wx = a[0] << 8 | a[1]
    wy = a[2] << 8 | c[0]
    wz = c[1] << 8 | c[2]
    position = (np.array([wx, wy, wz]) - 32768) / 512
    u = b[0] | (b[2] & 7) << 8
    v = b[1] | ((b[2] >> 3) & 7) << 8
    u = (x - dx) + u - 1024
    v = (y - dy) + v - 1024
    normal = (d - 128) / 127
    return position, (u, v), normal, lighting


class PolicyTest(unittest.TestCase):
    def test_header_records_lighting_and_independent_texture_clock(self):
        model, motion, _ = cube()
        image, report, _ = encode.encode(
            model, motion,
            {"lighting": "ambient", "texture_clock": {"speed": .5, "start": .25, "mode": "hold"}},
        )
        pixels = np.asarray(image)
        self.assertEqual(tuple(pixels[0, 31, :3]), (1, 0x82, 4))
        self.assertEqual(tuple(pixels[0, 47, :3]), (0, 64, 0))
        self.assertEqual(report["lighting"], "ambient")
        self.assertEqual(report["texture_clock"], {"speed": .5, "start": 16384 / 65535, "mode": "hold"})

    def test_bad_presentation_values_are_refused(self):
        for options, pattern in (
            ({"lighting": "smooth"}, "directional、ambient 或 emissive"),
            ({"texture_clock": {"speed": .1}}, "步长"),
            ({"texture_clock": {"start": 2}}, "0–1"),
            ({"texture_clock": {"mode": "pingpong"}}, "loop、once 或 hold"),
            ({"backend": "triangle"}, "ray、mesh 或 native"),
        ):
            with self.subTest(options=options), self.assertRaisesRegex(ValueError, pattern):
                encode.presentation(options)

    def test_world_display_contexts_accept_partial_overrides(self):
        low, high = np.array([-1.0, -1.0, -1.0]), np.array([1.0, 1.0, 1.0])
        places = world.places(low, high, {
            "gui": {"scale": .5, "translation": [2, 3, 4]},
            "firstperson_righthand": {"rotation": [10, 20, 30]},
        })
        self.assertEqual(places["gui"]["scale"], [.5, .5, .5])
        self.assertEqual(places["gui"]["translation"], [2.0, 3.0, 4.0])
        self.assertEqual(places["firstperson_righthand"]["rotation"], [10.0, 20.0, 30.0])
        with self.assertRaisesRegex(ValueError, "未知上下文"):
            world.places(low, high, {"inventory": {"scale": 1}})

    def test_shader_features_are_defined_only_in_required_entry_points(self):
        self.assertEqual(make_pack.feature_prefix("entry_item_vertex", mesh=False), "")
        self.assertEqual(make_pack.feature_prefix("entry_outline_vertex", mesh=False), "")
        self.assertEqual(make_pack.feature_prefix("entry_item_vertex", mesh=True), "#define LAB_ENABLE_RASTER\n")
        self.assertEqual(make_pack.feature_prefix("entry_outline_vertex", mesh=True), "#define LAB_ENABLE_RASTER\n")
        self.assertEqual(make_pack.feature_prefix("entry_text_vertex", mesh=True), "")
        self.assertEqual(make_pack.feature_prefix("entry_item_fragment", lightmap_telemetry=True),
                         "#define LAB_LIGHTMAP_TELEMETRY\n")
        raster=Path(__file__).resolve().parents[1].joinpath("pack/shaders/raster.glsl").read_text("utf8")
        self.assertIn("#if !defined(GL_KHR_shader_subgroup_basic) || !defined(GL_KHR_shader_subgroup_ballot)",raster)
        self.assertIn("gl_Position=vec4(2.,2.,2.,1.);",raster)


class TextureClockTest(unittest.TestCase):
    def board(self, fps=7.3, options=None):
        model, motion, _ = cube()
        pixels = np.arange(8 * 3 * 8 * 4, dtype=np.uint8).reshape(8 * 3, 8, 4)
        pixels[..., 3] = 255
        model.textures = [ir.Texture(Image.fromarray(pixels, "RGBA"), 3, fps)]
        model.cubes[0].faces = [ir.Face(0, (0, 0, 8, 8)) for _ in range(6)]
        image, report, _ = encode.encode(model, motion, options or {})
        return image, report, Tile(image)

    def test_fps_speed_phase_and_modes_use_exact_units(self):
        cases = [
            ({"texture_clock": {"speed": 1, "start": 0, "mode": "loop"}}, .4, 2),
            ({"texture_clock": {"speed": .5, "start": .125, "mode": "loop"}}, .4, 1),
            ({"texture_clock": {"speed": 1, "start": .25, "mode": "loop"}}, .4, 0),
            ({"texture_clock": {"speed": 1, "start": 0, "mode": "once"}}, 2, 0),
            ({"texture_clock": {"speed": 1, "start": 0, "mode": "hold"}}, 2, 2),
            ({"texture_clock": {"speed": 0, "start": .75, "mode": "loop"}}, 50, 2),
        ]
        # fps 7.3, three frames: x = seconds * 7.3 * speed + phase.
        for options, seconds, expected in cases:
            with self.subTest(options=options, seconds=seconds):
                _, report, tile = self.board(7.3, options)
                self.assertEqual(report["texture_clock"]["speed"], options["texture_clock"]["speed"])
                self.assertEqual(tile.texture_pages(seconds / 1200)[0], expected)

    def test_old_zero_reserved_fields_mean_legacy_speed_one_loop(self):
        image, _, tile = self.board(8)
        self.assertTrue(tile.head["texture"]["modern"])
        pixels = np.asarray(image).copy()
        pixels[0, 31, :3] = 0
        pixels[0, 47:51, :3] = 0
        legacy = Tile(Image.fromarray(pixels, "RGBA"))
        self.assertFalse(legacy.head["texture"]["modern"])
        self.assertEqual(legacy.head["books"][0][2], 8)
        for seconds in (0, .2, .4, .8, 1.6):
            self.assertEqual(legacy.texture_pages(seconds / 1200)[0], int(seconds * 8) % 3)


class MeshPrototypeTest(unittest.TestCase):
    def test_static_box_writes_descriptor_vertices_and_normals(self):
        model, motion, options = cube("mesh")
        image, report, space = encode.encode(model, motion, options)
        pixels = np.asarray(image)
        self.assertEqual(report["backend"], "mesh")
        self.assertEqual(space["raster"]["faces"], 6)
        self.assertEqual(len(space["raster"]["blocks"]), 6)
        x, y = space["raster"]["blocks"][0]
        expected = [(32, -16, -16), (32, 32, -16), (32, 32, 32), (32, -16, 32)]
        for vertex, position in enumerate(expected):
            column, row = ((0, 0), (1, 0), (1, 1), (0, 1))[vertex]
            got, uv, normal, lighting = record(pixels, x + column, y + row)
            self.assertTrue(np.allclose(got, position, atol=.01), (vertex, got, position))
            self.assertEqual(len(uv), 2)
            self.assertTrue(0 <= uv[0] < image.width and 0 <= uv[1] < image.height)
            self.assertTrue(np.allclose(normal, (1, 0, 0), atol=.01), normal)
            self.assertEqual(lighting, 0)
        for corner, magic in (((0, 0), encode.MAGIC[0]), ((0, image.width - 1), encode.MAGIC[1]),
                              ((image.height - 1, 0), encode.MAGIC[2]),
                              ((image.height - 1, image.width - 1), encode.MAGIC[3])):
            self.assertEqual(tuple(pixels[corner][:3]), magic)

    def test_mesh_assets_replace_the_ray_proxy_with_face_carriers(self):
        model, motion, options = cube("mesh")
        image, _, space = encode.encode(model, motion, options)
        assets, _ = world.assets("sample", image.size, space, options)
        shape = next(value for path, value in assets.items() if "models/item" in path)
        self.assertEqual(len(shape["elements"]), 6)
        carrier = shape["elements"][0]
        self.assertEqual(set(carrier["faces"]), {"south", "east"})
        uv = carrier["faces"]["south"]["uv"]
        self.assertTrue(0 <= uv[0] < uv[2] <= 16 and 0 <= uv[1] < uv[3] <= 16)

    def test_many_faces_wrap_inside_body_without_touching_header_markers(self):
        model, _, _ = cube("mesh")
        original = model.cubes[0]
        model.cubes = [ir.Cube(f"c{i}", 0, (-2 + i * 5, -2, -2), (2 + i * 5, 2, 2),
                               original.pivot, original.rotation, original.faces) for i in range(32)]
        options = {"backend": "mesh", "max_size": 256}
        image, report, space = encode.encode(model, ir.build_motions(model, options), options)
        pixels = np.asarray(image)
        height, width = pixels.shape[:2]
        self.assertGreater(len(space["raster"]["blocks"]), width // 4)
        for (y, x), magic in (((0, 0), encode.MAGIC[0]), ((0, width - 1), encode.MAGIC[1]),
                              ((height - 1, 0), encode.MAGIC[2]), ((height - 1, width - 1), encode.MAGIC[3])):
            self.assertEqual(tuple(pixels[y, x, :3]), magic)
            d = 1 if x == 0 else -1
            self.assertEqual(tuple(pixels[y, x + d, :3]), (int(np.log2(width)), height & 255, height >> 8))
        for x, y in space["raster"]["blocks"]:
            for row, column in ((0, 0), (0, 1), (1, 0), (1, 1)):
                a = pixels[y + row, x + column, :3].astype(int)
                self.assertEqual((a[0] | a[1] << 8 | a[2] << 16) >> 8, encode.RASTER_MAGIC)
        self.assertNotEqual(0x123456 >> 8, encode.RASTER_MAGIC)

    def test_negative_scale_reverses_raster_winding_and_normal(self):
        model, motion, options = cube("mesh")
        model.cubes[0].scale = (-1, 1, 1)
        image, _, space = encode.encode(model, motion, options)
        pixels = np.asarray(image)
        x, y = space["raster"]["blocks"][0]
        normals = [record(pixels, x + column, y + row)[2]
                   for column, row in ((0, 0), (1, 0), (1, 1), (0, 1))]
        self.assertTrue(all(np.allclose(normal, (-1, 0, 0), atol=.02) for normal in normals))

    def test_corrupt_descriptor_fails_signature_before_record_access(self):
        model, motion, options = cube("mesh")
        image, _, space = encode.encode(model, motion, options)
        pixels = np.asarray(image).copy()
        x, y = space["raster"]["blocks"][0]
        pixels[y, x, :3] = (0x34, 0x12, 0x56)
        with self.assertRaises(AssertionError):
            record(pixels, x, y)

    def test_animated_and_emissive_models_are_refused(self):
        model, _, options = cube("mesh")
        def sample(times):
            pose = np.broadcast_to(np.eye(4)[:3, :], (len(times), 1, 3, 4)).copy()
            return pose, np.ones((len(times), 1), bool)
        motion = ir.Motion("move", 1, "loop", sample)
        with self.assertRaisesRegex(ValueError, "只支持静态模型"):
            encode.encode(model, [motion], options)
        model.cubes[0].emissive = True
        image, _, space = encode.encode(model, ir.build_motions(model, options), options)
        pixels = np.asarray(image)
        x, y = space["raster"]["blocks"][0]
        self.assertEqual(record(pixels, x, y)[3], 3)


class NativeBackendTest(unittest.TestCase):
    def test_capability_query_is_public_and_defensive(self):
        self.assertEqual(backends.names(),("ray","mesh","native"))
        info=backends.capabilities("native")
        self.assertFalse(info["needs_core_shader_for_world"])
        self.assertFalse(info["animated"])
        info["world"]=False
        self.assertTrue(backends.capabilities("native")["world"])

    def test_axis_aligned_cube_becomes_a_real_vanilla_element(self):
        model, motion, options = cube("native")
        image, report, space = encode.encode(model, motion, options)
        self.assertEqual(report["backend"], "native")
        assets, _ = world.assets("sample", image.size, space, options)
        shape = next(value for path, value in assets.items() if "models/item" in path)
        self.assertEqual(len(shape["elements"]), 1)
        element = shape["elements"][0]
        self.assertTrue(np.allclose(element["from"], [-16, -16, -16], atol=.02))
        self.assertTrue(np.allclose(element["to"], [32, 32, 32], atol=.02))
        self.assertEqual(set(element["faces"]), {"east", "west", "up", "down", "south", "north"})
        self.assertTrue(all("tintindex" not in face for face in element["faces"].values()))

    def test_native_refuses_geometry_vanilla_cannot_represent(self):
        model, _, _ = cube()
        options = {"backend": "native"}
        triangle = ir.Triangle("tri", 0, ((0, 0, 0), (1, 0, 0), (0, 1, 0)), ((0, 0), (1, 0), (0, 1)), 0)
        model.triangles.append(triangle)
        with self.assertRaisesRegex(ValueError, "任意三角面"):
            encode.encode(model, ir.build_motions(model, options), options)
        model, _, _ = cube("native")
        model.cubes[0].scale = (-1, 1, 1)
        with self.assertRaisesRegex(ValueError, "负缩放|负行列式"):
            encode.encode(model, ir.build_motions(model, options), options)
        model, _, _ = cube("native")
        model.bones[0].rotation = (10, 0, 0)
        _, _, space = encode.encode(model, ir.build_motions(model, options), options)
        self.assertAlmostEqual(space["native_model"]["elements"][0]["rotation"]["x"], 10)

    def test_native_preserves_item_rotation_uv_rotation_and_multiple_materials(self):
        model, _, _ = cube("native")
        cube0=model.cubes[0]
        cube0.rotation=(18,-27,36)
        second=np.full((8,8,4),180,np.uint8); second[...,3]=255
        model.textures.append(ir.Texture(Image.fromarray(second,"RGBA")))
        cube0.faces=[ir.Face(i%2,(0,0,4,4),rotation=1 if i==0 else 0) for i in range(6)]
        image,_,space=encode.encode(model,ir.build_motions(model,{"backend":"native"}),{"backend":"native"})
        assets,_=world.assets("native",image.size,space,{"backend":"native"})
        shape=next(v for k,v in assets.items() if "models/item" in k)
        element=shape["elements"][0]
        self.assertEqual((element["rotation"]["x"],element["rotation"]["y"],element["rotation"]["z"]),(18.0,-27.0,36.0))
        self.assertEqual(element["faces"]["east"]["rotation"],90)
        self.assertEqual({face["texture"] for face in element["faces"].values()},{"#d"})
        self.assertGreater(len({tuple(round(x,3) for x in face["uv"]) for face in element["faces"].values()}),1)

    def test_native_only_zip_contains_no_core_shader_override(self):
        from test_pack import project

        with tempfile.TemporaryDirectory() as folder:
            root=Path(folder)/"checkout"; (root/"pack").mkdir(parents=True); (root/"models").mkdir()
            (root/"pack/gallery.json").write_text("[]","utf8")
            (root/"models/box.bbmodel").write_text(json.dumps(project()),"utf8")
            (root/"models/box.ui.json").write_text(json.dumps(
                {"id":"box","name":"Box","backend":"native"}),"utf8")
            (root/"models/ray.bbmodel").write_text(json.dumps(project()),"utf8")
            output=root/"native.zip"
            with contextlib.redirect_stdout(io.StringIO()):
                make_pack.build_native_only(root,output)
            with ZipFile(output) as archive:
                names=archive.namelist()
                self.assertFalse(any("shaders/" in name for name in names))
                self.assertFalse(any(name.endswith("ray.png") for name in names))
                self.assertTrue(any(name.endswith("box.png") for name in names))
                self.assertTrue(any("/models/item/box.json" in name for name in names))
                self.assertTrue(any("/items/box.json" in name for name in names))
                sprite=next(name for name in names if name.endswith("box.png"))
                with Image.open(io.BytesIO(archive.read(sprite))) as art:
                    self.assertLess(art.width,64)
                    self.assertLess(art.height,12)
                    self.assertNotEqual(tuple(art.getpixel((0,0))[:3]),encode.MAGIC[0])
                shape=json.loads(archive.read(next(name for name in names if "/models/item/box.json" in name)))
                for face in shape["elements"][0]["faces"].values():
                    self.assertTrue(0<=face["uv"][1]<=16 and 0<=face["uv"][3]<=16)

    def test_dynamic_plan_groups_equal_rigid_tracks_and_applies_policy(self):
        texture=ir.Texture(Image.new("RGBA",(4,4),(255,)*4))
        faces=[ir.Face(0,(0,0,4,4)) for _ in range(6)]
        bones=[ir.Bone("root"),ir.Bone("left",0),ir.Bone("right",0)]
        cubes=[ir.Cube(f"c{i}",b,(0,0,0),(2,2,2),(0,0,0),(0,0,0),faces) for i,b in enumerate((0,0,1,2))]
        def sample(times):
            pose=np.broadcast_to(np.eye(4)[:3,:],(len(times),3,3,4)).copy()
            pose[:,1,1,3]=pose[:,2,1,3]=times
            return pose,np.ones((len(times),3),bool)
        result=native_dynamic.plan(ir.Model(bones=bones,cubes=cubes,textures=[texture]),
                                   [ir.Motion("move",1,"loop",sample)],
                                   {"max_entities":1,"update_hz":5,"lod_distance":48})
        self.assertEqual(result["entities"],2)
        self.assertEqual(result["moving_entities"],1)
        self.assertEqual(sorted(sorted(g["cubes"]) for g in result["groups"]),[[0,1],[2,3]])
        self.assertFalse(result["within_limit"])
        self.assertEqual(result["policy"]["update_ticks"],4)
        self.assertEqual(result["transform_updates_per_second"],5)


    def test_grouping_offsets_knots_visibility_and_clip_changes(self):
        model, _, _ = cube("native")
        import copy
        model.bones.append(ir.Bone("other"))
        model.cubes.append(copy.deepcopy(model.cubes[0]))
        model.cubes[1].bone = 1

        def motion(delta=0, pulse=False, hidden=False):
            def sample(t):
                p = np.broadcast_to(np.eye(4)[:3], (len(t), 2, 3, 4)).copy()
                p[:, :, 0, 3] = t[:, None]
                p[:, 1, 0, 3] += 42 + delta + pulse * (abs(t-.123) < .0001)
                v = np.ones((len(t), 2), bool)
                if hidden:
                    v[:, 1] = t < .123
                return p, v
            return ir.Motion("clip", 1, "loop", sample, (.123,), (.123,))

        shared = native_dynamic.plan(model, [motion()], {"update_hz": 13})
        self.assertEqual((shared["entities"], shared["transform_updates_per_second"]), (1, 10))
        for motions in ([motion(pulse=True)], [motion(hidden=True)], [motion(), motion(3)]):
            self.assertEqual(native_dynamic.plan(model, motions)["entities"], 2)


class TelemetryTest(unittest.TestCase):
    def test_patch_emits_all_26_3_lightmap_fields_in_alpha(self):
        source = """void main() {\n    // Calculate block\n    vec4 color = vec4(1.0);\n    fragColor = vec4(color, 1.0);\n}\n"""
        with tempfile.TemporaryDirectory() as folder:
            jar = Path(folder) / "client.jar"
            with ZipFile(jar, "w") as archive:
                archive.writestr(make_pack.CORE + "lightmap.fsh", source)
            patched = make_pack.lightmap_telemetry_source(jar)
        self.assertIn("fragColor = vec4(color, labLightmapByte());", patched)
        self.assertIn("case 17: return lightmapInfo.NightVisionColor[2];", patched)
        self.assertNotIn("fragColor = vec4(color, 1.0);", patched)

    def test_patch_refuses_unknown_vanilla_shader(self):
        with tempfile.TemporaryDirectory() as folder:
            jar = Path(folder) / "client.jar"
            with ZipFile(jar, "w") as archive:
                archive.writestr(make_pack.CORE + "lightmap.fsh", "void main() {}\n")
            with self.assertRaisesRegex(ValueError, "不匹配"):
                make_pack.lightmap_telemetry_source(jar)

    def test_opt_in_build_installs_the_patched_lightmap(self):
        from test_pack import project, stub_jar

        source = """void main() {\n    // Calculate block\n    vec4 color = vec4(1.0);\n    fragColor = vec4(color, 1.0);\n}\n"""
        with tempfile.TemporaryDirectory() as folder:
            root = Path(folder) / "checkout"
            shutil.copytree(Path(__file__).resolve().parents[1] / "pack/shaders", root / "pack/shaders")
            (root / "pack/gallery.json").write_text("[]", "utf8")
            (root / "models").mkdir()
            (root / "models/sample.bbmodel").write_text(json.dumps(project()), "utf8")
            jar = stub_jar(Path(folder) / "client.jar", **{"lightmap.fsh": source})
            output = Path(folder) / "output"
            with contextlib.redirect_stdout(io.StringIO()):
                make_pack.build(root, output=output, jar=jar, lightmap_telemetry=True)
            make_pack.validate_artifacts(output)
            with ZipFile(output / make_pack.PACK) as archive:
                manifest = json.loads(archive.read(make_pack.MANIFEST))
                patched = archive.read(make_pack.CORE + "lightmap.fsh").decode("utf8")
            self.assertTrue(manifest["lightmap_telemetry"])
            self.assertIn("labLightmapByte", patched)
            with ZipFile(output / make_pack.MODULE) as module:
                self.assertIn(make_pack.CORE + "lightmap.fsh",module.namelist())
                self.assertIn("labLightmapByte",module.read(make_pack.CORE+"lightmap.fsh").decode())
                entry=module.read(make_pack.INCLUDE+"entry_item_fragment.glsl").decode()
                self.assertEqual(entry.count("#define LAB_LIGHTMAP_TELEMETRY"),1)
            standalone=Path(folder)/"standalone.zip"
            code,text=composer.run("standalone","--module",output/make_pack.MODULE,"--output",standalone)
            self.assertEqual(code,0,text)
            with ZipFile(standalone) as archive:
                self.assertIn("labLightmapByte",archive.read(make_pack.CORE+"lightmap.fsh").decode())
                entry=archive.read(make_pack.INCLUDE+"entry_item_fragment.glsl").decode()
                self.assertEqual(entry.count("#define LAB_LIGHTMAP_TELEMETRY"),1)


if __name__ == "__main__":
    unittest.main()
