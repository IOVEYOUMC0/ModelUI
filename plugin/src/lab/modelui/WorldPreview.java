package lab.modelui;

import java.util.List;
import java.util.UUID;
import org.bukkit.Bukkit;
import org.bukkit.Color;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.entity.Display;
import org.bukkit.entity.ItemDisplay;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.Plugin;
import org.bukkit.util.Transformation;
import org.joml.Quaternionf;
import org.joml.Vector3f;

/** Generic world demo: unsaved ItemDisplays that carry their owner. The entity tag is the only bookkeeping. */
final class WorldPreview implements Listener {
    static final int LIMIT = 16;
    static final float MIN_SCALE = .1f, MAX_SCALE = 16;
    private final NamespacedKey key;

    /** View range by height. The catalog knows no width, so displays keep the culling size of zero, which never culls. */
    static float range(double blocks, float scale) {
        return Math.clamp(blocks == 0 ? scale : (float) Math.max(1, blocks) * scale / 4, 1, 4);
    }

    static float scale(float value) {
        if (!Float.isFinite(value) || value < MIN_SCALE || value > MAX_SCALE) {
            throw new IllegalArgumentException("scale must be between " + MIN_SCALE + " and " + MAX_SCALE);
        }
        return value;
    }

    WorldPreview(Plugin plugin) { key = new NamespacedKey(plugin, "world_preview"); }

    static ItemStack item(Catalog.Model model, WorldTag tag) {
        ItemStack stack = ItemStack.of(Material.PAPER);
        stack.editMeta(meta -> {
            meta.setItemModel(NamespacedKey.fromString(model.itemModel().asString()));
            var data = meta.getCustomModelDataComponent();
            data.setColors(List.of(Color.fromRGB(tag.encode())));
            meta.setCustomModelDataComponent(data);
        });
        return stack;
    }

    /** In front of the player at foot height. Source +Z faces them, the side a GUI shows at yaw 0. False at the limit. */
    boolean place(Player player, Catalog.Model model, int clip, int speed, float scale) {
        if (displays(player.getUniqueId()).size() >= LIMIT) return false;
        double turn = Math.toRadians(player.getYaw());
        double distance = 2 + Math.min(12, Math.max(1, model.blocks()) * scale);
        Location at = player.getLocation().add(-Math.sin(turn) * distance, 0, Math.cos(turn) * distance);
        at.setRotation(Location.normalizeYaw(player.getYaw() + 180), 0);
        // Looping keeps one-shot clips visible and never needs a second update when the 20 minute clock wraps.
        WorldTag tag = WorldTag.at(at.getWorld().getGameTime(), clip, speed, WorldTag.LOOP);
        at.getWorld().spawn(at, ItemDisplay.class, display -> {
            display.setPersistent(false);
            display.getPersistentDataContainer().set(key, PersistentDataType.STRING, player.getUniqueId().toString());
            display.setItemStack(item(model, tag));
            display.setItemDisplayTransform(ItemDisplay.ItemDisplayTransform.NONE);
            display.setBillboard(Display.Billboard.FIXED);
            display.setTransformation(new Transformation(new Vector3f(), new Quaternionf(),
                new Vector3f(scale), new Quaternionf()));
            display.setViewRange(range(model.blocks(), scale));
        });
        return true;
    }

    // null = everybody's
    private List<ItemDisplay> displays(UUID owner) {
        return Bukkit.getWorlds().stream().flatMap(world -> world.getEntitiesByClass(ItemDisplay.class).stream())
            .filter(display -> {
                String tag = display.getPersistentDataContainer().get(key, PersistentDataType.STRING);
                return tag != null && (owner == null || tag.equals(owner.toString()));
            }).toList();
    }

    int clear(UUID owner) {
        List<ItemDisplay> found = displays(owner);
        found.forEach(ItemDisplay::remove);
        return found.size();
    }

    @EventHandler public void quit(PlayerQuitEvent event) { clear(event.getPlayer().getUniqueId()); }
}
