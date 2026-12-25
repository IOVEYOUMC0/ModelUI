"""Deterministic creature-like .bbmodel files for performance and regression runs. No external assets."""

import argparse
import base64
import hashlib
import io
import json
import math
import random
import uuid
import zlib
from pathlib import Path

import numpy as np
from PIL import Image

SIDES = ("north", "east", "south", "west", "up", "down")
CLIP = "idle"
DEFAULT = dict(cubes=128, bones=8, depth=2, animated=0, seconds=0, kind="static", texture=128)
PRESETS = {
    "static_32": dict(cubes=32, bones=4, texture=32),
    "static_128": dict(cubes=128),
    "static_512": dict(cubes=512),
    "static_1024": dict(cubes=1024),
    "static_2048": dict(cubes=2048),
    "static_4096": dict(cubes=4096),
    "rig_128x8": dict(cubes=128, bones=8, depth=1, animated=8, seconds=2, kind="rotation"),
    "rig_512x32": dict(cubes=512, bones=32, depth=8, animated=32, seconds=2, kind="rotation"),
    "rig_512x64_deep32": dict(cubes=512, bones=64, depth=32, animated=64, seconds=2, kind="rotation"),
    "rig_1024x64": dict(cubes=1024, bones=64, depth=8, animated=64, seconds=2, kind="rotation"),
    "rig_1024x200": dict(cubes=1024, bones=200, depth=8, animated=200, seconds=2, kind="rotation"),
    "long_256x32_20s": dict(cubes=256, bones=32, depth=8, animated=32, seconds=20, kind="rotation"),
    "long_256x32_120s": dict(cubes=256, bones=32, depth=8, animated=32, seconds=120, kind="rotation"),
    "scale_128x16": dict(cubes=128, bones=16, depth=4, animated=16, seconds=2, kind="scale"),
    "step_128x16": dict(cubes=128, bones=16, depth=4, animated=16, seconds=2, kind="step"),
    "curves_128x16": dict(cubes=128, bones=16, depth=4, animated=16, seconds=2, kind="curves"),
    "tex512_256": dict(cubes=256, bones=16, depth=4, animated=16, seconds=2, kind="rotation", texture=512),
}
PALETTE = ((38, 58, 92), (52, 112, 128), (222, 148, 74), (236, 214, 168), (128, 62, 88), (92, 146, 86))
# Limb anchor, direction, total length and radius in source pixels. The creature looks north.
LIMBS = (
    ("tail", (0, 15, 14), (0, -.12, 1), 40, 3.4), ("neck", (0, 19, -13), (0, .45, -1), 16, 4.2),
    ("wing_left", (7, 19, -2), (1, .18, .1), 36, 3), ("wing_right", (-7, 19, -2), (-1, .18, .1), 36, 3),
    ("leg_front_left", (6, 11, -9), (.12, -1, 0), 14, 2.6), ("leg_front_right", (-6, 11, -9), (-.12, -1, 0), 14, 2.6),
    ("leg_back_left", (6, 11, 9), (.12, -1, .1), 14, 2.8), ("leg_back_right", (-6, 11, 9), (-.12, -1, .1), 14, 2.8),
)


def number(value, digits=4):
    value = round(float(value), digits)
    return int(value) if value == int(value) else value


def numbers(values, digits=4):
    return [number(v, digits) for v in values]


def noise(x, y, seed):
    """Integer lattice hash in 0..1. Independent of library random streams."""
    h = (np.asarray(x, np.uint64)*374761393 + np.asarray(y, np.uint64)*668265263 + np.uint64(seed)*2246822519) & 0xFFFFFFFF
    h = ((h ^ (h >> np.uint64(13)))*1274126177) & 0xFFFFFFFF
    return ((h ^ (h >> np.uint64(16))) & 0xFFFF)/65535


def paint(size, seed):
    """Patchwork skin with rivets, stripes and cutout holes."""
    y, x = np.mgrid[:size, :size]
    cell = max(8, size//8)
    patch = (noise(x//cell, y//cell, seed)*len(PALETTE)*.999).astype(int)
    colour = np.array(PALETTE, float)[patch]
    shade = .82 + .3*noise(x, y, seed+1) + .12*np.sin((x + y*2)*.7)*(noise(x//cell, y//cell, seed+2) > .5)
    edge = (x % cell == 0) | (y % cell == 0)
    shade = np.where(edge, shade*.62, np.where((x % cell == 1) | (y % cell == 1), shade*1.2, shade))
    alpha = np.full((size, size), 255)
    # Torn membranes: whole patches receive holes, the others stay opaque.
    alpha[(noise(x//cell, y//cell, seed+3) > .78) & (noise(x//2, y//2, seed+4) > .62) & ~edge] = 0
    image = np.dstack([np.clip(colour*shade[..., None], 0, 255), alpha]).astype(np.uint8)
    out = io.BytesIO()
    Image.fromarray(image, "RGBA").save(out, format="PNG")
    return out.getvalue()


def faces(size, texture, rng):
    """Box UV rectangle at a random texel position, shrunk when the cube is larger than the sheet."""
    w, h, d = (max(1, round(v)) if v else 0 for v in size)
    fit = min(1, texture/max(1, 2*(w+d)), texture/max(1, h+d))
    w, h, d = w*fit, h*fit, d*fit
    u, v = rng.randint(0, int(texture - 2*(w+d))), rng.randint(0, int(texture - h - d))
    rects = dict(north=(u+d, v+d, u+d+w, v+d+h), east=(u, v+d, u+d, v+d+h), south=(u+2*d+w, v+d, u+2*(d+w), v+d+h),
                 west=(u+d+w, v+d, u+2*d+w, v+d+h), up=(u+d+w, v+d, u+d, v), down=(u+d+2*w, v, u+d+w, v+d))
    empty = [side for side, (a, b) in dict(north=(0, 1), south=(0, 1), east=(2, 1), west=(2, 1), up=(0, 2), down=(0, 2)).items()
             if not size[a] or not size[b]]
    return {side: dict(uv=[0, 0, 0, 0], texture=None) if side in empty else
            dict(uv=numbers(np.floor(np.array(rects[side])*8)/8, 3), texture=0) for side in SIDES}


def plan(bones, depth):
    """Bone rows: name, parent, pivot, direction, length, radius. Parents come first."""
    if depth == 1:
        rows = [("body", -1, (0, 15, 0), None, 0, 0)]
        for k in range(bones-1):
            name, anchor, way, length, radius = limb(k)
            rows.append((name, -1, anchor, way, length, radius))
        return rows
    rows = [("body", -1, (0, 15, 0), None, 0, 0)]
    k = 0
    while len(rows) < bones:
        name, anchor, way, length, radius = limb(k)
        count = min(depth-1, bones-len(rows))
        step = np.array(way)/np.linalg.norm(way)*length/count
        parent = 0
        for j in range(count):
            rows.append((f"{name}_{j+1}", parent, tuple(np.array(anchor) + step*j), way, length/count,
                         radius*(1 - .6*j/count)))
            parent = len(rows)-1
        k += 1
    return rows


def limb(k):
    if k < len(LIMBS):
        return LIMBS[k]
    # Extra tentacles in a golden-angle fan over the back and flanks.
    k -= len(LIMBS)
    turn, height = k*2.39996, .75 - 1.1*((k*.618) % 1)
    way = (math.cos(turn), height, math.sin(turn))
    return f"tendril_{k+1}", (6*way[0], 15 + 4*height, 11*way[2]), way, 18, 1.4


def solids(rows, cubes, rng):
    """Bone index, centre, size and rotation of every cube. Includes buried and repeated cubes."""
    share = [max(1., r[4]*r[5]) for r in rows]
    share[0] = .45*sum(share[1:]) + 40
    quota = [max(1, int(cubes*s/sum(share))) for s in share]
    while sum(quota) > cubes:
        quota[quota.index(max(quota))] -= 1
    quota[0] += cubes - sum(quota)
    out = []
    for bone, (row, count) in enumerate(zip(rows, quota)):
        _, _, pivot, way, length, radius = row
        if bone == 0:
            middle, core, axis = np.array(pivot, float), np.array((12., 9., 26.)), None
        else:
            axis = np.array(way)/np.linalg.norm(way)
            middle = np.array(pivot) + axis*length/2
            core = np.maximum(2*radius*np.array((1, .8, 1)), np.abs(axis)*length*1.05)
        wing = row[0].startswith("wing")
        if wing:
            core[1:] = max(1, radius*.6), 9
        start = len(out)
        for k in range(count):
            turn = [0, 0, 0]
            kind = rng.random()
            if k == 0:
                centre, size = middle, core
            elif k > 4 and kind < .04:
                out.append(out[rng.randrange(start, len(out))])  # exact duplicate
                continue
            elif kind < .13:  # buried inside the core
                size = core*[rng.uniform(.1, .4) for _ in range(3)]
                centre = middle + (core - size)/2*[rng.uniform(-.8, .8) for _ in range(3)]
            else:  # armour plates and studs on the surface
                side = rng.randrange(3)
                grain = max(.18, min(1, (8/count)**.5))
                size = core*[max(.05, rng.uniform(.25, .7)*grain) for _ in range(3)]
                size[side] = rng.choice((0, .5, .75, 1, 1.5)) if not wing else rng.choice((0, .25, .5))
                centre = middle + core/2*[rng.uniform(-.92, .92) for _ in range(3)]
                centre[side] = middle[side] + rng.choice((-1, 1))*(core[side]/2 + .4*size[side])
                if rng.random() < .3:
                    turn[rng.randrange(3)] = rng.choice((-45, -30, -22.5, 15, 22.5, 45))
            size = np.where(np.asarray(size) > 0, np.maximum(.125, np.round(np.asarray(size)*8)/8), 0)
            out.append((bone, np.round(np.asarray(centre)*16)/16, size, tuple(turn)))
    return out


def wave(rng, seconds, amplitude, spacing):
    """Looping keys: a few harmonics of the clip length with random phases."""
    count = max(4, round(seconds/spacing))
    cycles = max(1, round(seconds/2))
    parts = [(rng.uniform(.3, 1), rng.randint(max(1, cycles//2), max(1, cycles*3//2)), rng.uniform(0, math.tau)) for _ in range(3)]
    total = sum(p[0] for p in parts)
    return [(seconds*i/count, [amplitude*k*sum(a*math.sin(math.tau*n*i/count + phase + axis*2.1)
                                             for a, n, phase in parts)/total for axis, k in enumerate((1, .7, .5))])
            for i in range(count+1)]


def channels(index, spec, rng):
    """Channel, time, value and interpolation rows for one bone."""
    seconds, kind = spec["seconds"], spec["kind"]
    spacing = .25 if seconds <= 2 else .5 if seconds <= 20 else 1
    rows = [("rotation", t, v, "linear") for t, v in wave(rng, seconds, 7 if spec["depth"] > 8 else 14, spacing)]
    if kind == "scale":
        shape = [
            [(0, (1, 1, 1)), (.25, (1.35, 1.35, 1.35)), (.5, (1, 1, 1)), (.75, (.7, .7, .7)), (1, (1, 1, 1))],
            [(0, (1, 1, 1)), (.25, (1.6, .6, 1.1)), (.5, (1, 1, 1)), (.75, (.55, 1.5, .8)), (1, (1, 1, 1))],
            [(0, (1, 1, 1)), (.25, (-1, 1, 1)), (.5, (-1, 1.3, 1)), (.75, (1, 1, 1)), (1, (1, 1, 1))],
            [(0, (1, 1, 1)), (.375, (0, 0, 0)), (.5, (0, 0, 0)), (.75, (1.2, 1.2, 1.2)), (1, (1, 1, 1))],
        ][index % 4]
        rows += [("scale", t*seconds, v, "linear") for t, v in shape]
    elif kind == "step":
        rows = [(c, t, v, "step" if index % 3 or n % 2 else "linear") for n, (c, t, v, _) in enumerate(rows)]
        if index % 4 == 1:
            rows += [("position", t*seconds, (0, v, 0), "step") for t, v in ((0, 0), (.3, 1.5), (.6, -.5), (.85, 0))]
        if index % 4 == 3:
            rows += [("scale", t*seconds, (v, v, v), "step") for t, v in ((0, 1), (.4, 0), (.7, 1))]
    elif kind == "curves":
        mode = ("catmullrom", "bezier", "molang")[index % 3]
        if mode == "molang":
            a, n, p = rng.randint(6, 18), rng.randint(1, 3), rng.randint(0, 359)
            turn = number(360*n/seconds)
            rows = [("rotation", 0, (f"math.sin(query.anim_time * {turn} + {p}) * {a}", 0,
                                     f"math.cos(query.anim_time * {turn} - {p}) * {a/2:g} + math.sin(query.anim_time * {2*turn:g}) * 2"), "linear"),
                    ("position", 0, (0, f"math.sin(q.anim_time * {turn}) * 0.4", 0), "linear")]
        else:
            rows = [(*row[:3], mode) for row in rows]
    if kind != "static" and index == 0 and kind != "curves":
        rows += [("position", t, (0, .08*v[0], 0), "linear") for t, v in wave(rng, seconds, 12, spacing)]
    return rows


def build(name):
    """Return the Blockbench document of one preset."""
    if name not in PRESETS:
        raise ValueError(f"未知性能模型 {name}，可选 {'、'.join(PRESETS)}")
    spec = {**DEFAULT, **PRESETS[name]}
    seed = zlib.crc32(name.encode())
    rng = random.Random(seed)
    make = lambda *key: str(uuid.uuid5(uuid.NAMESPACE_URL, "/".join(map(str, ("modelui-perf", name, *key)))))
    size = spec["texture"]
    rows = plan(spec["bones"], spec["depth"])
    nodes = [dict(name=row[0], uuid=make("bone", i), origin=numbers(row[2]), rotation=[0, 0, 0], color=i % 8, export=True,
                  visibility=True, locked=False, isOpen=False, autouv=0, children=[]) for i, row in enumerate(rows)]
    outliner = []
    for node, row in zip(nodes, rows):
        (outliner if row[1] < 0 else nodes[row[1]]["children"]).append(node)
    elements = []
    for k, (bone, centre, extent, turn) in enumerate(solids(rows, spec["cubes"], rng)):
        uid = make("cube", k)
        element = dict(name=f"{rows[bone][0]}_{k}", type="cube", uuid=uid, box_uv=False, rescale=False, locked=False, autouv=0,
                       color=bone % 8, inflate=0, visibility=True, export=True, origin=numbers(centre), rotation=list(turn),
                       faces=faces(extent, size, rng))
        element["from"], element["to"] = numbers(centre - extent/2), numbers(centre + extent/2)
        elements.append(element)
        nodes[bone]["children"].append(uid)
    animators = {}
    for i in range(spec["animated"]):
        keys = []
        for j, (channel, time, value, mode) in enumerate(channels(i, spec, rng)):
            point = {c: v if isinstance(v, str) else number(v) for c, v in zip("xyz", value)}
            key = dict(channel=channel, data_points=[point], uuid=make("key", i, j), time=number(time, 5), color=-1, interpolation=mode)
            if mode == "bezier":
                key.update(bezier_linked=True, bezier_left_time=[-.08]*3, bezier_right_time=[.08]*3,
                           bezier_left_value=numbers(rng.uniform(-3, 3) for _ in range(3)))
                key["bezier_right_value"] = [-v for v in key["bezier_left_value"]]
            keys.append(key)
        animators[nodes[i]["uuid"]] = dict(name=nodes[i]["name"], type="bone", keyframes=keys)
    animations = [dict(uuid=make("animation"), name=CLIP, loop="loop", override=False, length=spec["seconds"], snapping=24,
                       selected=True, anim_time_update="", blend_weight="", start_delay="", loop_delay="",
                       animators=animators)] if animators else []
    texture = dict(name="skin.png", id="0", uuid=make("texture"), width=size, height=size, uv_width=size, uv_height=size,
                   particle=False, render_mode="default", mode="bitmap",
                   source="data:image/png;base64," + base64.b64encode(paint(size, seed & 0xFFFF)).decode())
    return dict(meta=dict(format_version="4.10", model_format="free", box_uv=False), name=name, model_identifier="",
                visible_box=[1, 1, 0], resolution=dict(width=size, height=size), elements=elements, outliner=outliner,
                textures=[texture], animations=animations)


def dump(name):
    return json.dumps(build(name), ensure_ascii=False, separators=(",", ":")).encode()


def write(output, names=None):
    """Write the models and index.json. Index rows also carry the options make_pack understands."""
    output = Path(output)
    output.mkdir(parents=True, exist_ok=True)
    rows = []
    for name in names or PRESETS:
        data = dump(name)
        (output/f"{name}.bbmodel").write_bytes(data)
        spec = {**DEFAULT, **PRESETS[name]}
        rows.append(dict(id=name, file=f"{name}.bbmodel", animation=CLIP if spec["animated"] else "static", **spec,
                         bytes=len(data), sha256=hashlib.sha256(data).hexdigest()))
    (output/"index.json").write_text(json.dumps(dict(version=1, models=rows), indent=2) + "\n", encoding="utf-8")
    return rows


def main():
    parser = argparse.ArgumentParser(description="生成确定性的性能测试模型")
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--only", nargs="*", choices=list(PRESETS), metavar="NAME")
    args = parser.parse_args()
    for row in write(args.output, args.only):
        print(f"{row['id']:<20} {row['cubes']:>5} 方块  {row['bones']:>3} 骨骼  深度 {row['depth']:>2}  "
              f"{row['seconds']:>3} 秒  {row['kind']:<8}  贴图 {row['texture']}²  {row['bytes']/1024:.0f} KiB")


if __name__ == "__main__":
    main()
