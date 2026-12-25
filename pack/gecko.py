"""Bedrock geometry and GeckoLib or Bedrock animation JSON to the shared scene."""

import math
import re

import molang
from inputs import local_file, model_stem, need, num, read_doc, vec
from ir import Clip, Key, Track, warn

ZERO = (0, 0, 0)
SIDES = ("east", "west", "up", "down", "south", "north")


def axes(channel, value):
    # Bedrock angles and X offsets are mirrored relative to Blockbench model space.
    x, y, z = value
    if channel == "rotation":
        return molang.negated(x), molang.negated(y), z
    if channel == "position":
        return molang.negated(x), y, z
    return x, y, z


def box_uv(uv, size, mirror):
    need(isinstance(uv, list) and len(uv) == 2, "盒 UV 需要 [u, v]")
    u, v = map(num, uv)
    w, h, d = (abs(math.floor(n + 1e-7)) for n in size)     # As Blockbench, 5.6 - 2.6 is 2.9999999999999996
    rects = {
        "east": [u, v + d, u + d, v + d + h],
        "west": [u + d + w, v + d, u + 2 * d + w, v + d + h],
        "up": [u + d + w, v + d, u + d, v],
        "down": [u + d + 2 * w, v, u + d + w, v + d],
        "south": [u + 2 * d + w, v + d, u + 2 * (d + w), v + d + h],
        "north": [u + d, v + d, u + d + w, v + d + h],
    }
    if mirror:
        rects["east"], rects["west"] = rects["west"], rects["east"]
        for rect in rects.values():
            rect[0], rect[2] = rect[2], rect[0]
    return {side: {"uv": rect, "texture": 0} for side, rect in rects.items()}


def face_uv(uv, size):
    w, h, d = map(abs, size)
    faces = {}
    for side, face in uv.items():
        need(side in SIDES, f"未知面 {side}")
        horizontal = side in ("up", "down")
        if side in ("east", "west"):
            default = (d, h)
            side = "west" if side == "east" else "east"
        else:
            default = (w, d if horizontal else h)
        u, v = map(num, face["uv"])
        du, dv = map(num, face.get("uv_size", default))
        if du == dv == 0:
            continue
        # Preserve signed UV extents, including mirrored face textures.
        rect = [u + du, v + dv, u, v] if horizontal else [u, v, u + du, v + dv]
        faces[side] = {"uv": rect, "texture": 0, "rotation": face.get("uv_rotation", 0)}
    return faces


def cube_element(uid, cube, bone):
    origin = axes("position", vec(cube["origin"]))
    size = vec(cube["size"])
    dx, dy, dz = size
    end = tuple(a + b for a, b in zip(origin, (-dx, dy, dz)))
    uv = cube.get("uv", [0, 0])
    mirror = cube.get("mirror", bone.get("mirror", False))
    return {
        "uuid": uid,
        "name": bone["name"],
        "from": list(map(min, origin, end)),
        "to": list(map(max, origin, end)),
        "origin": axes("position", vec(cube.get("pivot", bone.get("pivot", ZERO)))),
        "rotation": axes("rotation", vec(cube.get("rotation", ZERO))),
        "inflate": cube.get("inflate", bone.get("inflate", 0)),
        "faces": face_uv(uv, size) if isinstance(uv, dict) else box_uv(uv, size, mirror),
    }


def geometry(doc, file, options, warnings):
    """Build the same parent-first tree as a Blockbench 4.x inline outliner."""
    models = doc.get("minecraft:geometry")
    need(isinstance(models, list) and models, "需要含 minecraft:geometry 数组的 .geo.json")
    if "geometry" in options:
        models = [m for m in models if m["description"]["identifier"] == options["geometry"]]
    need(len(models) == 1, "需要用 geometry 指定唯一的 description.identifier")
    desc = models[0]["description"]
    bones = models[0]["bones"]
    need(isinstance(bones, list) and 0 < len(bones) <= 5000, "需要 1 至 5000 根骨骼")
    texture = options.get("texture", model_stem(file) + ".png")
    need(local_file(file, texture, ".png"), f"需要模型目录或子目录内的 PNG 贴图 {texture}")
    groups, roots, elements = {}, [], []
    for i, bone in enumerate(bones):
        name = bone["name"]
        need(isinstance(name, str) and name and name not in groups, f"骨骼名为空或重复 {name}")
        need(not any(k in bone for k in ("poly_mesh", "texture_meshes")), f"不支持 mesh 骨骼 {name}")
        if bone.get("bind_pose_rotation") or bone.get("reset"):
            warn(warnings, "未模拟 bind_pose_rotation 和 reset")
        node = {
            "name": name,
            "uuid": f"bone{i}",
            "origin": axes("position", vec(bone.get("pivot", ZERO))),
            "rotation": axes("rotation", vec(bone.get("rotation", ZERO))),
            "visibility": not bone.get("neverRender", False),
            "children": [],
        }
        groups[name] = node
        for cube in bone.get("cubes", []):
            need(len(elements) < 5000, "元素数超过 5000")
            uid = f"cube{len(elements)}"
            elements.append(cube_element(uid, cube, bone))
            node["children"].append(uid)
        for label, spot in bone.get("locators", {}).items():
            spot = spot if isinstance(spot, dict) else {"offset": spot}
            uid = f"locator{len(elements)}"
            elements.append({"uuid": uid, "type": "locator", "name": label,
                             "position": axes("position", vec(spot.get("offset", ZERO))),
                             "rotation": axes("rotation", vec(spot.get("rotation", ZERO)))})
            node["children"].append(uid)
    # Declaration order is independent of hierarchy. A disconnected cycle has no root.
    for bone in bones:
        parent = bone.get("parent")
        node = groups[bone["name"]]
        if parent is None:
            roots.append(node)
        else:
            need(parent in groups, f"缺少父骨骼 {parent}")
            groups[parent]["children"].append(node)
    pending = roots.copy()
    count = 0
    while pending:
        count += 1
        node = pending.pop()
        pending.extend(item for item in node["children"] if isinstance(item, dict))
    need(count == len(bones), "骨骼父子关系存在环")
    return {
        "resolution": {"width": desc.get("texture_width"), "height": desc.get("texture_height")},
        "textures": [{"name": texture}],
        "elements": elements,
        "outliner": roots,
    }


class UnsupportedChannel(ValueError):
    """An unsupported channel may be omitted without suppressing the rest of the clip."""


NUMBER = r"(?:\d+(?:\.\d*)?|\.\d+)"
TIME = r"(?:query|q)\.anim_time"
# Infer a period for simple waves only. Parsing and evaluation live in molang.py.
WAVE = re.compile(
    rf"(?:(?P<base>[+-]?{NUMBER})(?=[+-]))?(?P<sign>[+-]?)math\.(?P<fn>sin|cos)\("
    rf"(?:{TIME}|\({TIME}(?P<shift>[+-]{NUMBER})\))\*(?P<speed>[+-]?{NUMBER})"
    rf"(?P<phase>[+-]{NUMBER})?\)(?:\*(?P<gain>[+-]?{NUMBER}))?"
)


def value(channel, raw, scope, notes):
    """Three floats or expressions in model space."""
    if isinstance(raw, dict):
        raw = raw["vector"]
    if not isinstance(raw, list):
        raw = [raw]
    if len(raw) == 1:
        raw = raw * 3
    need(len(raw) == 3, "需要 XYZ 数组")
    try:
        parts = [molang.component(v, scope["params"], scope["shared"], notes) for v in raw]
    except ValueError as exc:
        if str(exc).startswith("Molang"):
            raise UnsupportedChannel(str(exc)) from exc
        raise
    for part in raw:
        if isinstance(part, str) and (match := WAVE.fullmatch("".join(part.lower().split()))):
            scope["speeds"].append(abs(round(num(match["speed"]) * 1000)))
    return axes(channel, parts)


EASE = re.compile(r"ease(inout|in|out)(sine|circ|expo|quad|cubic|quart|quint|back|elastic|bounce)")


def easing(item, mode, warnings):
    """(mode, ease) for the segment arriving at a key."""
    name = item.get("easing", mode)
    need(isinstance(name, str), "Gecko 缓动类型需要字符串")
    arguments = item.get("easingArgs") or []
    if not isinstance(arguments, list):
        arguments = [arguments]
    argument = num(arguments[0]) if arguments and arguments[0] is not None else None
    name = name.lower()
    if name in ("linear", "none"):
        return "linear", ()
    if name == "catmullrom":
        return name, ()
    if name == "step":
        # GeckoLib's step easing is a staircase, lerp_mode step holds the value.
        if "easing" not in item:
            return name, ()
        need(argument is None or 2 <= argument <= 1000, "Gecko step 缓动的步数应为 2–1000")
        return "ease", ("step", "in", argument)
    match = EASE.fullmatch(name)
    if not match:
        warn(warnings, f"不支持缓动 {name}，按线性插值")
        return "linear", ()
    return "ease", (match[2], match[1], argument)


def keyframes(channel, data, scope, notes):
    if not isinstance(data, dict) or any(k in data for k in ("vector", "pre", "post")):
        data = {"0": data}
    frames = {}
    for stamp, item in data.items():
        time = num(stamp)
        need(time >= 0, "Gecko 关键帧时间为负")
        if not isinstance(item, dict):
            item = {"vector": item}
        after = item.get("post", item.get("vector", item.get("pre")))
        need(after is not None, "Gecko 关键帧需要 vector、pre 或 post")
        pre = value(channel, item["pre"], scope, notes) if "pre" in item else None
        post = value(channel, after, scope, notes)
        frames[time] = (post, post if pre is None else pre, item)
    need(frames, "Gecko 关键帧不能为空")
    times = sorted(frames)
    keys = []
    for i, t in enumerate(times):
        post, pre, item = frames[t]
        # Gecko easing describes arrival at the next key. Bedrock lerp_mode is
        # outgoing, with Catmull-Rom also affecting the segment leading into that key.
        target = frames[times[i + 1]][2] if i + 1 < len(times) else {}
        mode = item.get("lerp_mode", "linear")
        if target.get("lerp_mode") == "catmullrom":
            mode = "catmullrom"
        mode, ease = easing(target, mode, notes)
        keys.append(Key(t, pre, post, mode, ease))
    return keys


def sidecar(file, options):
    """Return external clips, or None for native Blockbench tracks."""
    relative = options.get("animation_file", model_stem(file) + ".animation.json")
    path = local_file(file, relative, ".json")
    if path is None and "animation_file" not in options and not file.with_name(relative).exists():
        return None
    need(path, f"需要模型目录或子目录内的动画 JSON {relative}")
    clips = read_doc(path).get("animations")
    need(isinstance(clips, dict) and clips, f"{relative} 需要非空 animations 对象")
    return clips


def loop_mode(raw):
    if raw is True or raw in ("true", "loop"):
        return "loop"
    return "hold" if raw in ("hold_on_last_frame", "hold") else "once"


def clip(data, name, names, params, shared):
    """names maps a bone name to its visible bone indices."""
    need(isinstance(data, dict), f"Gecko 动作 {name} 需要 JSON 对象")
    out = Clip(name, num(data.get("animation_length", 0)), loop_mode(data.get("loop")))
    need(out.length >= 0, f"Gecko 动作 {name} 时长为负")
    warnings = out.warnings
    scope = {"params": params, "shared": dict(shared), "speeds": []}
    skipped, unsupported, varying, last = [], {}, False, 0.0
    bones = data.get("bones", {})
    need(isinstance(bones, dict), "Gecko 动作 bones 需要 JSON 对象")
    for bone, channels in bones.items():
        if bone not in names:
            skipped.append(bone)
            continue
        need(len(names[bone]) == 1, f"可见骨骼重名，无法绑定 Gecko 动作 {bone}")
        need(isinstance(channels, dict), f"{bone} 需要骨骼通道对象")
        for channel, frames in channels.items():
            if channel not in ("rotation", "position", "scale"):
                warn(warnings, f"忽略未知通道 {bone}.{channel}")
                continue
            try:
                keys = keyframes(channel, frames, scope, warnings)
            except UnsupportedChannel as error:
                unsupported.setdefault(str(error), []).append(f"{bone}.{channel}")
                continue
            last = max(last, keys[-1].time)
            varying |= any(k.time > 0 and (k.post != keys[0].post or k.pre != keys[0].post) for k in keys)
            out.tracks.append(Track(names[bone][0], channel, keys, label=f"{name}.{bone}.{channel}"))
    if skipped:
        warn(warnings, f"忽略 {len(skipped)} 根不存在或隐藏的骨骼，包括 " + "、".join(skipped[:8]))
    for reason, paths in unsupported.items():
        warn(warnings, f"跳过 {len(paths)} 个通道（{reason}），保持基础姿态，包括 " + "、".join(paths[:8]))
    if not out.tracks:
        warn(warnings, f"Gecko 动作 {name} 没有可用轨道，回退到基础姿态")
        out.length, out.mode = 0.0, "loop"
        return out
    out.length = out.length or last     # Keys behind a declared end only shape the curve before it
    ignored = ("timeline", "sound_effects", "particle_effects", "blend_weight", "anim_time_update")
    if any(k in data for k in ignored):
        warn(warnings, "只烘焙骨骼，忽略事件、动作混合和自定义时间")
    timed = any(track.dynamic for track in out.tracks)
    if scope["speeds"] and not out.length:
        # Millidegrees per second suffice for inferring a common loop from authored speeds.
        out.length = min(60, max(0.1, 360000 / (math.gcd(*scope["speeds"]) or 360000)))
        warn(warnings, f"未声明时长，按周期曲线预览 {out.length:g} 秒")
    if timed and not out.length:
        warn(warnings, "未声明表达式周期，默认采样 2 秒")
        out.length = 2.0
    if not varying and not timed:
        out.length = 0.0
        warn(warnings, "Gecko 动作只有固定姿态，烘焙为单帧")
    return out


def load(file, options=None):
    import bb
    return bb.load(file, options)
