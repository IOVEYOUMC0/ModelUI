"""Development benchmark. Requires psutil. Run from the repository root with JDK 25."""
import argparse
import json
import os
from pathlib import Path
import re
import statistics
import subprocess
import sys
import tempfile
import time
import zipfile

import psutil


def measured(cmd, folder, java):
    log = folder.with_suffix(".log")
    with log.open("wb") as f:
        start = time.perf_counter()
        process = subprocess.Popen(cmd, stdout=f, stderr=subprocess.STDOUT)
        peak = 0
        child = psutil.Process(process.pid)
        while process.poll() is None:
            try:
                info = child.memory_info()
                peak = max(peak, getattr(info, "peak_wset", info.rss))
            except psutil.NoSuchProcess:
                break
            time.sleep(.005)
        process.wait()
        elapsed = time.perf_counter() - start
    text = log.read_text("utf8", errors="replace")
    if process.returncode:
        raise RuntimeError(text)
    result = dict(wallMs=round(elapsed * 1000), peakRSSMiB=round(peak / 2**20, 2))
    if java:
        data = [json.loads(line) for line in text.splitlines() if line.startswith("{")][-1]
        pauses = re.findall(r"GC\(\d+\) Pause .*?([\d.]+)ms", text)
        result.update(compileMs=data["elapsedMs"], hits=data["cacheHits"],
                      pauses=len(pauses), pauseMs=sum(map(float, pauses)))
    pack = folder / "ModelUI-Lab.zip"
    result.update(pack=pack.stat().st_size, module=(folder / "ModelUI-Lab-module.zip").stat().st_size)
    with zipfile.ZipFile(pack) as z:
        result["png"] = {Path(e.filename).stem: e.file_size for e in z.infolist()
                         if "textures/item/" in e.filename and e.filename.endswith(".png")}
        result["outfitPng"] = sum(e.file_size for e in z.infolist()
                                  if "textures/wardrobe/" in e.filename and e.filename.endswith(".png"))
    result["dataPng"] = sum(result["png"].values())
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--baseline", type=Path, required=True)
    parser.add_argument("--client", type=Path, help="optional 26.3 assets jar for the Python reference")
    parser.add_argument("--rounds", type=int, default=3)
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    # Windows PATH may resolve to an Oracle launcher that starts a separate JVM.
    # Sample the JVM process itself, not the small forwarding executable.
    java = Path(os.environ["JAVA_HOME"]) / "bin" / ("java.exe" if os.name == "nt" else "java") if "JAVA_HOME" in os.environ else "java"
    if os.name == "nt" and java == "java":
        parser.error("Set JAVA_HOME to a JDK directory to measure the JVM directly")
    root = Path(tempfile.mkdtemp(prefix="compiler-bench-", dir="build"))
    results = {}
    for i in range(args.rounds):
        for tag, jar in (("old", args.baseline), ("new", "cli/build/libs/ModelUI-CLI.jar")):
            cache = root / f"{tag}-{i}-cache"
            for kind in ("cold", "hit"):
                folder = root / f"{tag}-{i}-{kind}"
                cmd = [java, "-Xms64m", "-Xmx512m", "-Xlog:gc", "-jar", jar, "build",
                       "--jobs", "2", "--output", folder, "--cache", cache]
                row = measured(cmd, folder, True)
                assert row["hits"] == (3 if kind == "hit" else 0)
                if tag == "new" and kind == "hit":
                    for f in folder.iterdir():
                        assert f.read_bytes() == (root / f"new-{i}-cold" / f.name).read_bytes(), f.name
                results.setdefault(tag + "-" + kind, []).append(row)
        if args.client:
            folder = root / f"python-{i}"
            cmd = [sys.executable, "-X", "utf8", "pack/make_pack.py", "--output", folder, "--jar", args.client]
            results.setdefault("python", []).append(measured(cmd, folder, False))
    median = {name: {key: statistics.median(r[key] for r in rows)
                     for key in rows[0] if key != "png"} for name, rows in results.items()}
    out = dict(median=median, runs=results)
    if any(row["peakRSSMiB"] < 32 for tag, rows in results.items() if tag != "python" for row in rows):
        raise RuntimeError("Unexpectedly low RSS. Check that JAVA_HOME points to the JVM, not a launcher")
    args.output.write_text(json.dumps(out, indent=2) + "\n", "utf8")
    print(root, median)


if __name__ == "__main__":
    main()
