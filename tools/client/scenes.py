"""按已构建的资源包生成 run.py 的步骤脚本。界面组件与插件发送的逐一对应，不需要服务端。"""

import argparse
import json
import struct
from pathlib import Path

MINT, COPPER, TITLE, DETAIL = "#9CE2D2", "#FFC78D", "#643F26", "#355B5A"
# Red channel of a carrier tag.
CHEST, DIALOG, GRID, CARD, BARE = 1, 2, 3, 4, 5
RULER, HUD, SLIDER = 41, 42, 43
PORTRAIT, SELECTED, SECOND_ROW, EMPTY = 1, 2, 4, 8
PLAIN = {"shadow_color": 0, "italic": False, "bold": False}
PLAYER = {"name": "ModelUIBench"}
POSES, VIEWS = ("待机", "行走", "挥手"), ("斜前", "正面", "侧面", "背面", "旋转")


def catalog(folder):
    """Models and outfits of models.tsv, like Catalog.load."""
    models, outfits = [], [dict(id="none", name="原皮肤", glyph="")]
    for line in (folder / "models.tsv").read_text("utf8").splitlines():
        row = line.split("\t")
        if row[0] == "#outfit":
            outfits.append(dict(id=row[1], name=row[2], glyph=chr(int(row[3], 16))))
        elif line.strip() and not line.startswith("#"):
            models.append(dict(id=row[0], name=row[1], sprite=row[2], clips=(row + [""])[3].split(","),
                               blocks=float((row + ["", ""])[4] or 1)))
    if not models:
        raise SystemExit(f"{folder / 'models.tsv'} 中没有模型")
    return models, outfits


def short(entry):
    return entry["name"] if len(entry["name"]) <= 9 else entry["name"][:8] + "…"


def at(entries, index):
    return entries[index % len(entries)]


# ---- PreviewViews ----

def text(value, color, **style):
    return {"text": value, "color": color, **style}


def glyph(font, value, color="white", **style):
    return {"text": value, "font": "modelui:" + font, "color": color, **PLAIN, **style}


def space(px):
    return glyph("space", "".join(chr((0xE210 if px < 0 else 0xE200) + k) for k in range(11) if abs(px) >> k & 1))


def tag(red, green=0, blue=0):
    return f"#{red:02X}{green:02X}{blue:02X}"


def sprite(model, color):
    return {"object": "atlas", "atlas": "minecraft:items", "sprite": model["sprite"], "color": color, **PLAIN}


def click(name):
    return {"click_event": {"action": "custom", "id": "modelui:page/bench/" + name}}


def hover(model, verb):
    return {"hover_event": {"action": "show_text", "value": [text(model["name"], COPPER), text("\n" + verb, MINT)]}}


def picture(model, carrier, clip=0, **events):
    size = 54 if carrier == CARD else 90
    return ["", glyph("controls", "\uE114" if carrier == CARD else "\uE113", **events),
            space(-size - 1), sprite(model, tag(carrier, clip)), space(size + 1 - 8)]


def chest_title(models, index, clip=0):
    model = at(models, index)
    return ["", space(35), sprite(model, tag(CHEST, clip)), space(-43), text(short(model), TITLE),
            text(f"  ·  {index + 1} / {len(models)}", DETAIL)]


def button(label, color=COPPER, width=110, tooltip=None):
    data = {"label": text(label, color), "width": width, "action": {"type": "dynamic/custom", "id": "modelui:page/bench/button"}}
    return data | ({"tooltip": tooltip} if tooltip else {})


def screen(title, body, columns, buttons, leave="关闭预览", **extra):
    return {"type": "minecraft:multi_action", "title": title if isinstance(title, dict) else text(title, COPPER), "pause": False, "can_close_with_escape": True,
            "after_action": "none", "body": [{"type": "minecraft:plain_message", "contents": body, "width": 260}],
            "columns": columns, "actions": buttons, "exit_action": button(leave, "white" if leave == "关闭预览" else MINT), **extra}


def dialog(models, index, clip=0, carrier=DIALOG):
    model = at(models, index)
    body = ["", picture(model, carrier, clip, **click("slide")), text("\n" * 11 + f"{index + 1} / {len(models)}  ·  ", MINT),
            text("点图开滑条", COPPER), text("  ·  滚轮缩放", MINT)]
    return screen(model["name"], body, 2, [
        button("上一款", tooltip=hover(at(models, index - 1), "查看上一款")["hover_event"]["value"]), button("下一款"),
        button("切换到箱子", MINT), button("返回模型图鉴", MINT), button("打开试衣间", MINT), button("模型中心", MINT)])


def carousel(models, index):
    row = [""]
    if len(models) > 2:
        model = at(models, index - 1)
        row += [picture(model, CARD, **click("prev"), **hover(model, "切换到上一款")), space(17)]
    row.append(picture(at(models, index), DIALOG, **click("dialog")))
    if len(models) > 1:
        model = at(models, index + 1)
        row += [space(17), picture(model, CARD, **click("next"), **hover(model, "切换到下一款"))]
    return row + [text("\n" * 11 + short(at(models, index)), COPPER), text(f"  ·  {index + 1} / {len(models)}  ·  点大图看详情", MINT)]


def menu(models, outfits, index, look=(0, 0, 0)):
    return screen("模型中心", carousel(models, index), 3, [
        button("上一款", width=82), button("模型详情", width=82), button("下一款", width=82),
        button("玩家预览", MINT, 82, tooltip(outfits[0], look)), button("试衣间", MINT, 82, tooltip(at(outfits, 1), look)),
        button("模型图鉴", MINT, 82)])


# ---- GridTitle ----

def grid_title(models, index):
    first, picked = index // 6 * 6, models[index]
    title = ["", glyph("space", "\uE103"), sprite(picked, tag(GRID, PORTRAIT)), space(54 - 8)]
    for cell in range(6):
        if cell == 3:
            title.append(space(-108))
        here = first + cell
        flags = (EMPTY if here >= len(models) else SELECTED if here == index else 0) | (SECOND_ROW if cell >= 3 else 0)
        title += [sprite(models[here] if here < len(models) else picked, tag(GRID, flags)), space(36 - 8)]
    return title + [space(-161), text(short(picked), TITLE), text(f"  ·  {first // 6 + 1} / {-(-len(models) // 6)}", DETAIL)]


# ---- Wardrobe ----

def marker(look, chest):
    pose, view, slim = look
    return tag(41, 212, 128 | pose | view << 2 | slim << 5 | chest << 6)


def portrait(outfit, color):
    head = {"object": "player", "player": PLAYER, "hat": False, "color": color, **PLAIN}
    if not outfit["glyph"]:
        return ["", head]
    return ["", head, glyph("space", "\uE107"), glyph("wardrobe", outfit["glyph"], color), glyph("space", "\uE103")]


def tooltip(outfit, look):
    pad = glyph("space", "\uE10D")
    return ["", pad, portrait(outfit, marker(look, 0)), pad, text("\n" * 12 + short(outfit) + "  ·  " + POSES[look[0]], COPPER)]


def wardrobe_title(outfit, look):
    pose, view, slim = look
    return ["", glyph("space", "\uE108"), portrait(outfit, marker(look, 1)), glyph("space", "\uE109"), text(short(outfit), TITLE),
            text(f"  {POSES[pose]} · {VIEWS[view]} · {'细臂' if slim else '宽臂'}", DETAIL)]


def wardrobe(outfit, look):
    pose, view, slim = look
    gap = glyph("space", "\uE10E")
    jewel = lambda name: glyph("controls", "\uE110", **click(name), hover_event={"action": "show_text", "value": text("换一套", COPPER)})
    body = ["", portrait(outfit, marker(look, 0)), "\n", jewel("prev"), gap, glyph("controls", "\uE111", **click("slide")), gap, jewel("next"),
            text("\n" * 12 + short(outfit) + "  ·  ", MINT), text("点图开滑条", COPPER), text("  ·  滚轮缩放", MINT)]
    return screen("试衣间", body, 3, [button("上一套", width=82), button("还原皮肤", MINT, 82), button("下一套", width=82),
                  button("动作 · " + POSES[pose], MINT, 82), button("视角 · " + VIEWS[view], MINT, 82), button("臂型 · " + "宽细"[slim] + "臂", MINT, 82),
                  button("切换到箱子", MINT, 82), button("返回模型图鉴", MINT, 82), button("模型中心", MINT, 82)])


# ---- PreviewCamera, PreviewSlider, OrbitPreview ----

def image(entry, color):
    return portrait(entry, color) if "glyph" in entry else sprite(entry, color)


def arms(entry, look):
    return look[0] << 5 | look[2] << 7 if "glyph" in entry else 0


def fold(phase):
    return 16 - abs(16 - phase)


def ruler(entry, rotate=False, angle=0, phase=4, look=(0, 0, 0), rows=128):
    """The scrolling dialog. One carrier every four rows, exactly one of them is on screen."""
    body = ["", "\n"]
    for row in range(rows):
        value = ((angle if rotate else phase) + row - 4) % (24 if rotate else 32)
        mark = value if rotate else fold(value)
        major = mark % 3 == 0 if rotate else mark % 5 == 4
        body += ["\n\n"] * (row > 0) + [[text(f"{15 * mark}°" if rotate else f"{60 + 10 * mark}%", COPPER if major else MINT, **click(f"mark/{value}")),
                 glyph("space", "\uE10F"), glyph("controls", "\uE112"), glyph("controls", "\uE112", **click(f"continue/{value}"))]]
        if row % 4:
            body.append(glyph("space", "\uE10A"))
        else:
            color = tag(RULER, 128 | (32 | value if rotate else angle), (phase if rotate else value) | arms(entry, look))
            body += [glyph("space", "\uE10C"), image(entry, color)]
    title = {"text": short(entry) + "  ·  " + (f"{60 + 10 * fold(phase)}%" if rotate else f"{15 * angle}°"), "color": COPPER,
             "extra": [text(f"  滚轮{'旋转' if rotate else '缩放'}  点数字开滑条，点箭头续滚", MINT)]}
    return {"type": "minecraft:confirmation", "title": title, "pause": False, "can_close_with_escape": True, "after_action": "none",
            "body": [{"type": "minecraft:plain_message", "contents": body, "width": 260}],
            "yes": button("重置视角"), "no": button("返回预览", MINT)}


def single(value):
    return struct.unpack(">f", struct.pack(">f", value))[0]


CENTRE = struct.unpack(">f", struct.pack(">i", struct.unpack(">i", struct.pack(">f", -27.5))[0] - 1))[0]  # Math.nextUp(-27.5f)


def slider(entry, fine=False, angle=0, zoom=4, look=(0, 0, 0)):
    color = tag(SLIDER, 128 | fine << 5 | angle, zoom | arms(entry, look))
    label = ["", glyph("space", "\uE114"), image(entry, color), glyph("space", "\uE116\uE118")]
    title = {"text": f"{short(entry)}  ·  {60 + 10 * zoom}%", "color": COPPER, "extra": [text(f"  左右拖动旋转  ·  每格 {15 if fine else 45}°", MINT)]}
    # The offset of a stop is a float in the plugin, not a double.
    turn = {"type": "minecraft:number_range", "key": "modelui_turn", "width": 244, "label": label, "label_format": "%1$s%2$s%2$s",
            "start": single(CENTRE - 110), "end": single(CENTRE + 110), "initial": CENTRE, "step": 27.5}
    return screen(title, "\n" * 12 + "\u00a0", 3, [
        button("滑块回中", width=82), button("整圈 · 45°" if fine else "微调 · 15°", MINT, 82), button("重置视角", MINT, 82),
        button("滚轮缩放", MINT, 82), button("滚轮旋转", MINT, 82), button("循环滚轮", width=82)], "返回预览", inputs=[turn])


def hud(entry, angle=0, zoom=4, look=(0, 0, 0)):
    return ["", image(entry, tag(HUD, 128 | angle, zoom | arms(entry, look))), glyph("space", "\uE107"),
            text(f"{15 * angle}°  {60 + 10 * zoom}%  ", COPPER), text("滚轮旋转 · 潜行缩放 · ", MINT),
            {"keybind": "key.swapOffhand", "color": COPPER}, text(" 返回", MINT)]


# ---- step scripts ----

def buttons(slots):
    return {str(slot): "minecraft:" + item for slot, item in slots.items()}


CHEST_ITEMS = buttons({46: "arrow", 48: "writable_book", 49: "compass", 50: "barrier", 51: "leather_chestplate", 52: "spectral_arrow"})
GRID_ITEMS = buttons({39: "writable_book", 40: "leather_chestplate", 41: "barrier"})
WARDROBE_ITEMS = buttons({45: "leather_chestplate", 46: "arrow", 47: "armor_stand", 48: "writable_book", 49: "compass", 50: "barrier",
                          51: "ender_eye", 52: "spectral_arrow", 53: "stick"})


def untouched():
    """Ordinary text, vanilla sprites and heads, in the colours of the carriers too. Must equal the client without a pack."""
    colors = ["white", COPPER, tag(CHEST), tag(DIALOG, 1), tag(GRID, 2), tag(CARD), tag(BARE), tag(RULER, 128, 4), tag(SLIDER, 160, 4), tag(41, 212, 128)]
    sprites = [("items", "item/diamond_sword"), ("items", "item/compass_00"), ("blocks", "block/stone"), ("gui", "icon/ping_5")]
    body = [""]
    for color in colors:
        body.append(text("模型 Model 012 ▣ ", color))
        body += [{"object": "atlas", "atlas": "minecraft:" + atlas, "sprite": "minecraft:" + name, "color": color} for atlas, name in sprites]
        body.append(text(" ᛟ é\n", color, bold=True))
    return body + [{"object": "player", "player": PLAYER}, " ", {"object": "player", "player": PLAYER, "hat": False}, " ",
                   {"object": "player", "player": {"texture": "minecraft:entity/player/slim/alex"}, "color": COPPER}]


def gui(models, outfits, time=100, only=()):
    """Every GUI carrier once per relevant state. A name in only keeps the scenes which start with it."""
    steps = []

    def scene(name, *actions, before=()):
        if not only or name.startswith(tuple(only)):
            steps.extend([*before, *actions, {"screenshot": name + ".png"}, {"close_screen": True}])

    def shots(name, first, *more):
        if not only or name.startswith(tuple(only)):
            steps.extend([first, {"screenshot": name + ".png"}])
            for suffix, *actions in more:
                steps.extend([*actions, {"screenshot": f"{name}-{suffix}.png"}])
            steps.append({"close_screen": True})

    show = lambda value: {"open_dialog": value}
    title = lambda value, items, rows=6: {"open_container_title": value, "rows": rows, "items": items}
    steady, walk, wave = (0, 0, 0), (1, 4, 1), (2, 1, 0)
    scene("untouched", show(screen("原版文字", untouched(), 2, [button("按钮"), button("Button", MINT)])))
    for i, model in enumerate(models[:6]):
        scene("chest-" + model["id"], title(chest_title(models, i), CHEST_ITEMS))
        scene("dialog-" + model["id"], show(dialog(models, i)))
        for clip in range(1, min(4, len(model["clips"]))):
            scene(f"chest-{model['id']}-{clip}", title(chest_title(models, i, clip), CHEST_ITEMS))
            scene(f"dialog-{model['id']}-{clip}", show(dialog(models, i, clip)))
        scene("bare-" + model["id"], show(dialog(models, i, len(model["clips"]) - 1, BARE)))
    for i in range(min(2, len(models))):
        scene(f"grid-{i}", title(grid_title(models, i), GRID_ITEMS, 5))
    if len(models) > 6:
        scene("grid-page", title(grid_title(models, 6), GRID_ITEMS, 5))
    # GUI coordinates of a 1280x720 window at scale 3
    shots("menu", show(menu(models, outfits, 0, walk)), ("hover", {"hover": [114, 100]}), ("player", {"hover": [130, 200]}), ("outfit", {"hover": [213, 200]}))
    first = models[0]
    shots("ruler", show(ruler(first)), ("scrolled", {"scroll": -3, "at": [300, 150]}, {"wait_frames": 5}))
    shots("ruler-turn", show(ruler(at(models, 1), True, 3, 7)), ("scrolled", {"scroll": -4, "at": [300, 150]}, {"wait_frames": 5}))
    shots("slider", show(slider(first)), ("left", {"click": [96, 178]}), ("right", {"click": [300, 178]}))
    scene("slider-fine", show(slider(at(models, 1), True, 21, 9)))
    clear = {"command": 'title @s actionbar ""'}
    for name, entry, look in (("hud", first, steady), ("hud-player", at(outfits, 1), wave)):
        if not only or name.startswith(tuple(only)):
            steps.extend([{"command": "title @s actionbar " + json.dumps(hud(entry, 3, 6, look), ensure_ascii=False)}, {"wait_ticks": 2},
                          {"screenshot": name + ".png"}, clear])
    scene("player", show(wardrobe(outfits[0], steady)))
    scene("wardrobe", title(wardrobe_title(outfits[0], walk), WARDROBE_ITEMS))
    for i, outfit in enumerate(outfits[1:3]):
        scene("player-" + outfit["id"], show(wardrobe(outfit, (steady, wave)[i])))
        scene("wardrobe-" + outfit["id"], title(wardrobe_title(outfit, (walk, (0, 3, 0))[i]), WARDROBE_ITEMS))
        shots("ruler-" + outfit["id"], show(ruler(outfit, bool(i), 2, 4, look=(steady, wave)[i])), ("scrolled", {"scroll": -3, "at": [300, 150]}, {"wait_frames": 5}))
        scene("slider-" + outfit["id"], show(slider(outfit, bool(i), 6, 5, walk)))
    if not only or "untouched".startswith(tuple(only)):   # last, the chat stays on the screen
        steps.extend([{"command": "tellraw @s " + json.dumps(untouched(), ensure_ascii=False)}, {"wait_frames": 5}, {"screenshot": "untouched-chat.png"}])
    return [{"freeze": True}, {"game_time": time}, *steps]


def summon(model, x, y, z, yaw=0, scale=1, color=0):
    return (f'summon minecraft:item_display {x} {y} {z} {{Tags:["bench"],Rotation:[{yaw}f,0f],item:{{id:"minecraft:paper",count:1,components:{{'
            f'"minecraft:item_model":"{model["sprite"].replace("item/", "")}","minecraft:custom_model_data":{{colors:[{color}]}}}}}},'
            f'transformation:{{translation:[0f,0f,0f],scale:[{scale}f,{scale}f,{scale}f],left_rotation:[0f,0f,0f,1f],right_rotation:[0f,0f,0f,1f]}}}}')


def world(models, outfits=(), time=100, only=()):
    """The catalogue in a row among blocks, seen from five places."""
    steps = [{"commands": ["gamemode spectator", "fill -10 0 -12 10 6 -12 minecraft:stone", "fill -1 0 -4 -1 2 -4 minecraft:oak_log",
                           "fill 3 0 -4 3 1 -4 minecraft:glass", "fill -5 0 -8 -4 1 -8 minecraft:oak_fence"]}]
    row = models[:5]
    for i, model in enumerate(row):
        x = 3 * (i - (len(row) - 1) / 2)
        steps.append({"command": summon(model, x, .02, -6, 0, round(2 / max(.25, model["blocks"]), 3))})
    steps += [{"hide_hud": True}, {"wait_ticks": 20}, {"freeze": True}, {"game_time": time}, {"wait_frames": 10}]
    views = {"front": (0, 1.8, 0, 180, 5), "left": (-6, 3, -2, -130, 15), "right": (6, 1, -8, 65, 0), "back": (0, 2.5, -11, 0, 12), "top": (0, 8, -6, 180, 88)}
    for name, place in views.items():
        if not only or name in only:
            steps += [{"camera": list(place)}, {"wait_frames": 6}, {"screenshot": f"world-{name}.png"}]
    return steps


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("scene", choices=["gui", "world"])
    parser.add_argument("--pack", type=Path, required=True, help="make_pack.py 的输出目录，读取其中的 models.tsv")
    parser.add_argument("--output", type=Path, required=True, help="步骤脚本 JSON")
    parser.add_argument("--time", type=int, default=100, help="冻结时的游戏刻")
    parser.add_argument("--only", nargs="*", default=[], help="只保留这些前缀的画面")
    args = parser.parse_args()
    steps = {"gui": gui, "world": world}[args.scene](*catalog(args.pack), args.time, args.only)
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(json.dumps({"steps": steps}, ensure_ascii=False), encoding="utf8")
    print(sum("screenshot" in step for step in steps), "张截图，脚本位于", args.output)


if __name__ == "__main__":
    main()
