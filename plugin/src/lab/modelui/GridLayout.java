package lab.modelui;

import lab.modelui.PreviewViews.Target;
import lab.modelui.PreviewViews.View;
import org.bukkit.event.inventory.ClickType;

final class GridLayout {
    static final int SIZE = 6;
    static final int PREVIOUS = 37, CHEST = 39, PLAYER = 40, EXIT = 41, NEXT = 43;

    private GridLayout() {}

    static int start(int index) { return index / SIZE * SIZE; }
    static int pages(int count) { return Math.ceilDiv(count, SIZE); }

    private static Target page(Target target, int count, int delta) {
        int pages = pages(count);
        if (pages == 1) return null;
        return target.select(Math.floorMod(target.model() / SIZE + delta, pages) * SIZE);
    }

    static Target click(Target target, int count, int slot, ClickType click) {
        int index = target.model();
        if (slot < 0 || slot >= 45 || (click != ClickType.LEFT && click != ClickType.RIGHT)) return null;
        if (slot >= 36) {
            if (click != ClickType.LEFT) return null;
            return switch (slot) {
                case PREVIOUS -> page(target, count, -1);
                case NEXT -> page(target, count, 1);
                case CHEST -> target.open(View.CHEST);
                case PLAYER -> target.open(View.PLAYER);
                case EXIT -> target.open(View.EXIT);
                default -> null;
            };
        }
        int column = slot % 9;
        if (column < 3) return target.open(View.DIALOG);
        // The right six columns contain three 2x2 thumbnails per row.
        int picked = start(index) + (slot / 18) * 3 + (column - 3) / 2;
        if (picked >= count) return null;
        if (click == ClickType.RIGHT) return target.select(picked).open(View.DIALOG);
        return picked == index ? null : target.select(picked);
    }
}
