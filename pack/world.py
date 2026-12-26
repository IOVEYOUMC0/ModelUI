"""World carrier: an item model shaped as an inward-facing box around the model.

Only the far walls of the box face the viewer, so it covers the model exactly once per
pixel both from outside and with the camera inside. Shown by an ItemDisplay it keeps the
model's own size, every other place of an item gets a display transform that fits it.
"""

import numpy as np

from inputs import need, num

# Vanilla face order of vertex index 0-3, bits x y z, set = maximum (FaceInfo).
FACES = "down", "up", "north", "south", "west", "east"
WINDING = {
    "down": (0b001, 0b000, 0b100, 0b101), "up": (0b010, 0b011, 0b111, 0b110),
    "north": (0b110, 0b100, 0b000, 0b010), "south": (0b011, 0b001, 0b101, 0b111),
    "west": (0b010, 0b000, 0b001, 0b011), "east": (0b111, 0b101, 0b100, 0b110),
}
DEFAULT_TINT = 0
# A wall only shows its own two axes. Turned a little it shows all three, which is what a
# display with uneven scale needs. LAB_TILT in world_fragment.glsl is the same rotation.
TILT = 5.7
# Rotation in degrees, size of the longest side in blocks and centre in pixels. The front of a
# model points to +Z here. Hands, ground and head follow the vanilla block items.
PLACES = {
    "gui": ((20, 30, 0), None, (0, 0, 0)), "fixed": ((0, 180, 0), .75, (0, 0, 0)),
    "ground": ((0, 0, 0), .4, (0, 2, 0)), "head": ((0, 180, 0), 1, (0, 4, 0)),
    "thirdperson_righthand": ((75, 225, 0), .5, (0, 2.5, 0)), "thirdperson_lefthand": ((75, 225, 0), .5, (0, 2.5, 0)),
    "firstperson_righthand": ((0, -25, 0), .45, (0, 3, 0)), "firstperson_lefthand": ((0, -25, 0), .45, (0, 3, 0)),
}


def corner(face, u, v):
    """Box corner (x bit 2, y bit 1, z bit 0) carrying one UV corner of a proxy face.

    The element is written with its Y range inverted, which turns every face inwards.
    """
    vertex = {(0, 0): 0, (0, 1): 1, (1, 1): 2, (1, 0): 3}[u, v]
    return WINDING[face][vertex] ^ 0b010


def turn(x, y, z):
    """Vanilla order of item display rotations, X then Y then Z applied from the outside."""
    (a, b, c), (d, e, f) = np.cos(np.radians((x, y, z))), np.sin(np.radians((x, y, z)))
    return (np.array([[1, 0, 0], [0, a, -d], [0, d, a]]) @ np.array([[b, 0, e], [0, 1, 0], [-e, 0, b]])
            @ np.array([[c, -f, 0], [f, c, 0], [0, 0, 1]]))


def places(low, high, overrides=None):
    """Display transforms which centre the box low…high (blocks, item axes) and give it a fixed size."""
    middle, half, out = (low + high) / 2, (high - low) / 2, {}
    for name, (angles, size, centre) in PLACES.items():
        r = turn(*angles)
        scale = min(4, .46 / float((np.abs(r) @ half)[:2].max()) if size is None else size / 2 / float(half.max()))
        move = np.clip(np.array(centre) - 16 * scale * (r @ middle), -80, 80)
        out[name] = {"rotation": list(angles), "translation": [round(float(v), 4) for v in move], "scale": [round(scale, 6)] * 3}
    for name, change in (overrides or {}).items():
        need(name in out, "world.display 包含未知上下文 " + name)
        need(isinstance(change, dict) and set(change) <= {"rotation", "translation", "scale"},
             f"world.display.{name} 仅支持 rotation、translation 和 scale")
        if "rotation" in change:
            try:
                out[name]["rotation"] = [num(v) for v in change["rotation"]]
            except TypeError:
                raise ValueError(f"world.display.{name}.rotation 需要三个数") from None
            need(len(out[name]["rotation"]) == 3, f"world.display.{name}.rotation 需要三个数")
        if "translation" in change:
            try:
                out[name]["translation"] = [num(v) for v in change["translation"]]
            except TypeError:
                raise ValueError(f"world.display.{name}.translation 需要三个 −1000–1000 的数") from None
            need(len(out[name]["translation"]) == 3 and max(map(abs, out[name]["translation"])) <= 1000,
                 f"world.display.{name}.translation 需要三个 −1000–1000 的数")
        if "scale" in change:
            value = change["scale"]
            if isinstance(value, (int, float)) and not isinstance(value, bool):
                value = [value] * 3
            try:
                out[name]["scale"] = [num(v) for v in value]
            except TypeError:
                raise ValueError(f"world.display.{name}.scale 需要 0.001–64 的数值或三轴数组") from None
            need(len(out[name]["scale"]) == 3 and all(.001 <= v <= 64 for v in out[name]["scale"]),
                 f"world.display.{name}.scale 需要 0.001–64 的数值或三轴数组")
    return out


def assets(tag, size, space, options):
    """Item definition and model. One data unit keeps a uniform scale on all axes."""
    world = options.get("world", {})
    need(isinstance(world, dict) and set(world) <= {"scale", "origin", "stretch", "display"},
         "world 仅支持 scale、origin、stretch 和 display")
    scale = num(world.get("scale", 1))
    need(0.01 <= scale <= 64, "world.scale 应在 0.01–64 之间")
    origin = [num(v) for v in world.get("origin", (0, 0, 0))]
    need(len(origin) == 3, "world.origin 需要三个数")
    stretch = world.get("stretch", False)
    need(isinstance(stretch, bool), "world.stretch 需要布尔值")
    lo, hi = np.asarray(space["proxy"], float)
    width, height = size
    half = (hi - lo) / 2
    if stretch:
        half = half @ np.abs(turn(0, 0, TILT) @ turn(0, TILT, 0) @ turn(TILT, 0, 0))
    fit = 24 / float(half.max())
    start, stop = (8 - half * fit).tolist(), (8 + half * fit).tolist()
    start[1], stop[1] = stop[1], start[1]
    # Marker texels per vertex. The place inside the texel tells the shader about the tilt.
    at = .25 if stretch else .5
    faces = {}
    for f, name in enumerate(FACES):
        x = 32 + 2 * f + at
        faces[name] = {"uv": [16 * x / width, 16 * .5 / height, 16 * (x + 1) / width, 16 * 1.5 / height],
                       "texture": "#d", "tintindex": 0}
    element = {"from": start, "to": stop, "shade": False, "faces": faces}
    if stretch:
        element["rotation"] = {"origin": [8, 8, 8], "x": TILT, "y": TILT, "z": TILT}
    native = space.get("native_model")
    raster = space.get("raster")
    if native:
        # Ordinary vanilla elements use the packed artwork region in the same data sprite.
        # No core-shader replacement is needed to show these shapes.
        elements = [{
            "from": element["from"], "to": element["to"], "shade": False,
            "faces": {name: {**face, "texture": "#d"} for name, face in element["faces"].items()},
            **({"rotation": element["rotation"]} if "rotation" in element else {}),
        } for element in native["elements"]]
    elif raster:
        # A 2x2 descriptor block sits at the top-left of each 4x6 face block. Carrier
        # corners land on the four texel centres and select their records explicitly.
        elements = []
        for x, y in raster["blocks"]:
            elements.append({
                "from": [7.99, 7.99, 7.99], "to": [8.01, 8.01, 8.01], "shade": False,
                "faces": {
                    "south": {
                        "uv": [16 * (x + .5) / width, 16 * (y + .5) / height,
                               16 * (x + 1.5) / width, 16 * (y + 1.5) / height],
                        "texture": "#d", "tintindex": 0,
                    },
                    "east": {
                        "uv": [16 * (x + 2.5) / width, 16 * (y + .5) / height,
                               16 * (x + 3.5) / width, 16 * (y + 1.5) / height],
                        "texture": "#d", "tintindex": 0,
                    },
                },
            })
    else:
        elements = [element]
    block = scale / 16 / space["unit"]          # blocks per data unit
    s = block * 16 / fit
    base = (np.asarray(space["centre"], float) - origin) * space["unit"]
    low, high = block * (lo + base), block * (hi + base)
    a = ((low + high) / 2 - s / 2).tolist()
    # Undo the half turn of ItemDisplay and the half block shift of the item transform.
    item = {"model": {"type": "minecraft:model", "model": f"modelui:item/{tag}",
                      "tints": [{"type": "minecraft:custom_model_data", "index": 0, "default": DEFAULT_TINT}],
                      "transformation": {"translation": [.5 - a[0], .5 + a[1], .5 - a[2]], "left_rotation": [0, 1, 0, 0],
                                         "scale": [s, s, s], "right_rotation": [0, 0, 0, 1]}}}
    back = np.array([-1, 1, -1])
    model = {"textures": {"d": f"modelui:item/{tag}", "particle": f"modelui:item/{tag}"},
             "display": places(np.minimum(low * back, high * back), np.maximum(low * back, high * back),
                               world.get("display")),
             "elements": elements}
    bounds = [[round(float(v), 4) for v in side] for side in (low, high)]
    return {f"assets/modelui/items/{tag}.json": item, f"assets/modelui/models/item/{tag}.json": model}, bounds
