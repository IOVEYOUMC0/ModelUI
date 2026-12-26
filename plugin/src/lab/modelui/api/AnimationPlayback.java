package lab.modelui.api;

import org.bukkit.inventory.ItemStack;

/**
 * One immutable playback choice and its logical server-side clock.
 *
 * <p>The carrier item starts moving playback when it is created. Progress is predicted from the supplied Bukkit
 * world's game time. The shader does not report its GPU phase back to the server, so client rendering can trail
 * this value by the normal Minecraft clock latency. Paused playback is exact because it uses a stored phase.
 */
public interface AnimationPlayback {
    ModelInfo model();

    AnimationInfo animation();

    DisplayAnimation state();

    /** World game time supplied when this playback was created. */
    long startedAt();

    /** Elapsed logical time within ModelUI's 24,000-tick world clock window. */
    double elapsedSeconds();

    /**
     * Current phase. Looping playback wraps in [0,1). ONCE returns to zero after completion, matching the shader.
     * HOLD remains at one. Paused playback returns its selected phase.
     */
    double progress();

    double durationSeconds();

    /** Whether a ONCE or HOLD clip has reached its compiled period. */
    boolean finished();

    /** A fresh carrier stack for this playback choice.
     *
     * @throws IllegalStateException when the world no longer has reliable game time
     */
    ItemStack itemStack();
}
