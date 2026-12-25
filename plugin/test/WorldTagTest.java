package lab.modelui;

import java.util.List;

public final class WorldTagTest {
    private static int cases;

    private static void check(boolean value, String label) {
        if (!value) throw new AssertionError(label);
        ++cases;
    }

    private static boolean rejects(Runnable code) {
        try { code.run(); } catch (IllegalArgumentException expected) { return true; }
        return false;
    }

    public static void main(String[] args) {
        check(new WorldTag(0, 0, 0, 0).encode() == 0, "zero tag");
        check(new WorldTag(1, 0, 0, 0).encode() == 1 && new WorldTag(0, 1, 0, 0).encode() == 1 << 15
            && new WorldTag(0, 0, 1, 0).encode() == 1 << 19 && new WorldTag(0, 0, 0, 1).encode() == 1 << 22, "bit positions");
        check(new WorldTag(WorldTag.PHASES, 15, WorldTag.PAUSED, 3).encode() == 0xFFFFFF, "24 bits");
        for (int start : new int[]{0, 1, 255, 256, 12345, 23999}) {
            for (int clip = 0; clip < 16; ++clip) for (int speed = 0; speed < 8; ++speed) for (int mode = 0; mode < 4; ++mode) {
                WorldTag tag = new WorldTag(start, clip, speed, mode);
                int rgb = tag.encode();
                check(rgb >>> 24 == 0 && WorldTag.decode(rgb).equals(tag), "round trip " + tag);
                // The client splits the colour into channels before the shader joins them again.
                check((rgb >> 16 & 255) * 65536 + (rgb >> 8 & 255) * 256 + (rgb & 255) == rgb, "channels " + tag);
            }
        }
        check(WorldTag.at(24000L * 90000 + 7, 3, 1, WorldTag.LOOP).equals(new WorldTag(7, 3, 1, 1)), "start wraps with the clock");
        check(WorldTag.at(23999, 0, 0, 0).start() == 23999, "last tick");
        check(WorldTag.at(500, 2, WorldTag.PAUSED, WorldTag.LOOP).start() == 0, "paused at the first frame");
        check(WorldTag.paused(1, 2).start() == WorldTag.PHASES && WorldTag.paused(.5, 2).start() == 16384
            && WorldTag.paused(-1, 2).start() == 0 && WorldTag.paused(.5, 2).factor() == 0, "paused phase");
        check(rejects(() -> new WorldTag(24000, 0, 0, 0)) && rejects(() -> new WorldTag(-1, 0, 0, 0))
            && rejects(() -> new WorldTag(0, 16, 0, 0)) && rejects(() -> new WorldTag(0, 0, 8, 0))
            && rejects(() -> new WorldTag(0, 0, 0, 4)) && rejects(() -> new WorldTag(32768, 0, 7, 0)), "ranges");
        double[] speeds = {1, .25, .5, .75, 1.5, 2, 3, 0};
        for (int i = 0; i < speeds.length; ++i) {
            check(WorldTag.speed("" + speeds[i]) == i && WorldTag.speed(speeds[i] + "x") == i
                && new WorldTag(0, 0, i, 0).factor() == speeds[i], "speed " + speeds[i]);
        }
        check(WorldTag.speed(".5") == 2 && WorldTag.speed("2") == 5 && WorldTag.speed("0") == WorldTag.PAUSED, "short speeds");
        for (String raw : List.of("", "x", ".", "-1", "1.1", "NaN", "1e1", "100")) check(WorldTag.speed(raw) == -1, "reject " + raw);

        check(GalleryCommand.scale("1") == 1 && GalleryCommand.scale("0.5") == .5f && GalleryCommand.scale("16") == 16, "scales");
        for (String raw : List.of("0", "17", "-1", "NaN", "0.01", "1f", "")) check(GalleryCommand.scale(raw) == 0, "reject scale " + raw);
        check(WorldPreview.range(0, 1) == 1 && WorldPreview.range(0, 3) == 3 && WorldPreview.range(2, 3) == 1.5f, "view range");
        check(WorldPreview.range(100, 1) == 4 && WorldPreview.range(.5, 1) == 1 && WorldPreview.range(0, 16) == 4, "view range limits");
        for (int clip = 0; clip < 16; ++clip) for (int yaw = 0; yaw < 64; yaw += 7) for (int pitch = 0; pitch < 16; ++pitch) for (int zoom = 0; zoom < 16; zoom += 5) {
            for (int speed = 0; speed < 8; ++speed) for (boolean spin : new boolean[] {false, true}) {
                GuiTag tag = new GuiTag(clip, yaw, pitch, zoom, speed, spin);
                int rgb = tag.encode();
                check(rgb >>> 24 == 0 && (rgb >> 16) >= 64 && (rgb >> 16) < 128 && GuiTag.decode(rgb).equals(tag), "gui round trip " + tag);
            }
        }
        check(GuiTag.of(3).encode() == (1 << 22 | 3 | 8 << 14), "plain gui tag");
        check(GuiTag.of(0).turned(90).yaw() == 16 && GuiTag.of(0).turned(-90).yaw() == 48 && GuiTag.of(0).turned(720).yaw() == 0, "yaw");
        check(GuiTag.of(0).tilted(0).pitch() == 8 && GuiTag.of(0).tilted(-90).pitch() == 1 && GuiTag.of(0).tilted(33).pitch() == 11 && GuiTag.of(0).tilted(90).pitch() == 15, "pitch");
        check(GuiTag.of(0).scaled(1).zoom() == 8 && GuiTag.of(0).scaled(2).zoom() == 12 && GuiTag.of(0).scaled(.25).zoom() == 0 && GuiTag.of(0).scaled(100).zoom() == 15, "zoom");
        check(rejects(() -> new GuiTag(16, 0, 0, 0, 0, false)) && rejects(() -> new GuiTag(0, 64, 0, 0, 0, false)) && rejects(() -> new GuiTag(0, 0, 16, 0, 0, false))
            && rejects(() -> new GuiTag(0, 0, 0, 16, 0, false)) && rejects(() -> new GuiTag(0, 0, 0, 0, 8, false)) && rejects(() -> GuiTag.decode(0x040000)), "gui ranges");
        System.out.println(cases + " world and gui tag checks passed");
    }
}
