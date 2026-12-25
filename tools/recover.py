"""Rebuild editable Blockbench projects from the tiles of a published pack (tile v3/v4, outfits v1)."""

import argparse
import base64
import hashlib
import io
import json
import math
import re
import sys
import uuid
from collections import defaultdict
from pathlib import Path
from typing import NamedTuple
from zipfile import ZipFile

import numpy as np
from PIL import Image

SIDES = ("east", "west", "up", "down", "south", "north")
PARTS = ("head", "body", "right_arm", "left_arm", "right_leg", "left_leg", "root")
JOINTS = ((0, 24, 0), (0, 12, 0), (-5, 22, 0), (5, 22, 0), (-2, 12, 0), (2, 12, 0), (0, 0, 0))
TILE = re.compile(r"assets/modelui/textures/font/([a-z0-9_.-]+)_chest\.png")
OUTFIT = re.compile(r"assets/modelui/textures/wardrobe/([a-z0-9_.-]+)\.png")
QUANTUM = 1 / 512
CLIP = "idle"
# The pack stores neither display names nor bone names. Titles come from the README, bone labels were chosen
# by looking at the decoded shapes. Anything missing here keeps its positional name.
TITLES = {"aurora": "极光信使", "sunwing": "日轮飞翼"}
LABELS = {
    "manta": {"root": "body", "front_1": "tail_1", "front_2": "tail_2", "front_3": "fluke",
              **{f"{side}_{k}": f"wing_{name}_{k}" for side, name in (("east", "left"), ("west", "right")) for k in (1, 2, 3)}},
    "lantern": {"static": "bracket", "root": "lantern", "centre_1": "tassel"},
    "aurora": {"east_1": "ribbon"},
    "sunwing": {"east_1": "wing_left", "west_1": "wing_right"},
}


class Tile(NamedTuple):
    version: int
    period: float
    center: np.ndarray  # frame, cube, xyz in data units
    half: np.ndarray    # frame, cube, xyz. Zero means hidden
    quat: np.ndarray    # frame, cube, xyzw
    faces: list         # six (u, v, U, V, rotation, glow) or None per cube, texture px
    art: Image.Image
    parts: list | None  # outfit joint per cube


def need(ok, message):
    if not ok:
        raise ValueError(message)


def qmul(a, b):
    ax, ay, az, aw = np.moveaxis(a, -1, 0)
    bx, by, bz, bw = np.moveaxis(b, -1, 0)
    return np.stack([aw*bx + ax*bw + ay*bz - az*by, aw*by - ax*bz + ay*bw + az*bx,
                     aw*bz + ax*by - ay*bx + az*bw, aw*bw - ax*bx - ay*by - az*bz], -1)


def conj(q):
    return q * (-1, -1, -1, 1)


def matrix(q):
    x, y, z, w = np.moveaxis(q, -1, 0)
    return np.stack([1-2*(y*y+z*z), 2*(x*y-z*w), 2*(x*z+y*w), 2*(x*y+z*w), 1-2*(x*x+z*z), 2*(y*z-x*w),
                     2*(x*z-y*w), 2*(y*z+x*w), 1-2*(x*x+y*y)], -1).reshape(*q.shape[:-1], 3, 3)


def euler_matrix(degrees):
    x, y, z = np.moveaxis(np.radians(degrees), -1, 0)
    X, Y, Z, a, b, c = np.cos(x), np.cos(y), np.cos(z), np.sin(x), np.sin(y), np.sin(z)
    return np.stack([Z*Y, Z*b*a-c*X, Z*b*X+c*a, c*Y, c*b*a+Z*X, c*b*X-Z*a, -b, Y*a, Y*X],
                    -1).reshape(*np.shape(degrees)[:-1], 3, 3)


def euler(m):
    """Blockbench ZYX angles in degrees, continuous along the first axis."""
    y = np.arcsin(np.clip(-m[..., 2, 0], -1, 1))
    out = np.stack([np.arctan2(m[..., 2, 1], m[..., 2, 2]), y, np.arctan2(m[..., 1, 0], m[..., 0, 0])], -1)
    return np.degrees(np.unwrap(out, axis=0)) if out.ndim > 1 else np.degrees(out)


def average(q, axis=0):
    """Mean rotation of nearby quaternions, ignoring their sign."""
    m = np.einsum("...i,...j->...ij", q, q).mean(axis)
    q = np.linalg.eigh(m)[1][..., -1]
    return q * np.where(q[..., 3:] < 0, -1, 1)


def angle(a, b):
    return 2 * np.linalg.norm(qmul(conj(a), b)[..., :3], axis=-1)


def decode(source):
    """Read one published data texture."""
    with Image.open(source) as image:
        need(image.size == (256, 256), "数据图尺寸应为 256×256")
        image = image.convert("RGBA")
    px = np.asarray(image).reshape(-1, 4).astype(np.int64)
    magic = tuple(px[0, :3]), tuple(px[1, :3])

    def vector(block, i):
        return (block[..., i, :] * 256 + block[..., i+1, :] - 32768) * QUANTUM

    def pose(block):
        q = np.concatenate([vector(block, 4) / 63, ((block[..., 6, :1]*256 + block[..., 6, 1:2]) - 32768) / 32256], -1)
        return vector(block, 0), vector(block, 2), q / np.linalg.norm(q, axis=-1, keepdims=True)

    def materials(count):
        rows = px[16:16+18*count, :3].reshape(count, 6, 3, 3)
        need(count and rows.size == count*54, "面表越界")
        u, v = rows[..., 0] + 256*(rows[..., 2] & 15), rows[..., 1] + 256*(rows[..., 2] >> 4)
        return [[None if not rows[i, s, 2, 1] else
                 (*(float(x)/8 for x in (u[i, s, 0], v[i, s, 0], u[i, s, 1], v[i, s, 1])),
                  int(rows[i, s, 2, 0]), int(rows[i, s, 2, 1]) - 1) for s in range(6)] for i in range(count)]

    frames, period = int(px[3, 0]), int(px[3, 1] + 256*px[3, 2]) / 100
    parts = None
    if magic == ((93, 206, 154), (211, 38, 123)):
        version, n, top = map(int, px[2, :3])
        need(version == 1, f"不支持的时装格式 {version}")
        start, stride = 16 + 18*n, 28 + 7*n
        need(start + stride*frames <= top*256, "姿态数据越界")
        block = px[start:start+stride*frames, :3].reshape(frames, stride, 3)[:, 28:].reshape(frames, n, 7, 3)
        center, half, quat = pose(block)
        faces = materials(n)
        parts = [k for k in range(len(PARTS)) for _ in range(px[6+k, 1])]
        need(len(parts) == n, "时装挂点计数错误")
    elif magic == ((25, 183, 157), (240, 72, 119)):
        version, n, top = int(px[2, 2]), int(px[2, 1] + 256*px[6, 1]), int(px[4, 0])
        need(version in (3, 4), f"不支持的数据格式 v{version}")
        if version == 3:
            start = 16 + 18*n
            need(start + 7*n*frames <= top*256, "姿态数据越界")
            center, half, quat = pose(px[start:start+7*n*frames, :3].reshape(frames, n, 7, 3))
            faces = materials(n)
        else:
            groups, tracks = int(px[13, 0] + 256*px[13, 1]), int(px[14, 0] + 256*px[14, 1])
            start = 16 + 18*groups
            base = px[start:start+8*n, :3].reshape(n, 8, 3)
            first = pose(base)
            slots = base[:, 7]
            ids = slots[:, 1] + 256*(slots[:, 2] >> 4)
            table = materials(groups)
            faces = [table[i] for i in slots[:, 0] + 256*(slots[:, 2] & 15)]
            start += 8*n
            need(start + 7*tracks*(frames-1) <= top*256, "姿态数据越界")
            moving = pose(px[start:start+7*tracks*(frames-1), :3].reshape(frames-1, tracks, 7, 3))
            center, half, quat = (np.repeat(a[None], frames, 0) for a in first)
            for i, k in enumerate(ids):
                if k & 2047:
                    c, h, q = (a[:, (k & 2047) - 1] for a in moving)
                    if k & 2048:
                        center[1:, i], half[1:, i], quat[1:, i] = c, h, q
                    else:
                        center[1:, i] = matrix(q) @ first[0][i] + c
                        quat[1:, i] = qmul(q, first[2][i])
    else:
        raise ValueError("不是 Model UI Lab 数据图")
    return Tile(version, period, center, half, quat, faces, image.crop((0, top, 256, 256)), parts)


def compare(a, b, scale=1.0):
    """Match cubes of two tiles by pose and material. Report maximum errors in data units and degrees."""
    out = dict(cubes=(len(a.faces), len(b.faces)), frames=(len(a.center), len(b.center)), period=(a.period, b.period))
    if out["cubes"][0] != out["cubes"][1] or out["frames"][0] != out["frames"][1]:
        return dict(out, comparable=False)
    free = set(range(len(b.faces)))
    match = []
    for i in range(len(a.faces)):
        cost = {j: np.abs(a.center[:, i] - b.center[:, j]*scale).max() + np.abs(a.half[:, i] - b.half[:, j]*scale).max()
                + (0 if a.faces[i] == b.faces[j] else .01) for j in free}
        j = min(cost, key=cost.get)
        free.discard(j)
        match.append(j)
    visible = a.half.any(-1)
    delta = np.abs(a.center - b.center[:, match]*scale).max(-1), np.degrees(angle(a.quat, b.quat[:, match]))
    corners = np.array([(x, y, z) for x in (-1, 1) for y in (-1, 1) for z in (-1, 1)])

    def corner(t, ids, k):
        return t.center[:, ids, None]*k + np.einsum("fnij,fncj->fnci", matrix(t.quat[:, ids]), t.half[:, ids, None]*k*corners)

    faces = sum(p != q for i, j in enumerate(match) for p, q in zip(a.faces[i], b.faces[j]))
    size = min(a.art.height, b.art.height)
    art = np.asarray(a.art), np.asarray(b.art)
    pixels = int((art[0][:size] != art[1][:size]).any(-1).sum() + (art[0][size:] != 0).any(-1).sum()
                 + (art[1][size:] != 0).any(-1).sum())
    own = range(len(match))
    return dict(out, comparable=True, position=float(delta[0][visible].max()),
                size=float(2*np.abs(a.half - b.half[:, match]*scale).max()), angle=float(delta[1][visible].max()),
                corner=float(np.abs(corner(a, own, 1) - corner(b, match, scale)).max(-1)[visible].max()),
                hidden=int((visible != b.half[:, match].any(-1)).sum()), faces=faces, art_pixels=pixels,
                moved=sum(i != j for i, j in enumerate(match)), parts=a.parts == b.parts)


def grid_unit(tile):
    """Guess data units per source pixel. Sizes land on a decimal or binary grid and match the texel density."""
    half = tile.half[tile.half.any(-1).argmax(0), range(len(tile.faces))]
    sizes = np.unique(np.round(2*half/QUANTUM/2)) * QUANTUM * 2
    sizes = sizes[sizes > .05]
    ratios = []
    for i, sides in enumerate(tile.faces):
        for side, face in enumerate(sides):
            if face:
                w, h = [(2, 1), (0, 2), (0, 1)][side//2]
                spans = (abs(face[2]-face[0]), abs(face[3]-face[1]))
                area = half[i, w]*half[i, h]
                ratios += [(2*half[i, k]/span, area) for k, span in zip((w, h), spans) if span >= 2]
    # Area-weighted median: small parts often stretch a shared swatch.
    ratios.sort()
    area = np.cumsum([a for _, a in ratios])
    density = ratios[int(np.searchsorted(area, area[-1]/2))][0] if ratios else 1.
    error = 2.6*QUANTUM/2
    best = None
    for quantum in np.geomspace(3, .035, 60000):
        chance = 2*error/quantum
        hits = np.abs(sizes/quantum - np.round(sizes/quantum))*quantum < error
        if hits.mean() >= .95 and (score := (hits.mean() - chance)/math.sqrt(chance*(1-chance)/len(sizes))) > 8:
            best = quantum
            break
    if best is None:
        return 2., 0, "尺寸没有落在可识别的网格上，按 1 数据单位 = 0.5 px 换算"
    count = np.round(sizes/best)
    quantum = float((sizes*count).sum()/(count*count).sum())
    # The same quantum fits every step below. Texel density picks the overall size.
    step = min((1, 1/2, 1/4, 1/5, 1/8, 1/10, 1/16, 1/20, 1/25, 1/32, 1/40, 1/50, 1/100),
               key=lambda s: abs(math.log(quantum/s/density)))
    return quantum/step, step, f"尺寸落在 {step:g} px 网格，整体大小按贴图密度推定（1 px ≈ {quantum/step:.4f} 数据单位）"


def snap(values, step, tolerance):
    near = np.round(np.asarray(values)/step)*step
    return np.where(np.abs(near - values) <= tolerance, near, values)


class Track:
    """World motion of one rigid set of cubes."""

    def __init__(self, tile, ids, static=False):
        self.ids, self.scale = ids, None
        frames = len(tile.center)
        self.volume = tile.half[:, ids].max(0).prod(-1)
        big = ids[int(self.volume.argmax())]
        relative = average(qmul(conj(tile.quat[:, [big]]), tile.quat[:, ids]))
        if static:
            self.quat = np.tile((0., 0, 0, 1), (frames, 1))
            self.turn = tile.quat[0, ids]
        else:
            # The dominant orientation inside a bone becomes its unrotated basis.
            weight = [(self.volume*(angle(q, relative) < .01)).sum() for q in relative]
            basis = relative[int(np.argmax(weight))]
            self.turn = qmul(conj(basis), relative)
            self.quat = average(qmul(tile.quat[:, ids], conj(self.turn)), 1)
        self.turn = euler_matrix(snap(np.round(euler(matrix(self.turn[None]))[0], 3), .5, .02))
        self.rotation = matrix(self.quat)
        if static:
            self.shift, self.points = np.zeros((frames, 3)), tile.center[0, ids]
        else:
            self.shift = tile.center[:, big].copy()
            for _ in range(2):
                self.points = np.einsum("fji,fnj->ni", self.rotation, tile.center[:, ids] - self.shift[:, None])/frames
                self.shift = (tile.center[:, ids] - np.einsum("fij,nj->fni", self.rotation, self.points)).mean(1)
        self.half = tile.half[:, ids].max(0)


def cluster(tile):
    """Split cubes into a static set, rigid sets and single cubes that change size."""
    n = len(tile.faces)
    visible = tile.half.any(-1)
    fixed = [i for i in range(n) if visible[:, i].all() and np.ptp(tile.center[:, i], 0).max() <= QUANTUM
             and np.ptp(tile.half[:, i], 0).max() <= QUANTUM and angle(tile.quat[:, i], tile.quat[0, i]).max() < 3e-4]
    sets = defaultdict(list)
    for i in fixed:
        sets[tile.parts[i] if tile.parts else 0].append(i)
    tracks = [Track(tile, ids, True) for _, ids in sorted(sets.items())]
    rigid, loose = [], []
    for i in range(n):
        if i in fixed:
            continue
        if not visible[:, i].all() or np.ptp(tile.half[:, i], 0).max() > QUANTUM:
            loose.append(i)
            continue
        for ids in rigid:
            j = ids[0]
            q = qmul(conj(tile.quat[:, j]), tile.quat[:, i])
            p = np.einsum("fji,fj->fi", matrix(tile.quat[:, j]), tile.center[:, i] - tile.center[:, j])
            if angle(q, average(q)).max() < 4e-4 and np.ptp(p, 0).max() < 8*QUANTUM and \
                    (not tile.parts or tile.parts[i] == tile.parts[j]):
                ids.append(i)
                break
        else:
            rigid.append([i])
    tracks += [Track(tile, ids) for ids in rigid]
    for i in loose:
        # Hidden frames keep the last visible transform. Their size returns through a scale track.
        last, order = int(visible[:, i].argmax()), []
        for f in range(len(visible)):
            last = f if visible[f, i] else last
            order.append(last)
        copy = tile._replace(center=tile.center[order], half=tile.half[order], quat=tile.quat[order])
        track = Track(copy, [i])
        # The baker clamps thin axes to .012, which hides their share of a uniform scale.
        size, thin = tile.half[:, i], track.half[0] < .02
        track.scale = size/np.maximum(track.half[0], QUANTUM)
        if thin.any() and not thin.all():
            track.scale[:, thin] = track.scale[:, ~thin].mean(-1, keepdims=True)
        tracks.append(track)
    return tracks


def hinge(track, parent, weight=(1, 1, 1)):
    """Least-squares point that stays fixed in both bones, with its worst residual. Weights select fixed axes."""
    frames = len(track.shift)
    turn, shift = track.rotation, track.shift
    if parent is not None:
        inverse = parent.rotation.transpose(0, 2, 1)
        turn, shift = inverse @ turn, np.einsum("fij,fj->fi", inverse, shift - parent.shift)
    middle = np.average(track.points, axis=0, weights=track.volume + 1e-6)
    # Eliminate the parent-side point, then keep weakly determined directions near the geometry.
    mean, target = turn.mean(0), -(shift - shift.mean(0) + (turn - turn.mean(0)) @ middle)
    weight = np.array(weight, float)
    a = ((turn - mean)*weight[:, None]).reshape(-1, 3)
    ridge = .0006*math.sqrt(frames)
    child = np.linalg.solve(a.T @ a + ridge**2*np.eye(3), a.T @ (target*weight).reshape(-1)) + middle
    if track.scale is not None:
        child = track.points[0]
    path = turn @ child + shift
    centre = path.mean(0)
    q = average(turn_quat := qmul(conj(parent.quat), track.quat) if parent is not None else track.quat)
    return child, centre, float(np.abs((path - centre)*weight).max()), float(angle(turn_quat, q).max())


def skeleton(tracks):
    """Attach each moving set to the bone it hinges on. Free sets keep position keys under the nearest root."""
    parents = {i: None for i, t in enumerate(tracks) if not np.ptp(t.rotation, 0).any() and not np.ptp(t.shift, 0).any()}
    static = list(parents)
    todo = [i for i in range(len(tracks)) if i not in parents]
    order = list(static)
    edges = {}
    while todo:
        for i in todo:
            for p in [None, *order]:
                if (i, p) not in edges and p not in static and (p is None or tracks[p].scale is None):
                    edges[i, p] = hinge(tracks[i], None if p is None else tracks[p])
        joined = [(edge[3], i, p) for (i, p), edge in edges.items() if i in todo and edge[2] < 7*QUANTUM]
        if joined:
            _, i, p = min(joined, key=lambda e: (e[0], e[1], -1 if e[2] is None else e[2]))
        else:
            i = max(todo, key=lambda k: tracks[k].volume.sum())
            p = min((p for k, p in edges if k == i), key=lambda p: edges[i, p][2] + 4*edges[i, p][3])
            # Most free roots only bob, so prefer a pivot that leaves a purely vertical position track.
            parent = None if p is None else tracks[p]
            bob = hinge(tracks[i], parent, (1, 0, 1))
            if bob[2] < 7*QUANTUM and np.abs(bob[0]).max() < 128:
                edges[i, p] = bob
        parents[i] = p
        order.append(i)
        todo.remove(i)
    return order, parents, edges


def names_for(tracks, order, parents, parts):
    """Positional names such as root, east_1 (first joint) and east_2 (its child)."""
    result, used = {}, set()
    centres = [np.average(t.points @ t.rotation.mean(0).T + t.shift.mean(0), axis=0, weights=t.volume + 1e-6) for t in tracks]
    middle = np.zeros(3) if parts else centres[max(order, key=lambda i: tracks[i].volume.sum())]
    slack = .05*np.ptp(centres, 0).max() + .1
    for i in order:
        track, p = tracks[i], parents[i]
        if track.static:
            name = PARTS[parts[track.ids[0]]] if parts else "static"
        elif p is None and not parts and sum(q is None and not tracks[k].static for k, q in parents.items()) == 1:
            name = "root"
        else:
            depth, up = 1, p
            while up is not None and result[up] != "root":
                depth, up = depth+1, parents[up]
            x, _, z = centres[i] - middle
            side = ("east" if x > slack else "west" if x < -slack else
                    "front" if z < -slack else "back" if z > slack else "centre")
            name = f"{side}_{depth}"
        serial = 1
        while (label := name if serial == 1 else f"{name}{chr(95+serial)}") in used:
            serial += 1
        used.add(label)
        result[i] = label
    return result


def number(value, digits=4):
    value = round(float(value), digits)
    return int(value) if value == int(value) else value


def rebuild(tile, tag, origin):
    """Return a Blockbench 4.10 document and a short summary."""
    if tile.parts:
        unit, step, note = 1., .01, "时装坐标原样保存，单位为皮肤像素，脚底 y=0，面朝 +Z"
    else:
        unit, step, note = grid_unit(tile)
    make = lambda *key: str(uuid.uuid5(uuid.NAMESPACE_URL, "/".join(map(str, ("modelui-recover", tag, *key)))))
    tracks = cluster(tile)
    for track in tracks:
        track.static = not np.ptp(track.rotation, 0).any() and not np.ptp(track.shift, 0).any()
        track.points, track.shift, track.half = track.points/unit, track.shift/unit, track.half/unit
        track.volume = track.volume/unit**3
        if step:
            track.half = snap(2*track.half, step, 2*QUANTUM/unit)/2
    order, parents, edges = skeleton(tracks)
    names = names_for(tracks, order, parents, tile.parts)
    names = {i: LABELS.get(tag, {}).get(name, name) for i, name in names.items()}
    frames = len(tile.center)
    # Rounded down, so that a step key is already active at its own sample time.
    times = [number(math.floor(tile.period*f/frames*1e6)/1e6, 6) for f in range(frames)] + [number(tile.period, 6)]
    used = [f for sides in tile.faces for f in sides if f]
    box = tile.art.getbbox() or (0, 0, 1, 1)
    width = max(box[2], math.ceil(max(max(f[0], f[2]) for f in used)))
    width = min(256, 16*math.ceil(width/16))
    art = tile.art.crop((0, 0, width, tile.art.height))
    data = io.BytesIO()
    art.save(data, format="PNG")
    texture = dict(name=f"{tag}.png", id="0", uuid=make("texture"), width=width, height=art.height,
                   uv_width=width, uv_height=art.height, particle=False, render_mode="default", mode="bitmap",
                   source="data:image/png;base64," + base64.b64encode(data.getvalue()).decode())
    elements, animators, groups, nodes, done = [], {}, [], {}, {}
    keys, rank = 0, {}
    for i in order:
        track, p = tracks[i], parents[i]
        parent = done.get(p, (np.tile(np.eye(3), (frames, 1, 1)), np.zeros((frames, 3)), np.zeros(3)))
        if track.static:
            base, rest, pivot = np.zeros(3), np.zeros(3), np.average(track.points, axis=0, weights=track.volume)
            if tile.parts:
                pivot = np.array(JOINTS[tile.parts[track.ids[0]]], float)
            done[i] = track.rotation, track.shift, base
            channels = {}
        else:
            # Solve against the rounded parent so that errors do not accumulate along a chain.
            inverse = parent[0].transpose(0, 2, 1)
            angles = euler(inverse @ track.rotation)
            rest = np.round(snap(np.round(angles.mean(0), 2), .5, .07), 4)
            turn = np.round(angles - rest, 4)
            local = euler_matrix(turn + rest)
            path = np.einsum("fij,fj->fi", inverse, track.shift - parent[1])
            child = edges[i, p][0]
            pivot = np.round((local @ child + path).mean(0) + parent[2], 3)
            base = pivot - child
            move = np.round(path + parent[2] + local @ child - pivot, 4)
            channels = {}
            if np.abs(turn).max() > 0:
                channels["rotation"] = turn
            if np.abs(move).max() > 2.5*QUANTUM/unit:
                channels["position"] = move
            else:
                move = np.zeros_like(move)
            if track.scale is not None:
                channels["scale"] = np.round(track.scale, 5)
            world = parent[0] @ local
            shift = np.einsum("fij,fj->fi", parent[0], pivot + move - parent[2] - local @ child) + parent[1]
            done[i] = world, shift, base
        uid = make("bone", names[i])
        children = []
        for k, cube in enumerate(track.ids):
            centre = track.points[k] + base
            half = track.half[k]
            turn = snap(np.round(euler(track.turn[k][None])[0], 3), .5, .002)
            if track.static or tile.parts:
                centre = snap(centre, .01, 1.5*QUANTUM)
            glow = any(f and f[5] for f in tile.faces[cube])
            cid = make("cube", names[i], k)
            faces = {side: dict(uv=[number(x) for x in face[:4]], texture=0, **({"rotation": face[4]*90} if face[4] else {}))
                     if face else dict(uv=[0, 0, 0, 0], texture=None) for side, face in zip(SIDES, tile.faces[cube])}
            element = dict(name=f"{names[i]}_{k+1}", type="cube", uuid=cid, box_uv=False, rescale=False, locked=False,
                           autouv=0, color=i % 8, inflate=0, visibility=True, export=True,
                           origin=[number(x) for x in centre], rotation=[number(x, 3) for x in turn], faces=faces)
            element["from"], element["to"] = ([number(x, 5) for x in centre + sign*half] for sign in (-1, 1))
            if glow:
                element["light_emission"] = 15
            elements.append(element)
            rank[cid] = cube
            children.append(cid)
        node = dict(name=names[i], uuid=uid, origin=[number(x) for x in pivot], rotation=[number(x) for x in rest],
                    color=i % 8, export=True, visibility=True, locked=False, isOpen=p is None, autouv=0, children=children)
        nodes[i] = node
        (groups if p is None else nodes[p]["children"]).append(node)
        if channels:
            frames_out = []
            for channel, values in channels.items():
                stepped = channel == "scale" and not np.all(track.scale)
                for f, time in enumerate(times):
                    # Blockbench negates these components when it opens files before format 5.0.
                    value = values[f % frames] * np.array({"position": (-1, 1, 1), "rotation": (-1, -1, 1)}.get(channel, (1, 1, 1))) + 0.0
                    frames_out.append(dict(channel=channel, data_points=[dict(zip("xyz", map(number, value)))],
                                           uuid=make("key", names[i], channel, f), time=time, color=-1,
                                           interpolation="step" if stepped else "linear"))
            keys += len(frames_out)
            animators[uid] = dict(name=names[i], type="bone", keyframes=frames_out)
    if tile.parts:
        # wardrobe.py binds groups, so every animated set must sit inside the group of its joint.
        for part in dict.fromkeys(tile.parts):
            home = next((g for g in groups if g["name"] == PARTS[part]), None)
            if home is None:
                home = dict(name=PARTS[part], uuid=make("bone", PARTS[part]), origin=list(JOINTS[part]), rotation=[0, 0, 0],
                            color=0, export=True, visibility=True, locked=False, isOpen=True, autouv=0, children=[])
                groups.append(home)
            for i in order:
                if parents[i] is None and not tracks[i].static and tile.parts[tracks[i].ids[0]] == part:
                    groups.remove(nodes[i])
                    home["children"].append(nodes[i])
        groups.sort(key=lambda g: PARTS.index(g["name"]))

    def settle(node):
        # Tree order decides coplanar ties, so children follow the published cube order.
        if isinstance(node, str):
            return rank[node]
        keyed = sorted(((settle(c), k) for k, c in enumerate(node["children"])))
        node["children"] = [node["children"][k] for _, k in keyed]
        return keyed[0][0]

    for node in groups:
        settle(node)
    animations = [] if not animators else [dict(
        uuid=make("animation"), name=CLIP, loop="loop", override=False, length=number(tile.period, 6),
        snapping=round(frames/tile.period), selected=True, anim_time_update="", blend_weight="", start_delay="",
        loop_delay="", animators=animators)]
    if not tile.parts:
        # The original origin is unknown: stand the unrotated model on y=0, centred on its largest fixed or root bone.
        volume = np.array([np.prod(np.subtract(e["to"], e["from"])) for e in elements[:len(tracks[order[0]].ids)]])
        middle = np.average([np.add(e["from"], e["to"])/2 for e in elements[:len(volume)]], axis=0, weights=volume)
        offset = np.round((-middle[0], -min(e["from"][1] for e in elements), -middle[2]), 3)
        for item in (*elements, *nodes.values()):
            for key in ("origin", "from", "to"):
                if key in item:
                    item[key] = [number(v, 5) for v in item[key] + offset]
    meta = dict(format_version="4.10", model_format="free", box_uv=False, recovered_from=dict(
        **origin, tile_version=tile.version, unit=note,
        note="由已发布的数据贴图反推，不是原始工程；分组、命名、枢轴和绝对尺寸为推定值"))
    doc = dict(meta=meta, name=f"{tag} (recovered)", model_identifier="", visible_box=[1, 1, 0], variable_placeholders="",
               variable_placeholder_buttons=[], timeline_setups=[], unhandled_root_fields={},
               resolution=dict(width=width, height=art.height), elements=elements, outliner=groups,
               textures=[texture], animations=animations)
    return doc, dict(cubes=len(elements), bones=len(tracks), keyframes=keys, frames=frames, period=tile.period,
                     unit=note, groups=[names[i] for i in order])


def manifest(tile, tag):
    out = dict(version=1, id=tag, name=TITLES.get(tag, tag), model=f"{tag}.bbmodel")
    parts = list(dict.fromkeys(tile.parts))
    if len(parts) == 1:
        out["attach"] = PARTS[parts[0]]
    else:
        out["bind"] = {PARTS[p]: PARTS[p] for p in parts}
    if tile.period:
        out.update(animation=CLIP, fps=round(len(tile.center)/tile.period))
    return out


def recover(pack, output, only=None):
    """Write examples/<id>.bbmodel and fashion/<id>/. Returns id, path and summary rows."""
    pack, output, rows = Path(pack), Path(output), []
    with ZipFile(pack) as archive:
        for name in archive.namelist():
            found = TILE.fullmatch(name) or OUTFIT.fullmatch(name)
            if not found or only and found[1] not in only:
                continue
            tag, data = found[1], archive.read(name)
            tile = decode(io.BytesIO(data))
            doc, info = rebuild(tile, tag, dict(pack=pack.name, tile=name, sha256=hashlib.sha256(data).hexdigest()))
            folder = output/"fashion"/tag if tile.parts else output/"examples"
            folder.mkdir(parents=True, exist_ok=True)
            path = folder/f"{tag}.bbmodel"
            path.write_text(json.dumps(doc, ensure_ascii=False, separators=(",", ":")), encoding="utf-8")
            if tile.parts:
                text = json.dumps(manifest(tile, tag), ensure_ascii=False, indent=2)
                (folder/"manifest.json").write_text(text + "\n", encoding="utf-8")
            rows.append((tag, path, info))
    need(rows, "资源包里没有可恢复的模型或时装")
    return rows


def main():
    parser = argparse.ArgumentParser(description="从已发布资源包反推可编辑的 Blockbench 工程（恢复品，不是原始工程）")
    parser.add_argument("pack", type=Path)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--only", nargs="*", metavar="ID")
    args = parser.parse_args()
    try:
        for tag, path, info in recover(args.pack, args.output, args.only):
            print(f"{tag}  {info['cubes']} 方块  {info['bones']} 骨骼  {info['keyframes']} 关键帧  {info['frames']} 帧 / {info['period']:g} 秒")
            print(f"  {info['unit']}\n  {'、'.join(info['groups'])}\n  → {path}")
    except (OSError, ValueError, KeyError) as exc:
        sys.exit(f"恢复失败：{exc}")


if __name__ == "__main__":
    main()
