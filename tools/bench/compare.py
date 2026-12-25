"""Time the shaders of several built packs on the same scenes: ordinary text, ordinary items, cards and world models.

    python -X utf8 tools/bench/compare.py --output DIR --pack before=OLD.zip --pack after=ModelUI-Lab.zip

Any pack with tile format 5 will do, also a third party pack after "inject". The untouched client is always the
first column. Rounds alternate between the packs, so a drifting clock or a busy GPU affects all alike. Times are
medians in microseconds, OpenGL, off screen. Images of all packs are compared too. Starts no game.
"""

import argparse
import json
import sys
import tempfile
from pathlib import Path

import numpy as np
from PIL import Image

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[1]
sys.path[:0] = [str(ROOT / "pack"), str(HERE), str(HERE.parent)]

import gl  # noqa: E402
import level  # noqa: E402
import make_pack  # noqa: E402
import perf_models  # noqa: E402
import world  # noqa: E402

ATLAS = 2048
MODELS = {"courier": None, "static_32": {}, "static_1024": {}, "rig_128x8": {"animation": "idle"}, "rig_1024x200": {"animation": "idle"}}


class Vanilla:
    """The client's own shaders behind the interface of gl.Pack."""

    def __new__(cls):
        pack = gl.Pack.__new__(gl.Pack)
        pack.path, pack.zip, pack.vanilla, pack.names = Path("."), None, gl.ZipFile(gl.JAR), None
        pack.path = Path("no such folder")
        return pack


def tiles(work):
    """One atlas per model, with the assets which carry it."""
    perf_models.write(work / "models", [name for name, options in MODELS.items() if options is not None])
    out = {}
    for name, options in MODELS.items():
        source = ROOT / "pack/courier.json" if options is None else work / f"models/{name}.bbmodel"
        image, _, space = make_pack.convert(source, dict(options or {}))
        assets, (lo, hi) = world.assets(name, image.size, space, dict(options or {}))
        sheet = Image.new("RGBA", (ATLAS, ATLAS))
        sheet.paste(image, (64, 128))
        sheet.save(work / f"{name}.png", compress_level=1)
        out[name] = image.size, assets, np.array(lo, float), np.array(hi, float)
    return out


def scenes(models):
    """name: (program, vertices, texture, blocks, options of gl.draw, has a model)."""
    out = {}
    random = np.random.default_rng(1)
    screen = gl.gui_blocks(640, 360, 1.234)
    glyphs = []
    for i in range(3000):
        u, v = i % 100 % 31 * 8, i // 100 % 31 * 8
        for shadow in (1, 0):
            glyphs += gl.quad(10 + 6 * (i % 100) + shadow, 8 + 11 * (i // 100) + shadow, 7, 8, uv=((u + .5) / 256, (v + .5) / 256, (u + 7.5) / 256, (v + 7.99) / 256))
    out["文字，6000 个字形"] = "text", glyphs, "font", screen, {}, False
    out["文字，铺满屏幕 4 层"] = "text", gl.quad(0, 0, 640, 360, uv=(.5 / 256, .5 / 256, 250.3 / 256, 250.3 / 256)) * 4, "font", screen, {}, False
    plain = dict(attributes=gl.ITEM, depth=True, blend=False, cull=False)

    def face(x, y, z, w, h):
        return sum((gl.vertex((x + a * w, y + b * h, z), uv=(.3 + .02 * a, .3 + .02 * b), normal=(0, 0, 1)) for a, b in ((0, 1), (0, 0), (1, 0), (1, 1))), [])

    view = level.blocks(1920, 1080, 1.234, yaw=180, pitch=0)
    small = sum((face(x, y, -6 - .01 * i, .06, .06) for i, (x, y) in enumerate(zip(random.uniform(-4, 4, 4000), random.uniform(-2, 2, 4000)))), [])
    out["物品，4000 个小面"] = "item", small, "item", view, plain, False
    out["物品，铺满屏幕 4 层"] = "item", sum((face(-9, -6, -6 + .1 * i, 18, 12) for i in range(4)), []), "item", view, plain, False
    for name, ((w, h), assets, lo, hi) in models.items():
        uv = 64 / ATLAS, 128 / ATLAS, (64 + w) / ATLAS, (128 + h) / ATLAS
        for count in (1, 9):
            cards = sum((gl.quad(10 + 95 * (k % 3), 2 + 78 * (k // 3), 8, 8, uv=uv, color=[2 / 255, 0, 0, 1]) for k in range(count)), [])
            out[f"界面，{name} × {count}"] = "text", cards, name, gl.gui_blocks(480, 270, 1.234), {}, True
        middle, size = (lo + hi) / 2, float((hi - lo).max())
        carrier = dict(attributes=gl.ITEM, depth=True, blend=False)
        for count in (1, 64):
            side = int(count ** .5)
            eye = middle + ([0, 0, 1.6 * size] if count == 1 else [0, 1.6 * size, 3 * size])
            vertices = []
            for i in range(count):
                spot = np.array([(i % side - (side - 1) / 2) * 1.3 * size, 0, -(i // side) * 1.3 * size])
                vertices += level.proxy(assets, name, (ATLAS, ATLAS), (64, 128, w, h), spot - eye, scale=1)
            out[f"世界，{name} × {count}"] = "item", vertices, name, level.blocks(1920, 1080, 1.234, yaw=180, pitch=0 if count == 1 else 20), carrier, True
    return out


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--pack", action="append", required=True, metavar="NAME=PATH", help="may be repeated")
    parser.add_argument("--rounds", type=int, default=5)
    parser.add_argument("--repeat", type=int, default=16)
    args = parser.parse_args()
    args.output.mkdir(parents=True, exist_ok=True)
    packs = {"vanilla": Vanilla(), **{name: gl.Pack(path) for name, path in (one.split("=", 1) for one in args.pack)}}
    with tempfile.TemporaryDirectory(prefix="modelui-compare-", ignore_cleanup_errors=True) as temp:
        work = Path(temp)
        todo = scenes(tiles(work))
        font = np.full((256, 256, 4), 255, np.uint8)
        font[..., 3] = (np.random.default_rng(1).random((256, 256)) < .45) * 255
        Image.fromarray(font).save(work / "font.png")
        Image.new("RGBA", (256, 256), (200, 150, 90, 255)).save(work / "item.png")
        Image.new("RGBA", (16, 16), (255,) * 4).save(work / "white.png")
        programs = {f"{core} {name}": pack.program(core, defines) for name, pack in packs.items() for core, defines in (("text", ("IS_GUI",)), ("item", ("ALPHA_CUTOUT 0.1",)))}
        jobs = []
        for r in range(args.rounds):
            for label, (core, vertices, texture, blocks, options, ours) in todo.items():
                for name in packs:
                    if not ours or name != "vanilla":
                        draw = gl.draw(f"{core} {name}", vertices, {"Sampler0": texture, "Sampler1": "white", "Sampler2": "white"}, blocks, **options)
                        jobs.append(dict(name=f"{label}|{name}|{r}", width=1920, height=1080, repeat=args.repeat, image=r == 0, draws=[draw]))
        textures = {name: work / f"{name}.png" for name in ("font", "item", "white", *MODELS)}
        report, images, _ = gl.run(programs, textures, jobs, work / "gl")
    rows = {}
    for label, (*_, ours) in todo.items():
        names = [name for name in packs if not ours or name != "vanilla"]
        # The first frames of a round include uploads and clock changes.
        times = {name: np.concatenate([np.asarray(report["ns"][f"{label}|{name}|{r}"])[3:] for r in range(args.rounds)]) / 1e3 for name in names}
        first = images[f"{label}|{names[0]}|0"]
        rows[label] = {name: dict(p50=float(np.median(t)), sd=float(t.std()), different=int((images[f"{label}|{name}|0"] != first).any(2).sum())) for name, t in times.items()}
    result = dict(renderer=report.get("renderer"), rows=rows, compile_ms=report["compile_ms"], listing=report["listing"])
    (args.output / "compare.json").write_text(json.dumps(result, ensure_ascii=False, indent=1), "utf8")
    print("| 场景 | " + " | ".join(packs) + " | 画面 |\n|---|" + "---|" * (len(packs) + 1))
    for label, row in rows.items():
        cells = [f"{row[name]['p50']:.0f} ± {row[name]['sd']:.0f}" if name in row else "–" for name in packs]
        apart = {name: one["different"] for name, one in row.items() if one["different"]}
        print(f"| {label} | {' | '.join(cells)} | {'相同' if not apart else ' '.join(f'{k} {v} 像素不同' for k, v in apart.items())} |")
    print({name: round(ms) for name, ms in report["compile_ms"].items()} if isinstance(report["compile_ms"], dict) else report["compile_ms"])
    print(report["listing"])


if __name__ == "__main__":
    main()
