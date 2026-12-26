"""Build, validate and publish a Model UI Lab gallery for the vanilla 26.3 client.

Every model is one data texture in the items atlas. GUI text and item displays share it.
"""

import argparse
import json
import os
import re
import shutil
import time
from dataclasses import dataclass
from hashlib import sha256
from io import BytesIO
from pathlib import Path
from tempfile import TemporaryDirectory
from zipfile import ZIP_DEFLATED, BadZipFile, ZipFile, ZipInfo

import numpy as np
from PIL import Image, ImageDraw

import bb
import composer
import display
import encode
import ir
import wardrobe
import world
from inputs import is_geo, model_stem, need

ROOT = Path(__file__).resolve().parent.parent
PACK, CATALOG, REPORT, MODULE = "ModelUI-Lab.zip", "models.tsv", "models-report.json", "ModelUI-Lab-module.zip"
ARTIFACTS = PACK, CATALOG, REPORT, MODULE
PROTOCOL = "1.0"
CORE = "assets/minecraft/shaders/core/"
INCLUDE = "assets/modelui/shaders/include/"
INCLUDES = ("tile", "wire", "scene", "pose", "trace", "raster", "telemetry", "gui_vertex", "gui_fragment", "player", "world_vertex", "world_fragment",
            *(f"entry_{carrier}_{stage}" for carrier in ("text", "item", "outline") for stage in ("vertex", "fragment")))
MANIFEST = "assets/modelui/modelui.json"
PACK_FORMAT = [97, 1]
MESH_EXTENSIONS = {
    "core/item.vsh": ["GL_KHR_shader_subgroup_basic", "GL_KHR_shader_subgroup_ballot"],
    "core/rendertype_outline.vsh": ["GL_KHR_shader_subgroup_basic", "GL_KHR_shader_subgroup_ballot"],
}
FONT = "assets/modelui/font/"
TEXTURES = "assets/modelui/textures/"
SPRITES = TEXTURES + "item/"
SPACE = {"providers": [{"type": "space", "advances": {
    "\ue103": -1, "\ue107": -8, "\ue108": 76, "\ue109": -84,  # Head rewind, chest inset, title rewind
    "\ue10d": 58,  # Center a portrait in a 124px tooltip
    "\ue10e": 5,  # Jewel gap
    # Any other offset is a sum of powers of two.
    **{chr(0xE200 + k): 1 << k for k in range(11)}, **{chr(0xE210 + k): -(1 << k) for k in range(11)},
}}]}
# Native text picking uses the untransformed glyph bounds. These tiny bitmaps
# have nonzero alpha for the font loader, below the GUI text discard threshold.
# (name, bitmap width, bitmap height, GUI height, ascent, character)
CONTROLS = (
    ("jewel", 1, 1, 20, -32, "\ue110"),
    ("portrait", 2, 3, 96, 6, "\ue111"),
    ("card", 1, 1, 90, 7, "\ue113"),
    ("peek", 1, 1, 54, -11, "\ue114"),
    ("yaw_left", 12, 12, 12, 7, "\ue115"),
    ("yaw_right", 12, 12, 12, 7, "\ue117"),
    ("zoom_out", 12, 12, 12, 7, "\ue119"),
    ("zoom_in", 12, 12, 12, 7, "\ue11a"),
)
CONTROL_FONT = FONT + "controls.json"
# Everything a gallery entry or a .ui.json may contain
OPTIONS = {
    "id", "name", "file", "texture", "geometry", "animation_file", "attach", "molang", "seed",
    "animation", "layers", "blend", "animations", "duration", "loop_mode",
    "raw_keyframes", "visibility",
    "pitch", "yaw", "spin", "fov", "accent", "background", "opacity", "border", "pedestal", "scale", "offset", "views", "light",
    "world", "tolerance", "window", "max_size", "cull",
    "backend", "lighting", "texture_clock",
}


def control_assets():
    providers = []
    for name, width, height, size, ascent, code in CONTROLS:
        path = f"gui/modelui_{name}.png"
        image = Image.new("RGBA", (width, height), (0, 0, 0, 1))
        if name in ("yaw_left", "yaw_right", "zoom_out", "zoom_in"):
            image = Image.new("RGBA", (width, height), (0, 0, 0, 0))
            draw, ink = ImageDraw.Draw(image), (255, 255, 255, 255)
            if name in ("zoom_out", "zoom_in"):
                draw.ellipse((1, 1, 8, 8), outline=ink, width=1)
                draw.line((7, 7, 11, 11), fill=ink, width=1)
                draw.line((3, 4, 6, 4), fill=ink)
                if name == "zoom_in":
                    draw.line((4, 2, 4, 6), fill=ink)
            else:
                draw.arc((2, 1, 10, 10), 210, 390, fill=ink, width=1)
                if name == "yaw_left":
                    draw.polygon(((1, 4), (1, 8), (4, 4)), fill=ink)
                else:
                    draw.polygon(((10, 3), (11, 7), (7, 5)), fill=ink)
        buf = BytesIO()
        image.save(buf, format="PNG")
        yield TEXTURES + path, buf.getvalue()
        providers.append(dict(type="bitmap", file="modelui:" + path, height=size, ascent=ascent, chars=[code]))
    yield CONTROL_FONT, {"providers": providers}


@dataclass(frozen=True)
class Model:
    tag: str
    label: str
    options: dict

    @property
    def sprite(self):
        return f"modelui:item/{self.tag}"

    def tsv(self, clips, height, animations=()):
        columns = [self.tag, self.label, self.sprite, ",".join(clips), f"{height:g}"]
        if animations:
            columns.extend((
                ",".join(f"{float(animation.get('playback_seconds', animation['seconds'])):.9g}"
                         for animation in animations),
                ",".join(animation["mode"] for animation in animations),
            ))
        return "\t".join(columns) + "\n"


def make_catalog(root=ROOT):
    """Keep explicit gallery order, then append top-level user models in filename order."""
    rows = json.loads((root / "pack/gallery.json").read_text("utf-8-sig"))
    need(isinstance(rows, list), "gallery.json 必须为数组")
    files = (p for p in (root / "models").glob("*") if p.suffix.lower() == ".bbmodel" or is_geo(p))
    for path in sorted(files, key=lambda p: (p.name.casefold(), p.name)):
        stem = model_stem(path)
        tag = (
            stem.lower()
            if re.fullmatch(r"[A-Za-z0-9_.-]+", stem)
            else "bb_" + sha256(stem.encode()).hexdigest()[:10]
        )
        settings = path.with_name(stem + ".ui.json")
        extra = json.loads(settings.read_text("utf-8-sig")) if settings.exists() else {}
        need(isinstance(extra, dict), f"{settings.name} 必须为 JSON 对象")
        rows.append({"id": tag, "name": stem, **extra, "file": "models/" + path.name})
    return rows


def catalog_entries(rows):
    need(isinstance(rows, list) and rows, "图鉴需要至少一款模型")
    names = set()
    models = []
    for i, row in enumerate(rows):
        need(
            isinstance(row, dict) and all(isinstance(row.get(k), str) for k in ("id", "name", "file")),
            f"图鉴第 {i + 1} 项需要 id、name 和 file 字符串",
        )
        tag = row["id"].lower()
        label = row["name"].strip()
        path = row["file"]
        need(
            re.fullmatch(r"[a-z0-9_.-]{1,64}", tag) and tag not in names,
            f"{path} 的 ID 无效或重复，请指定其他英文 id",
        )
        need(
            label and len(label) <= 24 and not re.search(r"[\x00-\x1f\x7f-\x9f]", label),
            f"{path} 展示名需为 1–24 字符且不含控制字符",
        )
        need(
            Path(path).suffix.lower() == ".bbmodel" or is_geo(Path(path)) or path == "pack/courier.json",
            f"{path} 需要 .bbmodel 或 .geo.json 文件",
        )
        names.add(tag)
        models.append(Model(tag, label, row))
    return models


def feature_prefix(name, lightmap_telemetry=False, mesh=False):
    prefix=""
    if lightmap_telemetry and name=="entry_item_fragment":
        prefix+="#define LAB_LIGHTMAP_TELEMETRY\n"
    if mesh and name in ("entry_item_vertex", "entry_outline_vertex"):
        prefix+="#define LAB_ENABLE_RASTER\n"
    return prefix


def shader_info(folder, lightmap_telemetry=False, mesh=False):
    """What the pack tells other tools about itself."""
    source=b""
    for name in INCLUDES:
        text=(folder / f"{name}.glsl").read_text("utf8")
        text=feature_prefix(name,lightmap_telemetry,mesh)+text
        source+=text.encode()
    extra={}
    if lightmap_telemetry:
        extra["lightmap_telemetry"]=True
    if mesh:
        extra["mesh"]=True
        extra["extensions"]=MESH_EXTENSIONS
    suffix=(b"lightmap-telemetry" if lightmap_telemetry else b"")+(b"mesh" if mesh else b"")
    return {"protocol": PROTOCOL, "tile_version": encode.VERSION, "client": "26.3", "pack_format": PACK_FORMAT,
            "renderer": sha256(source+suffix).hexdigest()[:16], **extra}


TELEMETRY_MARKER="    fragColor = vec4(color, 1.0);"
TELEMETRY_FIELDS=(
    "lightmapInfo.SkyFactor", "lightmapInfo.BlockFactor", "lightmapInfo.NightVisionFactor",
    "lightmapInfo.DarknessScale", "lightmapInfo.BossOverlayWorldDarkeningFactor", "lightmapInfo.BrightnessFactor",
    *(f"lightmapInfo.BlockLightTint[{axis}]" for axis in range(3)),
    *(f"lightmapInfo.SkyLightColor[{axis}]" for axis in range(3)),
    *(f"lightmapInfo.AmbientColor[{axis}]" for axis in range(3)),
    *(f"lightmapInfo.NightVisionColor[{axis}]" for axis in range(3)),
)


def lightmap_telemetry_source(jar):
    """Patch the vanilla 26.3 lightmap fragment without keeping a copy of its source here."""
    with ZipFile(jar) as archive:
        source=archive.read(CORE+"lightmap.fsh").decode("utf8").replace("\r\n","\n")
    need(source.count(TELEMETRY_MARKER)==1, "26.3 lightmap 着色器与数据旁路补丁不匹配")
    fields=[]
    for index,value in enumerate(TELEMETRY_FIELDS):
        fields.append(f"        case {index}: return {value};")
    helper="""\nfloat labLightmapValue(int index) {
    switch (index) {
%s
    }
    return 0.0;
}
float labLightmapByte() {
    int at=int(floor(gl_FragCoord.y))*16+int(floor(gl_FragCoord.x));
    uint bits=floatBitsToUint(labLightmapValue(at/4));
    return float((bits>>((at%%4)*8))&255u)/255.0;
}
""" % "\n".join(fields)
    source=source.replace("void main() {\n    // Calculate block", helper+"\nvoid main() {\n    // Calculate block")
    return source.replace(TELEMETRY_MARKER, "    fragColor = vec4(color, labLightmapByte());")


def shader_sources(jar, folder, lightmap_telemetry=False, mesh=False):
    """The renderer and the three vanilla programs which carry models. Everything else stays untouched."""
    with ZipFile(jar) as archive:
        version = json.loads(archive.read("version.json"))
        need(version["id"] == "26.3" and version["pack_version"]["resource_major"] == PACK_FORMAT[0], "需要 26.3 客户端")
    includes = {f"{INCLUDE}{name}.glsl": (folder / f"{name}.glsl").read_text("utf8") for name in INCLUDES}
    for name in INCLUDES:
        key=f"{INCLUDE}{name}.glsl"
        includes[key]=feature_prefix(name,lightmap_telemetry,mesh)+includes[key]
    yield from includes.items()
    yield from composer.standalone(shader_info(folder,lightmap_telemetry,mesh), includes, vanilla_sources(jar,mesh)).items()
    if lightmap_telemetry:
        yield CORE+"lightmap.fsh",lightmap_telemetry_source(jar)


def vanilla_sources(jar, mesh=False):
    """Vanilla programs needed as module inputs, with subgroup extensions only for Mesh carriers."""
    sources=composer.vanilla(jar)
    if not mesh:
        return sources
    extensions=("#extension GL_KHR_shader_subgroup_basic : enable\n"
                "#extension GL_KHR_shader_subgroup_ballot : enable\n")
    for name in ("core/item.vsh","core/rendertype_outline.vsh"):
        key=composer.VANILLA+name
        text=sources[key].decode("utf8")
        first,rest=text.split("\n",1)
        sources[key]=(first+"\n"+extensions+rest).encode("utf8")
    return sources


def put(archive, path, data):
    if isinstance(data, dict):
        data = json.dumps(data, ensure_ascii=False, indent=2)
    archive.writestr(ZipInfo(path), data, compress_type=ZIP_DEFLATED)


def convert(path, options):
    """Model file and options to (image, report, item assets)."""
    clock = time.perf_counter()
    model = bb.load(path, options)
    motions = ir.build_motions(model, options)
    image, report, space = encode.encode(model, motions, options, display.writer(options))
    for key in sorted(set(options) - OPTIONS):
        text = "动画按误差自适应采样，不再需要 fps" if key == "fps" else f"未知设置 {key} 已忽略"
        report["warnings"].append(text)
    report["seconds"] = round(time.perf_counter() - clock, 3)
    return image, report, space


def png(image):
    buffer = BytesIO()
    image.save(buffer, format="PNG", compress_level=9)
    return buffer.getvalue()


def build_native_only(root=ROOT, output=None):
    """Write a vanilla-only resource pack with no core-shader overrides or Wardrobe fonts."""
    output=Path(output or (root/"ModelUI-Native.zip"))
    models=catalog_entries(make_catalog(root))
    need(models,"native 资源包至少需要一款模型")
    need(all(model.options.get("backend")=="native" for model in models),
         "native-only 资源包中的每款模型都需要 backend=native")
    output.parent.mkdir(parents=True,exist_ok=True)
    temporary=output.with_name("."+output.name+".tmp")
    with ZipFile(temporary,"w") as archive:
        put(archive,"pack.mcmeta",{"pack":{
            "description":"ModelUI-Lab Native · Minecraft 26.3",
            "min_format":PACK_FORMAT,"max_format":PACK_FORMAT}})
        for model in models:
            path=root/model.options["file"]
            image,meta,space=convert(path,model.options)
            assets,_=world.assets(model.tag,image.size,space,model.options)
            # Native-only has no Ray data readers. Keep only the padded artwork canvas and
            # rebase its v coordinates, removing header, body, descriptors and animation tables.
            width,height=image.size
            art_height=meta["texels"]["art"]//width
            art_y=height-1-art_height
            art=image.crop((0,art_y,width,art_y+art_height))
            model_path=f"assets/modelui/models/item/{model.tag}.json"
            for element in assets[model_path]["elements"]:
                for face in element["faces"].values():
                    u,v,U,V=face["uv"]
                    face["uv"]=[u,16*(v/16*height-art_y)/art_height,
                                U,16*(V/16*height-art_y)/art_height]
            put(archive,f"{SPRITES}{model.tag}.png",png(art))
            for name,value in assets.items():
                put(archive,name,value)
    with ZipFile(temporary) as archive:
        need(archive.testzip() is None,"native ZIP 校验失败")
        need(not any(name.startswith(CORE) or name.startswith(INCLUDE) for name in archive.namelist()),
             "native-only 资源包不应包含核心着色器")
    temporary.replace(output)
    return output


def write_gallery(root, folder, jar, models, lightmap_telemetry=False):
    """Encode one model at a time. All carriers share its data texture."""
    reports, catalog = [], ""
    mesh=any(model.options.get("backend","ray")=="mesh" for model in models)
    with ZipFile(folder / PACK, "w") as archive:
        put(archive, "pack.mcmeta", {"pack": {
                    "description": "ModelUI-Lab 1.0.0 · Minecraft 26.3",
            "min_format": PACK_FORMAT, "max_format": PACK_FORMAT}})
        put(archive, FONT + "space.json", SPACE)
        for path, data in control_assets():
            put(archive, path, data)
        for model in models:
            path = root / model.options["file"]
            try:
                image, meta, space = convert(path, model.options)
                assets, bounds = world.assets(model.tag, image.size, space, model.options)
            except Exception as error:
                raise ValueError(f"{path.name} → {error}") from error
            data = png(image)
            put(archive, f"{SPRITES}{model.tag}.png", data)
            for name, value in assets.items():
                put(archive, name, value)
            meta.update(png_bytes=len(data), world_bounds=bounds)
            reports.append(dict(id=model.tag, name=model.label, file=model.options["file"], sprite=model.sprite, **meta))
            clips = [re.sub(r"[\t\r\n,]", " ", a["name"]) for a in meta["animations"]]
            catalog += model.tsv(clips, max(.001, round(bounds[1][1] - bounds[0][1], 3)), meta["animations"])
            print(f"{model.tag:16} {model.label}  {meta['format']}  {meta['primitives']} 图元  {meta['instances']} 实例  "
                  f"{image.width}×{image.height}  {len(data) / 1024:.1f} KiB  {meta['seconds']:.2f} s")
            for note in meta["warnings"][:4]:
                print("   提示", note)
        outfits = []
        for row, data in wardrobe.build(root):
            outfits.append(row)
            put(archive, wardrobe.texture_path(row["id"]), data)
            print(f"{row['id']:16} {row['name']}  时装  {row['cubes']} cubes  {row['animation']}  {row['frames']} frames")
            for note in row["warnings"][:4]:
                print("   提示", note)
        if outfits:
            put(archive, wardrobe.FONT, {"providers": [wardrobe.provider(row) for row in outfits]})
        put(archive, MANIFEST, shader_info(root / "pack/shaders",lightmap_telemetry,mesh))
        for name, source in shader_sources(jar, root / "pack/shaders",lightmap_telemetry,mesh):
            put(archive, name, source)
    with ZipFile(folder / PACK) as archive:
        module_assets = {name: archive.read(name) for name in archive.namelist() if name.startswith("assets/modelui/")}
        if lightmap_telemetry:
            prefix=b"#define LAB_LIGHTMAP_TELEMETRY\n"
            entry=module_assets[INCLUDE + "entry_item_fragment.glsl"]
            module_assets[INCLUDE + "entry_item_fragment.glsl"] = entry if entry.startswith(prefix) else prefix+entry
            module_assets[CORE + "lightmap.fsh"] = archive.read(CORE + "lightmap.fsh")
        composer.write_module(folder / MODULE, shader_info(root / "pack/shaders",lightmap_telemetry,mesh),
                              module_assets, vanilla_sources(jar,mesh))
    (folder / CATALOG).write_text(catalog + wardrobe.tsv(outfits), encoding="utf8")
    (folder / REPORT).write_text(json.dumps(reports + outfits, ensure_ascii=False, indent=2), encoding="utf8")


def validate_artifacts(folder: Path) -> None:
    """Cross-check the four files without a client, server or source models."""
    rows = json.loads((folder / REPORT).read_text("utf8"))
    need(isinstance(rows, list) and all(isinstance(row, dict) for row in rows), "模型报告格式错误")
    reports = [row for row in rows if "kind" not in row]
    outfits = [row for row in rows if row.get("kind") == "outfit"]
    need(rows == reports + outfits, "报告记录类型或顺序错误")
    models = catalog_entries(reports)
    lines = (folder / CATALOG).read_text("utf8").splitlines()
    need([line.split("\t")[:3] for line in lines[: len(models)]] == [[m.tag, m.label, m.sprite] for m in models]
         and "\n".join(lines[len(models):]) == wardrobe.tsv(outfits).rstrip("\n"), "清单与模型报告不匹配")
    with ZipFile(folder / PACK) as archive:
        need(archive.testzip() is None, "ZIP 校验失败")
        expected = {"pack.mcmeta", FONT + "space.json"}
        header = json.loads(archive.read("pack.mcmeta"))["pack"]
        need(header["min_format"] == header["max_format"] == PACK_FORMAT, "资源包版本不匹配")
        need(json.loads(archive.read(FONT + "space.json")) == SPACE, "间距字体不匹配")
        for path, data in control_assets():
            expected.add(path)
            if path == CONTROL_FONT:
                need(json.loads(archive.read(path)) == data, "点按区域字体不匹配")
            else:
                with Image.open(BytesIO(archive.read(path))) as image, Image.open(BytesIO(data)) as ref:
                    need(image.mode == "RGBA" and image.size == ref.size and image.tobytes() == ref.tobytes(),
                         f"{path} 点按区域不匹配")
        wardrobe.validate(archive, outfits, expected)
        for name in INCLUDES:
            path = f"{INCLUDE}{name}.glsl"
            expected.add(path)
            need(archive.read(path).strip(), f"{name} 着色器缺失")
        about = json.loads(archive.read(MANIFEST))
        expected.add(MANIFEST)
        text = b"".join(archive.read(f"{INCLUDE}{name}.glsl") for name in INCLUDES)
        telemetry=about.get("lightmap_telemetry") is True
        mesh=about.get("mesh") is True
        suffix=(b"lightmap-telemetry" if telemetry else b"")+(b"mesh" if mesh else b"")
        expected_about={"protocol": PROTOCOL, "tile_version": encode.VERSION, "client": "26.3", "pack_format": PACK_FORMAT,
                        "renderer": sha256(text+suffix).hexdigest()[:16]}
        if telemetry:
            expected_about["lightmap_telemetry"]=True
            expected.add(CORE+"lightmap.fsh")
        if mesh:
            expected_about["mesh"]=True
            expected_about["extensions"]=MESH_EXTENSIONS
        need(about == expected_about, "协议说明与渲染模块不匹配")
        for name in composer.NAMES:
            expected.add(CORE + name)
            stage = "vertex" if name.endswith(".vsh") else "fragment"
            entry = f"#include <modelui:entry_{name.split('.')[0].removeprefix('rendertype_')}_{stage}.glsl>".encode()
            need(archive.read(CORE + name).count(entry) == 1, f"{name} 的入口不匹配")
        for model, row in zip(models, reports):
            path = f"{SPRITES}{model.tag}.png"
            pair = f"assets/modelui/items/{model.tag}.json", f"assets/modelui/models/item/{model.tag}.json"
            expected.update((path, *pair))
            item, shape = (json.loads(archive.read(p)) for p in pair)
            need(item["model"]["model"] == shape["textures"]["d"] == model.sprite, f"{model.tag} 物品定义不匹配")
            with Image.open(BytesIO(archive.read(path))) as image:
                need(image.format == "PNG" and image.mode == "RGBA" and list(image.size) == row["size"], f"{path} 数据图格式错误")
                check_tile(np.asarray(image), row, path)
        need(len(archive.namelist()) == len(expected) and set(archive.namelist()) == expected, "资源包有重复或未登记的文件")
        with ZipFile(folder / MODULE) as module:
            names = module.namelist()
            ours = {name for name in expected if name.startswith("assets/modelui/")}
            module_ours = set(ours)
            module_bytes = {name: archive.read(name) for name in ours}
            if telemetry:
                module_ours.update((INCLUDE + "entry_item_fragment.glsl", CORE + "lightmap.fsh"))
                module_bytes[INCLUDE + "entry_item_fragment.glsl"] = archive.read(INCLUDE + "entry_item_fragment.glsl")
                module_bytes[CORE + "lightmap.fsh"] = archive.read(CORE + "lightmap.fsh")
            need(module.testzip() is None and len(names) == len(set(names))
                 and {n for n in names if n.startswith("assets/") and not n.startswith("assets/modelui/vanilla/")} == module_ours
                 and all(module.read(name) == data for name, data in module_bytes.items()), "模块包与资源包不匹配")
            need({k: v for k, v in json.loads(module.read(composer.MODULE)).items() if k != "module"} == about, "模块包的协议说明不匹配")
            need({composer.VANILLA + "core/" + name for name in composer.NAMES} <= set(names), "模块包缺少原版着色器")


def check_tile(pixels, row, path):
    height, width = pixels.shape[:2]
    corners = (0, 0), (0, width - 1), (height - 1, 0), (height - 1, width - 1)
    size = width.bit_length() - 1, height & 255, height >> 8
    need(all(tuple(pixels[y, x]) == (*magic, 255) and tuple(pixels[y, x - 1 if x else 1, :3]) == size
             for (y, x), magic in zip(corners, encode.MAGIC)), f"{path} 角标不匹配")
    head = pixels[0].astype(int)
    need(head[2, 0] == encode.VERSION == row["tile_version"] and head[2, 2] == len(row["animations"]), f"{path} 版本或动作数不匹配")
    need(head[9, 0] | head[9, 1] << 8 == row["instances"], f"{path} 实例数不匹配")
    art = head[3, 0] | head[3, 1] << 8
    need(encode.HEAD_ROWS < art < height and (pixels[:art, :, 3] == 255).all(), f"{path} 数据区含透明像素")


def publish(folder, output):
    """Restore earlier files if one of the Windows replacements is refused."""
    previous = folder / "previous"
    previous.mkdir()
    replaced = []
    try:
        for name in ARTIFACTS:
            target = output / name
            if target.exists():
                shutil.copy2(target, previous / name)
            (folder / name).replace(target)
            replaced.append(name)
    except OSError:
        for name in reversed(replaced):
            saved = previous / name
            if saved.exists():
                saved.replace(output / name)
            else:
                (output / name).unlink(missing_ok=True)
        raise


def find_client(root, jar=None):
    """An explicit path wins, then MODELUI_CLIENT_JAR, then the usual launcher folders."""
    jar = jar or os.environ.get("MODELUI_CLIENT_JAR")
    if jar:
        need(Path(jar).is_file(), f"找不到客户端 {jar}")
        return Path(jar)
    version = "versions/26.3/26.3.jar"
    folders = [Path(os.environ.get("APPDATA", Path.home())) / ".minecraft", Path.home() / ".minecraft"]
    found = next((f / version for f in folders if (f / version).is_file()), None)
    need(found, "找不到 26.3 客户端，请用 --jar 或环境变量 MODELUI_CLIENT_JAR 指定 26.3.jar")
    return found


def build(root=ROOT, *, output=None, jar=None, lightmap_telemetry=False):
    output = Path(output or root)
    jar = find_client(root, jar)
    models = catalog_entries(make_catalog(root))
    if lightmap_telemetry and any(model.options.get("backend", "ray") == "mesh" for model in models):
        raise ValueError("lightmap 数据旁路暂不能与 mesh 后端同时启用")
    output.mkdir(parents=True, exist_ok=True)
    with TemporaryDirectory(dir=output, prefix=".modelui-") as temp:
        stage = Path(temp)
        write_gallery(root, stage, jar, models, lightmap_telemetry)
        validate_artifacts(stage)
        publish(stage, output)
    print("已保存", len(models), "款模型，资源包与清单位于", output)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", type=Path, default=None,
                        help="普通构建为四份配套文件的目录，--native-only 时为 ZIP 文件")
    parser.add_argument("--jar", type=Path, help="26.3 客户端 jar，默认查找环境变量和常见启动器目录")
    parser.add_argument("--check", action="store_true", help="仅校验该目录下已有的制品")
    parser.add_argument("--lightmap-telemetry", action="store_true",
                        help="实验性 lightmap alpha 旁路，供 OpenGL/Vulkan 数据验证")
    parser.add_argument("--native-only", action="store_true",
                        help="仅生成不含任何核心着色器的 Native 静态模型 ZIP，可配合 --output 指定文件")
    args = parser.parse_args()
    try:
        if args.native_only:
            output=build_native_only(output=args.output)
            print("已保存 Native 资源包",output)
        elif args.check:
            validate_artifacts(args.output)
            print("资源包、清单和转换报告校验通过")
        else:
            build(output=args.output, jar=args.jar, lightmap_telemetry=args.lightmap_telemetry)
    except (OSError, BadZipFile, ValueError, KeyError, TypeError) as error:
        parser.error(str(error))


if __name__ == "__main__":
    main()
