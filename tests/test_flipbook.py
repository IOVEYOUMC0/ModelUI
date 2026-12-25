"""Animated textures: long vertical strips keep every frame, and only the used part of each frame is stored."""

import base64
import io
import json
import tempfile
import unittest
from pathlib import Path

import numpy as np

from reference import keys, skin
from test_encode import Encoded

import bb  # noqa: E402  (reference puts the pack folder on the path)
import encode  # noqa: E402
import ir  # noqa: E402

FRAMES, SIZE = 16, 64


def strip(seed=3, frames=FRAMES, size=SIZE):
    """Opaque noise, so a wrong frame, row or column cannot look right."""
    pixels = np.random.default_rng(seed).integers(0, 256, (size * frames, size, 4), np.uint8)
    pixels[..., 3] = 255
    return pixels


def block(rects, texture=0):
    return ir.Cube("block", 0, (0, 0, 0), (8, 8, 8), (0, 0, 0), (0, 0, 0), [ir.Face(texture, tuple(map(float, r))) for r in rects])


def model(cubes, textures):
    return ir.Model(bones=[ir.Bone("b")], cubes=cubes, textures=textures)


class FlipbookTest(unittest.TestCase):
    def south(self, e, clock, count=16):
        """Colours seen on the south face [row, column, 3], sampled away from texel edges."""
        at = (np.arange(count) + .4) / count * 8
        x, y = np.meshgrid(at, 8 - at)
        start = np.stack([x, y, np.full_like(x, 60)], -1).reshape(-1, 3)
        hit = e.tile.scene(clock=clock).trace(e.data(start), np.tile([0., 0, -1], (len(start), 1))).nearest()
        self.assertTrue(hit[0].all())
        return np.rint(hit[2][:, :3] * 255).astype(int).reshape(count, count, 3)

    def expected(self, pixels, frame, rect, count=16):
        x, y, X, Y = rect
        step = (np.arange(count) + .4) / count
        rows, columns = (y + step * (Y - y)).astype(int), (x + step * (X - x)).astype(int)
        return pixels[frame * SIZE + rows][:, columns, :3].astype(int)

    def test_a_tall_strip_shows_every_frame(self):
        # 64×1024 once failed as "larger than 1024×1024", because the strip was stored as it is.
        pixels, rect = strip(), (0, 0, 64, 64)
        e = Encoded(model([block([rect] * 6)], [ir.Texture(encode.Image.fromarray(pixels, "RGBA"), FRAMES, 8)]))
        self.assertLessEqual(max(e.report["size"]), 512)
        frames, columns, fps, width, height = e.tile.head["books"][0]
        self.assertEqual((frames, fps, width, height), (FRAMES, 8, 64, 64))
        self.assertGreater(columns, 1)
        for frame in range(2 * FRAMES):
            got = self.south(e, (frame + .5) / 8)
            self.assertTrue((got == self.expected(pixels, frame % FRAMES, rect)).all(), frame)

    def test_only_the_used_part_is_stored(self):
        pixels, rect = strip(), (24, 40, 40, 56)
        texture = ir.Texture(encode.Image.fromarray(pixels, "RGBA"), FRAMES, 4)
        e = Encoded(model([block([rect] * 6)], [texture]))
        self.assertEqual(e.tile.head["books"][0][3:], (16, 16))
        self.assertLess(e.image.width * e.image.height, 2 * 16 * 16 * FRAMES)
        for frame in range(FRAMES):
            self.assertTrue((self.south(e, (frame + .5) / 4) == self.expected(pixels, frame, rect)).all(), frame)

    def test_frame_counts_which_do_not_fill_the_columns(self):
        for count in (2, 3, 7, 13, 61):
            pixels, rect = strip(count, count), (0, 0, 64, 32)
            e = Encoded(model([block([rect] * 6)], [ir.Texture(encode.Image.fromarray(pixels, "RGBA"), count, 10)]))
            for frame in {0, count // 2, count - 1}:
                self.assertTrue((self.south(e, (frame + .5) / 10) == self.expected(pixels, frame, rect)).all(), (count, frame))

    def test_a_still_texture_next_to_flipbooks_stays_still(self):
        still, moving = strip(5, 1), strip(6)
        rect = (0, 0, 64, 64)
        cubes = [block([rect] * 6), ir.Cube("other", 0, (20, 0, 0), (28, 8, 8), (0, 0, 0), (0, 0, 0), [ir.Face(1, tuple(map(float, rect)))] * 6)]
        e = Encoded(model(cubes, [ir.Texture(encode.Image.fromarray(still, "RGBA")), ir.Texture(encode.Image.fromarray(moving, "RGBA"), FRAMES, 8)]))
        for clock in (.01, .6, 1.4):
            self.assertTrue((self.south(e, clock) == self.expected(still, 0, rect)).all(), clock)

    def test_clips_keep_their_own_pose_next_to_flipbooks(self):
        """The reference decoder itself: the frame counter must not replace the clip number."""
        base = model([block([(0, 0, 32, 32)] * 6)], [skin(9, frames=3, fps=5)])
        for name, height in (("low", 0), ("high", 12)):
            rows = keys([(0, (0, height, 0)), (1, (0, height, 0))])
            base.clips[name] = ir.Clip(name, 1.0, "loop", [ir.Track(0, "position", rows)])
        e = Encoded(base, {"animation": "low", "animations": ["high"]})
        first, second = (e.tile.scene(k, clock=.5) for k in (0, 1))
        start, ray = e.data(np.array([[4., 4, 60], [4, 16, 60]])), np.tile([0., 0, -1], (2, 1))
        self.assertEqual(first.trace(start, ray).nearest()[0].tolist(), [True, False])
        self.assertEqual(second.trace(start, ray).nearest()[0].tolist(), [False, True])


class LoaderTest(unittest.TestCase):
    def test_a_strip_from_a_project_file(self):
        """Blockbench keeps the strip as one image and derives the frames from the UV height."""
        pixels = strip(11)
        data = io.BytesIO()
        encode.Image.fromarray(pixels, "RGBA").save(data, "PNG")
        face = {"uv": [0, 0, 16, 16], "texture": 0}
        doc = {"meta": {"format_version": "4.10", "model_format": "free", "box_uv": False}, "resolution": {"width": 16, "height": 16},
               "elements": [{"uuid": "e", "name": "c", "type": "cube", "from": [0, 0, 0], "to": [8, 8, 8], "origin": [0, 0, 0],
                             "faces": {side: face for side in ("north", "east", "south", "west", "up", "down")}}],
               "outliner": ["e"], "animations": [],
               "textures": [{"name": "strip.png", "width": 64, "height": 1024, "uv_width": 16, "uv_height": 16, "frame_time": 2,
                             "source": "data:image/png;base64," + base64.b64encode(data.getvalue()).decode()}]}
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder) / "strip.bbmodel"
            path.write_text(json.dumps(doc), "utf-8")
            loaded = bb.load(path, {})
        self.assertEqual(loaded.textures[0].frames, FRAMES)
        e = Encoded(loaded)
        self.assertEqual(e.tile.head["books"][0][0], FRAMES)
        self.assertLessEqual(max(e.report["size"]), 512)


if __name__ == "__main__":
    unittest.main()
