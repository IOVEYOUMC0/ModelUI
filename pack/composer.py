"""Runs ModelUI-Composer.jar, the one place where shaders are put together."""

import json
import os
import re
import shutil
import subprocess
import sys
from hashlib import sha256
from pathlib import Path
from tempfile import TemporaryDirectory
from zipfile import ZIP_DEFLATED, ZipFile, ZipInfo

from inputs import need

JAR = Path(__file__).resolve().parent.parent / "composer/ModelUI-Composer.jar"
CORE = "assets/minecraft/shaders/core/"
INCLUDE = "assets/minecraft/shaders/include/"
NAMES = "text.vsh", "text.fsh", "item.vsh", "item.fsh", "rendertype_outline.vsh", "rendertype_outline.fsh"
VANILLA = "modelui/vanilla/"
MODULE = "modelui/module.json"
_java = None
_done = {}


def java():
    """Java 21 or newer. The launcher brings a fitting one for the 26.3 client."""
    global _java
    if _java:
        return _java
    exe = "java.exe" if os.name == "nt" else "java"
    places = [os.environ.get("MODELUI_JAVA"), os.environ.get("JAVA_HOME") and Path(os.environ["JAVA_HOME"], "bin", exe), shutil.which("java")]
    roots = [Path(os.environ.get("ProgramFiles", "/usr/lib/jvm")), Path(os.environ.get("ProgramFiles", "/usr/lib/jvm"), "Java"), Path(os.environ.get("ProgramFiles", "/opt"), "Zulu"),
             Path(os.environ.get("ProgramFiles", "/opt"), "Eclipse Adoptium"), Path(os.environ.get("ProgramFiles", "/opt"), "Microsoft"), Path.home() / ".jdks"]
    for root in roots:
        if root.is_dir():
            places += sorted(root.glob(f"*/bin/{exe}"), reverse=True)
    runtimes = [Path(os.environ.get("APPDATA", Path.home())) / ".minecraft/runtime", Path.home() / ".minecraft/runtime"]
    if os.name == "nt":
        runtimes.append(Path(os.environ.get("LOCALAPPDATA", Path.home())) / "Packages/Microsoft.4297127D64EC6_8wekyb3d8bbwe/LocalCache/Local/runtime")
    for root in runtimes:
        if root.is_dir():
            places += sorted(root.glob(f"*/*/*/bin/{exe}"), reverse=True)
    for place in filter(None, places):
        try:
            text = subprocess.run([str(place), "-version"], capture_output=True, text=True, timeout=30, errors="replace").stderr
        except OSError:
            continue
        version = re.search(r'version "(\d+)', text)
        if version and int(version[1]) >= 21:
            _java = str(place)
            return _java
    raise ValueError("合成着色器需要 Java 21 或更新版本，请安装或用环境变量 MODELUI_JAVA 指定 java 程序")


def run(*args):
    """Exit code and output of one call of the command line."""
    need(JAR.is_file(), f"缺少 {JAR}，请运行 composer/build.ps1")
    done = subprocess.run([java(), "-Xshare:auto", "-XX:TieredStopAtLevel=1", "-jar", str(JAR), *map(str, args)], capture_output=True, text=True, encoding="utf8", errors="replace")
    return done.returncode, done.stdout + done.stderr


def vanilla(jar):
    """What a module needs from the client jar, by its name in the module."""
    with ZipFile(jar) as archive:
        names = [n for n in archive.namelist() if n.startswith(INCLUDE) and n.endswith(".glsl")] + [CORE + n for n in NAMES]
        if CORE + "lightmap.fsh" in archive.namelist():
            names.append(CORE + "lightmap.fsh")
        return {VANILLA + name.removeprefix("assets/minecraft/shaders/"): archive.read(name) for name in names}


def write_module(target, info, assets, originals):
    """info goes into module.json. Text or bytes in assets, by path."""
    files = {**assets, **originals, MODULE: json.dumps({"module": 1, **info}, ensure_ascii=False, indent=2)}
    with ZipFile(target, "w") as archive:
        for name in sorted(files):
            archive.writestr(ZipInfo(name), files[name], compress_type=ZIP_DEFLATED)


def standalone(info, includes, originals, *options):
    """The six composed vanilla shaders by path. Equal input is composed only once in a process."""
    key = sha256(repr((info, sorted(includes.items()), sorted(originals.items()), options, JAR.stat().st_mtime_ns if JAR.is_file() else 0)).encode()).hexdigest()
    if key not in _done:
        with TemporaryDirectory(prefix="modelui-") as temp:
            write_module(Path(temp, "module.zip"), info, includes, originals)
            code, text = run("standalone", "--module", Path(temp, "module.zip"), "--output", Path(temp, "pack.zip"), *options)
            need(code == 0, "着色器合成失败\n" + text)
            with ZipFile(Path(temp, "pack.zip")) as archive:
                _done[key] = {CORE + name: archive.read(CORE + name).decode("utf8") for name in NAMES}
    return _done[key]


if __name__ == "__main__":
    status, output = run(*sys.argv[1:])
    print(output, end="")
    raise SystemExit(status)
