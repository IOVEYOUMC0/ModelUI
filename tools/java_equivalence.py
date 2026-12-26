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
import display
import encode  # noqa: E402
import gl  # noqa: E402
import ir  # noqa: E402
import wardrobe  # noqa: E402
import make_pack  # noqa: E402
from reference import CORNERS, Gui, Scene, Tile  # noqa: E402


def image(pack, tag):
    with zipfile.ZipFile(pack) as archive:
        return Image.open(io.BytesIO(archive.read(f"assets/modelui/textures/item/{tag}.png"))).convert("RGBA")


def cloud(scene):
    boxes = [c + CORNERS @ edge.T for c, edge in zip(scene.centre, scene.edge)]
    return boxes + list(scene.points)


def audit_index(tile, k, phase):
    """Test both levels independently of the brute force ray oracle."""
    clip = tile.clip(k)
    w = min(int(phase * clip["windows"]), clip["windows"] - 1)
    base, root, *_ = tile.window(clip, w)
    linear, move, visible = (a[0] for a in tile.pose(k, [phase]))
    found = set()
    for (count, i), top in tile.leaves(base, root, clip["lo"], clip["hi"]):
        assert count == 1 and i < tile.count
        found.add(i)
        if not visible[i]:
            continue
        lo, hi, sub = tile.instance(i)
        for (size, first), path in tile.leaves(tile.nodes, sub, lo, hi):
            assert 1 <= size <= 3 and first + size <= tile.primitives
            for j in range(first, first + size):
                kind, c, edge, _, _ = tile.primitive(j)
                pts = c + (np.array([[0, 0, 0], edge[:, 0], edge[:, 1]])
                           if kind == encode.TRIANGLE else CORNERS @ edge.T)
                for a, b in (*path, (lo, hi)):
                    assert (pts >= a - 1e-6).all() and (pts <= b + 1e-6).all(), ("BLAS", j)
                world = pts @ linear[i].T + move[i]
                for a, b in (*top, (clip["lo"], clip["hi"])):
                    assert (world >= a - 1e-6).all() and (world <= b + 1e-6).all(), ("TLAS", j)
    assert set(np.flatnonzero(visible)) <= found


def pose_error(tile, model, motion, k, phases, report):
    """Compare decoded group motion with the source driver's bind-relative matrices."""
    rest = ir.rest(model)
    src, seen = motion.sample(np.array(phases) * motion.period)
    linear, move, visible = tile.pose(k, phases)
    unit, centre = report["unit"], np.array(report["centre"])
    error = 0.
    for i, group in enumerate(report["motion_groups"]):
        bone = group["driver"]
        if bone < 0:
            assert visible[:, i].all() and (linear[:, i] == np.eye(3)).all() and not move[:, i].any()
            continue
        if model.bones[bone].name != group["bone"]:
            matches = [b for b, item in enumerate(model.bones) if item.name == group["bone"]]
            assert len(matches) == 1
            bone = matches[0]
        assert np.array_equal(visible[:, i], seen[:, bone]), ("visibility", i)
        a = src[:, bone, :, :3] @ np.linalg.inv(rest[bone, :, :3])
        b = (a @ (np.array(group["origin"]) - rest[bone, :, 3]) + src[:, bone, :, 3] - centre) * unit
        lo, hi, _ = tile.instance(i)
        corners = np.where(CORNERS < 0, lo, hi)
        delta = (a - linear[:, i]) @ corners.T + (b - move[:, i])[:, :, None]
        error = max(error, float(abs(delta[visible[:, i]]).max(initial=0.)))
    assert error <= report["pose"]["tolerance"] + 1e-6, ("decoded pose", error)
    return error


def decoded_scene(tile, clip, phase, clock):
    scene = tile.scene(clip, phase, clock)
    for book, (page, info) in enumerate(zip(tile.texture_pages(clock / 1200), tile.head["books"]), 1):
        _, columns, _, width, height = info
        x, y = page % max(1, columns) * width, page // max(1, columns) * height
        for index in (book * 2, book * 2 + 1):
            pixels, *_, soft = scene.images[index]
            scene.images[index] = pixels, x, y, len(pixels) - y, soft
    return scene


def decoded(java_dist, tag, options, report, baseline_dist):
    baseline = None
    if baseline_dist:
        old = json.loads((baseline_dist / "models-report.json").read_text("utf8"))
        old_meta = next(row for row in old if row.get("id") == tag)
        baseline = Tile(image(baseline_dist / "ModelUI-Lab.zip", tag))
        previous = dict(javaOnly=0, pythonOnly=0, both=0, colourOrGlow=0)
    model = bb.load(Path(options["file"]), options)
    motions = ir.build_motions(model, options)
    ref, meta, space = encode.encode(model, motions, options, display.writer(options))
    other = Tile(ref)
    tile = Tile(image(Path(java_dist) / "ModelUI-Lab.zip", tag))
    unit, centre = report["unit"], np.array(report["centre"])
    assert tile.head["clips"] == other.head["clips"] == len(motions)
    assert int((tile.owners() >= 0).sum()) == report["primitives"]
    for key in ("pitch", "yaw", "spin", "texture", "style", "opacity", "light"):
        assert tile.head[key] == other.head[key], (tag, key)
    grid = np.arange(-44, 45, 2.0) + .013
    points = np.stack(np.meshgrid(grid, grid), -1).reshape(-1, 2)
    counts = dict(both=0, sourceOnly=0, javaOnly=0, colourOrGlow=0, coplanar=0,
                  depthOutsideTolerance=0, sameDepthOutlierInPython=0, depthOnDifferentPrimitive=0,
                  differentPrimitive=0, samePrimitiveDifferentNormal=0, sameSurfaceColour=0, javaVsPythonBlend=0,
                  pythonTileOnly=0, javaVsPythonOnly=0, javaVsPythonColour=0, javaVsPythonDepth=0,
                  javaVsPythonNormal=0, maxDecodedDepthDelta=0.)
    max_corner = max_pose = 0.
    samples = 0
    for k, motion in enumerate(motions):
        clip = tile.clip(k)
        for key in ("rate", "mode"):
            assert clip[key] == other.clip(k)[key], (tag, key)
        phases = set(np.linspace(0, 1, 17)) | {0., .29, .57}
        if motion.period:
            phases.update(t / motion.period for t in motion.knots if 0 <= t <= motion.period)
            phases.update(max(0., t - 1e-6) / motion.period for t in motion.breaks if t <= motion.period)
        max_pose = max(max_pose, pose_error(tile, model, motion, k, sorted(phases), report))
        for phase in sorted(phases):
            samples += 1
            audit_index(tile, k, phase)
            clock = 3 * k + phase
            source = Scene.posed(model, motion, phase * motion.period, encode.THIN / unit, clock)
            baked = decoded_scene(tile, k, phase, clock)
            # Use the independently encoded reference clock for authored flipbooks.
            animated = [t for t in model.textures if t.frames > 1]
            if animated:
                pages = other.texture_pages(clock / 1200)
                for index, tex in enumerate(model.textures):
                    if tex.frames <= 1:
                        continue
                    pixels, x, _, height, soft = source.images[index]
                    match = [page for page, (frames, _, fps, _, _) in zip(pages, other.head["books"])
                             if frames == tex.frames and fps == max(1, round(tex.fps * 4)) / 4]
                    assert match and len(set(match)) == 1, "Ambiguous reference flipbook"
                    source.images[index] = pixels, x, match[0] * height, height, soft
            # BVH order is free. Match all visible oriented corner sets one-to-one.
            for a, b in ((source.centre, baked.centre), (source.points, baked.points)):
                assert len(a) == len(b), (tag, "geometry count")
            owner = {}
            for vertices in (3, 8):
                ids = baked.item if vertices == 8 else baked.name
                expected_ids = source.item if vertices == 8 else source.name
                candidates = np.array([p for p in cloud(baked) if len(p) == vertices])
                for source_id, src in zip(expected_ids, (p for p in cloud(source) if len(p) == vertices)):
                    errors = np.abs((src - centre) * unit - candidates).max((1, 2))
                    i = errors.argmin()
                    max_corner = max(max_corner, float(errors[i]))
                    candidates[i] = np.inf
                    owner[ids[i]] = source_id
            if phase not in (0., .29, .57):
                continue
            start, ray = Gui(tile, clock, centre=centre, unit=unit).rays(points)
            hits = source.trace(start, ray)
            e = hits.nearest()
            actual = baked.trace((start - centre) * unit, ray)
            reference = decoded_scene(other, k, phase, clock).trace((start - space["centre"]) * meta["unit"], ray)
            a, b = actual.nearest(), reference.nearest()
            if baseline:
                # Keep camera, source rays, phase and reference fixed across both Java builds.
                origin = (start - old_meta["centre"]) * old_meta["unit"]
                old_hit = decoded_scene(baseline, k, phase, clock).trace(origin, ray).nearest()
                same = old_hit[0] & b[0]
                previous["both"] += int(same.sum())
                previous["javaOnly"] += int((old_hit[0] & ~b[0]).sum())
                previous["pythonOnly"] += int((b[0] & ~old_hit[0]).sum())
                previous["colourOrGlow"] += int((same & ((abs(old_hit[2] - b[2]).max(1) > .01) |
                                                        (old_hit[4] != b[4]))).sum())
            rgb_a, alpha_a = actual.blend()
            rgb_b, alpha_b = reference.blend()
            counts["javaVsPythonBlend"] += int(((abs(rgb_a - rgb_b).max(1) > .01) |
                                                 (abs(alpha_a - alpha_b) > .01)).sum())
            common = e[0] & a[0]
            diff = common & (((np.abs(e[2] - a[2])).max(1) > .01) | (e[4] != a[4]))
            tied = np.bincount(hits.ray[hits.tied(ray, .003 / unit)], minlength=len(ray)) > 1
            switched = np.array([owner.get(idx, -1) for idx in a[5]]) != e[5]
            rotated = (e[3] * a[3]).sum(1) < .999
            counts["differentPrimitive"] += int((diff & switched).sum())
            counts["samePrimitiveDifferentNormal"] += int((diff & ~switched & rotated).sum())
            counts["sameSurfaceColour"] += int((diff & ~switched & ~rotated).sum())
            counts["both"] += int(common.sum())
            counts["sourceOnly"] += int((e[0] & ~a[0]).sum())
            counts["javaOnly"] += int((a[0] & ~e[0]).sum())
            counts["colourOrGlow"] += int(diff.sum())
            counts["coplanar"] += int((diff & tied).sum())
            normal_depth = abs((e[3][common] * ray[common]).sum(1))
            depth = abs(e[1][common] * unit - a[1][common]) * normal_depth
            tolerance = report["pose"]["tolerance"] + .02
            counts["depthOutsideTolerance"] += int((depth > tolerance).sum())
            counts["depthOnDifferentPrimitive"] += int(((depth > tolerance) & switched[common]).sum())
            py_depth = abs(e[1][common] - b[1][common] / meta["unit"]) * unit * normal_depth
            counts["sameDepthOutlierInPython"] += int(((depth > tolerance) & (py_depth > tolerance)).sum())
            pair = a[0] & b[0]
            projection = abs((a[3][pair] * ray[pair]).sum(1))
            gap = abs(a[1][pair] - b[1][pair] * unit / meta["unit"]) * projection
            counts["maxDecodedDepthDelta"] = max(counts["maxDecodedDepthDelta"], float(gap.max(initial=0.)))
            counts["javaVsPythonDepth"] += int((gap > 2 * tolerance).sum())
            counts["javaVsPythonNormal"] += int(((a[3][pair] * b[3][pair]).sum(1) < .999).sum())
            counts["pythonTileOnly"] += int((b[0] & ~a[0]).sum())
            counts["javaVsPythonOnly"] += int((a[0] & ~b[0]).sum())
            counts["javaVsPythonColour"] += int((a[0] & b[0] &
                ((np.abs(a[2] - b[2]).max(1) > .01) | (a[4] != b[4]))).sum())
    assert max_corner <= report["pose"]["tolerance"] + .02, (tag, max_corner)
    assert counts["sourceOnly"] == counts["javaOnly"] == 0, (tag, counts)
    assert counts["pythonTileOnly"] == counts["javaVsPythonOnly"] == 0, (tag, counts)
    assert counts["javaVsPythonColour"] == counts["javaVsPythonDepth"] == counts["javaVsPythonNormal"] == 0, (tag, counts)
    assert counts["depthOutsideTolerance"] == counts["sameDepthOutlierInPython"], (tag, counts)
    assert counts["javaVsPythonBlend"] == 0, (tag, counts)
    return dict(baselineVsPythonOnSameRays=previous if baseline else None, maxPoseDataUnits=max_pose, size=[tile.width, tile.height], pythonSize=list(ref.size), primitives=tile.primitives,
                instances=tile.count, checkedPoses=samples, maxCornerDataUnits=max_corner,
                unitDelta=abs(unit - meta["unit"]), centreDelta=float(abs(centre - space["centre"]).max()),
                rays=counts, ratio=counts["colourOrGlow"] / max(1, counts["both"]),
                reportError=report["pose"]["max_error"])


def outfits(project, java_dist):
    result = {}
    with zipfile.ZipFile(java_dist / "ModelUI-Lab.zip") as archive:
        for meta, png in wardrobe.build(project):
            tag = meta["id"]
            java = np.asarray(Image.open(io.BytesIO(
                archive.read(f"assets/modelui/textures/wardrobe/{tag}.png"))).convert("RGBA"))
            reference = np.asarray(Image.open(io.BytesIO(png)).convert("RGBA"))
            assert java.shape == reference.shape == (256, 256, 4)
            changed = np.any(java != reference, axis=2).ravel()
            n, frames = meta["cubes"], meta["frames"]
            start = wardrobe.HEADER + wardrobe.FACE_STRIDE * n
            stride = wardrobe.BOUNDS + wardrobe.POSE_STRIDE * n
            end = start + stride * frames
            a, b = (x.reshape(-1, 4)[start:end].reshape(frames, stride, 4) for x in (java, reference))
            result[tag] = dict(checkedFrames=frames, cubes=n, differentTexels=int(changed.sum()),
                               headerOrMaterial=int(changed[:start].sum()), differentFrames=int(
                                   (a != b).any(axis=(1, 2)).sum()), artOrPadding=int(changed[end:].sum()))
            assert not changed.any(), (tag, result[tag])
    return result


def gpu_compare(java_dist, python_pack, tags, clothing):
    java_dist, python_pack = Path(java_dist), Path(python_pack)
    java_pack, py_pack = gl.Pack(java_dist / "ModelUI-Lab.zip"), gl.Pack(python_pack)
    programs = {
        "text java": java_pack.program("text", ("IS_GUI",)),
        "text python": py_pack.program("text", ("IS_GUI",)),
    }
    with tempfile.TemporaryDirectory(prefix="modelui-java-gpu-") as work:
        return render(Path(work), java_dist, python_pack, tags, clothing, programs)


def render(work, java_dist, python_pack, tags, clothing, programs):
    white = work / "white.png"
    Image.new("RGBA", (4, 4), (255, 255, 255, 255)).save(white)
    textures, jobs = {"white": white}, []
    all_tags = [(tag, "item") for tag in tags] + [(tag, "wardrobe") for tag in clothing]
    for tag, folder in all_tags:
        for kind, pack in (("java", java_dist / "ModelUI-Lab.zip"),
                           ("python", python_pack)):
            path = work / f"{tag}-{kind}.png"
            with zipfile.ZipFile(pack) as archive:
                path.write_bytes(archive.read(f"assets/modelui/textures/{folder}/{tag}.png"))
            textures[f"{tag}-{kind}"] = path
            for seconds in (0, .58, 1.73):
                color = (41 / 255, 212 / 255, 128 / 255, 1) if folder == "wardrobe" else (2 / 255, 0, 0, 1)
                quad = gl.quad(20, 20, 420, 230, uv=(0, 0, 1, 1), color=color)
                draw = gl.draw(f"text {kind}", quad,
                               {"Sampler0": f"{tag}-{kind}", "Sampler1": "white", "Sampler2": "white"},
                               gl.gui_blocks(480, 270, seconds), attributes=gl.TEXT)
                jobs.append(dict(name=f"{tag}|{seconds}|{kind}", width=480, height=270, draws=[draw]))
    _, images, _ = gl.run(programs, textures, jobs, work / "gl")
    rows = {}
    for tag, folder in all_tags:
        for seconds in (0, .58, 1.73):
            a, b = images[f"{tag}|{seconds}|java"], images[f"{tag}|{seconds}|python"]
            assert a[..., 3].any() and b[..., 3].any(), "empty GPU readback"
            rows[f"{tag}@{seconds}"] = dict(differentPixels=int((a != b).any(2).sum()),
                                            maximumChannelDelta=int(np.abs(a.astype(int) - b.astype(int)).max()))
            assert rows[f"{tag}@{seconds}"]["differentPixels"] <= 480 * 270 * .0002, (tag, seconds)
            if folder == "wardrobe":
                assert not rows[f"{tag}@{seconds}"]["differentPixels"], (tag, seconds)
    return dict(renderer="desktop OpenGL offscreen", width=480, height=270, rows=rows,
                note="Offscreen readback measures differences "
                     "instead of claiming pixel identity.")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--project", type=Path, default=ROOT)
    parser.add_argument("--java-dist", type=Path, required=True)
    parser.add_argument("--python-pack", type=Path)
    parser.add_argument("--baseline-dist", type=Path)
    parser.add_argument("--gpu", action="store_true")
    parser.add_argument("--output", type=Path)
    args = parser.parse_args()
    args.project, args.java_dist = args.project.resolve(), args.java_dist.resolve()
    if args.baseline_dist:
        args.baseline_dist = args.baseline_dist.resolve()
    if args.output:
        args.output = args.output.resolve()
    if args.gpu:
        if not args.python_pack:
            parser.error("--gpu requires an explicit --python-pack")
        args.python_pack = args.python_pack.resolve()
    os.chdir(args.project)
    rows = make_pack.catalog_entries(make_pack.make_catalog(args.project))
    reports = json.loads((args.java_dist / "models-report.json").read_text("utf8"))
    selected, models = [], {}
    for model in rows:
        if model.options.get("backend", "ray") != "ray":
            continue
        report = next(row for row in reports if row.get("id") == model.tag)
        models[model.tag] = decoded(args.java_dist, model.tag, model.options, report, args.baseline_dist)
        selected.append(model.tag)
    assert selected, "No Ray models compared"
    result = dict(models=models, outfits=outfits(args.project, args.java_dist))
    if args.gpu:
        result["gpu"] = gpu_compare(args.java_dist, args.python_pack, selected, result["outfits"])
    rendered = json.dumps(result, ensure_ascii=False, indent=2)
    if args.output:
        args.output.write_text(rendered + "\n", "utf8")
    print(rendered)


if __name__ == "__main__":
    main()
