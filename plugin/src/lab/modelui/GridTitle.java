package lab.modelui;

import static lab.modelui.PreviewViews.glyph;
import static lab.modelui.PreviewViews.space;
import static lab.modelui.PreviewViews.sprite;
import static lab.modelui.PreviewViews.tag;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.TextColor;

/** One title places a 3x4-slot portrait and six 2x2-slot model buttons. */
final class GridTitle {
    private GridTitle() {}

    // Green bits of the grid carrier.
    static final int PORTRAIT = 1, SELECTED = 2, SECOND_ROW = 4, EMPTY = 8;

    private static Component card(Catalog.Model model, int flags) {
        return sprite(model, tag(PreviewViews.GRID, flags));
    }

    static Component build(Catalog catalog, int index) {
        Catalog.Model selected = catalog.get(index);
        int first = GridLayout.start(index);
        // Inventory labels start 1px right of the slot border. The portrait is 54px
        // wide, each cell 36px. The native advance of a carrier is always 8px.
        var title = Component.text().append(glyph("space", "\uE103"))
            .append(card(selected, PORTRAIT)).append(space(54 - 8));
        for (int cell = 0; cell < GridLayout.SIZE; ++cell) {
            if (cell == 3) title.append(space(-108));
            int id = first + cell;
            boolean exists = id < catalog.size();
            int flags = !exists ? EMPTY : id == index ? SELECTED : 0;
            if (cell >= 3) flags |= SECOND_ROW;
            title.append(card(exists ? catalog.get(id) : selected, flags)).append(space(36 - 8));
        }
        String pages = (first / GridLayout.SIZE + 1) + " / " + GridLayout.pages(catalog.size());
        return title.append(space(-161))
            .append(Component.text(selected.shortName(), TextColor.color(0x643F26)))
            .append(Component.text("  ·  " + pages, TextColor.color(0x355B5A))).build();
    }
}
