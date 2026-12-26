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

    /** Fallback for catalogs without a full bounds report. */
    static float range(double blocks, float scale) {
        return Math.clamp(blocks == 0 ? scale : (float) Math.max(1, blocks) * scale / 4, 1, 4);
    }

    static float scale(float value) {
        if (!Float.isFinite(value) || value < MIN_SCALE || value > MAX_SCALE) {
            throw new IllegalArgumentException("scale must be between " + MIN_SCALE + " and " + MAX_SCALE);
        }
        return value;
    }

    private final PackPublisher packs;
    private record Preview(UUID owner, ItemDisplay display, Catalog.Model model,
                           lab.modelui.api.DisplayAnimation choice, long start, long next) {}
    private final java.util.Map<UUID, Preview> active = new java.util.HashMap<>();

    WorldPreview(Plugin plugin, PackPublisher packs) {
        key = new NamespacedKey(plugin, "world_preview");
        this.packs = packs;
    }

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
        long start = at.getWorld().getGameTime();
        WorldTag tag = WorldTag.at(at.getWorld().getGameTime(), clip, speed, WorldTag.LOOP);
        ItemDisplay entity = at.getWorld().spawn(at, ItemDisplay.class, display -> {
            display.setVisibleByDefault(false);
            display.setPersistent(false);
            display.getPersistentDataContainer().set(key, PersistentDataType.STRING, player.getUniqueId().toString());
            display.setItemStack(item(model, tag));
            display.setItemDisplayTransform(ItemDisplay.ItemDisplayTransform.NONE);
            display.setBillboard(Display.Billboard.FIXED);
            display.setTransformation(new Transformation(new Vector3f(), new Quaternionf(),
                new Vector3f(scale), new Quaternionf()));
            display.setViewRange(range(model.blocks(), scale));
        });
        var choice = new lab.modelui.api.DisplayAnimation(clip,
            java.util.Arrays.stream(lab.modelui.api.DisplayAnimation.Speed.values())
                .filter(v -> v.factor() == tag.factor()).findFirst().orElseThrow(),
            speed == WorldTag.PAUSED ? lab.modelui.api.DisplayAnimation.Playback.DEFAULT
                : lab.modelui.api.DisplayAnimation.Playback.LOOP, 0);
        long next = PlaybackMath.carrier(ApiBridge.animationInfo(model, clip), choice, start, start).next();
        active.put(entity.getUniqueId(), new Preview(player.getUniqueId(), entity, model, choice, start, next));
        packs.bounds(entity, model, scale);
        packs.track(entity);
        return true;
    }

    void tick() {
        for (var entry : active.entrySet()) {
            Preview p = entry.getValue();
            if (p.next == Long.MAX_VALUE) continue;
            long now = p.display.getWorld().getGameTime();
            if (now < p.next) continue;
            var wire = PlaybackMath.carrier(ApiBridge.animationInfo(p.model, p.choice.animation()), p.choice, p.start, now);
            p.display.setItemStack(item(p.model, wire.tag()));
            entry.setValue(new Preview(p.owner, p.display, p.model, p.choice, p.start, wire.next()));
        }
    }

    @EventHandler public void removed(org.bukkit.event.entity.EntityRemoveEvent event) {
        var id = event.getEntity().getUniqueId();
        if (active.remove(id) != null) packs.forget(id);
    }

    private List<ItemDisplay> displays(UUID owner) {
        return active.values().stream().filter(p -> owner == null || owner.equals(p.owner)).map(Preview::display).toList();
    }

    int clear(UUID owner) {
        List<ItemDisplay> found = displays(owner);
        found.forEach(ItemDisplay::remove);
        return found.size();
    }

    @EventHandler public void quit(PlayerQuitEvent event) { clear(event.getPlayer().getUniqueId()); }
}
