package lab.modelui.api;

import java.util.List;
import java.util.Optional;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.Plugin;

/**
 * Public runtime service registered in Bukkit's {@code ServicesManager}.
 *
 * <p>Catalog queries are immutable and may run on any thread. Methods that open a player interface, create game
 * entities, or touch their state require the server's primary thread. The service operates only on models already
 * compiled into the active resource pack and catalog. It does not compile or install model resources at runtime.
 */
public interface ModelUIService {
    int API_VERSION = 2;

    int apiVersion();

    /** Thread-safe. Empty for legacy catalogs without a validated report. */
    default Optional<ModelDetails> details(String id) { return Optional.empty(); }

    /** Thread-safe. Both values come from one successful transaction. */
    record ShaderModule(String resourceVersion, lab.modelui.composer.Module module) {}
    default Optional<ShaderModule> shaderModule() { return Optional.empty(); }

    /** Thread-safe version token to match against a completed external pack-manager request. */
    default Optional<String> resourceVersion() { return Optional.empty(); }

    /** Primary thread. Check before sending items or virtual display packets. */
    default PackState packState(Player player) { return PackState.UNMANAGED; }

    /** Primary thread. External managers call only after successful loading of this resource version. */
    default boolean confirmPack(Player player, String resourceVersion) { return false; }

    /** A snapshot of the compiled catalog in gallery order. */
    List<ModelInfo> models();

    /** Finds a compiled model by its catalog ID, ignoring ASCII case. */
    Optional<ModelInfo> model(String id);

    /**
     * Opens ModelUI's single-model dialog for an online player at the selected animation.
     *
     * @return false when the player is offline, the server cannot accept the dialog, or lacks
     *         {@code modelui.preview}
     */
    boolean openPreview(Player player, String modelId, int animation);

    /**
     * Creates a vanilla carrier stack suitable for an ItemDisplay, item frame, hand, or other item-rendering context.
     * Moving playback is timed from {@code world}'s current game time.
     */
    ItemStack createItem(String modelId, DisplayAnimation animation, World world);

    /**
     * Creates a reusable logical playback session. Packet-driven displays can send {@link AnimationPlayback#itemStack()}
     * as virtual ItemDisplay metadata and query the same session for predicted progress.
     */
    AnimationPlayback playback(String modelId, DisplayAnimation animation, World world);

    /**
     * Spawns a non-persistent fixed ItemDisplay at {@code location}, facing the location's yaw.
     * The owner plugin is charged against the configured API display limit and owns cleanup.
     */
    WorldDisplay place(Plugin owner, Location location, String modelId, DisplayAnimation animation, float scale);

    /** Removes every live API display owned by {@code owner} and returns the removed count. */
    int clear(Plugin owner);
}
