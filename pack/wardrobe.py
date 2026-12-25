"""Bake player-space clothing into a separate font. No gallery autofit or shader generation."""

import io
import json
import math
import re
from collections import Counter

import numpy as np
from PIL import Image

import bb
from inputs import is_geo, local_file, need, num, read_doc, vec
from ir import ZERO, build_motion, cube_matrix, warn

# Outfit tile layout. player.glsl and outfit.glsl read it, so it stays independent of format v5.
SIZE = 256
HEADER = 16
FACE_STRIDE = 18
POSE_STRIDE = 7
MAX_FRAMES = 120

# Shared with player.glsl. Body and clothing use the same pivot, time and view.
BONES = ("head", "body", "right_arm", "left_arm", "right_leg", "left_leg", "root")
MAGIC = ((93, 206, 154), (211, 38, 123))
LIMIT = 96
FONT = "assets/modelui/font/wardrobe.json"
BOUNDS = 4 * len(BONES)  # two fixed point vectors per bone per frame
CONFIG = {
    "version", "id", "name", "model", "bind", "attach", "offset", "scale", "front",
    "animation", "animation_file", "duration", "fps", "geometry", "texture",
}
SOURCE = {"animation", "animation_file", "duration", "geometry", "texture"}  # Passed on to the model reader


def check_name(tag, label, seen):
    need(isinstance(tag, str) and re.fullmatch(r"[a-z0-9_.-]{1,64}", tag)
         and tag not in seen and tag != "none", f"时装 ID 无效、保留或重复：{tag}")
    need(isinstance(label, str) and 1 <= len(label) <= 24 and label.strip() == label
         and not re.search(r"[\x00-\x1f\x7f-\x9f]", label), f"{tag} 时装名需为 1–24 字符且不含控制字符")
    seen.add(tag)


def bindings(model, opts):
    """Use the nearest explicitly bound ancestor, optionally with a whole-model fallback."""
    default = opts.get("attach")
    mapping = opts.get("bind", {})
    need(isinstance(mapping, dict) and (mapping or default is not None), "需要 bind 分组或 attach 整体挂点")
    need(default is None or default in BONES, f"未知挂点 {default}")
    targets = {}
    for name, part in mapping.items():
        ids = [i for i, bone in enumerate(model.bones) if bone.name == name]
        need(len(ids) == 1, f"绑定分组 {name} 不存在、不可见或重名")
        need(part in BONES, f"未知挂点 {part}")
        targets[ids[0]] = part
    ancestors = []
    for i, bone in enumerate(model.bones):
        inherited = ancestors[bone.parent] if bone.parent >= 0 else None
        ancestors.append(i if i in targets else inherited)
    sources = [ancestors[cube.bone] for cube in model.cubes]
    need(default is not None or None not in sources, "有可见立方体未绑定，请补全 bind 或指定 attach")
    need(not (set(targets) - set(sources)), "有绑定分组没有可见立方体或已被子分组完全覆盖")
    return [targets.get(i, default) for i in sources]


def provider(row):
    # The 8x8 quad matches the player's head object. Both expand in the vertex shader.
    return {"type": "bitmap", "file": f"modelui:wardrobe/{row['id']}.png",
            "height": 8, "ascent": 8, "chars": [chr(int(row["code"][2:], 16))]}


def tsv(rows):
    # Older plugins ignore these records as comments.
    return "".join(f"#outfit\t{r['id']}\t{r['name']}\t{r['code'][2:]}\n" for r in rows)


def texture_path(tag):
    return f"assets/modelui/textures/wardrobe/{tag}.png"


# Texture area of the 256x256 tile

def _span(a, b, size):
    """Eighth-pixel endpoints, a half-open source interval and local endpoints."""
    a, b = round(a * 8) / 8, round(b * 8) / 8
    # The shader clamps interpolation to [0.0001, 0.9999]. A constant UV on
    # a texel boundary belongs to its right pixel, including at the image edge.
    if a == b:
        start = min(size - 1, math.floor(a))
        return start, start + 1, 0.5, 0.5
    lo, hi = sorted((a, b))
    # A non-integral endpoint is at least 1/8 pixel away from the next
    # boundary. For short spans include any neighbour within float error.
    epsilon = 2**-14
    start = max(0, math.floor(lo + (hi - lo) * 0.0001 - epsilon))
    stop = min(size, math.floor(hi - (hi - lo) * 0.0001 + epsilon) + 1)
    return start, stop, a - start, b - start


def _crop(images, cubes, faces, max_height):
    """Copy sampled RGBA rectangles without reducing the available animation budget."""
    crops, patches, mapped = {}, {}, []
    visited = area = 0
    for cube in cubes:
        row = []
        for face in cube.faces:
            if face is None:
                row.append(None)
                continue
            image = images[face.texture]
            u, v, U, V = face.uv
            x, X, a, b = _span(u, U, image.width)
            y, Y, c, d = _span(v, V, image.height)
            w, h = X - x, Y - y
            if w > 256 or h > max_height:
                return None
            region = face.texture, x, y, X, Y
            if region not in crops:
                # Bound work even for thousands of overlapping large source regions.
                visited += w * h
                if visited > 4_000_000:
                    return None
                key = w, h, image.crop((x, y, X, Y)).tobytes()
                if key not in patches:
                    area += w * h
                    if area > 256 * max_height:
                        return None
                    patches[key] = len(patches)
                crops[region] = patches[key]
            row.append((crops[region], a, c, b, d, face.rotation, int(cube.emissive)))
        mapped.append(row)

    # A stable shelf order makes output independent of hash randomization.
    ordered = sorted(patches, key=lambda p: (-p[1], -p[0], p[2]))
    positions = {}
    height = x = shelf_height = 0
    canvas = Image.new("RGBA", (256, max_height))
    for key in ordered:
        w, h, pixels = key
        if x + w > 256:
            height += shelf_height
            x = shelf_height = 0
        if height + h > max_height:
            return None
        positions[patches[key]] = x, height
        canvas.paste(Image.frombytes("RGBA", (w, h), pixels), (x, height))
        x += w
        shelf_height = max(shelf_height, h)
    height += shelf_height
    for row in mapped:
        for i, face in enumerate(row):
            if face is not None:
                patch, u, v, U, V, rot, glow = face
                x, y = positions[patch]
                row[i] = (x + u, y + v, x + U, y + V, rot, glow)
    if len(set(map(tuple, mapped))) > len(set(map(tuple, faces))):
        return None
    return [(canvas.crop((0, 0, 256, height)), 0, 0)], height, mapped


def atlas(model):
    """(image, x, y) placements, their height and per-cube face tuples in atlas pixels."""
    images = []
    for texture in model.textures:
        im = texture.image
        if texture.frames > 1:
            warn(model.warnings, "时装不播放翻页贴图，使用第一帧")
            im = im.crop((0, 0, im.width, im.height // texture.frames))
        images.append(im)
    need(0 < len(images) <= 16, "需要 1 到 16 张 PNG 贴图")
    for limit in [128, 96, 64, 48, 32]:
        x = y = h = 0
        out, scaled = [], set()
        for im in images:
            ratio = min(1, limit / max(im.size))
            w, v = (max(1, round(k * ratio)) for k in im.size)
            if x + w > 256:
                x = 0
                y += h
                h = 0
            if y + v > 128:
                break
            if im.size != (w, v):
                scaled.add(f"{im.width}×{im.height} → {w}×{v}")
            out.append((im.resize((w, v), Image.Resampling.NEAREST), x, y))
            x += w
            h = max(v, h)
        if len(out) == len(images):
            break
    else:
        raise ValueError("图集布局失败")
    height = y + h
    faces = []
    for cube in model.cubes:
        row = []
        for face in cube.faces:
            if face is None:
                row.append(None)
                continue
            tile, x, y = out[face.texture]
            w, h = images[face.texture].size
            u, v, U, V = face.uv
            row.append((x + u * tile.width / w, y + v * tile.height / h, x + U * tile.width / w,
                        y + V * tile.height / h, face.rotation, int(cube.emissive)))
        faces.append(row)
    if scaled:
        packed = None
        if sum(im.width * im.height * 4 for im in images) <= 128_000_000:
            packed = _crop(images, model.cubes, faces, height)
        if packed:
            warn(model.warnings, f"按原分辨率重排有效 UV 区域至 256×{packed[1]}")
            return packed
        warn(model.warnings, "原分辨率 UV 重排超过布局或处理预算，使用缩放贴图")
        for text in sorted(scaled):
            warn(model.warnings, "贴图近邻缩放 " + text)
    return out, height, faces


# Tile writing

def quaternion(axes):
    a, b, c = axes
    # Matrix columns. Choose the largest quaternion component for stability.
    x, y, z = a[0], b[1], c[2]
    diag = [1 + x - y - z, 1 - x + y - z, 1 - x - y + z, 1 + x + y + z]
    i = max(range(4), key=diag.__getitem__)
    q = [
        [diag[0], a[1] + b[0], a[2] + c[0], b[2] - c[1]],
        [a[1] + b[0], diag[1], b[2] + c[1], c[0] - a[2]],
        [a[2] + c[0], b[2] + c[1], diag[2], a[1] - b[0]],
        [b[2] - c[1], c[0] - a[2], a[1] - b[0], diag[3]],
    ][i]
    size = math.sqrt(sum(v * v for v in q))
    return tuple(v / size for v in q)


def bounds(boxes):
    low, high = [math.inf] * 3, [-math.inf] * 3
    for centre, half, axes in boxes:
        for i in range(3):
            reach = sum(abs(axes[k][i]) * half[k] for k in range(3))
            low[i], high[i] = min(low[i], centre[i] - reach), max(high[i], centre[i] + reach)
    return low, high


def tile_writer(tiles, tex0):
    img = Image.new("RGBA", (SIZE, SIZE))
    for tex, x, y in tiles:
        img.paste(tex, (x, y + tex0))

    def write(k, rgb):
        img.putpixel((k % SIZE, k // SIZE), (*rgb, 255))

    def vector(k, v):
        # 16-bit fixed point per component. Alpha remains 255 even for negative coordinates.
        words = [max(0, min(65535, round(32768 + x * 512))) for x in v]
        write(k, [x >> 8 for x in words])
        write(k + 1, [x & 255 for x in words])

    def uv(k, u, v):
        u = round(u * 8)
        v = round(v * 8)
        need(0 <= u <= 4095 and 0 <= v <= 4095, "UV 越界")
        write(k, [u & 255, v & 255, (u >> 8) + 16 * (v >> 8)])

    return img, write, vector, uv


def write_faces(order, faces, write, uv):
    for j, idx in enumerate(order):
        for side, face in enumerate(faces[idx]):
            k = HEADER + FACE_STRIDE * j + 3 * side
            if face:
                u, v, U, V, rot, glow = face
                uv(k, u, v)
                uv(k + 1, U, V)
                write(k + 2, (rot, 1 + glow, 0))
            else:
                write(k + 2, (0, 0, 0))


def write_pose(start, pose, write, vector):
    center, ext, axes = pose
    vector(start, center)
    vector(start + 2, ext)
    q = quaternion(axes)
    vector(start + 4, [v * 63 for v in q[:3]])
    w = round(32768 + q[3] * 32256)
    write(start + 6, (w >> 8, w & 255, 0))


def boxes(model, motion, times):
    """[(centre, half extents, axes)] per time and cube. Hidden cubes have zero extents."""
    matrices, visible = motion.sample(times)
    owner = [cube.bone for cube in model.cubes]
    matrices = matrices[:, owner]
    local = np.array([cube_matrix(cube) for cube in model.cubes])
    basis = matrices[..., :3] @ local[:, :, :3]
    shift = np.einsum("tnij,nj->tni", matrices[..., :3], local[:, :, 3]) + matrices[..., 3]
    lo, hi = (np.array([getattr(cube, k) for cube in model.cubes]) for k in ("lo", "hi"))
    centre = np.einsum("tnij,nj->tni", basis, (lo + hi) / 2) + shift
    size = np.linalg.norm(basis, axis=2)
    shown = visible[:, owner]
    need(not (shown & (np.linalg.det(basis) < 0)).any(), "时装不支持镜像缩放，请调整动作或模型")
    axes = basis / np.maximum(size, 1e-12)[:, :, None, :]
    half = (hi - lo) / 2 * size
    gram = np.abs(np.einsum("tnki,tnkj->tnij", axes, axes) - np.eye(3)).max((2, 3))
    sheared = shown & (gram >= 1e-4)
    if sheared.any():
        warn(model.warnings, "非等比缩放产生剪切，时装使用正交包围盒近似，贴图可能拉伸")
        x = axes[..., 0]
        y = axes[..., 1] - x * np.sum(x * axes[..., 1], -1, keepdims=True)
        y = y / np.maximum(np.linalg.norm(y, axis=-1, keepdims=True), 1e-12)
        square = np.stack([x, y, np.cross(x, y)], -1)
        # Sum the projected half edges to cover the support point on each axis.
        cover = (np.abs(np.swapaxes(square, 2, 3) @ axes) * half[:, :, None, :]).sum(-1)
        axes = np.where(sheared[:, :, None, None], square, axes)
        half = np.where(sheared[:, :, None], cover, half)
    unit = ((1.0, 0.0, 0.0), (0.0, 1.0, 0.0), (0.0, 0.0, 1.0))
    columns = np.swapaxes(axes, 2, 3)
    for t in range(len(times)):
        c, h, a = centre[t].tolist(), half[t].tolist(), columns[t].tolist()
        yield [(tuple(c[n]), tuple(h[n]), tuple(map(tuple, a[n]))) if shown[t, n] else (ZERO, ZERO, unit)
               for n in range(len(model.cubes))]


def convert(file, opts):
    options = {"animation": "static", **{k: v for k, v in opts.items() if k in SOURCE}}
    model = bb.load(file, options)
    motion = build_motion(model, options)
    need(not model.triangles, "时装只支持立方体，请先把网格转为立方体")
    n = len(model.cubes)
    need(1 <= n <= LIMIT, f"单套时装需要 1–{LIMIT} 个可见立方体")
    parts = bindings(model, opts)
    tiles, texture_height, faces = atlas(model)
    counts = Counter(parts)
    order = sorted(range(n), key=lambda i: BONES.index(parts[i]))
    front = opts.get("front", "south")
    need(front in ("south", "north"), "front 应为 south 或 north")
    offset = vec(opts.get("offset", ZERO))
    scale = num(opts.get("scale", 1))
    need(0 < scale <= 64, "scale 应大于 0 且不超过 64")
    fps = num(opts.get("fps", 20))
    need(1 <= fps <= 60, "fps 应为 1–60")
    tex0 = SIZE - texture_height
    start, stride = HEADER + n * FACE_STRIDE, BOUNDS + n * POSE_STRIDE
    capacity = tex0 * SIZE
    desired = max(2, round(motion.period * fps)) if motion.period else 1
    frames = min(MAX_FRAMES, desired, (capacity - start - 1) // stride)
    need(frames >= (2 if motion.period else 1), "时装数据超过图集容量")
    if frames < desired:
        model.warnings.append(f"时装动画按空间限制采样为 {frames} 帧")
    img, write, vector, uv = tile_writer(tiles, tex0)
    write(0, MAGIC[0])
    write(1, MAGIC[1])
    write(2, (1, n, tex0))
    ticks = max(round(100 * motion.period), frames > 1)      # The shader divides by it
    write(3, (frames, ticks & 255, ticks >> 8))
    write_faces(order, faces, write, uv)
    first = 0
    for i, part in enumerate(BONES):
        write(6 + i, (first, counts[part], 0))
        first += counts[part]

    def orient(v):
        return (-v[0], v[1], -v[2]) if front == "north" else v

    visible = False
    for frame, poses in enumerate(boxes(model, motion, np.arange(frames) * motion.period / frames)):
        base = start + frame * stride
        packed = []
        for j, index in enumerate(order):
            center, ext, axes = poses[index]
            center = tuple(x * scale + y for x, y in zip(orient(center), offset))
            ext = tuple(max(.003, x * scale) for x in ext) if any(ext) else ZERO
            need(max(map(abs, center + ext)) < 63.99, "时装坐标超出 ±64 像素，请调整 scale 或 offset")
            box = (center, ext, tuple(map(orient, axes)))
            packed.append(box)
            write_pose(base + BOUNDS + j * POSE_STRIDE, box, write, vector)
        first = 0
        for i, part in enumerate(BONES):
            group = [box for box in packed[first:first + counts[part]] if any(box[1])]
            first += counts[part]
            if not group:
                continue
            visible = True
            low, high = bounds(group)
            # Round outwards to keep the early ray rejection conservative after quantization.
            need(min(low) >= -63.98 and max(high) <= 63.98, "时装边界超出 ±64 像素，请调整 scale 或 offset")
            vector(base + 4 * i, [x - .015 for x in low])
            vector(base + 4 * i + 2, [x + .015 for x in high])
    need(visible, "所有采样帧均不可见")
    write(capacity - 1, MAGIC[0])  # force full width even when the PNG is mostly transparent
    buf = io.BytesIO()
    img.save(buf, format="PNG")
    return buf.getvalue(), dict(format=model.version, cubes=n, bindings=dict(counts), frames=frames,
                                animation=motion.name, data_texels=start + stride * frames,
                                available_texels=capacity, warnings=model.warnings)


def build(root):
    folder = root / "fashion"
    seen = set()
    for i, manifest in enumerate(sorted(folder.glob("*/manifest.json"), key=lambda p: p.as_posix())):
        try:
            need(i < 64, "时装最多 64 套")
            need(manifest.resolve().is_relative_to(root.resolve()), "清单必须位于项目内")
            options = read_doc(manifest)
            need(options.get("version") == 1, "需要时装格式 version 1")
            need(not set(options) - CONFIG, f"未知设置 {sorted(set(options) - CONFIG)}")
            tag = options.get("id", manifest.parent.name)
            label = options.get("name", tag)
            check_name(tag, label, seen)
            path = options.get("model")
            model = local_file(manifest, path, ".bbmodel") or local_file(manifest, path, ".json")
            need(model and (is_geo(model) or model.suffix.lower() == ".bbmodel"),
                 "请提供时装目录内的 .bbmodel 或 .geo.json")
            data, meta = convert(model, options)
            yield dict(kind="outfit", id=tag, name=label, code=f"U+{0xE300 + i:04X}",
                       file=model.relative_to(root.resolve()).as_posix(), **meta), data
        except (KeyError, TypeError, ValueError, OSError) as exc:
            raise ValueError(f"{manifest.relative_to(root)} → {exc}") from exc


def validate(archive, rows, expected):
    if not rows:
        return
    need(len(rows) <= 64, "时装清单过长")
    seen = set()
    for i, row in enumerate(rows):
        tag = row["id"]
        check_name(tag, row["name"], seen)
        need(row["code"] == f"U+{0xE300 + i:04X}", "时装码位不匹配")
        path = texture_path(tag)
        expected.add(path)
        with Image.open(io.BytesIO(archive.read(path))) as img:
            need(img.format == "PNG" and img.size == (256, 256) and img.mode == "RGBA",
                 f"{path} 时装数据图格式错误")
            px = img.load()
            version, n, tex0, alpha = px[2, 0]
            frames = px[3, 0][0]
            end = HEADER + FACE_STRIDE * n + frames * (BOUNDS + POSE_STRIDE * n)
            need(px[0, 0] == (*MAGIC[0], 255) and px[1, 0] == (*MAGIC[1], 255)
                 and version == 1 and alpha == 255 and 1 <= n == row["cubes"] <= LIMIT
                 and 1 <= frames == row["frames"] <= MAX_FRAMES and 0 < tex0 < SIZE
                 and end == row["data_texels"] < tex0 * SIZE == row["available_texels"]
                 and px[255, tex0 - 1] == (*MAGIC[0], 255), f"{path} 时装图与报告不匹配")
            first = 0
            counts = {}
            for j, bone in enumerate(BONES):
                index, count, _, _ = px[6 + j, 0]
                need(first == index, f"{path} 时装挂点地址不连续")
                if count:
                    counts[bone] = count
                first += count
            need(first == n and counts == row["bindings"], f"{path} 时装挂点与报告不匹配")
    expected.add(FONT)
    need(json.loads(archive.read(FONT)) == {"providers": [provider(r) for r in rows]}, "时装字体与清单不匹配")
