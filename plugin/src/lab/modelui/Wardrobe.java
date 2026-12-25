package lab.modelui;

import static lab.modelui.PreviewViews.COPPER;
import static lab.modelui.PreviewViews.MINT;
import static lab.modelui.PreviewViews.button;
import static lab.modelui.PreviewViews.glyph;

import io.papermc.paper.dialog.Dialog;
import io.papermc.paper.registry.data.dialog.ActionButton;
import java.util.List;
import lab.modelui.PreviewViews.Action;
import lab.modelui.PreviewViews.Page;
import lab.modelui.PreviewViews.Target;
import lab.modelui.PreviewViews.View;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.ShadowColor;
import net.kyori.adventure.text.format.TextColor;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.text.object.ObjectContents;
import net.kyori.adventure.text.object.PlayerHeadObjectContents;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.profile.PlayerTextures;

/** Transient, per-screen outfit state. Never writes armor, skin or inventory contents to the player. */
final class Wardrobe {
    private Wardrobe() {}

    private static final List<String> POSES = List.of("待机", "行走", "挥手");
    private static final List<String> VIEWS = List.of("斜前", "正面", "侧面", "背面", "旋转");

    record Look(int pose, int angle, boolean slim) {
        String arms() { return slim ? "细臂" : "宽臂"; }
        String motion() { return POSES.get(pose); }
        String facing() { return VIEWS.get(angle); }

        TextColor marker(boolean chest) {
            // gui_vertex.glsl reads bits 0..1 pose, 2..4 camera, 5 slim, 6 chest.
            return TextColor.color(0x29D480 | pose | (angle << 2) | (slim ? 32 : 0) | (chest ? 64 : 0));
        }
    }

    static Target resolve(Player player, Target target) {
        if (target.look() != null) return target;
        boolean slim = player.getPlayerProfile().getTextures().getSkinModel() == PlayerTextures.SkinModel.SLIM;
        return target.pose(new Look(0, 0, slim));
    }

    static Target next(Catalog catalog, Target current, Action action) {
        Look look = current.look();
        int at = current.index();
        View view = current.view();
        return switch (action) {
            case PREVIOUS -> current.wear(Math.floorMod(at - 1, catalog.looks()));
            case NEXT -> current.wear((at + 1) % catalog.looks());
            case CLEAR -> current.wear(0);
            case SWITCH -> current.open(view == View.PLAYER ? View.WARDROBE : View.PLAYER);
            case POSE -> current.pose(new Look((look.pose + 1) % POSES.size(), look.angle, look.slim));
            case TURN -> current.pose(new Look(look.pose, (look.angle + 1) % VIEWS.size(), look.slim));
            case ARMS -> current.pose(new Look(look.pose, look.angle, !look.slim));
            case GRID -> current.open(View.GRID);
            case MENU -> current.open(View.MENU);
            case EXIT -> current.open(View.EXIT);
            default -> null;
        };
    }

    static Component portrait(PlayerHeadObjectContents.SkinSource source, Catalog.Outfit outfit, Look look, boolean chest) {
        return portrait(source, outfit, look.marker(chest));
    }

    static Component portrait(PlayerHeadObjectContents.SkinSource source, Catalog.Outfit outfit, TextColor tag) {
        // skin(source) also applies the hat preference. Force a single 8px quad
        // after that: the shader already samples the whole second skin layer.
        Component head = Component.object(ObjectContents.playerHead().skin(source).hat(false).build())
            .color(tag).shadowColor(ShadowColor.none())
            .decoration(TextDecoration.ITALIC, false).decoration(TextDecoration.BOLD, false);
        Component body = Component.empty().append(head);
        if (outfit.point() != 0) {
            // Rewind the 8px player advance. The bitmap advances 8+1, so cancel tracking.
            body = body.append(glyph("space", "\uE107"))
                .append(glyph("wardrobe", outfit.glyph()).color(tag))
                .append(glyph("space", "\uE103"));
        }
        return body;
    }

    static Component tooltip(PlayerHeadObjectContents.SkinSource source, Catalog.Outfit outfit, Look look) {
        Component pad = glyph("space", "\uE10D");
        return Component.empty().append(pad).append(portrait(source, outfit, look, false)).append(pad)
            .append(Component.text("\n".repeat(12) + outfit.shortName() + "  ·  " + look.motion(), COPPER));
    }

    private static Component title(Player player, Catalog.Outfit outfit, Look look) {
        return Component.empty().append(glyph("space", "\uE108"))
            .append(portrait(player, outfit, look, true)).append(glyph("space", "\uE109"))
            .append(Component.text(outfit.shortName(), TextColor.color(0x643F26)))
            .append(Component.text("  " + look.motion() + " · " + look.facing() + " · " + look.arms(),
                TextColor.color(0x355B5A)));
    }

    static final class Chest extends PreviewViews.Menu {
        Chest(Player player, Catalog catalog, Target target) {
            super(player.getUniqueId(), target, 54, title(player, catalog.outfit(target.outfit()), target.look()));
            int index = target.outfit();
            Look look = target.look();
            inventory.setItem(45, button(Material.LEATHER_CHESTPLATE, "还原皮肤", MINT));
            inventory.setItem(46, button(Material.ARROW, "上一套  ·  " + catalog.outfit(index - 1).shortName(), COPPER));
            inventory.setItem(47, button(Material.ARMOR_STAND, "动作  ·  " + look.motion(), MINT));
            inventory.setItem(48, button(Material.WRITABLE_BOOK, "切换到对话框", MINT));
            inventory.setItem(49, button(Material.COMPASS, "返回模型图鉴", MINT));
            inventory.setItem(50, button(Material.BARRIER, "关闭预览", NamedTextColor.GRAY));
            inventory.setItem(51, button(Material.ENDER_EYE, "视角  ·  " + look.facing(), MINT));
            inventory.setItem(52, button(Material.SPECTRAL_ARROW, "下一套  ·  " + catalog.outfit(index + 1).shortName(), COPPER));
            inventory.setItem(53, button(Material.STICK, "切换臂型  ·  " + look.arms(), MINT));
        }

        @Override Target click(Catalog catalog, int slot, ClickType click) {
            if (click != ClickType.LEFT || slot < 45 || slot > 53) return null;
            Action action = switch (slot) {
                case 45 -> Action.CLEAR;
                case 47 -> Action.POSE;
                case 51 -> Action.TURN;
                case 53 -> Action.ARMS;
                default -> Action.atSlot(slot);
            };
            return next(catalog, target, action);
        }
    }

    private static Component jewel(Page page, Action action, String tip) {
        return glyph("controls", "\uE110").clickEvent(ClickEvent.custom(page.bind(action)))
            .hoverEvent(HoverEvent.showText(Component.text(tip, COPPER)));
    }

    static Component preview(PlayerHeadObjectContents.SkinSource player, Catalog catalog, Page page) {
        Look look = page.target().look();
        Catalog.Outfit outfit = catalog.outfit(page.index());
        ClickEvent drag = ClickEvent.custom(page.bind(Action.SLIDE));
        Component gap = glyph("space", "\uE10E");
        // The shader expands the 8px player object. Keep its native advance
        // unchanged and put the three hitboxes on the line immediately below.
        return portrait(player, outfit, look, false).append(Component.newline())
            .append(jewel(page, Action.PREVIOUS, "上一套  ·  " + catalog.outfit(page.index() - 1).shortName()))
            .append(gap).append(glyph("controls", "\uE111").clickEvent(drag)).append(gap)
            .append(jewel(page, Action.NEXT, "下一套  ·  " + catalog.outfit(page.index() + 1).shortName()))
            .append(Component.text("\n".repeat(12) + outfit.shortName() + "  ·  ", MINT))
            .append(Component.text("点图开滑条", COPPER).clickEvent(drag))
            .append(Component.text("  ·  滚轮缩放", MINT).clickEvent(ClickEvent.custom(page.bind(Action.CAMERA))));
    }

    static Dialog dialog(Player player, Catalog catalog, Page page) {
        Look look = page.target().look();
        Component body = preview(player, catalog, page);
        List<ActionButton> buttons = List.of(
            page.button("上一套", COPPER, Action.PREVIOUS),
            page.button("还原皮肤", MINT, Action.CLEAR),
            page.button("下一套", COPPER, Action.NEXT),
            page.button("动作 · " + look.motion(), MINT, Action.POSE),
            page.button("视角 · " + look.facing(), MINT, Action.TURN),
            page.button("臂型 · " + look.arms(), MINT, Action.ARMS),
            page.button("切换到箱子", MINT, Action.SWITCH),
            page.button("返回模型图鉴", MINT, Action.GRID),
            page.button("模型中心", MINT, Action.MENU)
        );
        return PreviewViews.screen(page, "试衣间", body, 3, buttons);
    }
}
