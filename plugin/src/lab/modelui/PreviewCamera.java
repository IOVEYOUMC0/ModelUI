package lab.modelui;

import static lab.modelui.PreviewViews.COPPER;
import static lab.modelui.PreviewViews.MINT;
import static lab.modelui.PreviewViews.glyph;
import static lab.modelui.PreviewViews.sprite;
import static lab.modelui.PreviewViews.space;

import io.papermc.paper.dialog.Dialog;
import io.papermc.paper.registry.data.dialog.DialogBase;
import io.papermc.paper.registry.data.dialog.body.DialogBody;
import io.papermc.paper.registry.data.dialog.type.DialogType;
import java.util.List;
import lab.modelui.PreviewViews.Action;
import lab.modelui.PreviewViews.Page;
import lab.modelui.PreviewViews.Target;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.format.TextColor;
import net.kyori.adventure.text.object.PlayerHeadObjectContents;

/** Persistent camera state used by the fixed studio and its direct font controls. */
record PreviewCamera(boolean rotate, int angle, int zoomPhase) {
    static final int CENTRE = 4;
    static final PreviewCamera DEFAULT = new PreviewCamera(false, 0, 4);

    PreviewCamera {
        if (angle < 0 || angle >= 24 || zoomPhase < 0 || zoomPhase >= 32) throw new IllegalArgumentException("camera value");
    }

    static PreviewCamera start(Target target) {
        if (!target.view().player()) return DEFAULT;
        int angle = switch (target.look().angle()) {
            case 0 -> 1;
            case 2 -> 6;
            case 3 -> 12;
            default -> 0;
        };
        return new PreviewCamera(false, angle, CENTRE);
    }

    // A round trip lets repeated button clicks move beyond either end without a larger zoom tag.
    private static int fold(int phase) { return 16 - Math.abs(16 - phase); }
    int zoom() { return fold(zoomPhase); }
    int percent() { return 60 + 10 * zoom(); }
    int degrees() { return 15 * angle; }
    PreviewCamera axis(boolean turn) { return new PreviewCamera(turn, angle, zoomPhase); }
    PreviewCamera step(int delta) {
        return rotate ? new PreviewCamera(true, Math.floorMod(angle + delta, 24), zoomPhase)
            : new PreviewCamera(false, angle, Math.floorMod(zoomPhase + delta, 32));
    }

    /** Direct studio buttons commit one discrete step without another confirmation screen. */
    PreviewCamera apply(Action action) {
        return switch (action) {
            case YAW_LEFT -> axis(true).step(-1);
            case YAW_RIGHT -> axis(true).step(1);
            case ZOOM_OUT -> axis(false).step(-1);
            case ZOOM_IN -> axis(false).step(1);
            default -> null;
        };
    }

    private static Component image(PlayerHeadObjectContents.SkinSource player, Catalog catalog, Target target, TextColor tag) {
        return target.view().player() ? Wardrobe.portrait(player, catalog.outfit(target.outfit()), tag)
            : sprite(catalog.get(target.model()), tag);
    }

    /** Tag 44 marks the one fixed studio carrier, including Wardrobe portraits inside a Dialog. */
    Component fixedGlyph(PlayerHeadObjectContents.SkinSource player, Catalog catalog, Target target) {
        Wardrobe.Look look = target.view().player() ? target.look() : null;
        int arms = look == null ? 0 : (look.pose() << 5) | (look.slim() ? 128 : 0);
        TextColor tag = TextColor.color(44, 128 | angle, zoom() | arms);
        return Component.empty().append(image(player, catalog, target, tag)).append(glyph("space", "\uE107"));
    }

    private static Component icon(Page page, String glyph, Action action, TextColor color, String tip) {
        return glyph("controls", glyph).color(color)
            .clickEvent(ClickEvent.custom(page.bind(action)))
            .hoverEvent(HoverEvent.showText(Component.text(tip, MINT)));
    }

    private static Component toolbar(Page page) {
        return Component.empty()
            .append(space(83))
            .append(icon(page, "\uE115", Action.YAW_LEFT, COPPER, "向左旋转 15°"))
            .append(space(16))
            .append(icon(page, "\uE119", Action.ZOOM_OUT, MINT, "缩小一档"))
            .append(space(16))
            .append(icon(page, "\uE11A", Action.ZOOM_IN, MINT, "放大一档"))
            .append(space(16))
            .append(icon(page, "\uE117", Action.YAW_RIGHT, COPPER, "向右旋转 15°"));
    }

    Component body(PlayerHeadObjectContents.SkinSource player, Catalog catalog, Page page) {
        Target target = page.target();
        return Component.empty()
            .append(fixedGlyph(player, catalog, target))
            .append(Component.text("\n".repeat(10)))
            .append(toolbar(page))
            .append(Component.text("\n\n直接点击图标调整视角  ·  每次旋转 15°", MINT));
    }

    Dialog dialog(PlayerHeadObjectContents.SkinSource player, Catalog catalog, Page page) {
        Target target = page.target();
        String name = (target.view().player() ? catalog.outfit(target.outfit()) : catalog.get(target.model())).shortName();
        Component title = Component.text(name + "  ·  " + degrees() + "°  ·  " + percent() + "%", COPPER)
            .append(Component.text("  模型工作室", MINT));
        Component body = body(player, catalog, page);
        DialogBase base = DialogBase.builder(title).pause(false).canCloseWithEscape(true)
            .afterAction(DialogBase.DialogAfterAction.NONE)
            .body(List.of(DialogBody.plainMessage(body, 260))).build();
        var reset = page.button("重置视角", COPPER, Action.CAMERA);
        var back = page.button("返回预览", MINT, Action.BACK);
        return Dialog.create(f -> f.empty().base(base)
            .type(DialogType.multiAction(List.of(reset)).columns(1).exitAction(back).build()));
    }
}
