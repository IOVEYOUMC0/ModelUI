"""Presentation of a model in GUI carriers: framing, camera, backdrop and light.

These values only fill header texels. Geometry, artwork and animation never depend on them.
"""

import math
import re

import numpy as np

from inputs import need, num

PANELS = {"chest": (81, 45), "dialog": (45, 45)}


def rgb(value):
    need(isinstance(value, str) and re.fullmatch(r"#?[a-fA-F0-9]{6}", value), "需要六位十六进制颜色")
    return tuple(bytes.fromhex(value.lstrip("#")))


def number(opts, key, default, low, high, label=None):
    value = num(opts.get(key, default))
    need(low <= value <= high, f"{label or key} 应为 {low:g}–{high:g}")
    return value


def frame(shapes, pitch, yaw, spin):
    """Centre, GUI scale and card bounds covering the default motion over a full turn."""
    low = np.min([p.min((0, 1)) for p in shapes], 0)
    high = np.max([p.max((0, 1)) for p in shapes], 0)
    centre = (low + high) / 2
    c, s = math.cos(pitch), math.sin(pitch)
    cy, sy = math.cos(yaw), math.sin(yaw)
    radius = rise = across = along = 0.0
    for p in shapes:
        q = p - centre
        r = np.hypot(q[..., 0], q[..., 2])
        radius = max(radius, float(r.max()))
        rise = max(rise, float((np.abs(q[..., 1]) * c + abs(s) * r).max()))
        across = max(across, float(np.abs(q[..., 0] * cy - q[..., 2] * sy).max()))
        along = max(along, float(np.abs(q[..., 1] * c - (q[..., 0] * sy + q[..., 2] * cy) * s).max()))
    fit = min(37 / max(1e-3, radius), 31 / max(1e-3, rise))
    if not spin:
        radius, rise = across, along
    return centre, fit, min(37, radius * fit), min(31, rise * fit)


def writer(opts):
    """Validate the options once and return the callback for encode.encode."""
    pitch = round(number(opts, "pitch", 16, -70, 70))
    spin = num(opts.get("spin", 12))
    need(spin == 0 or 1 <= spin <= 25, "spin 应为 0 或 1–25 秒")
    turn = round((num(opts.get("yaw", 24)) % 360) * 255 / 360)
    fov = round(number(opts, "fov", 0, 0, 90, "fov（0 为正交）"))
    accent = rgb(opts.get("accent", "71dcc8"))
    background = opts.get("background", "default")
    custom = background != "default"
    transparent = background == "transparent"
    alpha = num(opts.get("opacity", 0 if transparent else 1))
    need(0 <= alpha <= 1 and (not transparent or alpha == 0), "opacity 需在 0–1 之间，透明背景须为 0")
    flags, settings = 0, {}
    for bit, key in enumerate(("border", "pedestal")):
        enabled = opts.get(key, not custom)
        need(isinstance(enabled, bool), f"{key} 需要布尔值")
        flags |= enabled << bit
        settings[key] = enabled
    colors = None
    if custom and not transparent:
        colors = background if isinstance(background, list) else [background] * 2
        need(len(colors) == 2, "background 渐变需要顶部和底部两个颜色")
        colors = [rgb(c) for c in colors]
        flags |= 4
    views = opts.get("views", {})
    need(isinstance(views, dict) and set(views) <= set(PANELS), "views 仅支持 chest、dialog")
    framing, notes = {}, []
    for name, (half, tall) in PANELS.items():
        view = views.get(name, {})
        need(isinstance(view, dict) and set(view) <= {"scale", "offset"}, f"{name} 仅支持 scale 和 offset")
        scale = num(view.get("scale", opts.get("scale", 1)))
        need(0.1 <= scale <= 2.5, "scale 应为 0.1–2.5")
        offset = view.get("offset", opts.get("offset", [0, 0]))
        need(isinstance(offset, list) and len(offset) == 2, "offset 需要 [x, y]")
        x, y = map(num, offset)
        need(abs(x) <= half and abs(y) <= tall, f"{name} 偏移超过面板范围")
        framing[name] = round(scale * 100), round(x), round(y)
        if abs(x) + 37 * scale > half or abs(y - 2) + 31 * scale > tall:
            notes.append(f"{name} 模型可能超出预览区域，边缘将裁切")
    light = opts.get("light", {})
    need(isinstance(light, dict) and set(light) <= {"direction", "ambient", "diffuse", "rim"},
         "light 仅支持 direction、ambient、diffuse、rim")
    direction = (0, 0, 0)
    if "direction" in light:
        # Camera space: right, up, towards the viewer
        v = np.array([num(x) for x in light["direction"]])
        need(len(v) == 3 and np.linalg.norm(v) > 1e-3, "light.direction 需要非零的 [右, 上, 前]")
        direction = tuple(int(round(x * 127)) + 128 for x in v / np.linalg.norm(v))
    strength = [round(100 * number(light, k, 1, 0, 2.5, "light." + k)) for k in ("ambient", "diffuse", "rim")]

    def write(head, space, warnings):
        def put(at, *value):
            head[at, :3] = value

        centre, fit, width, height = frame(space["shapes"][0], math.radians(pitch), math.tau * turn / 255, spin != 0)
        put(10, *accent)
        if colors:
            put(11, *colors[0])
            put(12, *colors[1])
        put(13, flags, round(alpha * 255), pitch + 90)
        put(14, turn, round(spin * 10), fov)
        for at, (scale, x, y) in zip((15, 16), framing.values()):
            put(at, scale, 128 + x, 128 + y)
        middle = np.clip(np.rint((centre - space["centre"]) * space["unit"] * 512) + 32768, 0, 65535).astype(int)
        put(17, *(middle >> 8))
        put(18, *(middle & 255))
        scale = min((1 << 24) - 1, round(fit / space["unit"] * 65536))
        put(19, scale & 255, scale >> 8 & 255, scale >> 16)
        put(20, min(255, math.ceil(4 * (width + .125))), min(255, math.ceil(4 * (height + .125))), 0)
        put(29, *direction)
        put(30, *strength)
        warnings.extend(notes)
        return dict(background=background, opacity=round(alpha * 255) / 255, fov=fov,
                    views={k: dict(scale=s / 100, offset=[x, y]) for k, (s, x, y) in framing.items()}, **settings)

    return write
