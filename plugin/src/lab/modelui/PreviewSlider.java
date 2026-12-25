package lab.modelui;

import static lab.modelui.PreviewViews.COPPER;
import static lab.modelui.PreviewViews.MINT;

import io.papermc.paper.dialog.Dialog;
import io.papermc.paper.registry.data.dialog.DialogBase;
import io.papermc.paper.registry.data.dialog.body.DialogBody;
import io.papermc.paper.registry.data.dialog.input.DialogInput;
import io.papermc.paper.registry.data.dialog.type.DialogType;
import java.util.List;
import lab.modelui.PreviewViews.Action;
import lab.modelui.PreviewViews.Page;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.object.PlayerHeadObjectContents;

/** Horizontal yaw adjustment with a client-local preview and a validated submit. */
record PreviewSlider(PreviewCamera camera, boolean fine) {
    static final String INPUT = "modelui_turn";
    // Vanilla formats slider values as an integer when exact, Float.toString otherwise.
    // Around the next float above -27.5 these nine stops have distinct label
    // widths in both stock GUI fonts. PreviewTest checks all the encodings.
    // The two copies of the numeric value are outside the body scissor. Their combined
    // advance shifts the centered label by exactly one width (see labSliderStep).
    static final float CENTRE = Math.nextUp(-27.5f);
    static final float STEP = 27.5f;
    static float value(int offset) { return CENTRE + offset * STEP; }

    PreviewCamera select(Float raw) {
        if (raw == null || !Float.isFinite(raw)) return null;
        for (int i = -4; i <= 4; ++i) {
            if (raw == value(i)) return camera.axis(true).step(i * (fine ? 1 : 3));
        }
        return null;
    }

    Dialog dialog(PlayerHeadObjectContents.SkinSource player, Catalog catalog, Page page) {
        var target = page.target();
        String name = (target.view().player() ? catalog.outfit(target.outfit()) : catalog.get(target.model())).shortName();
        Component title = Component.text(name + "  ·  " + camera.percent() + "%", COPPER)
            .append(Component.text("  左右拖动旋转  ·  每格 " + (fine ? 15 : 45) + "°", MINT));
        // The slider glyph also draws the nine degree labels and active tick.
        Component space = Component.text("\n".repeat(12) + "\u00A0");
        Component label = camera.fixedGlyph(player, catalog, target, true, fine);
        var input = DialogInput.numberRange(INPUT, 244, label, "%1$s%2$s%2$s",
            value(-4), value(4), CENTRE, STEP);
        DialogBase base = DialogBase.builder(title).pause(false).canCloseWithEscape(true)
            .afterAction(DialogBase.DialogAfterAction.NONE)
            .body(List.of(DialogBody.plainMessage(space, 260))).inputs(List.of(input)).build();
        var buttons = List.of(
            page.button("滑块回中", COPPER, Action.SLIDE,
                Component.text("保留当前方向，把滑块移回中央继续拖动。", MINT)),
            page.button(fine ? "整圈 · 45°" : "微调 · 15°", MINT, Action.PRECISION),
            page.button("重置视角", MINT, Action.RESET_SLIDER),
            page.button("滚轮缩放", MINT, Action.ZOOM),
            page.button("滚轮旋转", MINT, Action.TURN_WHEEL),
            page.button("循环滚轮", COPPER, Action.ORBIT,
                Component.text("进入 HUD，滚轮转动，潜行滚轮缩放，交换副手键返回。", MINT))
        );
        var back = page.button("返回预览", MINT, Action.BACK);
        return Dialog.create(f -> f.empty().base(base)
            .type(DialogType.multiAction(buttons).columns(3).exitAction(back).build()));
    }
}
