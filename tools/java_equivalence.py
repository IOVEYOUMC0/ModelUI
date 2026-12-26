"""Compare a Java-built pack with the Python reference encoder and optionally the GPU.

This is a development/reference tool. Production ModelUI builds do not import or execute it.

    python -X utf8 tools/java_equivalence.py --java-dist DIST --python-pack ModelUI-Lab.zip --gpu
"""

import argparse
import io
import json
import os
import sys
import tempfile
import zipfile
from pathlib import Path

import numpy as np
from PIL import Image

ROOT = Path(__file__).resolve().parent.parent
sys.path[:0] = [str(ROOT / "tests"), str(ROOT / "pack"), str(ROOT / "tools/bench")]

import bb  # noqa: E402
import encode  # noqa: E402
import gl  # noqa: E402
import ir  # noqa: E402
import make_pack  # noqa: E402
from reference import Gui, Scene, Tile  # noqa: E402


def image(pack, tag):
    with zipfile.ZipFile(pack) as archive:
        return Image.open(io.BytesIO(archive.read(f"assets/modelui/textures/item/{tag}.png"))).convert("RGBA")


def decoded(project, java_dist, tag, options, reference_report):
    path = Path(options["file"])
    model = bb.courier(path) if tag == "courier" else bb.load(path, options)
    motions = ir.build_motions(model, options)
    java_image = image(Path(java_dist) / "ModelUI-Lab.zip", tag)
    tile = Tile(java_image)
    owners = tile.owners()
    # Node records share the primitive addressing range and deliberately have owner -1.
    # Tile.owners() also asserts that no leaf contains one primitive twice.
    if not (owners >= 0).any():
        raise AssertionError(f"{tag}: index has no reachable leaf")
    if tile.head["clips"] != len(motions):
        raise AssertionError(f"{tag}: clip count differs")
    for k, motion in enumerate(motions):
        described = reference_report["animations"][k]
        if tile.clip(k)["mode"] != described["mode"]:
            raise AssertionError(f"{tag}: clip mode differs")
        if abs(tile.clip(k)["rate"] - described["rate"] / 256) > 1e-9:
            raise AssertionError(f"{tag}: encoded rate differs")
        linear, move, shown = tile.pose(k, [0, .25, .5, .75])
        if not np.isfinite(linear).all() or not np.isfinite(move).all():
            raise AssertionError(f"{tag}: non-finite decoded pose")
        if not shown.any():
            raise AssertionError(f"{tag}: invisible animation")

    unit, centre = reference_report["unit"], np.array(reference_report["centre"])
    grid = np.arange(-44, 45, 2.0) + .013
    points = np.stack(np.meshgrid(grid, grid), -1).reshape(-1, 2)
    wrong = total = 0
    for k, motion in enumerate(motions):
        for phase in (0, .29, .57):
            # A jump may be sampled just before it in either implementation.
            while any(abs(phase * motion.period - edge) < 1.01 / 48 for edge in motion.breaks):
                phase += .01
            gui = Gui(tile, 3 * k + phase, centre=centre, unit=unit)
            start, ray = gui.rays(points)
            expected = Scene.posed(model, motion, phase * motion.period,
                                   encode.THIN / unit, 3 * k + phase).trace(start, ray).nearest()
            actual = tile.scene(k, phase, 3 * k + phase).trace(
                (start - centre) * unit, ray).nearest()
            different = ((expected[0] != actual[0])
                         | (np.abs(expected[2] - actual[2]).max(1) > .01)
                         | (expected[4] != actual[4]))
            hit = expected[0] & actual[0]
            total += int(hit.sum())
            wrong += int((hit & different).sum())
    ratio = wrong / max(1, total)
    if ratio >= .025:
        raise AssertionError(f"{tag}: {wrong}/{total} reference rays differ ({ratio:.2%})")
    depths = []
    for instance in range(tile.count):
        lo, hi, root = tile.instance(instance)
        depths.append(tile.depth(tile.nodes, root, lo, hi))
    return dict(size=list(java_image.size), primitives=tile.primitives, instances=tile.count,
                indexDepth=max(depths, default=0), referenceRays=total,
                differingReferenceRays=wrong, ratio=ratio,
                reportError=reference_report["pose"]["max_error"])


def gpu_compare(project, java_dist, python_pack, tags):
    java_dist, python_pack = Path(java_dist), Path(python_pack)
    java_pack, py_pack = gl.Pack(java_dist / "ModelUI-Lab.zip"), gl.Pack(python_pack)
    programs = {
        "text java": java_pack.program("text", ("IS_GUI",)),
        "text python": py_pack.program("text", ("IS_GUI",)),
    }
    work = Path(tempfile.mkdtemp(prefix="modelui-java-gpu-"))
    white = work / "white.png"
    Image.new("RGBA", (4, 4), (255, 255, 255, 255)).save(white)
    textures, jobs = {"white": white}, []
    for tag in tags:
        for kind, pack in (("java", java_dist / "ModelUI-Lab.zip"),
                           ("python", python_pack)):
            path = work / f"{tag}-{kind}.png"
            with zipfile.ZipFile(pack) as archive:
                path.write_bytes(archive.read(f"assets/modelui/textures/item/{tag}.png"))
            textures[f"{tag}-{kind}"] = path
            for seconds in (0, .58, 1.73):
                quad = gl.quad(20, 20, 420, 230, uv=(0, 0, 1, 1), color=(2 / 255, 0, 0, 1))
                draw = gl.draw(f"text {kind}", quad,
                               {"Sampler0": f"{tag}-{kind}", "Sampler1": "white", "Sampler2": "white"},
                               gl.gui_blocks(480, 270, seconds), attributes=gl.TEXT)
                jobs.append(dict(name=f"{tag}|{seconds}|{kind}", width=480, height=270, draws=[draw]))
    _, images, _ = gl.run(programs, textures, jobs, work / "gl")
    rows = {}
    for tag in tags:
        for seconds in (0, .58, 1.73):
            a, b = images[f"{tag}|{seconds}|java"], images[f"{tag}|{seconds}|python"]
            rows[f"{tag}@{seconds}"] = dict(differentPixels=int((a != b).any(2).sum()),
                                            maximumChannelDelta=int(np.abs(a.astype(int) - b.astype(int)).max()))
    return dict(renderer="desktop OpenGL offscreen", width=480, height=270, rows=rows,
                note="Camera framing and dense Java tracks can move edges; this report records differences "
                     "instead of claiming pixel identity.")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--project", type=Path, default=ROOT)
    parser.add_argument("--java-dist", type=Path, required=True)
    parser.add_argument("--python-pack", type=Path, default=ROOT / "ModelUI-Lab.zip")
    parser.add_argument("--gpu", action="store_true")
    parser.add_argument("--output", type=Path)
    args = parser.parse_args()
    os.chdir(args.project)
    rows = make_pack.catalog_entries(make_pack.make_catalog(args.project))
    reports = json.loads((args.java_dist / "models-report.json").read_text("utf8"))
    selected, models = [], {}
    for model in rows[:3]:
        report = next(row for row in reports if row.get("id") == model.tag)
        models[model.tag] = decoded(args.project, args.java_dist, model.tag, model.options, report)
        selected.append(model.tag)
    result = dict(models=models)
    if args.gpu:
        result["gpu"] = gpu_compare(args.project, args.java_dist, args.python_pack, selected)
    rendered = json.dumps(result, ensure_ascii=False, indent=2)
    if args.output:
        args.output.write_text(rendered + "\n", "utf8")
    print(rendered)


if __name__ == "__main__":
    main()
