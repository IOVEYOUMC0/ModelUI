package lab.modelui;

import io.papermc.paper.dialog.Dialog;
import io.papermc.paper.registry.data.dialog.ActionButton;
import io.papermc.paper.registry.data.dialog.DialogBase;
import io.papermc.paper.registry.data.dialog.action.DialogAction;
import io.papermc.paper.registry.data.dialog.body.DialogBody;
import io.papermc.paper.registry.data.dialog.type.DialogType;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.ShadowColor;
import net.kyori.adventure.text.format.TextColor;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.text.object.ObjectContents;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;

final class PreviewViews {
    static final TextColor COPPER = TextColor.color(0xFFC78D);
    static final TextColor MINT = TextColor.color(0x9CE2D2);
    static final String NAMESPACE = "modelui";
    // Carrier types stored in the red channel.
    static final int CHEST = 1, DIALOG = 2, GRID = 3, CARD = 4, BARE = 5;
    private static final Key ITEMS = Key.key("minecraft", "items");

    private PreviewViews() {}

    enum View {
        MENU, CHEST, GRID, DIALOG, PLAYER, WARDROBE, EXIT;
        boolean player() { return this == PLAYER || this == WARDROBE; }
    }

    // A visit can move between models and outfits many times. Their indices
    // belong to different catalogs, even when both happen to contain three rows.
    // The clip belongs to the model and is only shown by the chest and the dialog.
    record Target(View view, int model, int outfit, Wardrobe.Look look, int clip) {
        Target(View view, int index) {
            this(view, view.player() ? 0 : index, view.player() ? index : 0, null, 0);
        }

        int index() { return view.player() ? outfit : model; }
        Target open(View next) { return new Target(next, model, outfit, look, clip); }
        Target select(int next) { return new Target(view, next, outfit, look, next == model ? clip : 0); }
        Target wear(int next) { return new Target(view, model, next, look, clip); }
        Target pose(Wardrobe.Look next) { return new Target(view, model, outfit, next, clip); }
        Target play(int next) { return new Target(view, model, outfit, look, next); }
    }

    enum Action {
        PREVIOUS(46, "prev"), SWITCH(48, "chest"), GRID(49, "grid"), EXIT(50, "close"), NEXT(52, "next"),
        TRY_ON(51, "try"), OPEN_DIALOG(-1, "dialog"), OPEN_WARDROBE(-1, "wardrobe"),
        MENU(-1, "menu"), POSE(-1, "pose"), TURN(-1, "turn"), ARMS(-1, "arms"), CLEAR(-1, "clear"),
        CAMERA(-1, "camera"), BACK(-1, "back"), SLIDE(-1, "slide"), PRECISION(-1, "precision"),
        RESET_SLIDER(-1, "reset_slider"), ZOOM(-1, "zoom"), TURN_WHEEL(-1, "turn_wheel"), ORBIT(-1, "orbit");

        final int slot;
        final String id;

        Action(int slot, String id) {
            this.slot = slot;
            this.id = id;
        }

        static Action atSlot(int slot) {
            if (slot < 0) return null;
            for (Action action : values()) if (action.slot == slot) return action;
            return null;
        }

        Target target(Catalog catalog, Target current) {
            if (current.view().player()) return Wardrobe.next(catalog, current, this);
            return switch (this) {
                case PREVIOUS -> current.select(catalog.step(current.model(), -1));
                case NEXT -> current.select(catalog.step(current.model(), 1));
                case SWITCH -> current.open(current.view() == View.CHEST ? View.DIALOG : View.CHEST);
                case GRID -> current.open(View.GRID);
                case EXIT -> current.open(View.EXIT);
                case OPEN_DIALOG -> current.open(View.DIALOG);
                case OPEN_WARDROBE -> current.open(View.WARDROBE)
                    .wear(current.look() == null && catalog.looks() > 1 ? 1 : current.outfit());
                case MENU -> current.open(View.MENU);
                case TRY_ON -> current.open(View.PLAYER);
                default -> null;
            };
        }
    }

    static Component glyph(String font, String value) {
        return Component.text(value, NamedTextColor.WHITE)
            .font(Key.key(NAMESPACE, font)).shadowColor(ShadowColor.none())
            .decoration(TextDecoration.ITALIC, false).decoration(TextDecoration.BOLD, false);
    }

    /** Any pixel offset up to 2047, composed of the binary steps of the space font. */
    static Component space(int px) {
        int size = Math.abs(px);
        if (size > 2047) throw new IllegalArgumentException("space " + px);
        var steps = new StringBuilder();
        for (int k = 0; k <= 10; ++k) if ((size >> k & 1) != 0) steps.append((char) ((px < 0 ? 0xE210 : 0xE200) + k));
        return glyph("space", steps.toString());
    }

    /** Green holds the clip number, for the grid its cell flags. */
    static TextColor tag(int carrier, int bits) { return TextColor.color(carrier, bits, 0); }

    // Natively an 8x8 picture with an 8px advance and its top 1px above the line.
    // The shader moves the quad to the rectangle of its tag, the advance stays.
    static Component sprite(Catalog.Model model, TextColor tag) {
        return Component.object(ObjectContents.sprite(ITEMS, model.sprite()))
            .color(tag).shadowColor(ShadowColor.none())
            .decoration(TextDecoration.ITALIC, false).decoration(TextDecoration.BOLD, false);
    }

    // Text picking knows native bounds only. A transparent glyph of the drawn size
    // takes the pointer, the sprite is drawn over it. The line advances size + 1.
    private static Component picture(Catalog.Model model, int carrier, int clip, ClickEvent<?> click, HoverEvent<?> hover) {
        int size = carrier == CARD ? 54 : 90;
        return Component.empty()
            .append(glyph("controls", carrier == CARD ? "\uE114" : "\uE113").clickEvent(click).hoverEvent(hover))
            .append(space(-size - 1)).append(sprite(model, tag(carrier, clip))).append(space(size + 1 - 8));
    }

    static Component chestTitle(Catalog.Model model, int clip, String counter) {
        // The 162px panel starts 36px left of the carrier, 1px left of the title.
        return Component.empty().append(space(35)).append(sprite(model, tag(CHEST, clip))).append(space(-43))
            .append(Component.text(model.shortName(), TextColor.color(0x643F26)))
            .append(Component.text("  ·  " + counter, TextColor.color(0x355B5A)));
    }

    static ItemStack button(Material material, String label, TextColor color) {
        ItemStack stack = ItemStack.of(material);
        stack.editMeta(meta -> meta.itemName(Component.text(label, color)
            .decoration(TextDecoration.ITALIC, false)));
        return stack;
    }

    abstract static class Menu implements InventoryHolder {
        final Inventory inventory;
        final UUID owner;
        final Target target;
        boolean pending;

        Menu(UUID owner, Target target, int size, Component title) {
            this.owner = owner;
            this.target = target;
            inventory = Bukkit.createInventory(this, size, title);
        }

        abstract Target click(Catalog catalog, int slot, ClickType click);

        @Override public Inventory getInventory() {
            return inventory;
        }
    }

    static final class Chest extends Menu {
        Chest(UUID owner, Catalog models, Target target) {
            super(owner, target, 54, chestTitle(models.get(target.model()), target.clip(), models.counter(target.model())));
            int index = target.model();
            inventory.setItem(Action.PREVIOUS.slot, button(Material.ARROW, "上一款  ·  " + models.get(index - 1).shortName(), COPPER));
            inventory.setItem(Action.SWITCH.slot, button(Material.WRITABLE_BOOK, "切换到对话框", MINT));
            inventory.setItem(Action.GRID.slot, button(Material.COMPASS, "返回模型图鉴", MINT));
            inventory.setItem(Action.EXIT.slot, button(Material.BARRIER, "关闭预览", NamedTextColor.GRAY));
            inventory.setItem(Action.TRY_ON.slot, button(Material.LEATHER_CHESTPLATE, "打开试衣间", MINT));
            inventory.setItem(Action.NEXT.slot, button(Material.SPECTRAL_ARROW, "下一款  ·  " + models.get(index + 1).shortName(), COPPER));
        }

        @Override Target click(Catalog catalog, int slot, ClickType click) {
            Action action = click == ClickType.LEFT ? Action.atSlot(slot) : null;
            return action == null ? null : action.target(catalog, target);
        }
    }

    static final class Grid extends Menu {
        Grid(UUID owner, Catalog models, Target target) {
            super(owner, target, 45, GridTitle.build(models, target.model()));
            int index = target.model();
            if (GridLayout.pages(models.size()) > 1) {
                inventory.setItem(GridLayout.PREVIOUS, button(Material.ARROW, "上一页", COPPER));
                inventory.setItem(GridLayout.NEXT, button(Material.SPECTRAL_ARROW, "下一页", COPPER));
            }
            inventory.setItem(GridLayout.CHEST, button(Material.WRITABLE_BOOK, "单款预览  ·  " + models.get(index).shortName(), MINT));
            inventory.setItem(GridLayout.PLAYER, button(Material.LEATHER_CHESTPLATE, "打开试衣间", MINT));
            inventory.setItem(GridLayout.EXIT, button(Material.BARRIER, "关闭图鉴", NamedTextColor.GRAY));
        }

        @Override Target click(Catalog catalog, int slot, ClickType click) {
            return GridLayout.click(target, catalog.size(), slot, click);
        }
    }

    // A new prefix per opening prevents late clicks, even on the same model.
    static final class Page {
        private final Target target;
        private final String prefix = "page/" + UUID.randomUUID() + "/";
        private final EnumSet<Action> bound = EnumSet.noneOf(Action.class);
        private final Map<String, PreviewCamera> marks = new HashMap<>();
        private final PreviewSlider slider;

        Page(Target target) { this(target, null); }
        Page(Target target, PreviewSlider slider) { this.target = target; this.slider = slider; }
        Target target() { return target; }
        PreviewSlider slider() { return slider; }
        int index() { return target.index(); }

        // Buttons and model pictures share the exact same set of allowed actions.
        Key bind(Action action) {
            bound.add(action);
            return Key.key(NAMESPACE, prefix + action.id);
        }

        Key bindMark(int value, PreviewCamera selected) {
            String key = prefix + "mark/" + value;
            marks.put(key, selected);
            return Key.key(NAMESPACE, key);
        }

        PreviewCamera mark(String value) { return marks.get(value); }

        Key bindContinuation(int phase, PreviewCamera selected) {
            String key = prefix + "continue/" + phase;
            marks.put(key, selected);
            return Key.key(NAMESPACE, key);
        }

        boolean continues(String value) { return value.startsWith(prefix + "continue/") && marks.containsKey(value); }

        Action action(String value) {
            if (!value.startsWith(prefix)) return null;
            String id = value.substring(prefix.length());
            for (Action action : bound) if (action.id.equals(id)) return action;
            return null;
        }

        ActionButton button(String label, TextColor color, Action action) {
            return button(label, color, action, null);
        }

        ActionButton button(String label, TextColor color, Action action, Component tooltip) {
            var button = ActionButton.builder(Component.text(label, color))
                .width((slider == null && target.view() == View.DIALOG) || action == Action.EXIT || action == Action.BACK ? 110 : 82)
                .action(DialogAction.customClick(bind(action), null));
            if (tooltip != null) button.tooltip(tooltip);
            return button.build();
        }
    }

    static Dialog screen(Page page, String title, Component body, int columns, List<ActionButton> buttons) {
        DialogBase base = DialogBase.builder(Component.text(title, COPPER))
            .pause(false).canCloseWithEscape(true)
            .afterAction(DialogBase.DialogAfterAction.NONE)
            .body(List.of(DialogBody.plainMessage(body, 260))).build();
        ActionButton exit = page.button("关闭预览", NamedTextColor.WHITE, Action.EXIT);
        return Dialog.create(f -> f.empty().base(base)
            .type(DialogType.multiAction(buttons).columns(columns).exitAction(exit).build()));
    }

    private static Component hint(Catalog.Model model, String verb) {
        return Component.text(model.name(), COPPER)
            .append(Component.text("\n" + verb, MINT));
    }

    private static Component sideCard(Page page, Catalog.Model model, Action action, String verb) {
        return picture(model, CARD, 0, ClickEvent.custom(page.bind(action)), HoverEvent.showText(hint(model, verb)));
    }

    // 54 + 18 + 90 + 18 + 54 pixels, plus one trailing pixel of bitmap tracking.
    // Only the picture areas carry events. Gutters and the caption stay inert.
    static Component carousel(Catalog catalog, Page page) {
        int at = page.index();
        Component gap = space(17);
        var row = Component.text();
        if (catalog.size() > 2) {
            row.append(sideCard(page, catalog.get(at - 1), Action.PREVIOUS, "切换到上一款")).append(gap);
        }
        row.append(picture(catalog.get(at), DIALOG, 0, ClickEvent.custom(page.bind(Action.OPEN_DIALOG)), null));
        if (catalog.size() > 1) {
            row.append(gap).append(sideCard(page, catalog.get(at + 1), Action.NEXT, "切换到下一款"));
        }
        return row.append(Component.text("\n".repeat(11) + catalog.get(at).shortName(), COPPER))
            .append(Component.text("  ·  " + catalog.counter(at) + "  ·  点大图看详情", MINT)).build();
    }

    static Component detail(Catalog catalog, Page page) {
        ClickEvent<?> drag = ClickEvent.custom(page.bind(Action.SLIDE));
        return Component.empty().append(picture(catalog.get(page.index()), DIALOG, page.target().clip(), drag, null))
            .append(Component.text("\n".repeat(11) + catalog.counter(page.index()) + "  ·  ", MINT))
            .append(Component.text("点图开滑条", COPPER).clickEvent(drag))
            .append(Component.text("  ·  滚轮缩放", MINT).clickEvent(ClickEvent.custom(page.bind(Action.CAMERA))));
    }

    static Dialog dialog(Catalog catalog, Page page) {
        int index = page.index();
        List<ActionButton> buttons = List.of(
            page.button("上一款", COPPER, Action.PREVIOUS, hint(catalog.get(index - 1), "查看上一款")),
            page.button("下一款", COPPER, Action.NEXT, hint(catalog.get(index + 1), "查看下一款")),
            page.button("切换到箱子", MINT, Action.SWITCH),
            page.button("返回模型图鉴", MINT, Action.GRID),
            page.button("打开试衣间", MINT, Action.TRY_ON),
            page.button("模型中心", MINT, Action.MENU)
        );
        return screen(page, catalog.get(index).name(), detail(catalog, page), 2, buttons);
    }

    static Dialog menu(org.bukkit.entity.Player player, Catalog catalog, Page page) {
        int index = page.index();
        Target fitting = Action.OPEN_WARDROBE.target(catalog, page.target());
        Wardrobe.Look look = Wardrobe.resolve(player, fitting).look();
        List<ActionButton> buttons = List.of(
            page.button("上一款", COPPER, Action.PREVIOUS, hint(catalog.get(index - 1), "切换到上一款")),
            page.button("模型详情", COPPER, Action.OPEN_DIALOG, hint(catalog.get(index), "查看单款预览")),
            page.button("下一款", COPPER, Action.NEXT, hint(catalog.get(index + 1), "切换到下一款")),
            page.button("玩家预览", MINT, Action.TRY_ON, Wardrobe.tooltip(player, catalog.outfit(page.target().outfit()), look)),
            page.button("试衣间", MINT, Action.OPEN_WARDROBE, Wardrobe.tooltip(player, catalog.outfit(fitting.outfit()), look)),
            page.button("模型图鉴", MINT, Action.GRID, Component.text("在图鉴中定位当前模型", MINT))
        );
        return screen(page, "模型中心", carousel(catalog, page), 3, buttons);
    }
}
