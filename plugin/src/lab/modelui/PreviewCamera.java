package lab.modelui;

import static lab.modelui.PreviewViews.COPPER;
import static lab.modelui.PreviewViews.MINT;
import static lab.modelui.PreviewViews.glyph;
import static lab.modelui.PreviewViews.sprite;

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
import net.kyori.adventure.text.format.TextColor;
import net.kyori.adventure.text.object.PlayerHeadObjectContents;

/** The client scrolls a real, clickable ruler. Only a click commits a value. */
record PreviewCamera(boolean rotate, int angle, int zoomPhase) {
    static final int ROWS = 128;
    static final int CENTRE = 4;
    static final int STRIDE = 4;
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
        return new PreviewCamera(false, angle, 4);
    }

    // Preserve the descending side of the triangle when continuing or switching axes.
    private static int fold(int phase) { return 16 - Math.abs(16 - phase); }
    int zoom() { return fold(zoomPhase); }
    int percent() { return 60 + 10 * zoom(); }
    int degrees() { return 15 * angle; }
    PreviewCamera axis(boolean turn) { return new PreviewCamera(turn, angle, zoomPhase); }
    PreviewCamera step(int delta) {
        return rotate ? new PreviewCamera(true, Math.floorMod(angle + delta, 24), zoomPhase)
            : new PreviewCamera(false, angle, Math.floorMod(zoomPhase + delta, 32));
    }

    int phase(int row) {
        return Math.floorMod((rotate ? angle : zoomPhase) + row - CENTRE, rotate ? 24 : 32);
    }

    int value(int row) {
        int p = phase(row);
        return rotate ? p : fold(p);
    }

    String label(int row) {
        return rotate ? (15 * value(row)) + "°" : (60 + 10 * value(row)) + "%";
    }

    PreviewCamera lock(int row) {
        return step(row - CENTRE).axis(!rotate);
    }

    // The two channels carry one periodic coordinate and one locked coordinate.
    // For player previews both quads get identical RGB, including pose and arms.
    TextColor marker(int row, Wardrobe.Look look) {
        int green = 128 | (rotate ? 32 | phase(row) : angle);
        int blue = rotate ? zoomPhase : phase(row);
        if (look != null) blue |= (look.pose() << 5) | (look.slim() ? 128 : 0);
        return TextColor.color(41, green, blue);
    }

    // Models and players are both 8px carriers, so they share every spacing step.
    private static Component image(PlayerHeadObjectContents.SkinSource player, Catalog catalog, Target target, TextColor tag) {
        return target.view().player() ? Wardrobe.portrait(player, catalog.outfit(target.outfit()), tag)
            : sprite(catalog.get(target.model()), tag);
    }

    // 42 is the action bar, 43 the number-range label. Both are fixed to
    // the last committed value unless a local slider changes the yaw.
    Component fixedGlyph(PlayerHeadObjectContents.SkinSource player, Catalog catalog, Target target,
                         boolean slider, boolean fine) {
        Wardrobe.Look look = target.view().player() ? target.look() : null;
        int arms = look == null ? 0 : (look.pose() << 5) | (look.slim() ? 128 : 0);
        TextColor tag = TextColor.color(slider ? 43 : 42, 128 | (fine ? 32 : 0) | angle, zoom() | arms);
        Component model = image(player, catalog, target, tag);
        return slider ? Component.empty().append(glyph("space", "\uE114")).append(model).append(glyph("space", "\uE116\uE118"))
            : Component.empty().append(model).append(glyph("space", "\uE107"));
    }

    Component ruler(PlayerHeadObjectContents.SkinSource player, Catalog catalog, Page page) {
        Target target = page.target();
        Wardrobe.Look look = target.view().player() ? target.look() : null;
        var body = Component.text().append(Component.newline());
        for (int row = 0; row < ROWS; ++row) {
            if (row != 0) body.append(Component.text("\n\n"));
            int mark = value(row);
            boolean major = rotate ? mark % 3 == 0 : mark % 5 == 4;
            // Click the numeral for the slider, the triangle for a fresh
            // scroll range on this axis. Keys include the direction of zoom.
            body.append(Component.text(label(row), major ? COPPER : MINT)
                .clickEvent(ClickEvent.custom(page.bindMark(phase(row), lock(row))))
                .append(glyph("space", "\uE10F")).append(glyph("controls", "\uE112"))
                .append(glyph("controls", "\uE112").clickEvent(ClickEvent.custom(
                    page.bindContinuation(phase(row), step(row - CENTRE))))));
            // Every line has 200px of space after its label, including the
            // native 8px advance of the carrier.
            if (row % STRIDE != 0) body.append(glyph("space", "\uE10A"));
            else body.append(glyph("space", "\uE10C")).append(image(player, catalog, target, marker(row, look)));
        }
        return body.build();
    }

    Dialog dialog(PlayerHeadObjectContents.SkinSource player, Catalog catalog, Page page) {
        Target target = page.target();
        String name = (target.view().player() ? catalog.outfit(target.outfit()) : catalog.get(target.model())).shortName();
        String axis = rotate ? "滚轮旋转" : "滚轮缩放";
        String locked = rotate ? percent() + "%" : degrees() + "°";
        Component title = Component.text(name + "  ·  " + locked, COPPER)
            .append(Component.text("  " + axis + "  点数字开滑条，点箭头续滚", MINT));
        DialogBase base = DialogBase.builder(title).pause(false).canCloseWithEscape(true)
            .afterAction(DialogBase.DialogAfterAction.NONE)
            .body(List.of(DialogBody.plainMessage(ruler(player, catalog, page), 260))).build();
        var reset = page.button("重置视角", COPPER, Action.CAMERA);
        var back = page.button("返回预览", MINT, Action.BACK);
        return Dialog.create(f -> f.empty().base(base).type(DialogType.confirmation(reset, back)));
    }
}
