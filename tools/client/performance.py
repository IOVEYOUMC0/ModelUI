"""Step scripts for run.py which time the GUI carriers and fields of world models in the real client.

    python -X utf8 tools/client/performance.py gui|world --pack DIR --output steps.json

Ticks run, so every measurement averages over poses. "empty" and "vanilla" scenes are the controls.
"""

import argparse
import json
from pathlib import Path

import scenes

DISPLAYS = ((3, 1280, 720), (2, 1280, 720), (4, 1920, 1080))
FRAMES = 1500


def measure(name, frames=FRAMES):
    return {"measure": {"name": name, "frames": frames, "warmup": 150, "max_seconds": 12}}


def gui(models, outfits, cards=3):
    steps = []
    title = lambda value, items, rows: {"open_container_title": value, "rows": rows, "items": items}
    for scale, width, height in DISPLAYS:
        label = f"gui{scale}-{height}"
        steps += [{"window": [width, height]}, {"gui_scale": scale}, {"wait_frames": 20}, measure(label + "-empty")]
        shown = [("chest-" + models[0]["id"], title(scenes.chest_title(models, 0), scenes.CHEST_ITEMS, 6)),
                 ("grid", title(scenes.grid_title(models, 0), scenes.GRID_ITEMS, 5)),
                 ("ruler-" + models[0]["id"], {"open_dialog": scenes.ruler(models[0])})]
        shown += [("dialog-" + m["id"], {"open_dialog": scenes.dialog(models, i)}) for i, m in enumerate(models)][:cards + 3]
        for name, action in shown:
            steps += [action, {"wait_frames": 10}, measure(f"{label}-{name}"), {"close_screen": True}]
    return steps


def world(models, outfits):
    steps = [{"hide_hud": True}, {"command": "gamemode spectator"}]
    stand = [0, 3.2, 0, 180, 12]

    def field(name, count, make, camera=stand, gap=1.5):
        side = max(1, round(count ** .5))
        spots = [((i % side - (side - 1) / 2) * gap, .02, -3 - gap * (i // side)) for i in range(count)]
        steps.extend([{"commands": [make(*map(lambda v: round(v, 3), s)) for s in spots]} if count else {"wait_ticks": 1},
                      {"wait_ticks": 5}, {"camera": camera}, {"wait_frames": 10}, measure(name)])
        if count:
            steps.extend([{"command": "kill @e[tag=bench]"}, {"wait_ticks": 3}])

    item = lambda x, y, z: (f'summon minecraft:item_display {x} {y} {z} {{Tags:["bench"],item:{{id:"minecraft:diamond_sword",count:1}}}}')
    field("empty", 0, item)
    for count in (16, 64, 256):
        field(f"vanilla-{count}", count, item)
    for m in models:
        make = lambda x, y, z, m=m: scenes.summon(m, x, y, z, 0, round(1.2 / max(.25, m["blocks"]), 4))
        for count in (1, 16, 64, 256):
            field(f"{m['id']}-{count}", count, make)
        for far in (1.5, 6, 24):
            field(f"{m['id']}-at{far:g}", 1, make, [0, .7, far - 3, 180, 0])
    return steps


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("scene", choices=["gui", "world"])
    parser.add_argument("--pack", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--models", help="逗号分隔的模型 ID，默认全部")
    args = parser.parse_args()
    models, outfits = scenes.catalog(args.pack)
    if args.models:
        models = [m for name in args.models.split(",") for m in models if m["id"] == name]
    steps = {"gui": gui, "world": world}[args.scene](models, outfits)
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(json.dumps({"steps": steps, "options": {"guiScale": "3"}}, ensure_ascii=False), encoding="utf8")
    print(sum("measure" in s for s in steps), "组测量，脚本位于", args.output)


if __name__ == "__main__":
    main()
