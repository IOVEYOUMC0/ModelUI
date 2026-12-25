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
from PIL import Image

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
INCLUDES = ("tile", "wire", "scene", "pose", "trace", "gui_vertex", "gui_fragment", "player", "world_vertex", "world_fragment",
            *(f"entry_{carrier}_{stage}" for carrier in ("text", "item", "outline") for stage in ("vertex", "fragment")))
MANIFEST = "assets/modelui/modelui.json"
PACK_FORMAT = [97, 1]
FONT = "assets/modelui/font/"
TEXTURES = "assets/modelui/textures/"
SPRITES = TEXTURES + "item/"
SPACE = {"providers": [{"type": "space", "advances": {
    "\ue103": -1, "\ue107": -8, "\ue108": 76, "\ue109": -84,  # Head rewind, chest inset, title rewind
    "\ue10a": 171, "\ue10c": 163,  # Camera ruler after two adjacent 27px hit areas
    "\ue10d": 58,  # Center a portrait in a 124px tooltip
    "\ue10e": 5, "\ue10f": -27,  # Jewel gap, ruler hit area inset
    "\ue114": -256, "\ue116": -264,  # Numeric slider label
    # Any other offset is a sum of powers of two.
    **{chr(0xE200 + k): 1 << k for k in range(11)}, **{chr(0xE210 + k): -(1 << k) for k in range(11)},
}}, {"type": "space", "filter": {"uniform": False}, "advances": {"\ue118": 0}},
    {"type": "space", "filter": {"uniform": True}, "advances": {"\ue118": 4}}]}
# Native text picking uses the untransformed glyph bounds. These tiny bitmaps
# have nonzero alpha for the font loader, below the GUI text discard threshold.
# (name, bitmap width, bitmap height, GUI height, ascent, character)
CONTROLS = (
    ("jewel", 1, 1, 20, -32, "\ue110"),
    ("portrait", 2, 3, 96, 6, "\ue111"),
    ("ruler", 3, 2, 18, 12, "\ue112"),
    ("card", 1, 1, 90, 7, "\ue113"),
    ("peek", 1, 1, 54, -11, "\ue114"),
)
CONTROL_FONT = FONT + "controls.json"
# Everything a gallery entry or a .ui.json may contain
OPTIONS = {
    "id", "name", "file", "texture", "geometry", "animation_file", "attach", "molang", "seed",
    "animation", "layers", "blend", "animations", "duration", "loop_mode",
    "raw_keyframes", "visibility",
    "pitch", "yaw", "spin", "fov", "accent", "background", "opacity", "border", "pedestal", "scale", "offset", "views", "light",
    "world", "tolerance", "window", "max_size", "cull",
}


def control_assets():
    providers = []
    for name, width, height, size, ascent, code in CONTROLS:
        path = f"gui/modelui_{name}.png"
        buf = BytesIO()
        Image.new("RGBA", (width, height), (0, 0, 0, 1)).save(buf, format="PNG")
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

    def tsv(self, clips, height):
        return "\t".join((self.tag, self.label, self.sprite, ",".join(clips), f"{height:g}")) + "\n"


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


def shader_info(folder):
    """What the pack tells other tools about itself."""
    return {"protocol": PROTOCOL, "tile_version": encode.VERSION, "client": "26.3", "pack_format": PACK_FORMAT,
            "renderer": sha256(b"".join((folder / f"{name}.glsl").read_text("utf8").encode() for name in INCLUDES)).hexdigest()[:16]}


def shader_sources(jar, folder):
    """The renderer and the three vanilla programs which carry models. Everything else stays untouched."""
    with ZipFile(jar) as archive:
        version = json.loads(archive.read("version.json"))
        need(version["id"] == "26.3" and version["pack_version"]["resource_major"] == PACK_FORMAT[0], "需要 26.3 客户端")
    includes = {f"{INCLUDE}{name}.glsl": (folder / f"{name}.glsl").read_text("utf8") for name in INCLUDES}
    yield from includes.items()
    yield from composer.standalone(shader_info(folder), includes, composer.vanilla(jar)).items()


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


def write_gallery(root, folder, jar, models):
    """Encode one model at a time. All carriers share its data texture."""
    reports, catalog = [], ""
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
            catalog += model.tsv(clips, max(.001, round(bounds[1][1] - bounds[0][1], 3)))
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
        put(archive, MANIFEST, shader_info(root / "pack/shaders"))
        for name, source in shader_sources(jar, root / "pack/shaders"):
            put(archive, name, source)
    with ZipFile(folder / PACK) as archive:
        composer.write_module(folder / MODULE, shader_info(root / "pack/shaders"),
                              {name: archive.read(name) for name in archive.namelist() if name.startswith("assets/modelui/")}, composer.vanilla(jar))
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
        need(about == {"protocol": PROTOCOL, "tile_version": encode.VERSION, "client": "26.3", "pack_format": PACK_FORMAT,
                       "renderer": sha256(text).hexdigest()[:16]}, "协议说明与渲染模块不匹配")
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
            need(module.testzip() is None and len(names) == len(set(names)) and {n for n in names if n.startswith("assets/")} == ours
                 and all(module.read(name) == archive.read(name) for name in ours), "模块包与资源包不匹配")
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


def build(root=ROOT, *, output=None, jar=None):
    output = Path(output or root)
    jar = find_client(root, jar)
    models = catalog_entries(make_catalog(root))
    output.mkdir(parents=True, exist_ok=True)
    with TemporaryDirectory(dir=output, prefix=".modelui-") as temp:
        stage = Path(temp)
        write_gallery(root, stage, jar, models)
        validate_artifacts(stage)
        publish(stage, output)
    print("已保存", len(models), "款模型，资源包与清单位于", output)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", type=Path, default=ROOT, help="四份配套文件的目录")
    parser.add_argument("--jar", type=Path, help="26.3 客户端 jar，默认查找环境变量和常见启动器目录")
    parser.add_argument("--check", action="store_true", help="仅校验该目录下已有的制品")
    args = parser.parse_args()
    try:
        if args.check:
            validate_artifacts(args.output)
            print("资源包、清单和转换报告校验通过")
        else:
            build(output=args.output, jar=args.jar)
    except (OSError, BadZipFile, ValueError, KeyError, TypeError) as error:
        parser.error(str(error))


if __name__ == "__main__":
    main()
