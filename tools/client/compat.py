"""在真实客户端里核对着色器接入。同一批画面用不同资源包各拍一次，冻结时间，逐像素比较。

原版与本包：普通文字、字体、头像、物品、实体必须完全相同。
第三方包与接入后的第三方包：它自己的画面必须完全相同，模型画面必须与单独使用本包时相同。
没有接入的一侧也装上同样的模型和贴图，只是没有着色器。否则图集布局不同，附魔光效和缩小的贴图本来就会有差别。
"""

import argparse
import io
import json
import re
import shutil
import subprocess
import sys
import time
from pathlib import Path
from zipfile import ZipFile

import numpy as np
from PIL import Image

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[1]
sys.path[:0] = [str(ROOT / part) for part in ("tests", "tools/bench", "pack", "tools/client")]

import composer  # noqa: E402
import gl  # noqa: E402
import scenes  # noqa: E402
import shaderpacks  # noqa: E402

TIME = 100
# Colours of our tags, of vanilla, and of the third party samples, all on things which are no models
COLORS = ["#010000", "#020100", "#030200", "#040000", "#050000", "#400000", "#555555", "#7FFFFF", "#29D480", "#298004", "#2A8304", "#2BA004", "#2980B9", "#FE0100", "#FE0200", "#FFFFFF"]
GLYPHS = "\uE113\uE114\uE103\uE109\uE200\uE210"      # Also code points of modelui:controls and modelui:space
PLACE, OURS = 60, 100       # x of the two scenes. No camera of one sees the other.


def crowded(v):
    """The same varyings as the sample, without tinting every item of the model scenes."""
    return {name: text.replace("0.001 * extra0", "0.0 * extra0") for name, text in shaderpacks.crowded(v).items()}


THIRD = {
    "hud": (shaderpacks.hud, shaderpacks.emissive, shaderpacks.outline),
    "heads": (shaderpacks.heads, crowded),
}


def picture(image):
    out = io.BytesIO()
    image.save(out, "PNG")
    return out.getvalue()


def content_pack(folder):
    """Fonts and items of somebody else, loaded in every run."""
    shutil.rmtree(folder, ignore_errors=True)
    random = np.random.default_rng(3)
    noise = lambda w, h, alpha=255: Image.fromarray(np.dstack([random.integers(0, 256, (h, w, 3), np.uint8), np.full((h, w), alpha, np.uint8)]), "RGBA")
    row = Image.new("RGBA", (8 * len(GLYPHS), 8))
    for i in range(len(GLYPHS)):
        row.paste((255, 255 - 30 * i, 40 * i, 255), (8 * i + 1, 1, 8 * i + 6 - i % 3, 7))
    almost = noise(64, 48)      # One corner mark of a data texture, and nothing else of it
    for x, color in enumerate(((25, 183, 157), (6, 48, 0), (4, 0, 1))):
        almost.putpixel((x, 0), (*color, 255))
    glow = noise(16, 16, 254)
    cube = {"parent": "minecraft:item/generated", "textures": {"layer0": "bench:item/noise"}}
    files = {
        "pack.mcmeta": shaderpacks.meta(),
        "assets/bench/font/same.json": json.dumps({"providers": [{"type": "bitmap", "file": "bench:font/row.png", "ascent": 7, "chars": [GLYPHS]}]}),
        "assets/bench/font/full.json": json.dumps({"providers": [{"type": "bitmap", "file": "bench:font/full.png", "ascent": 7, "height": 24, "chars": ["\uE113"]}]}),
        "assets/bench/textures/font/row.png": picture(row),
        "assets/bench/textures/font/full.png": picture(noise(256, 256)),
        **{f"assets/bench/textures/item/{name}.png": picture(image) for name, image in (("noise", noise(64, 64)), ("almost", almost), ("glow", glow))},
        "assets/bench/models/item/noise.json": json.dumps(cube),
        "assets/bench/models/item/glow.json": json.dumps({**cube, "textures": {"layer0": "bench:item/glow"}}),
        "assets/bench/items/noise.json": json.dumps({"model": {"type": "minecraft:model", "model": "bench:item/noise", "tints": [{"type": "minecraft:custom_model_data", "default": -1}]}}),
        "assets/bench/items/glow.json": json.dumps({"model": {"type": "minecraft:model", "model": "bench:item/glow"}}),
    }
    for name, data in files.items():
        path = folder / name
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_bytes(data if isinstance(data, bytes) else data.encode())
    return folder


def third_pack(folder, makers):
    vanilla = shaderpacks.Vanilla(ZipFile(gl.JAR))
    shutil.rmtree(folder, ignore_errors=True)
    for name, text in {"pack.mcmeta": shaderpacks.meta(), **{k: v for make in makers for k, v in make(vanilla).items()}}.items():
        path = folder / name
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(text, "utf8", newline="")
    return folder


def without_shaders(pack, target):
    """Models and pictures as in the pack, for the side which has to look like the plain client."""
    with ZipFile(pack) as source, ZipFile(target, "w") as out:
        for name in source.namelist():
            if "/shaders/" not in name:
                out.writestr(name, source.read(name))
    return target


def foreign_text():
    """Rows in every colour: text with and without shadow, foreign fonts on our code points, sprites and heads."""
    body = [""]
    for i, color in enumerate(COLORS):
        body += [scenes.text("模型 Model ", color), scenes.text("▣é ", color, bold=True, italic=True), scenes.text("无影 ", color, shadow_color=0),
                 {"text": GLYPHS[:3], "font": "bench:same", "color": color}, {"text": GLYPHS[3:] + " ", "font": "bench:same", "color": color, "shadow_color": 0},
                 {"text": "Uni ", "font": "minecraft:uniform", "color": color}]
        body += [{"object": "atlas", "atlas": "minecraft:items", "sprite": name, "color": color} for name in ("bench:item/noise", "bench:item/almost", "item/diamond_sword")]
        body.append(scenes.text(" ", color))
        body += [{"object": "player", "player": scenes.PLAYER, "color": color, **extra} for extra in ({}, {"hat": False}) if color != "#29D480"]
        body.append("\n" if i % 2 else "   ")
    return body


def foreign():
    """Everything which is not ours."""
    dialog = scenes.screen("第三方文字", foreign_text(), 2, [scenes.button("按钮"), scenes.button("Button", scenes.MINT)])
    large = [scenes.text("前 ", "white"), {"text": "\uE113", "font": "bench:full", "color": "#010000"}, {"text": "\uE113", "font": "bench:full", "color": "#29D480"}]
    say = lambda value: json.dumps(value, ensure_ascii=False)
    steps = [
        {"open_dialog": dialog}, {"screenshot": "foreign-text.png"}, {"close_screen": True},
        {"open_container_title": ["", *large, scenes.text(" 标题", "#040000")], "rows": 3, "items": {"1": "minecraft:shield", "3": "minecraft:player_head", "5": {"id": "minecraft:diamond_sword", "count": 1, "components": {"minecraft:enchantment_glint_override": True}}, "7": "minecraft:white_stained_glass"}},
        {"screenshot": "foreign-chest.png"}, {"close_screen": True},
        {"commands": ["bossbar add bench:bar " + say(scenes.text("首领 Boss ▣", "#FE0200")), "bossbar set bench:bar players @s", "scoreboard objectives add bench dummy " + say(scenes.text("记分板", "#030000")),
                      "scoreboard objectives setdisplay sidebar bench", "scoreboard players set 玩家 bench 41", "title @s times 0 10000 0",
                      "title @s subtitle " + say(scenes.text("副标题 sub", "#FE0100")), "title @s title " + say(scenes.text("标题", "#050000")), "title @s actionbar " + say(scenes.text("动作栏 bar ▣", "#2A8304"))]},
        {"wait_ticks": 3}, {"screenshot": "foreign-hud.png"},
        {"commands": ["bossbar remove bench:bar", "scoreboard objectives remove bench", "title @s clear", "title @s reset", 'title @s actionbar ""']},
    ]
    return steps


def display(kind, x, y, z, data, extra="", scale=1.0):
    return (f'summon minecraft:{kind}_display {x} {y} {z} {{Tags:["bench"],{data}{extra},transformation:{{translation:[0f,0f,0f],scale:[{scale}f,{scale}f,{scale}f],'
            "left_rotation:[0f,0f,0f,1f],right_rotation:[0f,0f,0f,1f]}}")


def foreign_world(x=PLACE):
    """A second place with signs, text and item displays, glint, dyes, an outline, glass, ice and slime. Water moves and is left out."""
    item = lambda name, components="": f'item:{{id:"minecraft:{name}",count:1{",components:{" + components + "}" if components else ""}}}'
    dye = lambda model, color: item("paper", f'"minecraft:item_model":"bench:{model}","minecraft:custom_model_data":{{colors:[{color}]}}')
    text = lambda value, color, extra="": (f'text:{{text:"{value}",color:"{color}"}}', extra)
    out = [f"fill {x - 8} 0 -9 {x + 8} 7 -9 minecraft:smooth_stone", f"fill {x - 6} 0 -5 {x - 5} 1 -5 minecraft:glass", f"fill {x + 5} 0 -5 {x + 6} 1 -5 minecraft:red_stained_glass",
           f"setblock {x - 2} 0 -7 minecraft:ice", f"setblock {x + 4} 0 -7 minecraft:slime_block",
           f'setblock {x} 0 -5 minecraft:oak_sign[rotation=0]{{front_text:{{messages:[{{text:"告示 Sign",color:"#010000"}},{{text:"第二行",color:"#FE0200"}},"",""]}}}}',
           f'setblock {x + 1} 0 -5 minecraft:oak_sign[rotation=0]{{front_text:{{has_glowing_text:true,color:"cyan",messages:["发光 Glow","","",""]}}}}']
    for i, (color, extra) in enumerate((("#010000", ""), ("#050000", ",shadow:true"), ("#29D480", ",see_through:true"), ("#FE0200", ",background:0"), ("#7FFFFF", ",background:1073807359"), ("#FFFFFF", ",text_opacity:120b"))):
        data, more = text("展示 Text ▣", color, extra)
        out.append(display("text", x - 6 + 2.4 * i, 4.6 - i % 2, -8, data, more, 1.6))
    goods = [item("diamond_sword"), item("diamond_sword", '"minecraft:enchantment_glint_override":true'), item("shield"), item("player_head"), item("leather_helmet", '"minecraft:dyed_color":4259840'),
             item("white_stained_glass"), dye("noise", 0), dye("noise", 0x29D480), dye("glow", 0x400000)]
    for i, one in enumerate(goods):
        out.append(display("item", x - 6 + 1.5 * i, 2.2, -7, one))
    out.append(display("item", x + 7, 1, -7, item("golden_apple"), ",Glowing:1b,glow_color_override:65280"))
    out.append(display("block", x - 1, .3, -8.4, 'block_state:{Name:"minecraft:grass_block"}', ",Glowing:1b"))
    out.append(f'summon minecraft:armor_stand {x + 3} 0 -7 {{Tags:["bench"],NoGravity:1b,CustomNameVisible:1b,CustomName:{{text:"名牌 Name",color:"#040000"}}}}')
    return out


def instances(models):
    """The server chooses clip, turn, tilt, size and speed of each picture."""
    tag = lambda clip=0, yaw=0, pitch=0, zoom=8, speed=0, spin=0: "#%06X" % (1 << 22 | clip | yaw << 4 | pitch << 10 | zoom << 14 | speed << 18 | spin << 21)
    looks = [dict(), dict(yaw=16), dict(yaw=32, pitch=8), dict(yaw=8, pitch=13, zoom=5), dict(yaw=52, zoom=9, clip=1), dict(speed=7, yaw=60, spin=1)]
    body = [""]
    for i, look in enumerate(looks):
        body += ["\n" * 8 if i == 3 else "", scenes.sprite(models[i % len(models)], tag(**look)), scenes.space(70)]
    return scenes.screen("实例参数", [*body, "\n" * 11], 1, [scenes.button("关闭")])


def script(models, outfits, ours):
    """ours adds the models. The same place, time and order in every run: glyphs land in the font atlas in the order of their first use, and that moves single pixels."""
    x, m = PLACE, OURS
    # Models between, behind and through foreign things. Turns are whole 256ths: the spawn packet rounds others, and the exact value follows after 20 seconds.
    steps = [{"freeze": False}, {"commands": [
        *foreign_world(x), f"fill {m - 4} 0 -9 {m + 4} 5 -9 minecraft:stone", f"fill {m - 2} 0 -5 {m - 1} 2 -5 minecraft:glass", f"fill {m + 1} 0 -5 {m + 1} 1 -5 minecraft:oak_log", f"setblock {m + 3} 0 -7 minecraft:stone_slab",
        scenes.summon(models[0], m - 1, .02, -7, 22.5, 1.6), scenes.summon(models[1], m - .4, .4, -6.6, 202.5, 1.6), scenes.summon(models[2], m + 3, .02, -7, 0, 1.6),
        scenes.summon(models[0], m + 1, .02, -8, 90, 1.6, 1 << 22 | 7 << 19 | 9000),
        display("text", m + 1, 1.2, -6.2, 'text:{text:"文字 Text",color:"#7FFFFF"}', "", 2)]}]
    steps += [{"camera": [x, 2.2, 2, 180, 5]}, {"wait_ticks": 20}, {"freeze": True}, {"game_time": TIME}, {"wait_frames": 10}]
    steps += foreign()
    steps += [{"hide_hud": True}, {"game_time": TIME}, {"camera": [x, 2.2, 2, 180, 5]}, {"wait_frames": 8}, {"screenshot": "foreign-world.png"},
              {"camera": [x + 6, 1.4, -4, 100, 0]}, {"wait_frames": 8}, {"screenshot": "foreign-near.png"}]
    if ours:
        steps += [{"camera": [m + .5, 1.8, 0, 180, 5]}, {"wait_frames": 8}, {"screenshot": "model-mixed.png"},
                  {"camera": [m - 3, 1.2, -5.8, -120, 0]}, {"wait_frames": 8}, {"screenshot": "model-inside.png"}]
        # The hand sways in real time and shows through the blur, so it stays hidden here
        steps += [{"open_dialog": instances(models)}, {"screenshot": "model-instances.png"}, {"close_screen": True}, {"hide_hud": False}]
        steps += [{**step, "screenshot": "model-" + step["screenshot"]} if "screenshot" in step else step
                  for step in scenes.gui(models, outfits, TIME, ())]
    # Loading everything again must not change anything
    steps += [{"hide_hud": True}, {"camera": [x, 2.2, 2, 180, 5]}, {"reload": True}, {"game_time": TIME}, {"wait_frames": 20}, {"screenshot": "foreign-world-again.png"}]
    if ours:
        steps += [{"camera": [m + .5, 1.8, 0, 180, 5]}, {"wait_frames": 8}, {"screenshot": "model-mixed-again.png"}]
    return {"steps": steps, "options": {"glintSpeed": 0.0}}      # The glint runs on real time


def differ(a, b):
    x, y = (np.asarray(Image.open(path).convert("RGB")).astype(int) for path in (a, b))
    if x.shape != y.shape:
        return -1, 255
    apart = np.abs(x - y).max(2)
    return int((apart > 0).sum()), int(apart.max())


def compare(output, first, second, prefix, rows):
    left, right = output / first, output / second
    names = sorted({path.name for folder in (left, right) for path in folder.glob(prefix + "*.png")})
    for name in names:
        if (left / name).is_file() and (right / name).is_file():
            rows.append((first, second, name, *differ(left / name, right / name)))
        elif (first, second) in SAME:
            rows.append((first, second, name, -1, 255))
    if not names:
        rows.append((first, second, prefix + "*", -1, 255))


def messages(path):
    """Warnings and errors of one run, without the numbers which change from run to run."""
    if not path.is_file():
        return None
    return {kind + "  " + re.sub(r"\d+", "#", entry["text"].splitlines()[0]) for kind, entries in json.loads(path.read_text("utf8"))["log"].items() for entry in entries}


SAME = {("ours", "baseline")}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--pack", type=Path, required=True, help="make_pack.py 的输出目录")
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--backend", choices=["opengl", "vulkan"], default="opengl")
    parser.add_argument("--baseline", type=Path, help="早先版本的输出目录，模型画面须与它相同")
    parser.add_argument("--other", type=Path, action="append", default=[], help="另外核对真实的第三方资源包 ZIP，可重复。只读，在副本上接入")
    parser.add_argument("--libraries", type=Path, help="客户端 libraries 目录，接入时做编译验证")
    parser.add_argument("--only", nargs="*", default=[], help="只运行这些资源包组合")
    args = parser.parse_args()
    out = args.output.resolve()
    out.mkdir(parents=True, exist_ok=True)
    models, outfits = scenes.catalog(args.pack)
    support, module, built = content_pack(out / "packs/content"), args.pack / "ModelUI-Lab-module.zip", args.pack / "ModelUI-Lab.zip"
    bare = without_shaders(built, out / "packs/models.zip")
    runs = {"vanilla": ([support, bare], False), "ours": ([support, built], True)}
    if args.baseline:
        runs["baseline"] = [support, args.baseline / "ModelUI-Lab.zip"], True
    pairs = [("vanilla", "ours", "foreign"), *([("ours", "baseline", "")] if args.baseline else [])]
    third = {name: third_pack(out / "packs" / name, makers) for name, makers in THIRD.items()} | {path.stem: path.resolve() for path in args.other}
    for name, pack in third.items():
        merged = out / "packs" / f"{name}-composed{pack.suffix}"
        if merged.is_dir():
            shutil.rmtree(merged)
        status, text = composer.run("inject", "--pack", pack, "--module", module, "--output", merged, *(("--libraries", args.libraries) if args.libraries else ()))
        print(text)
        if status:
            raise SystemExit(f"{name} 没有接入")
        runs |= {name: ([support, bare, pack], False), name + "+": ([support, merged], True)}
        pairs += [(name, name + "+", "foreign"), ("ours", name + "+", "model")]
    failed, others = [], {path.stem for path in args.other}      # Real packs often have warnings of their own
    for name, (packs, ours) in runs.items():
        if args.only and name not in args.only:
            continue
        folder = out / name
        shutil.rmtree(folder, ignore_errors=True)
        folder.mkdir()
        (folder / "script.json").write_text(json.dumps(script(models, outfits, ours), ensure_ascii=False), "utf8")
        clock = time.perf_counter()
        done = subprocess.run([sys.executable, "-X", "utf8", str(HERE / "run.py"), *(part for pack in packs for part in ("--pack", str(pack))), "--script", str(folder / "script.json"),
                               "--output", str(folder), "--backend", args.backend, *(["--lenient"] if name.rstrip("+") in others else [])], capture_output=True, text=True, encoding="utf8")
        print(f"{name}  {time.perf_counter() - clock:.0f} s\n{done.stdout.strip()}\n", flush=True)
        if done.returncode:
            failed.append(name)
            print(done.stderr[-600:])
    for name in others:
        logs = [messages(out / run / "results.json") for run in (name, name + "+")]
        if None not in logs:
            for text in sorted(logs[1] - logs[0]):
                print(f"接入后新出现的日志  {name}  {text}")
                failed.append(name + "+ 日志")
    rows = []
    for first, second, prefix in pairs:
        if (out / first).is_dir() and (out / second).is_dir():
            compare(out, first, second, prefix, rows)
    for name in runs:
        for shot in (out / name).glob("*-again.png"):
            rows.append((name, name + " 重载后", shot.name, *differ(shot, shot.with_name(shot.name.replace("-again", "")))))
    bad = [row for row in rows if row[3]]
    (out / "compat.json").write_text(json.dumps(dict(backend=args.backend, failed=failed, rows=rows), ensure_ascii=False, indent=1), "utf8")
    for first, second, name, count, most in bad:
        print(f"不同  {first} / {second}  {name}  {count} 像素，最多 {most} 级")
    print(f"{args.backend}  {len(rows)} 组画面，{len(rows) - len(bad)} 组逐像素相同，{len(failed)} 次运行有问题 {' '.join(failed)}")
    return 1 if bad or failed else 0


if __name__ == "__main__":
    raise SystemExit(main())
