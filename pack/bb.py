"""Blockbench 4.x/5.x projects, Bedrock geometry and the built-in courier to ir.Model."""

import base64
import io
import json
import math

import gecko
import molang
import numpy as np
from inputs import read_bytes, is_geo, local_file, model_stem, need, num, read_doc, vec
from ir import (Bone, Clip, Cube, Face, Key, Locator, Model, Texture, Track, Triangle, ZERO, attach, rest,
                rotation_matrix, warn)
from PIL import Image

DIRS = gecko.SIDES
MAX_TEXTURES = 64
MIN_HALF = 0.003
# Blockbench formats without uv_width/uv_height per texture use the project resolution.
PROJECT_UV = {"java_block", "bedrock", "bedrock_block", "bedrock_old", "modded_entity", "skin", "geckolib_model"}
SINGLE_TEXTURE = PROJECT_UV - {"java_block"}
NO_FLIPBOOK = {"modded_entity", "optifine_entity", "optifine_part", "skin"}
HELPERS = {"camera", "bounding_box", "reference_image"}
CHANNELS = ("rotation", "position", "scale")


def sub(a, b):
    return tuple(x - y for x, y in zip(a, b))


def dot(a, b):
    return sum(x * y for x, y in zip(a, b))


# Textures

def decode(d, file):
    """Only embedded PNG or local PNG in the model folder/subfolders. Returns the image and its path."""
    s, path = d.get("source", ""), None
    if isinstance(s, str) and s.startswith("data:image/png;base64,"):
        b = base64.b64decode("".join(s.split(",", 1)[1].split()), validate=True)
    else:
        for rel in (d.get(t) for t in ("relative_path", "name", "path", "source")):
            # Projects before 4.10 store paths relative to the model file, not to its folder.
            old = rel[3:] if isinstance(rel, str) and rel.startswith(("../", "..\\")) else None
            path = local_file(file, rel, ".png") or local_file(file, old, ".png")
            if path:
                need(path.stat().st_size < 16 * 1024 * 1024, "外部贴图过大")
                b = read_bytes(path)
                break
        else:
            raise ValueError("找不到 PNG，请在 Blockbench 中嵌入贴图或将同名 PNG 放在模型旁边")
    with Image.open(io.BytesIO(b)) as im:
        need(im.format == "PNG" and max(im.size) <= 4096 and im.width * im.height <= 8388608,
             "需要不超过 4096 边长及 8M 像素的 PNG")
        return im.convert("RGBA"), path


def frame_order(d, meta, frames, warnings):
    """Frame indices of one flipbook cycle, with per-frame times expressed by repetition."""
    if meta is not None:
        base = max(1, num(meta.get("frametime", 1)))
        rows = [(f, base) if not isinstance(f, dict) else (f["index"], num(f.get("time", base)))
                for f in meta.get("frames", range(frames))]
        smooth = meta.get("interpolate")
    else:
        base = max(1, num(d.get("frame_time") or 1))
        kind, custom = d.get("frame_order_type", "loop"), str(d.get("frame_order") or "").split()
        if kind == "custom" and custom:
            rows = [(int(a), num(b) if b else base) for a, _, b in (part.partition(":") for part in custom)]
        elif kind == "backwards":
            rows = [(i, base) for i in reversed(range(frames))]
        elif kind == "back_and_forth":
            rows = [(i, base) for i in (*range(frames), *range(frames - 2, 0, -1))]
        else:
            rows = [(i, base) for i in range(frames)]
        smooth = d.get("frame_interpolate")
    if smooth:
        warn(warnings, "翻页贴图不做帧间混合")
    need(rows and all(0 <= i < frames and t >= 1 for i, t in rows), "翻页贴图的帧序号或时长无效")
    unit = math.gcd(*(round(t) for _, t in rows))
    order = [int(i) for i, t in rows for _ in range(round(t) // unit)]
    if len(order) > 255:
        warn(warnings, "翻页贴图超过 255 帧，仅按等时长播放前 255 帧")
        order = [int(i) for i, _ in rows][:255]
    return order, 20 / unit


class Materials:
    """Decode referenced textures only and convert UVs to source pixels of the first frame."""

    def __init__(self, doc, file, warnings):
        self.rows, self.file, self.warnings = doc.get("textures", []), file, warnings
        self.by_id = {t.get("uuid"): i for i, t in enumerate(self.rows)}
        self.resolution = doc.get("resolution") or {}
        self.kind = "" if is_geo(file) else (doc.get("meta") or {}).get("model_format", "")
        self.geo = is_geo(file)
        self.slots, self.textures = {}, []

    def index(self, token):
        """None for a face without a texture."""
        if token is False and self.kind in SINGLE_TEXTURE and self.rows:
            return 0
        if token is None or token is False or token == -1:
            return None
        token = str(token).removeprefix("#")
        i = int(token) if token.isdigit() else self.by_id.get(token, -1)
        need(0 <= i < len(self.rows), "贴图索引不存在 " + token)
        return i

    def slot(self, i):
        """(output index, x scale, y scale, UV width, UV height, emissive)"""
        if i not in self.slots:
            self.slots[i] = self.load(self.rows[i])
        return self.slots[i]

    def load(self, d):
        need(len(self.textures) < MAX_TEXTURES, f"单个模型最多使用 {MAX_TEXTURES} 张贴图")
        im, path = decode(d, self.file)
        shared = self.kind in PROJECT_UV and self.resolution.get("width")
        uw = num((not shared and d.get("uv_width")) or self.resolution.get("width") or im.width)
        vh = num((not shared and d.get("uv_height")) or self.resolution.get("height") or im.height)
        need(uw > 0 and vh > 0, "UV 分辨率必须大于 0")
        name = str(d.get("name") or (path and path.name) or "")
        meta, frames, height, whole = None, 1, im.height, False
        side = path and path.with_name(path.name + ".mcmeta")
        if side and side.is_file():
            need(side.resolve().is_relative_to(self.file.resolve().parent), "贴图动画越出模型目录")
            meta = read_doc(side).get("animation")
        if isinstance(meta, dict):
            height = int(num(meta.get("height") or min(meta.get("width") or im.width, im.height)))
            need(0 < height <= im.height, f"{side.name} 的帧高度无效")
            frames = im.height // height
            whole = frames > 1 and abs(uw * im.height / (vh * im.width) - 1) < .02
        elif not self.geo and self.kind not in NO_FLIPBOOK:
            frames = max(1, math.ceil(uw * im.height / (vh * im.width) - .05))
            height = im.height // frames
        texture = Texture(im, name=name)
        if frames > 1:
            need(height > 0, f"翻页贴图 {name} 的帧高度不足 1 像素")
            if height * frames != im.height:
                warn(self.warnings, f"翻页贴图 {name} 高度不能整除 {frames} 帧，已截去末尾像素")
            order, fps = frame_order(d, meta, frames, self.warnings)
            if meta is None and self.kind != "java_block":
                fps = num(d["fps"]) if d.get("fps") else fps if d.get("frame_time") else 7.0
            if order != list(range(frames)) or height * frames != im.height:
                strip = Image.new("RGBA", (im.width, height * len(order)))
                for k, i in enumerate(order):
                    strip.paste(im.crop((0, i * height, im.width, (i + 1) * height)), (0, k * height))
                texture.image = strip
            texture.frames, texture.fps = len(order), min(60.0, max(1 / 64, fps)) if len(order) > 1 else 0
        self.textures.append(texture)
        return (len(self.textures) - 1, im.width / uw, (im.height if whole else height) / vh, uw, vh,
                d.get("render_mode") == "emissive")

    def finish(self, model):
        """List the used textures in file order, independent of which face came first."""
        order = sorted(self.slots)
        moved = {self.slots[i][0]: k for k, i in enumerate(order)}
        model.textures = [self.textures[self.slots[i][0]] for i in order]
        for part in [f for cube in model.cubes for f in cube.faces if f] + model.triangles:
            part.texture = moved[part.texture]

    def clamp(self, points, w, h):
        out = [(max(0, min(u, w)), max(0, min(v, h))) for u, v in points]
        if any(a != b for a, b in zip(out, points)):
            warn(self.warnings, "越界 UV 截到贴图边缘，原画面可能不同")
        return out

    def faces(self, element):
        """Six ir.Face or None entries and whether every one glows."""
        raw = element.get("faces") or {}
        if not raw and element.get("box_uv"):
            size = sub(vec(element["to"]), vec(element["from"]))
            raw = gecko.box_uv(element.get("uv_offset", [0, 0]), size, element.get("mirror_uv", False))
        out, glow = [], []
        for side in DIRS:
            f = raw.get(side)
            i = self.index(f.get("texture")) if f and f.get("enabled") is not False else None
            if i is None:
                out.append(None)
                continue
            index, sx, sy, w, h, lit = self.slot(i)
            uv = list(map(num, f["uv"]))
            need(len(uv) == 4, "需要逐面 UV 矩形")
            (u, v), (U, V) = self.clamp([uv[:2], uv[2:]], w, h) if self.outside(uv, w, h) else (uv[:2], uv[2:])
            turn = num(f.get("rotation") or 0)
            need(turn % 90 == 0, f"{element.get('name', '')} 的面旋转仅支持 90° 整数倍")
            out.append(Face(index, (u * sx, v * sy, U * sx, V * sy), int(turn // 90) % 4))
            glow.append(lit)
        return out, bool(glow) and all(glow)

    @staticmethod
    def outside(uv, w, h):
        return min(uv) < 0 or max(uv[::2]) > w or max(uv[1::2]) > h


# Geometry

def cube_part(node, bone, materials, warnings):
    faces, lit = materials.faces(node)
    if not any(faces):
        return None
    need("from" in node and "to" in node, f"方块 {node.get('name') or node.get('uuid', '')} 缺少 from 或 to")
    a, b = vec(node["from"]), vec(node["to"])
    pivot, turn = vec(node.get("origin", ZERO)), vec(node.get("rotation", ZERO))
    centre = tuple((x + y) * .5 for x, y in zip(a, b))
    stretch = vec(node.get("stretch") or (1, 1, 1))
    ext = tuple((abs(x - y) / 2 + num(node.get("inflate") or 0)) * k for x, y, k in zip(a, b, stretch))
    if min(ext) < 0:
        warn(warnings, "过量负膨胀产生反转面，按绝对厚度近似，可能有镜像差异")
        ext = tuple(map(abs, ext))
    if min(ext) == 0:
        warn(warnings, "零厚度面采用极薄盒表示")
    if node.get("rescale") is True:
        # Vanilla rescale enlarges the two axes across each rotation axis before rotating.
        grow = [1 / max(abs(math.cos(math.radians(r))), abs(math.sin(math.radians(r)))) for r in turn]
        k = (grow[1] * grow[2], grow[0] * grow[2], grow[0] * grow[1])
        centre = tuple(p + (c - p) * s for p, c, s in zip(pivot, centre, k))
        ext = tuple(e * s for e, s in zip(ext, k))
    ext = tuple(max(MIN_HALF, x) for x in ext)
    return Cube(node.get("name", ""), bone, tuple(c - e for c, e in zip(centre, ext)),
                tuple(c + e for c, e in zip(centre, ext)), pivot, turn, faces,
                bool(node.get("light_emission")) or lit)


def polygon(points):
    """Order a quad as Blockbench does, so its outline does not cross itself. Returns vertex indices."""
    def apart(n, o, r, s):
        n, o, r, s = (points[i] for i in (n, o, r, s))
        edge = o - n
        length = edge @ edge
        foot = n + edge * ((r - n) @ edge / length if length else 0)
        return (foot - r) @ (s - foot) > 0
    if len(points) != 4:
        return list(range(len(points)))
    if apart(1, 2, 0, 3):
        return [2, 0, 1, 3]
    return [0, 2, 1, 3] if apart(0, 1, 2, 3) else [0, 1, 2, 3]


def mesh_parts(node, bone, materials, warnings, place, weights=None, inverse=None):
    """Triangles in the source space of their bone. place maps mesh vertices to that space."""
    label = node.get("name", "")
    corners = {k: vec(v) for k, v in (node.get("vertices") or {}).items()}
    glow = bool(node.get("light_emission"))
    bare = flat = 0
    for face in (node.get("faces") or {}).values():
        names = face.get("vertices") or []
        if len(names) < 3:
            continue
        need(all(k in corners for k in names), f"网格 {label} 的面引用了不存在的顶点")
        i = materials.index(face.get("texture"))
        if i is None:
            bare += 1
            continue
        index, sx, sy, w, h, lit = materials.slot(i)
        points = np.array([corners[k] for k in names]) @ place[0].T + place[1]
        owner = bone
        if weights:
            owners = {weights[k] for k in names}
            need(len(owners) == 1, f"网格 {label} 有跨骨骼的面，顶点权重蒙皮仅支持整面跟随一根骨骼")
            owner = owners.pop()
            points = points @ inverse[owner][0].T + inverse[owner][1]
        uvs = [tuple(map(num, (face.get("uv") or {}).get(k, (0, 0)))) for k in names]
        uvs = [(u * sx, v * sy) for u, v in materials.clamp(uvs, w, h)]
        order = polygon(points)
        for a, b in zip(order[1:], order[2:]):
            tri = (order[0], a, b)
            p = points[list(tri)]
            if np.linalg.norm(np.cross(p[1] - p[0], p[2] - p[0])) < 1e-9:
                flat += 1
                continue
            yield Triangle(label, owner, tuple(tuple(map(float, q)) for q in p), tuple(uvs[k] for k in tri),
                           index, glow or lit)
    if bare:
        warn(warnings, f"网格 {label} 有 {bare} 个面没有贴图，未渲染")
    if flat:
        warn(warnings, f"网格 {label} 有 {flat} 个面积为零的三角形，未渲染")


class Tree:
    """Flatten visible groups in parent-first order."""

    def __init__(self, doc, model, materials):
        self.model, self.materials, self.warnings = model, materials, model.warnings
        self.elements = {e["uuid"]: e for e in doc.get("elements", [])}
        need(len(self.elements) == len(doc.get("elements", [])), "元素 UUID 重复")
        self.groups = {g["uuid"]: g for g in doc.get("groups", [])}
        self.names, self.index, self.hidden, self.seen = {}, {}, set(), set()
        self.meshes, self.armatures, self.root = [], {}, None
        # Before 5.x a bone's children may also be listed without an outliner.
        outliner = doc.get("outliner") or list(self.elements)
        for item in outliner:
            self.visit(item, -1, 0, ZERO, None)
        if set(self.elements) - self.seen:
            warn(self.warnings, "部分元素未在可见 outliner 中出现，未渲染")
        self.finish_meshes()

    def base(self, parent):
        if parent >= 0:
            return parent
        if self.root is None:
            self.root = self.bone("", -1, ZERO, ZERO)
        return self.root

    def bone(self, name, parent, pivot, turn):
        self.model.bones.append(Bone(name, parent, pivot, turn))
        return len(self.model.bones) - 1

    def hide(self, item):
        key = item if isinstance(item, str) else item["uuid"]
        self.hidden.add(key)
        self.seen.add(key)
        for child in item.get("children", []) if isinstance(item, dict) else ():
            self.hide(child)

    def visit(self, item, parent, level, shift, armature):
        """shift is non-zero below armature bones, whose children store positions relative to them."""
        need(level < 80, "骨骼层级过深")
        key = item if isinstance(item, str) else item["uuid"]
        need(key not in self.seen, "树节点重复 " + str(key))
        self.seen.add(key)
        element = self.elements.get(key)
        need(element or isinstance(item, dict) or key in self.groups, "未找到分组 " + str(key))
        extra = item if isinstance(item, dict) else {}
        node = {**extra, **element} if element else {**self.groups.get(key, {}), **extra}
        kind = node.get("type", "cube") if element else "group"
        name = node.get("name", "")
        if node.get("export") is False or node.get("visibility") is False:
            warn(self.warnings, f"未导出隐藏部件 {name}")
            self.hide(extra or key)
            return
        origin = node.get("position" if kind in ("locator", "null_object") else "origin") or ZERO
        pivot = tuple(a + b for a, b in zip(vec(origin), shift))
        turn = vec(node.get("rotation") or ZERO)
        if kind in ("group", "armature", "armature_bone"):
            if kind == "armature":
                pivot, turn, armature = ZERO, ZERO, key
                self.armatures[key] = []
            index = self.bone(name, parent, pivot, turn)
            self.index[key] = index
            if name:
                self.names.setdefault(name, []).append(index)
            if kind == "armature_bone":
                need(armature, f"骨架骨骼 {name} 不在 armature 内")
                self.armatures[armature].append((index, node.get("vertex_weights") or {}))
                shift = pivot
            else:
                shift = ZERO
            for child in extra.get("children", node.get("children", [])):
                self.visit(child, index, level + 1, shift, armature)
        elif kind == "cube":
            need(shift == ZERO, f"方块 {name} 不能直接位于骨架骨骼内")
            part = cube_part(node, self.base(parent), self.materials, self.warnings)
            if part:
                self.model.cubes.append(part)
        elif kind == "mesh":
            self.meshes.append((node, self.base(parent), pivot, turn, armature))
        elif kind in ("locator", "null_object"):
            self.model.locators.append(Locator(name, self.base(parent), pivot, turn))
            if node.get("ik_target"):
                warn(self.warnings, f"未求解 {name} 的 IK，请在 Blockbench 中烘焙 IK 动画")
        else:
            need(kind in HELPERS, f"不支持 {kind} 元素 {name}，请先转为立方体或网格")

    def finish_meshes(self):
        inverse = {}
        if any(armature for *_, armature in self.meshes):
            for i, m in enumerate(rest(self.model)):
                back = np.linalg.inv(m[:, :3])
                inverse[i] = back, -back @ m[:, 3]
        for node, bone, pivot, turn, armature in self.meshes:
            place = rotation_matrix(turn), np.array(pivot, float)
            weights = self.weights(node, armature) if armature else {}
            if weights:
                # Skinned vertices start at the mesh's rest position and follow one bone each.
                m = rest(self.model)[bone]
                place = m[:, :3] @ place[0], m[:, :3] @ place[1] + m[:, 3]
                weights = {k: weights.get(k, bone) for k in node.get("vertices") or {}}
            self.model.triangles += mesh_parts(node, bone, self.materials, self.warnings, place, weights, inverse)

    def weights(self, node, armature):
        """Vertex name to its only bone. Blended vertices are an error."""
        out, short = {}, node["uuid"][:6]
        for index, table in self.armatures[armature]:
            for key in node.get("vertices") or {}:
                if (num(table.get(f"{short}:{key}", table.get(key, 0)) or 0)) > 0:
                    need(key not in out, f"网格 {node.get('name', '')} 的顶点混合多根骨骼的权重，仅支持刚性绑定")
                    out[key] = index
        return out


# Native animation

def segment(a, b, smooth):
    """Blockbench picks the curve from both ends of a segment."""
    if a == "step":
        return "step"
    if smooth or (a == "linear" and b in ("linear", "step")):
        return "linear"
    return "catmullrom" if "catmullrom" in (a, b) else "bezier"


def track(name, bone, channel, frames, scope, mirrored, options, notes):
    """One channel of one animator. mirrored converts the Bedrock signs stored before format 5.0."""
    smooth = channel == "rotation" and bool(options.get("quaternion_interpolation"))
    signs = (-1, -1, 1) if channel == "rotation" else (-1, 1, 1) if channel == "position" else (1, 1, 1)
    signs = signs if mirrored else (1, 1, 1)
    rows = []
    for frame in sorted(frames, key=lambda f: num(f["time"])):
        at, mode = num(frame["time"]), frame.get("interpolation", "linear")
        need(at >= 0, "关键帧时间为负")
        need(mode in ("linear", "step", "catmullrom", "bezier"), f"不支持插值 {mode}，请转为线性关键帧，或指定 static")
        points = frame.get("data_points", [])
        need(1 <= len(points) <= 2, "关键帧需要 1 或 2 组数值")
        values = []
        for point in points:
            parts = [molang.component(point.get(c, 1 if channel == "scale" else 0), scope["params"], scope["shared"], notes)
                     for c in "xyz"]
            values.append(tuple(molang.negated(v) if s < 0 else v for v, s in zip(parts, signs)))
        handles = []
        for side, delta in (("left", -.1), ("right", .1)):
            times, offsets = ((frame.get(f"bezier_{side}_{k}") or fill if mode == "bezier" else (0, 0, 0))
                              for k, fill in (("time", (delta,) * 3), ("value", (0, 0, 0))))
            handles.append((vec(times), tuple(v * s for v, s in zip(vec(offsets), signs))))
        rows.append((mode, Key(at, values[0], values[-1], left=handles[0], right=handles[1])))
    for (a, key), (b, _) in zip(rows, rows[1:]):
        key.mode = segment(a, b, smooth)
    return Track(bone, channel, [key for _, key in rows], "global" if options.get("rotation_global") and
                 channel == "rotation" else "local", smooth, scope["loop"], label=name)


def native_clip(data, tree, scope, mirrored):
    name = data.get("name", "unnamed")
    out = Clip(name, num(data.get("length") or 0), data.get("loop") if data.get("loop") in ("loop", "hold") else "once")
    scope = {**scope, "shared": dict(scope["shared"]), "loop": out.mode == "loop"}
    notes = out.warnings
    for uid, tr in data.get("animators", {}).items():
        frames = tr.get("keyframes", [])
        label = tr.get("name") or uid
        if tr.get("type", "bone") not in ("bone", "armature_bone"):
            if frames:
                warn(notes, "跳过非骨骼轨道 " + label)
            continue
        if uid in tree.hidden:
            continue
        bone = tree.index.get(uid)
        if bone is None and len(tree.names.get(label, ())) == 1:
            bone = tree.names[label][0]
        if bone is None:
            if frames:
                warn(notes, f"找不到动画对应的骨骼 {label}，未播放该轨道")
            continue
        groups = {}
        for frame in frames:
            groups.setdefault(frame.get("channel"), []).append(frame)
        if tr.get("rotation_global"):
            groups.setdefault("rotation", [{"time": 0, "data_points": [{}]}])
        for channel, rows in groups.items():
            if channel not in CHANNELS:
                warn(notes, f"忽略未知通道 {label}.{channel}")
                continue
            try:
                out.tracks.append(track(f"{name}.{label}.{channel}", bone, channel, rows, scope, mirrored, tr, notes))
            except ValueError as exc:
                if "Molang" not in str(exc):
                    raise
                warn(notes, f"跳过 {label}.{channel}（{exc}）")
    if not out.tracks:
        out.length = 0.0
        return out
    # A last smooth key may lie behind the end of the clip, only to shape the curve before it.
    if out.length <= 0:
        out.length = max(t.keys[-1].time for t in out.tracks)
    if not out.length and any(t.dynamic for t in out.tracks):
        out.length = 2.0
        warn(notes, "未声明表达式周期，默认采样 2 秒")
    if any(str(data.get(k) or "").strip() not in ("", "0", "1") for k in ("anim_time_update", "blend_weight")):
        warn(notes, "忽略 anim_time_update 和 blend_weight")
    return out


def clips(doc, file, options, tree, mirrored):
    params = molang.context(options)
    shared = molang.placeholders(doc.get("animation_variable_placeholders"), params)
    external = None
    if options.get("animation") != "static" or "animations" in options or "blend" in options:
        external = gecko.sidecar(file, options)
    rows = external.items() if external is not None else (
        (a.get("name", "unnamed"), a) for a in doc.get("animations") or [])
    out = {}
    for name, data in rows:
        try:
            out[name] = (gecko.clip(data, name, tree.names, params, shared) if external is not None else
                         native_clip(data, tree, {"params": params, "shared": shared}, mirrored))
        except (ValueError, KeyError, TypeError, AttributeError) as exc:
            # A broken clip only matters when it is selected.
            out[name] = Clip(name, 0.0, error=str(exc) if isinstance(exc, ValueError) else f"动作数据缺失 {exc}")
    return out


# Entry points

def load(file, options=None, _depth=0):
    """Read any supported model. The attach option mounts further files below a locator or bone."""
    options = options or {}
    if file.name == "courier.json":
        model = courier(file)
    else:
        doc = read_doc(file)
        warnings = []
        if is_geo(file):
            version = "Bedrock " + str(doc.get("format_version", ""))
            doc = gecko.geometry(doc, file, options, warnings)
            major = 5
        else:
            version = str(doc.get("meta", {}).get("format_version", ""))
            need(version.startswith(("4.", "5.")), "需要 Blockbench 4.x 或 5.x 工程")
            major = int(version[0])
            for key in ("texture", "geometry"):
                if key in options:
                    warn(warnings, f"设置 {key} 只用于 .geo.json，已忽略")
        count = len(doc.get("elements", []))
        need(count, "模型为空，没有元素")
        need(count <= 5000, f"元素数 {count} 超过 5000")
        model = Model(version=version, warnings=warnings)
        materials = Materials(doc, file, warnings)
        tree = Tree(doc, model, materials)
        materials.finish(model)
        need(model.cubes or model.triangles, "模型没有可导出的方块或网格")
        # Blockbench negates position X and rotation X, Y when it opens keyframes saved before 5.0.
        model.clips = clips(doc, file, options, tree, major < 5 and not options.get("raw_keyframes"))
    hide(model, options.get("visibility") or {})
    rows = options.get("attach") or []
    need(isinstance(rows, list) and len(rows) <= 16, "attach 需要最多 16 项的数组")
    for row in rows:
        known = {"file", "to", "position", "rotation", "scale", "animation", "animation_file", "layers", "blend",
                 "molang", "texture", "geometry", "attach", "name"}
        need(isinstance(row, dict) and set(row) <= known, "attach 仅支持 " + "、".join(sorted(known)))
        need(_depth < 4, "attach 嵌套过深")
        path = next((p for s in (".bbmodel", ".json") if (p := local_file(file, row.get("file"), s))), None)
        need(path and (path.suffix == ".bbmodel" or is_geo(path)), f"attach 找不到模型目录内的 {row.get('file')}")
        need(isinstance(row.get("to"), str), "attach 需要 to，指定挂点或骨骼名")
        child = load(path, row, _depth + 1)
        attach(model, child, row["to"], position=row.get("position", ZERO), rotation=row.get("rotation", ZERO),
               scale=row.get("scale", 1), name=row.get("name", model_stem(path)), options=row)
    return model


def hide(model, rows):
    """The visibility option. No input format has such keys: {clip: {bone: {seconds: shown}}}."""
    need(isinstance(rows, dict), "visibility 需要 {动作: {骨骼: {秒: true/false}}}")
    for name, parts in rows.items():
        need(name in model.clips, f"visibility 未找到动作 {name}")
        need(isinstance(parts, dict), "visibility 需要 {动作: {骨骼: {秒: true/false}}}")
        clip = model.clips[name]
        for label, keys in parts.items():
            bones = [i for i, b in enumerate(model.bones) if b.name == label]
            need(len(bones) == 1, f"visibility 的骨骼 {label} 不存在或重名")
            need(isinstance(keys, dict) and keys and all(isinstance(v, bool) for v in keys.values()), f"visibility 的 {label} 需要 {{秒: true/false}}")
            rows_ = sorted((num(t), (float(v),) * 3) for t, v in keys.items())
            need(0 <= rows_[0][0] and rows_[-1][0] <= clip.length, f"visibility 的时刻应在 {name} 的 0–{clip.length:g} 秒内")
            clip.tracks.append(Track(bones[0], "visible", [Key(t, v, v, "step") for t, v in rows_], label=f"{label}.visible"))


def courier(file):
    """The built-in mascot. One bobbing body bone and two wings beating twice per cycle."""
    boxes = read_doc(file)["boxes"]
    swatch = Image.new("RGBA", (len(boxes), 1))
    model = Model(version="legacy", bones=[
        Bone("body", -1, (0, -0.5, 0)), Bone("left_wing", 0, (-3, -0.5, 0)), Bone("right_wing", 0, (3, -0.5, 0))])
    for i, (centre, half, colour, group) in enumerate(boxes):
        swatch.putpixel((i, 0), (*bytes.fromhex(colour), 255))
        lo, hi = (tuple(c + s * h for c, h in zip(centre, half)) for s in (-1, 1))
        bone = group if group in (1, 2) else 0
        model.cubes.append(Cube(f"part{i}", bone, lo, hi, ZERO, ZERO, [Face(0, (i, 0, i + 1, 1))] * 6, group == 3))
    model.textures.append(Texture(swatch, name="palette"))
    base, gain = math.degrees(.39), math.degrees(.44)
    motion = {(0, "position"): (0, "0.32*math.sin(q.anim_time*150)", 0)}
    for bone, sign in ((1, "-"), (2, "")):
        motion[bone, "rotation"] = (0, 0, f"{sign}({base!r}+{gain!r}*math.sin(q.anim_time*300))")
    clip = Clip("hover", 2.4)
    for (bone, channel), raw in motion.items():
        value = tuple(molang.component(v, {}) for v in raw)
        clip.tracks.append(Track(bone, channel, [Key(0.0, value, value)],
                                 label=f"hover.{model.bones[bone].name}.{channel}"))
    model.clips["hover"] = clip
    return model
