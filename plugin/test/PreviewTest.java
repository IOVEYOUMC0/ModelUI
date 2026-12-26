package lab.modelui;

import lab.modelui.PreviewViews.Action;
import lab.modelui.PreviewViews.Page;
import lab.modelui.PreviewViews.Target;
import lab.modelui.PreviewViews.View;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.ObjectComponent;
import net.kyori.adventure.text.TextComponent;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.format.ShadowColor;
import net.kyori.adventure.text.format.Style;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.text.object.PlayerHeadObjectContents;
import net.kyori.adventure.text.object.SpriteObjectContents;
import org.bukkit.event.inventory.ClickType;

public final class PreviewTest {
    private static int cases;

    private static void check(boolean value, String label) {
        if (!value) throw new AssertionError(label);
        ++cases;
    }

    // The named steps and control glyphs of the pack. A step the pack lacks would draw a box.
    // Ordinary text counts 6px per character.
    private static final Map<Integer, Integer> STEPS = Map.ofEntries(
        Map.entry(0xE103, -1), Map.entry(0xE107, -8), Map.entry(0xE108, 76), Map.entry(0xE109, -84),
        Map.entry(0xE10D, 58), Map.entry(0xE10E, 5));
    // width, height, ascent
    private static final Map<Integer, int[]> CONTROLS = Map.of(0xE110, new int[]{20, 20, -32}, 0xE111, new int[]{64, 96, 6},
        0xE113, new int[]{90, 90, 7}, 0xE114, new int[]{54, 54, -11},
        0xE115, new int[]{12, 12, 7}, 0xE117, new int[]{12, 12, 7}, 0xE119, new int[]{12, 12, 7},
        0xE11A, new int[]{12, 12, 7});

    private record Rect(int x0, int y0, int x1, int y1) {
        // A bitmap glyph has its top at 7 - ascent below the line.
        static Rect bitmap(int x, int width, int height, int ascent) { return new Rect(x, 7 - ascent, x + width, 7 - ascent + height); }
        Rect grow(int dx, int dy, int down) { return new Rect(x0 - dx, y0 - dy + down, x1 + dx, y1 + dy + down); }
    }

    private record Cell(int line, int x, int advance, Component source, Style style, String text) {
        boolean sprite() { return source instanceof ObjectComponent object && object.contents() instanceof SpriteObjectContents; }
        Key name() { return ((SpriteObjectContents) ((ObjectComponent) source).contents()).sprite(); }
        boolean control() { return style.font() != null && style.font().value().equals("controls"); }

        // Section 3 of the contract, relative to a carrier 1px above the line.
        Rect rect() {
            if (control()) {
                int[] c = CONTROLS.get((int) text.charAt(0));
                return Rect.bitmap(x, c[0], c[1], c[2]);
            }
            int bits = style.color().green(), row = (bits & 4) != 0 ? 36 : 0;
            return switch (style.color().red()) {
                case 1 -> new Rect(x - 36, 11, x + 126, 101);
                case 2, 5 -> new Rect(x, 0, x + 90, 90);
                case 3 -> (bits & 1) != 0 ? new Rect(x, 11, x + 54, 83) : new Rect(x, 11 + row, x + 36, 47 + row);
                case 4 -> new Rect(x, 18, x + 54, 72);
                default -> throw new AssertionError("carrier " + style.color());
            };
        }
    }

    // Cells in reading order. The last one is empty and holds the pen position of each line.
    private static final class Layout {
        final List<Cell> cells = new ArrayList<>();
        int line, x;

        Layout(Component root) { walk(root, Style.empty()); }

        private void walk(Component part, Style parent) {
            Style style = part.style().merge(parent, Style.Merge.Strategy.IF_ABSENT_ON_TARGET);
            if (part instanceof ObjectComponent) put(8, part, style, "");
            else for (String text = ((TextComponent) part).content(); !text.isEmpty(); ) {
                String font = style.font() == null ? "" : style.font().value();
                int cut = text.indexOf('\n');
                if (cut == 0) {
                    ++line;
                    x = 0;
                    text = text.substring(1);
                    continue;
                }
                String run = font.equals("controls") ? text.substring(0, 1) : cut < 0 ? text : text.substring(0, cut);
                put(switch (font) {
                    case "space" -> run.chars().map(PreviewTest::step).sum();
                    case "controls" -> CONTROLS.get((int) run.charAt(0))[0] + 1;
                    case "wardrobe" -> 9;
                    case "" -> 6 * run.length();
                    default -> throw new AssertionError("font " + font);
                }, part, style, run);
                text = text.substring(run.length());
            }
            for (Component child : part.children()) walk(child, style);
        }

        private void put(int advance, Component part, Style style, String text) {
            cells.add(new Cell(line, x, advance, part, style, text));
            x += advance;
        }

        List<Cell> sprites() { return cells.stream().filter(Cell::sprite).toList(); }
        List<Cell> controls() { return cells.stream().filter(Cell::control).toList(); }
        int end(int row) { return cells.stream().filter(c -> c.line() == row).mapToInt(c -> c.x() + c.advance()).reduce(0, (a, b) -> b); }
        Cell caption() { return cells.stream().filter(c -> c.style().font() == null && !c.sprite() && !c.text().isEmpty()).findFirst().orElseThrow(); }
    }

    private static int step(int c) {
        if (c >= 0xE200 && c <= 0xE20A) return 1 << (c - 0xE200);
        if (c >= 0xE210 && c <= 0xE21A) return -(1 << (c - 0xE210));
        Integer named = STEPS.get(c);
        if (named == null) throw new AssertionError("space font lacks U+" + Integer.toHexString(c));
        return named;
    }

    // Read the actual production font, even in a checkout with no generated packs.
    private static void steps() throws Exception {
        try(var input=PreviewTest.class.getResourceAsStream("/modelui/controls/space.json")) {
            var json=lab.modelui.composer.Json.parse(new String(input.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
            var providers=lab.modelui.compiler.Data.rows(lab.modelui.compiler.Data.obj(json),"providers");
            var found=new java.util.TreeMap<Integer,Integer>();
            lab.modelui.compiler.Data.sub(lab.modelui.compiler.Data.obj(providers.getFirst()),"advances").forEach((key,v)->{
                int code=key.codePointAt(0);
                if(code>=0xe100 && code<0xe120) found.put(code,((Number)v).intValue());
            });
            check(found.equals(STEPS),"space font of the pack "+found);
        }
    }

    private static void clean(Layout page, String label) {
        for (Cell cell : page.sprites()) {
            Style style = cell.style();
            check(style.shadowColor().equals(ShadowColor.none()) && style.decoration(TextDecoration.BOLD) == TextDecoration.State.FALSE
                && style.decoration(TextDecoration.ITALIC) == TextDecoration.State.FALSE, label + " sprite style");
            check(style.clickEvent() == null && style.hoverEvent() == null, label + " sprite is not a second click area");
        }
    }

    // Every number here comes from the bitmap fonts of the v4 pack: 72px at ascent -8 with the
    // 162x90 expansion, 90px at 7, 36px at -4 and 54px at -11, each with 1px of tracking.
    private static void rectangles(Catalog three) {
        for (int px : new int[]{0, 1, -1, 7, 35, -43, 46, -91, 1024, 2047, -2047}) {
            check(new Layout(PreviewViews.space(px)).x == px, "space " + px);
        }
        try {
            PreviewViews.space(2048);
            throw new AssertionError("space range");
        } catch (IllegalArgumentException expected) { ++cases; }

        Layout chest = new Layout(PreviewViews.chestTitle(three.get(1), 0, "2 / 3"));
        Cell panel = chest.sprites().getFirst();
        check(panel.rect().equals(Rect.bitmap(44, 72, 72, -8).grow(45, 9, 5)), "chest panel " + panel.rect());
        check(panel.name().equals(Key.key("modelui:item/b")) && panel.style().color().value() == 0x010000, "chest tag");
        check(chest.caption().x() == 0, "chest caption starts at the title");
        clean(chest, "chest");
        chest = new Layout(PreviewViews.chestTitle(three.get(1), 3, "2 / 3"));
        check(chest.sprites().getFirst().style().color().value() == 0x010300, "chest clip");
        chest = new Layout(PreviewViews.detail(three, new Page(new Target(View.DIALOG, 1).play(15))));
        check(chest.sprites().getFirst().style().color().value() == 0x020F00, "dialog clip");

        Layout detail = new Layout(PreviewViews.detail(three, new Page(new Target(View.DIALOG, 2))));
        check(detail.sprites().size() == 1 && detail.sprites().getFirst().rect().equals(Rect.bitmap(0, 90, 90, 7)), "dialog card");
        check(detail.controls().getFirst().rect().equals(detail.sprites().getFirst().rect()) && detail.end(0) == 91, "dialog area");
        check(detail.sprites().getFirst().style().color().value() == 0x020000 && detail.line == 11, "dialog tag and rows");
        clean(detail, "dialog");

        for (int count = 1; count <= 13; count += count == 1 ? 1 : 5) {
            for (int at = 0; at < count; ++at) {
                Layout grid = new Layout(GridTitle.build(models(count), at));
                List<Cell> cards = grid.sprites();
                check(cards.size() == 7 && cards.getFirst().style().color().value() == 0x030100
                    && cards.getFirst().name().equals(Key.key("modelui:item/m" + at)), "portrait");
                check(cards.getFirst().rect().equals(new Rect(-1, 11, 53, 83)), "portrait rectangle");
                for (int i = 0; i < 6; ++i) {
                    int id = GridLayout.start(at) + i;
                    int flags = (id >= count ? 8 : id == at ? 2 : 0) | (i < 3 ? 0 : 4);
                    Cell card = cards.get(i + 1);
                    check(card.style().color().value() == (3 << 16 | flags << 8), "cell flags " + at + "/" + i);
                    check(card.rect().equals(Rect.bitmap(53 + 36 * (i % 3), 36, 36, -4).grow(0, 0, i < 3 ? 0 : 36)), "cell rectangle " + i);
                    if (id < count) check(card.name().equals(Key.key("modelui:item/m" + id)), "cell picture " + i);
                }
                check(grid.caption().x() == 0, "grid caption");
                clean(grid, "grid");
            }
        }

        // The studio uses one fixed large carrier, five visible font icons and a restrained caption.
        PlayerHeadObjectContents.SkinSource skin = builder -> { };
        Wardrobe.Look look = new Wardrobe.Look(1, 0, false);
        for (Target target : List.of(new Target(View.DIALOG, 1), new Target(View.PLAYER, 0).pose(look), new Target(View.PLAYER, 1).pose(look))) {
            String label = target.view() + " " + target.outfit();
            for (boolean turn : new boolean[]{false, true}) {
                var lens = new PreviewCamera(turn, 3, 21);
                Page page = new Page(target, lens);
                Layout studio = new Layout(lens.body(skin, three, page));
                List<Cell> carriers = studio.cells.stream().filter(c -> c.source() instanceof ObjectComponent).toList();
                check(carriers.size() == 1 && studio.line == 12, label + " studio carrier");
                Cell model = carriers.getFirst();
                int arms = target.view().player() ? look.pose() << 5 | (look.slim() ? 128 : 0) : 0;
                check(model.style().color().value() == (44 << 16 | (128 | lens.angle()) << 8 | lens.zoom() | arms),
                    label + " studio tag");
                check(studio.controls().stream().map(Cell::x).toList().equals(List.of(83, 112, 141, 170)),
                    label + " studio toolbar positions");
                List<Action> actions = List.of(Action.YAW_LEFT, Action.ZOOM_OUT, Action.ZOOM_IN, Action.YAW_RIGHT);
                for (int i = 0; i < actions.size(); ++i) {
                    Cell icon = studio.controls().get(i);
                    check(icon.style().clickEvent().equals(ClickEvent.custom(page.bind(actions.get(i))))
                        && icon.style().hoverEvent() != null, label + " studio icon " + actions.get(i));
                }
                check(studio.caption().style().clickEvent() == null && studio.caption().style().hoverEvent() == null,
                    label + " studio caption is inert");

                clean(studio, label);
            }
        }
        Layout player = new Layout(Wardrobe.preview(skin, three, new Page(new Target(View.PLAYER, 1).pose(look))));
        check(player.end(0) == 8 && player.controls().size() == 3 && player.end(1) == 117, "player hit areas unchanged");
        check(player.cells.stream().filter(c -> "wardrobe".equals(c.style().font() == null ? "" : c.style().font().value()))
            .allMatch(c -> c.x() == 0 && c.text().equals("\uE300")), "clothes on the player");
    }

    private static Catalog models(int count) {
        try {
            Path file = Files.createTempFile(Path.of("build"), "grid-", ".tsv");
            try {
                var rows = new StringBuilder();
                for (int i = 0; i < count; ++i) rows.append("m").append(i).append("\t模型\tmodelui:item/m").append(i).append('\n');
                Files.writeString(file, rows);
                return Catalog.load(file, note -> { throw new AssertionError(note); });
            } finally { Files.delete(file); }
        } catch (java.io.IOException error) { throw new AssertionError(error); }
    }

    private static Target gridClick(int at, int size, int slot, ClickType click) {
        return GridLayout.click(new Target(View.GRID, at), size, slot, click);
    }

    private static void grid() {
        check(GridLayout.start(5) == 0 && GridLayout.start(6) == 6 && GridLayout.start(63) == 60, "page start");
        check(GridLayout.pages(1) == 1 && GridLayout.pages(6) == 1 && GridLayout.pages(7) == 2
                && GridLayout.pages(64) == 11, "page count");
        check(gridClick(2, 6, 37, ClickType.LEFT) == null
                && gridClick(2, 6, 43, ClickType.LEFT) == null, "single page arrows hidden");
        check(new Target(View.GRID, 12).equals(gridClick(4, 13, 37, ClickType.LEFT)), "previous wraps");
        check(new Target(View.GRID, 6).equals(gridClick(4, 13, 43, ClickType.LEFT)), "next page start");
        check(new Target(View.GRID, 0).equals(gridClick(12, 13, 43, ClickType.LEFT)), "next wraps");
        check(new Target(View.CHEST, 7).equals(gridClick(7, 13, 39, ClickType.LEFT)), "single chest");
        check(new Target(View.GRID, 7).open(View.PLAYER).equals(gridClick(7, 13, 40, ClickType.LEFT)), "try on");
        check(new Target(View.EXIT, 7).equals(gridClick(7, 13, 41, ClickType.LEFT)), "grid exit");

        int[][] rows = {
            {8,8,8, 6,6, 7,7, 8,8},
            {8,8,8, 6,6, 7,7, 8,8},
            {8,8,8, 9,9, 10,10, 11,11},
            {8,8,8, 9,9, 10,10, 11,11}
        };
        for (int slot = 0; slot < 36; slot++) {
            int picked = rows[slot / 9][slot % 9];
            Target left = gridClick(8, 13, slot, ClickType.LEFT);
            Target detail = new Target(View.DIALOG, picked);
            check(detail.equals(gridClick(8, 13, slot, ClickType.RIGHT)), "details at " + slot);
            if (slot % 9 < 3) check(detail.equals(left), "hero at " + slot);
            else if (picked == 8) check(left == null, "no refresh on reselect");
            else check(new Target(View.GRID, picked).equals(left), "select at " + slot);
        }
        for (int slot : new int[]{-999, -1, 5, 8, 36, 38, 42, 44, 45, 46, 47, 48, 49, 50, 52, 54, 80}) {
            check(gridClick(12, 13, slot, ClickType.LEFT) == null
                    && gridClick(12, 13, slot, ClickType.RIGHT) == null, "empty or outside at " + slot);
        }
        for (ClickType click : ClickType.values()) {
            if (click != ClickType.LEFT) check(gridClick(8, 13, 43, click) == null, "ignore nav " + click);
            if (click != ClickType.LEFT && click != ClickType.RIGHT) {
                check(gridClick(8, 13, 3, click) == null, "ignore thumbnail " + click);
            }
        }
    }

    private static void routes(Catalog catalog) {
        Target menu = new Target(View.MENU, 2);
        check(Action.NEXT.target(catalog, menu).equals(new Target(View.MENU, 0)), "menu wraps forward");
        check(Action.PREVIOUS.target(catalog, new Target(View.MENU, 0)).equals(menu), "menu wraps backward");
        Target detail = Action.OPEN_DIALOG.target(catalog, menu);
        check(detail.equals(new Target(View.DIALOG, 2)), "detail preserves selection");
        check(Action.MENU.target(catalog, detail).equals(menu), "detail returns to same model");
        Target playing = detail.play(2);
        check(Action.SWITCH.target(catalog, playing).equals(new Target(View.CHEST, 2).play(2)), "the clip survives the other view");
        check(Action.NEXT.target(catalog, playing).equals(new Target(View.DIALOG, 0)), "the next model starts with its own clip");
        check(Action.TRY_ON.target(catalog, menu).index() == 0, "first player visit shows skin");
        Target chest = Action.OPEN_WARDROBE.target(catalog, menu);
        check(chest.view() == View.WARDROBE && chest.index() == 1, "try on first outfit");
        Target player = Action.SWITCH.target(catalog, chest.pose(new Wardrobe.Look(0, 0, false)));
        player = Action.POSE.target(catalog, player);
        player = Action.TURN.target(catalog, player);
        player = Action.ARMS.target(catalog, player);
        check(player.view() == View.PLAYER && player.look().equals(new Wardrobe.Look(1, 1, true)), "pose updates");
        Target back = Action.MENU.target(catalog, player);
        check(back.index() == 2 && back.outfit() == 1, "no model/outfit index leak");
        check(Action.TRY_ON.target(catalog, back).equals(player), "resume player");
        Target grid = Action.GRID.target(catalog, player);
        check(grid.index() == 2 && grid.look().equals(player.look()), "return to matching grid");
        Target picked = GridLayout.click(grid, catalog.size(), 3, ClickType.LEFT);
        check(picked.index() == 0 && picked.outfit() == 1, "select another model in grid");
        Target throughChest = Action.SWITCH.target(catalog, GridLayout.click(picked, catalog.size(), 39, ClickType.LEFT));
        Target again = Action.OPEN_WARDROBE.target(catalog, Action.MENU.target(catalog, throughChest));
        check(again.model() == 0 && again.index() == 1 && again.look().equals(player.look()), "resume via chest");
        Target bare = Action.CLEAR.target(catalog, again);
        check(Action.OPEN_WARDROBE.target(catalog, Action.MENU.target(catalog, bare)).equals(bare), "remember unequipped");
        Target fromCommand = new Target(View.PLAYER, 1);
        check(Action.MENU.target(catalog, fromCommand).model() == 0, "no model history on direct command");
        check(Action.PREVIOUS.target(catalog, bare).index() == 1, "outfit wraps independently");
        check(Action.NEXT.target(catalog, again).index() == 0, "outfit returns to skin");
    }

    private static void carousel(Catalog catalog, int at, List<Action> actions) {
        Page page = new Page(new Target(View.MENU, at));
        Layout row = new Layout(PreviewViews.carousel(catalog, page));
        int seen = 0, x = 0;
        for (Cell child : row.cells) {
            if (child.style().clickEvent() == null) {
                check(child.style().hoverEvent() == null, "no tooltip on gaps, pictures or caption");
                continue;
            }
            Action action = actions.get(seen);
            Cell picture = row.sprites().get(seen++);
            boolean main = action == Action.OPEN_DIALOG;
            check(child.style().clickEvent().equals(ClickEvent.custom(page.bind(action))), "correct picture action " + action);
            check((child.style().hoverEvent() != null) == !main, "only side cards have tooltips " + action);
            int size = main ? 90 : 54;
            Rect old = Rect.bitmap(x, size, size, main ? 7 : -11);
            check(child.rect().equals(old) && picture.rect().equals(old), "picture rectangle " + action);
            check(picture.style().color().value() == (main ? 0x020000 : 0x040000), "picture carrier " + action);
            int offset = action == Action.PREVIOUS ? -1 : action == Action.NEXT ? 1 : 0;
            check(picture.name().equals(catalog.get(at + offset).sprite()), "picture id " + action);
            x += size + 1 + 17;
        }
        check(row.end(0) == x - 17 && row.sprites().size() == seen, "row advance");
        clean(row, "carousel");
        check(seen == actions.size(), "one card for each available model");
    }

    private static void camera(Catalog catalog) {
        Target model = new Target(View.DIALOG, 1);
        PreviewCamera start = PreviewCamera.start(model);
        int mid = PreviewCamera.CENTRE;
        check(start.zoomPhase() == mid && start.percent() == 100 && start.degrees() == 0, "studio start");
        PreviewCamera angle = start.axis(true).step(-1);
        check(angle.rotate() && angle.degrees() == 345 && angle.percent() == 100, "direct yaw wraps");
        PreviewCamera zoom = angle.axis(false).step(12);
        check(!zoom.rotate() && zoom.angle() == 23 && zoom.percent() == 220, "direct zoom reaches maximum");
        check(zoom.step(1).percent() == 220 && zoom.step(-32).percent() == 60, "zoom clamps");
        check(start.apply(Action.YAW_LEFT).equals(start.axis(true).step(-1))
            && start.apply(Action.ZOOM_IN).equals(start.axis(false).step(1))
            && start.apply(Action.TURN) == null, "direct action mapping");
        check(start.step(32).percent() == 220 && angle.step(24).equals(angle), "periods");
        var slim = new Wardrobe.Look(2, 3, true);
        check(PreviewCamera.start(new Target(View.PLAYER, 1).pose(slim)).angle() == 12, "player starts facing back");
    }

    private static void dialogs() throws Exception {
        Target detail = new Target(View.DIALOG, 1);
        Page page = new Page(detail);
        String next = page.bind(Action.NEXT).value();
        check(page.index() == 1 && next.startsWith("page/") && next.endsWith("/next"), "page key");
        check(page.action(next) == Action.NEXT, "registered action");
        check(page.action(next.replace("/next", "/arms")) == null, "known action absent from this page");
        check(page.action(next + "/extra") == null, "invalid route ignored");
        check(page.action("next") == null, "missing page key");
        Page reopened = new Page(detail);
        reopened.bind(Action.NEXT);
        check(reopened.action(next) == null, "late click after reopening");
        for (Action action : Action.values()) {
            check(page.action(page.bind(action).value()) == action, "unique action " + action);
        }

        Path file = Files.createTempFile(Path.of("build"), "menu-", ".tsv");
        try {
            String rows = "a\t甲\tmodelui:item/a\n";
            Files.writeString(file, rows);
            Catalog one = Catalog.load(file, note -> { throw new AssertionError(note); });
            carousel(one, 0, List.of(Action.OPEN_DIALOG));
            check(Action.OPEN_WARDROBE.target(one, new Target(View.MENU, 0)).outfit() == 0, "no outfits");
            rows += "b\t乙\tmodelui:item/b\n";
            Files.writeString(file, rows);
            carousel(Catalog.load(file, q -> {}), 1, List.of(Action.OPEN_DIALOG, Action.NEXT));
            Files.writeString(file, rows + "c\t丙\tmodelui:item/c\n#outfit\tcape\t披风\tE300\n");
            Catalog three = Catalog.load(file, note -> { throw new AssertionError(note); });
            for (int at = 0; at < 3; ++at) {
                carousel(three, at, List.of(Action.PREVIOUS, Action.OPEN_DIALOG, Action.NEXT));
            }
            routes(three);
            camera(three);
            rectangles(three);
        } finally {
            Files.deleteIfExists(file);
        }
    }

    public static void main(String[] args) throws Exception {
        steps();
        grid();
        check(Action.atSlot(46) == Action.PREVIOUS, "previous button");
        check(Action.atSlot(48) == Action.SWITCH, "switch button");
        check(Action.atSlot(49) == Action.GRID, "return to grid button");
        check(Action.atSlot(50) == Action.EXIT, "exit button");
        check(Action.atSlot(52) == Action.NEXT, "next button");
        check(Action.atSlot(47) == null && Action.atSlot(54) == null && Action.atSlot(-999) == null,
            "non-button clicks");

        dialogs();
        System.out.println(cases + " preview checks passed");
    }
}
