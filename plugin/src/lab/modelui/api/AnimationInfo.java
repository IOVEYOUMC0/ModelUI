package lab.modelui.api;

import java.util.Objects;

/**
 * Compiled timing for one animation slot.
 *
 * @param index            carrier animation index from 0 through 15
 * @param name             compiled animation name, or an empty string when unnamed
 * @param seconds          compiled period in seconds; zero means timing was unavailable in an older catalog
 * @param defaultPlayback  mode compiled into the motion, or DEFAULT when unavailable
 */
public record AnimationInfo(int index, String name, double seconds, DisplayAnimation.Playback defaultPlayback) {
    public AnimationInfo {
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(defaultPlayback, "defaultPlayback");
        if (index < 0 || index >= 16) throw new IllegalArgumentException("index must be in 0..15");
        if (!Double.isFinite(seconds) || seconds < 0) {
            throw new IllegalArgumentException("seconds must be finite and non-negative");
        }
    }

    /** Whether this catalog carries duration and default-mode metadata for progress calculations. */
    public boolean timed() {
        return seconds > 0 && defaultPlayback != DisplayAnimation.Playback.DEFAULT;
    }
}
