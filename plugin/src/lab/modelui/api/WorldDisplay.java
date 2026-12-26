package lab.modelui.api;

import java.util.UUID;

/**
 * A non-persistent world ItemDisplay created and tracked by ModelUI for an external plugin.
 *
 * <p>All operations except entityId() must run on the server's primary thread. The display is removed when its owner plugin
 * disables, ModelUI disables, the owner calls {@link ModelUIService#clear(org.bukkit.plugin.Plugin)}, or its entity is
 * removed by another part of the server.
 */
public interface WorldDisplay {
    UUID entityId();

    String modelId();

    boolean isAlive();

    /** The playback state most recently applied to this entity. */
    AnimationPlayback playback();

    /** Replaces the animation, starting moving playback at the entity world's current game time. */
    void play(DisplayAnimation animation);

    /** Changes only the uniform display scale. */
    void scale(float scale);

    /** Primary-thread controls. A cross-world teleport rebases the logical clock. */
    default boolean move(org.bukkit.Location location) { throw new UnsupportedOperationException(); }
    default void transform(org.bukkit.util.Transformation value, int ticks) { throw new UnsupportedOperationException(); }
    default void brightness(org.bukkit.entity.Display.Brightness value) { throw new UnsupportedOperationException(); }
    default void visible(org.bukkit.entity.Player viewer, boolean show) { throw new UnsupportedOperationException(); }
    default void switchModel(String id, DisplayAnimation animation) { throw new UnsupportedOperationException(); }
    default void pause() { throw new UnsupportedOperationException(); }
    default void resume() { throw new UnsupportedOperationException(); }

    /** Removes this entity when it still belongs to the plugin that created it. */
    void remove();
}
