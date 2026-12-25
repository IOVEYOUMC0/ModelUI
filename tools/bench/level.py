"""World-space scenes for the offscreen bench: item display proxies, boxes and a camera."""

import math
import sys
from pathlib import Path

import numpy as np

import gl

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "pack"))
from world import WINDING, turn as tilt  # noqa: E402

UV = (0, 0), (0, 1), (1, 1), (1, 0)


def rotation(yaw=0, pitch=0):
    """View rotation of a camera with vanilla yaw and pitch in degrees."""
    y, p = math.radians(yaw + 180), math.radians(pitch)
    ry = np.array([[math.cos(y), 0, math.sin(y)], [0, 1, 0], [-math.sin(y), 0, math.cos(y)]])
    rx = np.array([[1, 0, 0], [0, math.cos(p), -math.sin(p)], [0, math.sin(p), math.cos(p)]])
    return rx @ ry


def blocks(width, height, seconds=0, yaw=0, pitch=0, fov=70, near=.05, far=1024, fog=(1e6, 1e6), bob=None, ortho=0):
    """Uniforms of the level pass: reversed depth 1..0, camera at the origin."""
    f = 1 / math.tan(math.radians(fov) / 2)
    if ortho:
        proj = np.array([[2 / (ortho * width / height), 0, 0, 0], [0, 2 / ortho, 0, 0], [0, 0, 1 / far, 1], [0, 0, 0, 1]])
    else:
        proj = np.array([[f * height / width, 0, 0, 0], [0, f, 0, 0], [0, 0, near / (far - near), far * near / (far - near)], [0, 0, -1, 0]])
    if bob is not None:
        proj = proj @ bob
    view = np.eye(4)
    view[:3, :3] = rotation(yaw, pitch)
    a, b = np.array([.2, 1, -.7]), np.array([-.2, 1, .7])
    return {
        "Projection": proj.T.ravel().tolist(),
        "DynamicTransforms": [*view.T.ravel().tolist(), *gl.IDENTITY, 1, 1, 1, 1, 0, 0, 0, 0],
        "Globals": ["i:0", "i:0", "i:0", 0, 0, 0, 0, (seconds / 1200) % 1, width, height, "i:0", "i:0"],
        "Fog": [.6, .7, .9, 1, fog[0], fog[1], 1e6, 1e6, 1e6, 1e6],
        "Lighting": [*(a / np.linalg.norm(a)), 0, *(b / np.linalg.norm(b)), 0],
    }


def tint(start=0, clip=0, speed=0, mode=0):
    tag = start | clip << 15 | speed << 19 | mode << 22
    return [(tag >> s & 255) / 255 for s in (16, 8, 0)] + [1]


def proxy(assets, tag, atlas, place, position=(0, 0, 0), yaw=0, scale=1, tag_color=None, light=(240, 240)):
    """Quads of one ItemDisplay as vanilla bakes and transforms them, relative to the camera."""
    model = assets[f"assets/modelui/models/item/{tag}.json"]["elements"][0]
    move = assets[f"assets/modelui/items/{tag}.json"]["model"]["transformation"]
    lo, hi = np.array(model["from"]) / 16, np.array(model["to"]) / 16
    lean = model.get("rotation", {"x": 0, "y": 0, "z": 0})
    lean = tilt(0, 0, lean["z"]) @ tilt(0, lean["y"], 0) @ tilt(lean["x"], 0, 0)
    y = math.radians(yaw)
    turn = np.array([[math.cos(y), 0, math.sin(y)], [0, 1, 0], [-math.sin(y), 0, math.cos(y)]])
    half = np.diag([-1., 1, -1])       # ItemDisplay's own half turn, and the one inside the definition
    x, top, w, h = place
    out = []
    for name, face in model["faces"].items():
        u0, v0, u1, v1 = face["uv"]
        corners = []
        for bits, (u, v) in zip(WINDING[name], UV):
            p = np.array([hi[a] if bits >> (2 - a) & 1 else lo[a] for a in range(3)])
            p = .5 + lean @ (p - .5)
            p = half @ (p * move["scale"]) + move["translation"] - .5
            p = turn @ (half @ p * scale) + position
            uv = (x + w * (u1 if u else u0) / 16) / atlas[0], (top + h * (v1 if v else v0) / 16) / atlas[1]
            corners.append((p, uv))
        inward = np.cross(corners[1][0] - corners[0][0], corners[2][0] - corners[0][0])
        middle = np.mean([c[0] for c in corners], 0)
        out.append((middle, inward, corners))
    centre = np.mean([m for m, _, _ in out], 0)
    vertices = []
    for middle, inward, corners in out:
        if inward @ (centre - middle) < 0:
            corners, inward = corners[::-1], -inward
        for p, uv in corners:
            vertices += gl.vertex(p, tag_color or tint(), uv, uv2=light, normal=inward / np.linalg.norm(inward))
    return vertices


def box(lo, hi, color, uv):
    """An ordinary opaque box with outward faces, standing in for vanilla blocks."""
    out = []
    lo, hi = np.array(lo, float), np.array(hi, float)
    for bits in WINDING.values():
        corners = [np.array([hi[a] if b >> (2 - a) & 1 else lo[a] for a in range(3)]) for b in bits]
        normal = np.cross(corners[1] - corners[0], corners[2] - corners[0])
        if normal @ (np.mean(corners, 0) - (lo + hi) / 2) < 0:
            corners, normal = corners[::-1], -normal
        normal = normal / np.linalg.norm(normal)
        for c in corners:
            out += gl.vertex(c, color, uv, normal=normal)
    return out
