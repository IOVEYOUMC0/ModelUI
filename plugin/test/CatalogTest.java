package lab.modelui;

import java.nio.file.*;
import java.util.ArrayList;
import java.util.List;
import net.kyori.adventure.key.Key;

public final class CatalogTest {
    private static int cases;
    static void check(boolean value) {
        if (!value) throw new AssertionError("Failed case " + (cases + 1));
        ++cases;
    }

    // Loads one file and requires exactly these line numbers in the warnings.
    private static Catalog load(Path file, String text, List<String> notes, int... lines) throws Exception {
        Files.writeString(file, text);
        notes.clear();
        Catalog catalog = Catalog.load(file, notes::add);
        check(notes.size() == lines.length);
        for (int i = 0; i < lines.length; ++i) check(notes.get(i).startsWith("models.tsv 第 " + lines[i] + " 行"));
        return catalog;
    }

    public static void main(String[] args) throws Exception {
        Path dir = Files.createTempDirectory(Path.of("build"), "catalog-check-");
        Path file = dir.resolve("models.tsv");
        try {
            List<String> notes = new ArrayList<>();
            Catalog c = Catalog.load(file, notes::add);
            check(c.size() == 3 && notes.isEmpty());
            check(c.ids().equals(List.of("courier", "manta", "lantern")));
            check(c.get(0).sprite().equals(Key.key("modelui:item/courier")) && c.get(1).name().equals("星潮鳐")
                && c.get(2).itemModel().equals(Key.key("modelui:lantern")));
            check(c.step(0,-1) == 2 && c.step(2,1) == 0 && c.get(-1).id().equals("lantern"));
            check(c.find("Manta") == 1 && c.find("unknown") == -1 && c.counter(2).equals("3 / 3"));

            c = load(file, "\uFEFFa-1\t晴空\tmodelui:item/a-1\r\n# comment\r\n\nB.2\t一二三四五六七八九十\tmodelui:item/b.2\r\n" +
                "bad\tcolumn\nfoo\t\tmodelui:item/foo\nY\t坏贴图\tmodelui:font/y\nrepeat\t重复贴图\tmodelui:item/a-1\n" +
                "A-1\t重复ID\tmodelui:item/a-2\nupper\t大写\tmodelui:item/Upper\nx\t列过多\tmodelui:item/x\ta\t1\t2\t3\t4\n" +
                "repeat\t恢复\tmodelui:item/repeat\n", notes, 5, 6, 7, 8, 9, 10, 11);
            check(c.ids().equals(List.of("a-1", "B.2", "repeat")));
            check(c.get(1).itemModel().asString().equals("modelui:b.2") && c.get(1).shortName().equals("一二三四五六七八…"));

            // v4 lists name code points. Every notation is recognized and explained.
            c = load(file, "one\t甲\tE100\ntwo\t乙\tU+E101\nthree\t丙\t0xf0100\nfour\t丁\tmodelui:item/four\n", notes, 1, 2, 3);
            check(c.ids().equals(List.of("four")) && notes.stream().allMatch(n -> n.contains("旧版字形码位")));
            check(c.step(0, 1) == 0 && c.step(0, -1) == 0);
            Files.writeString(file, "one\t甲\tE100\n");
            notes.clear();
            check(Catalog.load(file, notes::add).size() == 3 && notes.size() == 2 && notes.get(1).contains("内置模型清单"));

            c = load(file, "walker\t行者\tmodelui:item/walker\tidle, walk ,,animation.run fast\t2.5\n" +
                "plain\t空列\tmodelui:item/plain\t \t\nno\t零高\tmodelui:item/no\tidle\t0\n" +
                "nan\t坏高度\tmodelui:item/nan\t\tNaN\nmany\t多动作\tmodelui:item/many\t" + "m,".repeat(20) + "\n" +
                "#outfit\tcape\t披风\tE300\n#outfit\tbad\t越界\tE340\n#outfit\tCape\t重复\tE301\n" +
                "#outfit\tsame\t重码\te300\n#outfit\thood\t兜帽\tU+E33F\n#outfit\tnew\t贴图\tmodelui:item/new\n",
                notes, 3, 4, 5, 7, 8, 9, 11);
            Catalog.Model walker = c.get(0);
            check(walker.clips().equals(List.of("idle", "walk", "2", "animation.run fast")) && walker.blocks() == 2.5);
            check(walker.clip("WALK") == 1 && walker.clip("3") == 3 && walker.clip("4") == -1 && walker.clip("run") == -1);
            Catalog.Model plain = c.get(1);
            check(plain.clips().isEmpty() && plain.blocks() == 0 && plain.clip("15") == 15 && plain.clip("16") == -1);
            check(c.ids().equals(List.of("walker", "plain", "many")) && c.get(2).clips().size() == WorldTag.CLIPS);
            check(c.outfitIds().equals(List.of("none", "cape", "hood")) && c.outfit(2).point() == 0xE33F
                && c.outfit(1).glyph().equals("\uE300") && c.findOutfit("CAPE") == 1 && c.looks() == 3);

            c = load(file, "timed\t计时\tmodelui:item/timed\tidle,run\t1\t2.5,0.4\tloop,hold\n", notes);
            check(c.get(0).motions().equals(List.of(new Catalog.Motion(2.5, "loop"), new Catalog.Motion(.4, "hold"))));

            var many = new StringBuilder();
            for (int i = 0; i < 500; ++i) many.append("m").append(i).append("\t模型\tmodelui:item/m").append(i).append('\n');
            c = load(file, many.toString(), notes);
            check(c.size() == 500 && c.find("m499") == 499 && GridLayout.pages(c.size()) == 84);

            Files.writeString(file, "# blank\n");
            check(Catalog.load(file, notes::add).size() == 3);
            Files.write(file, new byte[]{(byte) 0x80});
            check(Catalog.load(file, notes::add).size() == 3);
            System.out.println(cases + " catalog checks passed");
        } finally {
            Files.deleteIfExists(file);
            Files.delete(dir);
        }
    }
}
