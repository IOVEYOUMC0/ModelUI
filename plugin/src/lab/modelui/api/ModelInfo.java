package lab.modelui.api;

import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;

/**
 * One compiled model exposed through {@link ModelUIService}.
 *
 * @param id          catalog ID used by ModelUI commands and the service
 * @param name        display name from the generated catalog
 * @param itemModel   namespaced item-model ID used by the carrier stack
 * @param animations  animation names in wire order; an empty entry is an unnamed animation
 * @param heightBlocks model height measured from its compiled bounds
 * @param animationInfo compiled timing and default mode for each available motion
 */
public record ModelInfo(String id, String name, String itemModel, List<String> animations, double heightBlocks,
                        List<AnimationInfo> animationInfo) {
    /** Compatibility constructor for a catalog without compiled timing metadata. */
    public ModelInfo(String id, String name, String itemModel, List<String> animations, double heightBlocks) {
        this(id, name, itemModel, animations, heightBlocks,
            java.util.stream.IntStream.range(0, animations.size())
                .mapToObj(index -> new AnimationInfo(index, animations.get(index), 0,
                    DisplayAnimation.Playback.DEFAULT)).toList());
    }

    public ModelInfo {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(itemModel, "itemModel");
        animations = List.copyOf(Objects.requireNonNull(animations, "animations"));
        animationInfo = List.copyOf(Objects.requireNonNull(animationInfo, "animationInfo"));
        if (!Double.isFinite(heightBlocks) || heightBlocks < 0) {
            throw new IllegalArgumentException("heightBlocks must be finite and non-negative");
        }
        if (animationInfo.size() > 16) throw new IllegalArgumentException("at most 16 animations are supported");
        for (int i = 0; i < animationInfo.size(); ++i) {
            if (animationInfo.get(i).index() != i) throw new IllegalArgumentException("animation indexes must be contiguous");
        }
    }

    /**
     * Resolves an animation name or a decimal animation index.
     *
     * @return the wire index, or -1 when this model has no matching animation
     */
    public int animationIndex(String animation) {
        Objects.requireNonNull(animation, "animation");
        String query = animation.strip();
        for (int i = 0; i < animations.size(); ++i) {
            if (animations.get(i).equalsIgnoreCase(query)) return i;
        }
        if (!query.matches("[0-9]{1,2}")) return -1;
        int index = Integer.parseInt(query);
        return index < (animations.isEmpty() ? 16 : animations.size()) ? index : -1;
    }

    /** Compiled timing for one carrier animation index. */
    public Optional<AnimationInfo> animationInfo(int index) {
        return index >= 0 && index < animationInfo.size() ? Optional.of(animationInfo.get(index)) : Optional.empty();
    }
}
