"""Offscreen rendering with the patched vanilla 26.3 shaders. Images, GPU time and fetch counts."""

import json
import os
import re
import subprocess
import tempfile
from pathlib import Path
from zipfile import ZipFile

import numpy as np

HERE = Path(__file__).resolve().parent
RUNTIMES = Path(os.environ.get("MODELUI_RUNTIME_ROOT", Path.home() / ".modelui/runtime"))
JAR = Path(os.environ.get("MODELUI_CLIENT_JAR", Path.home() / ".minecraft/versions/26.3/26.3.jar"))
_JAVA_HOME = os.environ.get("JAVA_HOME") or os.environ.get("MODELUI_JAVA_HOME")
JAVA = Path(_JAVA_HOME or Path.home() / ".jdks/java-25") / "bin"
TEXT = {"0": "Position", "1": "Color", "2": "UV0", "3": "UV2"}
ITEM = {"0": "Position", "1": "Color", "2": "UV0", "3": "UV1", "4": "UV2", "6": "Normal"}
IDENTITY = np.eye(4).T.ravel().tolist()


def classpath():
    """Any 1.21.11 LWJGL set works; 26.3 itself ships without GLFW."""
    spec = json.loads((RUNTIMES / "1.21.11/runtime.json").read_text("utf8"))["classpath"]
    paths = spec if isinstance(spec, list) else spec.split(os.pathsep)
    return os.pathsep.join(p for p in paths if "lwjgl" in p or "gson" in p)


def preprocess(source, files, defines=()):
    """Resolve pack includes, then map the two Vulkan-only names to desktop GL."""
    def include(match):
        ns, path = match[1].split(":")
        return preprocess(files(f"assets/{ns}/shaders/include/{path}"), files)

    source = re.sub(r"^#include <([^>]+)>[^\n]*$", include, source, flags=re.M)
    source = source.replace("gl_VertexIndex", "gl_VertexID")
    if defines:
        head, rest = source.split("\n", 1)
        source = head + "\n" + "".join(f"#define {d}\n" for d in defines) + rest
    return source


class Pack:
    """Overlay a resource pack folder or zip on the vanilla client jar."""

    def __init__(self, path):
        self.path = Path(path)
        self.zip = None if self.path.is_dir() else ZipFile(self.path)
        self.vanilla = ZipFile(JAR)
        self.names = set(self.zip.namelist()) if self.zip else None

    def bytes(self, name):
        if self.zip:
            if name in self.names:
                return self.zip.read(name)
        elif (self.path / name).is_file():
            return (self.path / name).read_bytes()
        return self.vanilla.read(name)

    def text(self, name):
        return self.bytes(name).decode("utf8")

    def program(self, core, defines=(), count=False):
        base = ("RENDERPEARL_DEPTH_IS_ZERO_TO_ONE", *defines) + (("LAB_COUNT",) if count else ())
        vert, frag = (preprocess(self.text(f"assets/minecraft/shaders/core/{core}.{x}"), self.text, base) for x in ("vsh", "fsh"))
        if count:
            # Count every texelFetch issued by the fragment stage of the lab code.
            # The last main is ours. An earlier one belongs to the shader below and has another name on a carrier.
            frag = re.sub(r"\btexelFetch\(", "labCounted(", frag)
            frag = re.sub(r"(?s)(.*)\bvoid main\(\)", r"\1void labMain()", frag)
            at = frag.index("uniform sampler2D Sampler0;") + len("uniform sampler2D Sampler0;")
            frag = (frag[:at] + "\nint labFetches=0;\nvec4 labCounted(sampler2D s,ivec2 p,int l){labFetches++;return texelFetch(s,p,l);}\n" + frag[at:]
                    + "\nvoid main() {\n    labMain();\n    fragColor=vec4(float(labFetches&255)/255.,float(labFetches>>8)/255.,0.,1.);\n}\n")
        return vert, frag


def vertex(pos, color=(1, 1, 1, 1), uv=(0, 0), uv1=(0, 10), uv2=(240, 240), normal=(0, 1, 0)):
    return [*pos, *color, *uv, *uv1, *uv2, *normal]


def quad(x, y, w, h, uv=(0, 0, 1, 1), color=(1, 1, 1, 1), z=0):
    """Vanilla glyph order: top left, bottom left, bottom right, top right."""
    u, v, U, V = uv
    return sum((vertex((px, py, z), color, (a, b)) for px, py, a, b in
                ((x, y, u, v), (x, y + h, u, V), (x + w, y + h, U, V), (x + w, y, U, v))), [])


def gui_blocks(width, height, seconds):
    """GUI projection, y down, no depth. GameTime is a fraction of 24000 ticks."""
    proj = np.array([[2 / width, 0, 0, -1], [0, -2 / height, 0, 1], [0, 0, -.0005, .5], [0, 0, 0, 1]])
    return {
        "Projection": proj.T.ravel().tolist(),
        "DynamicTransforms": [*IDENTITY, *IDENTITY, 1, 1, 1, 1, 0, 0, 0, 0],
        "Globals": ["i:0", "i:0", "i:0", 0, 0, 0, 0, (seconds / 1200) % 1, width, height, "i:0", "i:0"],
    }


def draw(program, vertices, samplers, blocks, attributes=TEXT, depth=False, blend=True, cull=True):
    return dict(program=program, vertices=vertices, samplers=samplers, blocks=blocks, attributes=attributes,
                depth=depth, blend=blend, cull=cull)


def compiled(folder):
    target = folder / "GlBench.class"
    source = HERE / "GlBench.java"
    if not target.exists() or target.stat().st_mtime < source.stat().st_mtime:
        subprocess.run([JAVA / "javac", "-nowarn", "-cp", classpath(), "-d", folder, source], check=True)
    return folder


def run(programs, textures, jobs, work=None):
    """programs: name → (vsh, fsh). textures: name → png path. Returns timings and RGBA images."""
    work = Path(work or tempfile.mkdtemp(prefix="modelui-gl-"))
    work.mkdir(parents=True, exist_ok=True)
    spec = {"programs": {}, "textures": {k: str(v) for k, v in textures.items()}, "jobs": jobs}
    for i, (name, (vert, frag)) in enumerate(programs.items()):
        spec["programs"][name] = {}
        for ext, code in (("vsh", vert), ("fsh", frag)):
            path = work / f"p{i}.{ext}"
            path.write_text(code, "utf8")
            spec["programs"][name][ext] = str(path)
    for i, job in enumerate(jobs):
        job.setdefault("clear", [0, 0, 0, 0])
        job.setdefault("repeat", 1)
        if job.pop("image", True):
            job["out"] = str(work / f"j{i}.rgba")
        if job.pop("want_depth", False):
            job["depth_out"] = str(work / f"j{i}.depth")
    (work / "job.json").write_text(json.dumps(spec), "utf8")
    result = subprocess.run([JAVA / "java", "--enable-native-access=ALL-UNNAMED", f"-Djava.io.tmpdir={work}",
                             "-cp", f"{compiled(work)}{os.pathsep}{classpath()}", "GlBench", work / "job.json", work / "result.json"],
                            capture_output=True, text=True, encoding="utf8", errors="replace")
    if result.returncode:
        raise RuntimeError((result.stdout + result.stderr)[-6000:])
    report = json.loads((work / "result.json").read_text("utf8"))
    images, depths = {}, {}
    for job in jobs:
        if "out" in job:
            images[job["name"]] = np.fromfile(job["out"], np.uint8).reshape(job["height"], job["width"], 4)[::-1]
        if "depth_out" in job:
            depths[job["name"]] = np.fromfile(job["depth_out"], np.float32).reshape(job["height"], job["width"])[::-1]
    report["ns"] = {j["name"]: np.array(j["ns"]) for j in report.pop("jobs")}
    return report, images, depths
