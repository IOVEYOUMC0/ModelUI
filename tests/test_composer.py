"""ModelUI-Composer.jar on third party shaders. Their own look must survive, the models must appear, conflicts must change nothing."""

import json
import os
import re
import shutil
import subprocess
import tempfile
import unittest
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
from zipfile import ZipFile

import numpy as np
from PIL import Image

import shaderpacks
from reference import ROOT
from shaderpacks import CORE, meta
from test_render import missing, Subject, zoo

import composer  # noqa: E402  (reference puts the pack folder on the path)
import make_pack  # noqa: E402

import sys  # noqa: E402
sys.path.insert(0, str(ROOT / "tools/bench"))
import gl  # noqa: E402

HOME = "modelui_26_3/"


def libraries():
    """The LWJGL of the installed client, for the compiler."""
    if "MODELUI_LIBRARIES" in os.environ:
        return Path(os.environ["MODELUI_LIBRARIES"])
    file = gl.RUNTIMES / "26.3/runtime.json"
    if file.is_file():
        for path in (part for part in json.dumps(json.loads(file.read_text("utf8"))).replace("\\\\", "/").replace('"', ";").split(";")):
            if "/org/lwjgl/lwjgl-shaderc/" in path:
                return Path(path.split("/org/lwjgl/")[0])
    return None


def write(folder, files, header=None):
    for name, text in {"pack.mcmeta": header or meta(), **files}.items():
        path = folder / name
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_bytes(text if isinstance(text, bytes) else text.encode())
    return folder


def content(folder):
    if folder.is_file():
        with ZipFile(folder) as pack:
            return {name: pack.read(name) for name in pack.namelist() if not name.endswith("/")}
    return {p.relative_to(folder).as_posix(): p.read_bytes() for p in folder.rglob("*") if p.is_file()}


@unittest.skipIf(missing(), missing())
class ComposerCase:
    """Each test works on small folders. One module with one model serves all."""

    @classmethod
    def setUpClass(cls):
        cls.temp = tempfile.TemporaryDirectory(prefix="modelui-composer-", ignore_cleanup_errors=True)
        cls.work = Path(cls.temp.name)
        cls.addClassCleanup(cls.temp.cleanup)
        cls.jar = ZipFile(gl.JAR)
        cls.addClassCleanup(cls.jar.close)
        cls.vanilla = shaderpacks.Vanilla(cls.jar)
        folder = ROOT / "pack/shaders"
        assets = {f"{make_pack.INCLUDE}{name}.glsl": (folder / f"{name}.glsl").read_text("utf8") for name in make_pack.INCLUDES}
        assets |= {"assets/modelui/textures/item/x.png": b"picture", "assets/modelui/items/x.json": '{"model": {}}'}
        cls.module = cls.work / "module.zip"
        composer.write_module(cls.module, make_pack.shader_info(folder), assets, composer.vanilla(gl.JAR))
        cls.libraries = libraries()

    def call(self, command, pack, *options, code=0, compiler=False):
        report = self.work / f"{self.id()}.json"
        report.unlink(missing_ok=True)
        extra = ("--libraries", self.libraries) if compiler and self.libraries else ("--module", self.module)
        status, text = composer.run(command, "--pack", pack, "--module", self.module, *extra, "--report", report, *options)
        self.assertEqual(status, code, text)
        return json.loads(report.read_text("utf8")) if report.is_file() else text

    def folder(self, name, files=None, header=None):
        return write(self.work / self.id().rsplit(".", 1)[1] / name, files or {}, header)

    # What others changed

    def accept(self, *makers):
        for make in makers:
            with self.subTest(make.__name__):
                files = make(self.vanilla)
                pack = self.folder(make.__name__, files)
                before = content(pack)
                report = self.call("inject", pack, compiler=True)
                self.assertTrue(report["ok"])
                self.assertTrue(all(row["composed"] for row in report["programs"]))
                if self.libraries:
                    self.assertIn("全部通过", report["compile"])
                after = content(pack)
                self.assertEqual({k: v for k, v in after.items() if not k.startswith(HOME) and k != "pack.mcmeta"},
                                 {k: v for k, v in before.items() if k != "pack.mcmeta"})
                for name in files:
                    if name.startswith(CORE):       # their text is in there untouched
                        ours = after[HOME + name].decode()
                        head, rest = files[name].split("\n", 1)
                        self.assertTrue(ours.startswith(head))
                        self.assertIn(rest, ours)


class AcceptTest(ComposerCase, unittest.TestCase):
    """Packs which the composer has to take."""

    def test_accepted_a(self):
        self.accept(*shaderpacks.ACCEPTED[:4])

    def test_accepted_b(self):
        self.accept(*shaderpacks.ACCEPTED[4:8])

    def test_accepted_c(self):
        self.accept(*shaderpacks.ACCEPTED[8:12])

    def test_accepted_d(self):
        self.accept(*shaderpacks.ACCEPTED[12:])


    def test_predefined_macros(self):
        """The parser takes the same macros for given as the client's compiler does."""
        source = (ROOT / "composer/src/lab/modelui/composer/Preprocessor.java").read_text("utf8")
        listed = re.search(r"EXTENSIONS = List\.of\(\((.*?)\)\.split", source, re.S)[1]
        names = ["GL_" + name for part in re.findall(r'"([^"]*)"', listed) for name in part.split()]
        self.assertGreater(len(names), 100)
        text = "".join(f"#if !defined({name}) || {name} != 1\n#error {name}\n#endif\n" for name in names) + "#if __VERSION__ != 330 || VULKAN != 100\n#error version\n#endif\n"

        def every(v):
            return {CORE + name: v(name, ("void main() {", text + "void main() {")) for name in ("text.vsh", "text.fsh")}
        self.accept(every)


class ExtensionTest(ComposerCase, unittest.TestCase):
    """Mesh extension declarations are inserted after #version, deduplicated, and never override disable."""

    def mesh_module(self):
        folder=ROOT/"pack/shaders"
        assets={f"{make_pack.INCLUDE}{name}.glsl":(folder/f"{name}.glsl").read_text("utf8") for name in make_pack.INCLUDES}
        module=self.work/"mesh-module.zip"
        composer.write_module(module,make_pack.shader_info(folder,mesh=True),assets,make_pack.vanilla_sources(gl.JAR,True))
        original=self.module
        self.module=module
        self.addCleanup(setattr,self,"module",original)

    def test_extension_is_inserted_once_after_version(self):
        self.mesh_module()
        source=self.vanilla("item.vsh")
        pack=self.folder("mesh-add",{CORE+"item.vsh":source})
        report=self.call("inject",pack,compiler=True)
        self.assertTrue(report["ok"])
        output=content(pack)[HOME+CORE+"item.vsh"].decode()
        self.assertEqual(output.count("GL_KHR_shader_subgroup_basic : enable"),1)
        self.assertEqual(output.count("GL_KHR_shader_subgroup_ballot : enable"),1)
        version=output.index("#version")
        self.assertLess(output.index("GL_KHR_shader_subgroup_basic"),output.index("void main",version))

    def test_existing_enable_is_not_duplicated(self):
        self.mesh_module()
        source=self.vanilla("item.vsh").replace(
            "#version 330\n","#version 330\n#extension GL_KHR_shader_subgroup_basic : enable\n#extension GL_KHR_shader_subgroup_ballot : enable\n",1)
        pack=self.folder("mesh-existing",{CORE+"item.vsh":source})
        report=self.call("inject",pack,compiler=True)
        self.assertTrue(report["ok"])
        output=content(pack)[HOME+CORE+"item.vsh"].decode()
        self.assertEqual(output.count("GL_KHR_shader_subgroup_basic : enable"),1)
        self.assertEqual(output.count("GL_KHR_shader_subgroup_ballot : enable"),1)

    def test_unrelated_core_shader_is_not_an_asset(self):
        self.module = self.work/"bad-module.zip"
        composer.write_module(self.module, make_pack.shader_info(ROOT/"pack/shaders"),
                              {CORE+"terrain.vsh": b"unrelated"}, composer.vanilla(gl.JAR))
        pack = self.folder("protected")
        before = content(pack)
        self.call("inject", pack, code=2)
        self.assertEqual(content(pack), before)

    def test_effective_extension_scope(self):
        self.mesh_module()
        ext = "GL_KHR_shader_subgroup_basic"
        for i, (lines, expected) in enumerate([
            (f"#if 0\n#extension {ext} : disable\n#endif", 0),
            (f"#extension {ext} : require\n#extension all : disable", 1),
            (f"#extension all : warn\n#extension {ext} : enable", 0),
            (f"/* #extension {ext} : disable */", 0),
            (f"#extension {ext} : warn\n#extension {ext} : disable", 1),
        ]):
            source = self.vanilla("item.vsh").replace("#version 330\n", "#version 330\n" + lines + "\n", 1)
            pack = self.folder(f"scope{i}", {CORE+"item.vsh": source})
            self.call("inject", pack, code=expected)

    def test_telemetry_conflict_and_remove(self):
        folder = ROOT/"pack/shaders"
        assets = {f"{make_pack.INCLUDE}{name}.glsl": make_pack.feature_prefix(name, True) +
                  (folder/f"{name}.glsl").read_text("utf8") for name in make_pack.INCLUDES}
        light = CORE+"lightmap.fsh"
        assets[light] = make_pack.lightmap_telemetry_source(gl.JAR)
        self.module = self.work/"telemetry.zip"
        composer.write_module(self.module, make_pack.shader_info(folder, True), assets, composer.vanilla(gl.JAR))
        pack = self.folder("custom", {light: "// custom lightmap"})
        before = content(pack)
        for args in ((), ("--partial",)):
            self.call("inject", pack, *args, code=1)
            self.assertEqual(content(pack), before)
        pack = self.folder("plain")
        original = content(pack)
        self.call("inject", pack, compiler=True)
        once = content(pack)
        self.assertIn(HOME + light, once)
        self.call("inject", pack)
        self.assertEqual(content(pack), once)
        self.call("remove", pack)
        self.assertEqual(content(pack), original)

    def test_explicit_disable_is_a_diagnostic_conflict(self):
        self.mesh_module()
        source=self.vanilla("item.vsh").replace(
            "#version 330\n","#version 330\n#extension GL_KHR_shader_subgroup_basic : disable\n",1)
        pack=self.folder("mesh-disable",{CORE+"item.vsh":source})
        before=content(pack)
        report=self.call("inject",pack,code=1)
        messages=[p for row in report["programs"] for p in row["problems"] if p["code"]=="extension"]
        self.assertEqual(len(messages),1)
        self.assertIn("显式禁用",messages[0]["message"])
        self.assertEqual(content(pack),before)


class RefuseTest(ComposerCase, unittest.TestCase):
    """Packs which it has to refuse with a reason."""

    def refuse(self, part):
        for name, (files, finding) in list(shaderpacks.refused(self.vanilla).items())[part::3]:
            with self.subTest(name):
                pack = self.folder(name, files)
                before = content(pack)
                report = self.call("inject", pack, code=1)
                self.assertIn(finding, [p["code"] for row in report["programs"] for p in row["problems"] if p["level"] == "error"])
                self.assertTrue(all(p["message"] and p["hint"] for row in report["programs"] for p in row["problems"] if p["level"] == "error"))
                self.assertEqual(content(pack), before)

    def test_refused_a(self):
        self.refuse(0)

    def test_refused_b(self):
        self.refuse(1)

    def test_refused_c(self):
        self.refuse(2)

    def test_compiler_finds_what_parsing_cannot(self):
        """A type error passes the parser. It is the pack's own fault, so the report says so."""
        if not self.libraries:
            self.skipTest("没有客户端的 LWJGL 库")
        pack = self.folder("bad", {CORE + "text.fsh": self.vanilla("text.fsh", ("vec4 color = texColor * vertexColor * ColorModulator;", "vec4 color = vec2(1.0);"))})
        before = content(pack)
        report = self.call("inject", pack, code=1, compiler=True)
        self.assertEqual([p["code"] for row in report["programs"] for p in row["problems"]], ["compile-base"])
        self.assertEqual(content(pack), before)


class PlacesTest(ComposerCase, unittest.TestCase):
    """Packs in unusual states. What cannot be kept is refused before anything is written."""

    def test_old_clients(self):
        """Up to format 64 an entry without "formats" makes the client refuse the pack, from 65 on "formats" alone does."""
        header = json.dumps({"pack": {"description": "x", "pack_format": 46, "supported_formats": [46, 64], "min_format": 46, "max_format": [97, 1]}})
        pack = self.folder("pack", shaderpacks.hud(self.vanilla), header)
        original = content(pack)
        self.call("inject", pack)
        entries = json.loads((pack / "pack.mcmeta").read_text("utf8"))["overlays"]["entries"]
        self.assertEqual([entry["formats"] for entry in entries], [[64, 64], [97, 97]])
        self.assertEqual(entries[-1]["directory"], HOME[:-1])
        self.assertIn("没有改动", self.call("inject", pack)["state"])
        self.call("remove", pack)
        self.assertEqual(content(pack), original)

    def test_output_inside(self):
        pack = self.folder("pack", shaderpacks.hud(self.vanilla))
        before = content(pack)
        for place in (pack / "out", pack / "assets/deep/out"):
            self.assertIn("在资源包里面", self.call("inject", pack, "--output", place, code=2))
        self.assertEqual(content(pack), before)

    def test_own_file_in_our_folder(self):
        pack = self.folder("pack", {CORE + "item.fsh": self.vanilla("item.fsh", ("void main() {", "void draw() {"))})
        self.call("inject", pack, "--partial")
        (pack / CORE / "item.fsh").unlink()
        (pack / HOME / CORE / "item.fsh").write_text("// my own work\n", "utf8")
        before = content(pack)
        for command in ("check", "inject"):
            self.assertEqual([p["code"] for p in self.call(command, pack, code=1)["problems"]], ["modified"])
        self.assertEqual(content(pack), before)

    def test_folder_lost(self):
        """Somebody deleted our folder by hand and left the entry behind."""
        pack = self.folder("pack", shaderpacks.hud(self.vanilla))
        plain = json.loads((pack / "pack.mcmeta").read_text("utf8"))
        self.call("inject", pack)
        left = (pack / "pack.mcmeta").read_text("utf8")
        shutil.rmtree(pack / HOME)
        self.call("remove", pack)
        self.assertEqual(json.loads((pack / "pack.mcmeta").read_text("utf8")), plain)
        (pack / "pack.mcmeta").write_text(left, "utf8")
        self.call("inject", pack)
        self.call("remove", pack)
        self.assertEqual(json.loads((pack / "pack.mcmeta").read_text("utf8")), plain)

    def test_other_bytes(self):
        """Metadata which is no UTF-8 and the comment of a ZIP."""
        pack = self.folder("pack", {"a.txt": "a"})
        (pack / "pack.mcmeta").write_bytes(meta().replace("third party", "§6Gold").encode("latin-1"))
        original = content(pack)
        self.assertEqual([p["code"] for p in self.call("inject", pack)["problems"]], ["encoding"])
        self.call("remove", pack)
        self.assertEqual(content(pack), original)
        archive = pack.parent / "pack.zip"
        with ZipFile(archive, "w") as file:
            file.writestr("pack.mcmeta", meta())
            file.comment = "作者 Bob".encode()
        for command in ("inject", "inject", "remove"):
            self.call(command, archive)
            with ZipFile(archive) as file:
                self.assertEqual(file.comment, "作者 Bob".encode())
                self.assertIsNone(file.testzip())

    def test_archives(self):
        folder = self.folder("pack", {"a.txt": "a"})
        archive, front, target = (folder.parent / name for name in ("pack.zip", "front.zip", "new.zip"))
        with ZipFile(archive, "w") as file:
            file.writestr("pack.mcmeta", meta())
        front.write_bytes(b"\n" + archive.read_bytes())       # Java reads this but never finishes writing it
        for command in ("check", "inject", "remove"):
            self.assertRegex(self.call(command, front, code=2), r"[\\/]front\.zip 不是 ZIP，或文件开头有多余的内容")
        archive.chmod(0o444)
        try:
            self.call("inject", archive, "--output", target)
            first = target.read_bytes()
            self.call("inject", archive, "--output", target)
        finally:
            archive.chmod(0o666)
        self.assertEqual(target.read_bytes(), first)
        self.assertEqual({path.name for path in folder.parent.iterdir()}, {"pack", "pack.zip", "front.zip", "new.zip"})     # no backup, nothing left over


class CompilerTest(ComposerCase, unittest.TestCase):
    """The libraries of the client are unpacked by LWJGL."""

    def test_several_at_once(self):
        """LWJGL falls back to the current folder when it cannot test the temporary one."""
        if not self.libraries:
            self.skipTest("no LWJGL")
        pack, here, temp = self.folder("pack", shaderpacks.hud(self.vanilla)), self.folder("here"), self.folder("temp")
        self.call("inject", pack)
        before = content(here)
        line = [composer.java(), f"-Djava.io.tmpdir={temp}", "-jar", composer.JAR, "verify", "--pack", pack, "--module", self.module, "--libraries", self.libraries]
        runs = [subprocess.Popen(list(map(str, line)), cwd=here, stdout=subprocess.PIPE, stderr=subprocess.STDOUT) for _ in range(6)]
        for run in runs:
            text = run.communicate()[0].decode("utf8", "replace")
            self.assertEqual(run.returncode, 0, text)
        self.assertEqual(content(here), before)
        self.assertEqual({p.parts[0] for p in (path.relative_to(temp) for path in temp.rglob("*.*") if path.is_file())} - {"pack.mcmeta"}, {"modelui-composer"})


class FilesTest(ComposerCase, unittest.TestCase):
    """What is written, kept and taken back."""

    def test_repeat_update_remove(self):
        pack = self.folder("pack", shaderpacks.hud(self.vanilla), json.dumps(json.loads(meta()), indent=7))
        before = content(pack)
        self.call("inject", pack)
        first = content(pack)
        self.assertIn("没有改动", self.call("inject", pack)["state"])
        self.assertEqual(content(pack), first)
        # A new version of the third party shader is picked up from its own file.
        write(pack, shaderpacks.heads(self.vanilla), (pack / "pack.mcmeta").read_text("utf8"))
        self.call("inject", pack)
        self.assertNotEqual(content(pack), first)
        self.assertIn(b"rgb.r >= 1", content(pack)[HOME + CORE + "text.vsh"])
        write(pack, shaderpacks.hud(self.vanilla), (pack / "pack.mcmeta").read_text("utf8"))
        self.call("inject", pack)
        self.assertEqual(content(pack), first)
        self.call("remove", pack)
        self.assertEqual(content(pack), before)
        self.assertFalse((pack / HOME).exists())
        self.call("remove", pack, code=1)

    def test_touched_since(self):
        """Neither a hand edited result nor a changed pack.mcmeta may be lost."""
        pack = self.folder("pack", shaderpacks.emissive(self.vanilla))
        self.call("inject", pack)
        header = json.loads((pack / "pack.mcmeta").read_text("utf8"))
        header["pack"]["description"] = "new"
        header["overlays"]["entries"].append({"directory": "later", "min_format": 97, "max_format": 98})
        (pack / "pack.mcmeta").write_text(json.dumps(header), "utf8")
        self.call("inject", pack)
        header = json.loads((pack / "pack.mcmeta").read_text("utf8"))
        self.assertEqual([e["directory"] for e in header["overlays"]["entries"]], ["later", HOME[:-1]])
        self.assertEqual(header["pack"]["description"], "new")
        with (pack / HOME / CORE / "item.vsh").open("a") as file:
            file.write("// mine\n")
        before = content(pack)
        self.assertEqual(self.call("inject", pack, code=1)["problems"][0]["code"], "modified")
        self.assertEqual(self.call("remove", pack, code=1)["problems"][0]["code"], "modified")
        self.assertEqual(content(pack), before)

    def test_repacked(self):
        """Steps which pack pictures and JSON anew, such as CraftEngine's optimize, are no edit by hand."""
        pack = self.folder("pack", shaderpacks.hud(self.vanilla))
        original = content(pack)
        self.call("inject", pack)
        files = [path for path in (pack / HOME).rglob("*") if path.suffix in (".png", ".json") and path.name != "modelui.json"]
        self.assertTrue({path.suffix for path in files} == {".png", ".json"}, files)
        for path in files:
            path.write_bytes(path.read_bytes() + b" ")
        self.assertEqual([p["code"] for p in self.call("inject", pack)["problems"]], ["repacked"])
        self.assertEqual(self.call("inject", pack)["problems"], [])
        files[0].write_bytes(b"x")
        self.call("remove", pack)
        self.assertEqual(content(pack), original)

    def test_other_encoding(self):
        """The client replaces what is no UTF-8 and goes on, so a comment in GBK is no reason to stop."""
        pack = self.folder("pack")
        file = pack / CORE / "text.vsh"
        file.parent.mkdir(parents=True)
        file.write_bytes(self.vanilla("text.vsh").replace("void main", "// 文字\nvoid main").encode("gbk"))
        self.assertEqual([p["code"] for p in self.call("inject", pack, compiler=True)["problems"]], ["encoding"])
        self.assertIn("\ufffd", (pack / HOME / CORE / "text.vsh").read_text("utf8"))

    def test_zip(self):
        folder = self.folder("pack", {**shaderpacks.renamed(self.vanilla), "assets/x/lang/zh_cn.json": '{"a":"文字"}', "assets/x/空 格.txt": "x"})
        pack = folder.parent / "pack.zip"
        with ZipFile(pack, "w") as archive:
            for name, data in content(folder).items():
                archive.writestr(name, data)
        original = pack.read_bytes()
        apart = folder.parent / "apart.zip"
        self.call("inject", pack, "--output", apart)
        self.assertEqual(pack.read_bytes(), original)
        self.call("inject", pack)
        self.assertEqual(content(pack), content(apart))
        self.assertEqual(Path(f"{pack}.modelui.bak").read_bytes(), original)
        written = pack.read_bytes()
        self.assertIn("没有改动", self.call("inject", pack)["state"])
        self.assertEqual(pack.read_bytes(), written)
        status, text = composer.run("rollback", "--pack", pack)
        self.assertEqual((status, pack.read_bytes(), Path(f"{pack}.modelui.bak").read_bytes()), (0, original, written), text)
        composer.run("rollback", "--pack", pack)
        self.call("remove", pack)
        self.assertEqual(content(pack), content(folder))
        self.assertEqual([p.name for p in folder.parent.iterdir() if p.name.startswith(".")], [])
        for name, data in (("cut.zip", original[: len(original) // 2]), ("text.zip", b"no zip at all")):
            broken = folder.parent / name
            broken.write_bytes(data)
            self.assertEqual(composer.run("inject", "--pack", broken, "--module", self.module)[0], 2)
            self.assertEqual(broken.read_bytes(), data)

    def test_partial(self):
        """Only on request, and the report names what is missing."""
        pack = self.folder("pack", shaderpacks.refused(self.vanilla)["early depth"][0])
        report = self.call("inject", pack, "--partial")
        self.assertEqual([row["composed"] for row in report["programs"]], [True, False, False])
        self.assertNotIn(HOME + CORE + "rendertype_outline.vsh", content(pack))
        self.assertNotIn(HOME + CORE + "item.fsh", content(pack))
        self.assertFalse(report["ok"])

    # pack.mcmeta


class LayersTest(ComposerCase, unittest.TestCase):
    """Overlays, other folders, adapters and packs merged by hand."""

    def test_overlays(self):
        """The base is what a 26.3 client would see, and other versions stay as they were."""
        text = self.vanilla("text.fsh", ("vec4 color = texColor", "vec4 color = NAME * texColor"))
        name = CORE + "text.fsh"
        files = {name: "nonsense for an old version", **{f"{o}/{name}": text.replace("NAME", f"vec4({n}.0)") for n, o in enumerate(("low", "high", "other"))}}
        entry = lambda d, a, b, **more: {"directory": d, "min_format": a, "max_format": b, **more}
        new = [entry("low", 90, 97), entry("high", [97, 1], [98, 0]), entry("other", [97, 2], 99)]
        report = self.call("inject", pack := self.folder("new", files, meta((90, 0), (99, 0), new)))
        self.assertEqual(report["programs"][0]["base"]["text.fsh"], "high/")
        self.assertIn(b"vec4(1.0) * texColor", content(pack)[f"{HOME}{name}"])
        entries = json.loads(content(pack)["pack.mcmeta"])["overlays"]["entries"]
        self.assertEqual(entries, [*new, {"directory": HOME[:-1], "min_format": [97, 1], "max_format": [97, 1]}])
        # With one entry for old versions every entry needs the old field too, or the client drops the whole pack.
        old = [entry("low", 34, 97, formats=[34, 64]), entry("high", 97, 98, formats={"min_inclusive": 97, "max_inclusive": 98})]
        pack = self.folder("old", files, json.dumps({"pack": {"description": "x", "min_format": 34, "max_format": 98, "pack_format": 34, "supported_formats": [34, 64]}, "overlays": {"entries": old}}))
        self.call("inject", pack)
        self.assertEqual(json.loads(content(pack)["pack.mcmeta"])["overlays"]["entries"][-1],
                         {"directory": HOME[:-1], "min_format": [97, 1], "max_format": [97, 1], "formats": [97, 97]})
        for name, entries in (("half", [{"directory": "low", "min_format": 97}]), ("mixed", [entry("low", 34, 97, formats=[34, 64]), entry("high", 97, 98)]),
                              ("directory", [entry("a/b", 97, 98)]), ("order", [entry("low", 98, 97)])):
            with self.subTest(name):
                pack = self.folder(name, {}, meta(overlays=entries))
                self.assertEqual(self.call("inject", pack, code=1)["problems"][0]["code"], "mcmeta")

    def test_foreign_folder(self):
        pack = self.folder("pack", {HOME + "readme.txt": "somebody else"})
        self.assertEqual(self.call("inject", pack, code=1)["problems"][0]["code"], "record")
        self.assertEqual((pack / HOME / "readme.txt").read_text(), "somebody else")
        self.assertEqual(self.call("inject", self.folder("headless", {}, "{"), code=1)["problems"][0]["code"], "mcmeta")

    # Working with other tools

    def test_standalone_inside_another_pack(self):
        """Somebody merged the finished pack by hand. Its shaders are recognised and rebuilt, not wrapped twice."""
        alone = self.work / "alone.zip"
        self.assertEqual(composer.run("standalone", "--module", self.module, "--output", alone)[0], 0)
        pack = self.folder("pack", {k: v for k, v in content(alone).items() if k != "pack.mcmeta"})
        self.call("inject", pack)
        text = content(pack)[HOME + CORE + "text.vsh"].decode()
        self.assertEqual(text, content(alone)[CORE + "text.vsh"].decode())
        self.assertEqual(text.count("prologue"), 1)
        self.assertNotIn(HOME + "assets/modelui/textures/item/x.png", content(pack))      # equal files are not written twice
        changed = text.replace("texCoord0 = UV0;", "texCoord0 = UV0 * 2.0;")
        report = self.call("inject", self.folder("edited", {CORE + "text.vsh": changed}), code=1)
        self.assertIn("injected", [p["code"] for row in report["programs"] for p in row["problems"]])

    def test_adapter(self):
        """Names given by hand settle what cannot be guessed."""
        files, _ = shaderpacks.refused(self.vanilla)["light renamed"]
        settings = {"client": "26.3", "programs": {"core/item": {"fragment": {"LAB_LIGHT": "light"}}}}
        path = self.work / "adapter.json"
        path.write_text(json.dumps(settings), "utf8")
        report = self.call("inject", self.folder("light", files), "--adapter", path, compiler=True)
        self.assertEqual(report["programs"][1]["bindings"]["LAB_LIGHT"], "light")
        path.write_text(json.dumps({"client": "26.3", "programs": {"core/text": {"locations": {"LAB_LOC_WIRE": 8}}}}), "utf8")
        self.call("inject", pack := self.folder("place", shaderpacks.hud(self.vanilla)), "--adapter", path, compiler=True)
        self.assertIn(b"#define LAB_LOC_WIRE 8\n", content(pack)[HOME + CORE + "text.fsh"])
        for bad in ({"client": "26.2", "programs": {}}, {"client": "26.3", "programs": {"core/none": {}}},
                    {"client": "26.3", "programs": {"core/text": {"vertex": {"gl_Position": "x"}}}}):
            path.write_text(json.dumps(bad), "utf8")
            self.assertEqual(composer.run("inject", "--pack", self.folder("bad"), "--module", self.module, "--adapter", path)[0], 2)

    def test_verify(self):
        """A pack merged by hand: our code without the marks, straight in the shaders of the pack."""
        source = self.folder("source", shaderpacks.hud(self.vanilla))
        self.call("inject", source)
        made = content(source)
        files = {name.removeprefix(HOME): data for name, data in made.items() if name.startswith(HOME) and name.endswith((".vsh", ".fsh", ".glsl"))}
        files = {name: "\n".join(line for line in data.decode().split("\n") if ">>> ModelUI" not in line and "<<< ModelUI" not in line) for name, data in files.items()}
        good = self.folder("good", files)
        before = content(good)
        self.assertTrue(self.call("verify", good, compiler=True)["ok"])
        self.assertEqual(self.call("check", good, code=1)["programs"][0]["problems"][0]["code"], "injected")
        self.assertEqual(content(good), before)
        name = CORE + "text.fsh"
        for label, text, code in (("half", self.vanilla("text.fsh"), "carrier"), ("always", files[name].replace("#if defined(IS_GUI) && !defined(IS_GRAYSCALE)", "#if 1"), "carrier"),
                                  ("place", files[name].replace("LAB_LOC_WIRE 6", "LAB_LOC_WIRE 5"), "interface"), ("name", files[name].replace("void main() {", "int labStack;\nvec3 labMain;\nvoid labDraw() {}\nvoid main() {"), "symbol")):
            with self.subTest(label):
                report = self.call("verify", self.folder(label, {**files, name: text}), code=0 if code == "interface" and not self.libraries else 1, compiler=True)
                self.assertIn(code, [p["code"] for row in report["programs"] for p in row["problems"]])

    def test_manual(self):
        pack = self.folder("pack", shaderpacks.refused(self.vanilla)["early depth"][0])
        output = self.work / "manual"
        status, text = composer.run("manual", "--pack", pack, "--module", self.module, "--output", output)
        self.assertEqual(status, 0, text)
        files = content(output)
        self.assertIn("shaders/text.vsh", files)
        self.assertNotIn("shaders/item.fsh", files)
        self.assertIn("early_fragment_tests", files["接入说明.md"].decode())
        contract = json.loads(files["interface.json"])
        self.assertEqual(set(contract["programs"]), {"core/text", "core/item", "core/rendertype_outline"})
        self.assertEqual(contract["module"]["protocol"], make_pack.PROTOCOL)
        self.assertEqual({n for n in files if n.startswith("renderer/")}, {"renderer/" + n for n in content(self.module) if n.startswith("assets/")})


@unittest.skipIf(missing(), missing())
class ComposedLookTest(unittest.TestCase):
    """Pictures from the composed shaders next to pictures from the third party's own."""

    SIZE = 120, 80

    @classmethod
    def setUpClass(cls):
        with tempfile.TemporaryDirectory(prefix="modelui-look-", ignore_cleanup_errors=True) as folder:
            try:
                cls.render(Path(folder))
            except RuntimeError as error:
                if "context unavailable" in str(error) or "glfwInit" in str(error):
                    raise unittest.SkipTest("没有可用的 OpenGL 4.5 上下文") from error
                raise

    @classmethod
    def render(cls, work):
        folder = ROOT / "pack/shaders"
        includes = {f"{make_pack.INCLUDE}{name}.glsl": (folder / f"{name}.glsl").read_text("utf8") for name in make_pack.INCLUDES}
        module = work / "module.zip"
        composer.write_module(module, make_pack.shader_info(folder), includes, composer.vanilla(gl.JAR))
        model, options = zoo("boxes")
        subject = Subject("boxes", model, options, True)
        w, h = subject.image.size
        atlas = np.random.default_rng(3).integers(0, 256, (256, 512, 4), np.uint8)
        atlas[40 : 40 + h, 24 : 24 + w] = np.asarray(subject.image)
        Image.fromarray(atlas, "RGBA").save(work / "atlas.png")
        Image.new("RGBA", (16, 16), (255,) * 4).save(work / "white.png")
        uv = 24 / 512, 40 / 256, (24 + w) / 512, (40 + h) / 256
        glyphs, view = [], []
        colours = (255, 255, 255), (254, 1, 0), (254, 2, 0), (1, 0, 0), (3, 0, 0), (41, 128, 185), (255, 0, 0), (100, 7, 9)
        for i, colour in enumerate(colours):
            glyphs += gl.quad(4 + 14 * i, 30 + 3 * i, 8, 8, ((7 * i + .5) / 512, 100 / 256, (7 * i + 8.5) / 512, 108 / 256), [c / 255 for c in colour] + [.8])
        for x, colour in ((10, (4, 0, 0)), (70, (64 | 21, 16, 32))):
            view += gl.quad(x, 20, 8, 8, uv, [c / 255 for c in colour] + [1])
        with ZipFile(gl.JAR) as jar:
            vanilla = shaderpacks.Vanilla(jar)
            packs = {make.__name__: write(work / make.__name__, make(vanilla)) for make in shaderpacks.ACCEPTED if any("text." in n for n in make(vanilla))}
        packs["vanilla"] = write(work / "vanilla", {})
        programs, jobs = {}, []
        draw = lambda name, vertices: [gl.draw(name, vertices, {"Sampler0": "atlas", "Sampler2": "white"}, gl.gui_blocks(*cls.SIZE, 3.7), blend=False)]
        with ThreadPoolExecutor(4) as pool:
            done = {name: pool.submit(composer.run, "inject", "--pack", pack, "--module", module, "--output", work / f"{name}_composed") for name, pack in packs.items()}
        for name, pack in packs.items():
            for kind in ("own", "composed"):
                if kind == "composed":
                    status, text = done[name].result()
                    make_pack.need(status == 0, text)
                    pack = work / f"{name}_composed"
                    shutil.copytree(pack / HOME / "assets", pack / "assets", dirs_exist_ok=True)       # what the overlay does in the game
                programs[f"{name}_{kind}"] = gl.Pack(pack).program("text", ("IS_GUI",))
                jobs.append(dict(name=f"glyph_{name}_{kind}", width=cls.SIZE[0], height=cls.SIZE[1], draws=draw(f"{name}_{kind}", glyphs)))
            jobs.append(dict(name=f"model_{name}", width=cls.SIZE[0], height=cls.SIZE[1], draws=draw(f"{name}_composed", view)))
        _, cls.images, _ = gl.run(programs, {"atlas": work / "atlas.png", "white": work / "white.png"}, jobs, work / "gl")
        cls.names = list(packs)

    def test_own_look_survives(self):
        for name in self.names:
            with self.subTest(name):
                own, composed = self.images[f"glyph_{name}_own"], self.images[f"glyph_{name}_composed"]
                self.assertGreater(np.unique(own.reshape(-1, 4), axis=0).shape[0], 20)
                np.testing.assert_array_equal(own, composed)

    def test_the_packs_differ(self):
        """Otherwise the test above would prove nothing."""
        for name in set(self.names) - {"vanilla", "renamed", "called_color"}:
            with self.subTest(name):
                self.assertTrue((self.images[f"glyph_{name}_own"] != self.images["glyph_vanilla_own"]).any())

    def test_same_models_everywhere(self):
        want = self.images["model_vanilla"]
        self.assertGreater((want[:, :60, 3] > 0).sum(), 200)
        self.assertGreater((want[:, 60:, 3] > 0).sum(), 200)
        for name in self.names:
            with self.subTest(name):
                np.testing.assert_array_equal(self.images[f"model_{name}"], want)


if __name__ == "__main__":
    unittest.main()
