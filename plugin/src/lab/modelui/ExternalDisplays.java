package lab.modelui;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import lab.modelui.api.DisplayAnimation;
import lab.modelui.api.AnimationPlayback;
import lab.modelui.api.WorldDisplay;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.NamespacedKey;
import org.bukkit.entity.Display;
import org.bukkit.entity.Entity;
import org.bukkit.entity.ItemDisplay;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.server.PluginDisableEvent;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.Plugin;
import org.bukkit.util.Transformation;
import org.joml.Quaternionf;
import org.joml.Vector3f;

/** Owns the transient ItemDisplays created through {@code ModelUIService}. */
final class ExternalDisplays implements Listener {
    private final NamespacedKey ownerKey;
    private final int limit;
    private final Map<String, Set<UUID>> owned = new HashMap<>();

    ExternalDisplays(Plugin plugin, int limit) {
        if (limit < 1) throw new IllegalArgumentException("external display limit must be positive");
        this.ownerKey = new NamespacedKey(plugin, "api_display_owner");
        this.limit = limit;
    }

    WorldDisplay place(Plugin owner, Location location, Catalog.Model model, AnimationPlaybackImpl playback, float scale) {
        String ownerName = owner.getName();
        Set<UUID> ids = live(ownerName);
        if (ids.size() >= limit) {
            throw new IllegalStateException("plugin " + ownerName + " has reached ModelUI's API display limit of " + limit);
        }
        ItemDisplay display = location.getWorld().spawn(location, ItemDisplay.class, entity -> {
            entity.setPersistent(false);
            entity.getPersistentDataContainer().set(ownerKey, PersistentDataType.STRING, ownerName);
            entity.setItemStack(playback.itemStack());
            entity.setItemDisplayTransform(ItemDisplay.ItemDisplayTransform.NONE);
            entity.setBillboard(Display.Billboard.FIXED);
            entity.setTransformation(new Transformation(new Vector3f(), new Quaternionf(),
                new Vector3f(scale), new Quaternionf()));
            entity.setViewRange(WorldPreview.range(model.blocks(), scale));
        });
        ids.add(display.getUniqueId());
        return new Handle(ownerName, model, display.getUniqueId(), display.getWorld().getUID(), playback);
    }

    int clear(String ownerName) {
        Set<UUID> ids = owned.remove(ownerName);
        if (ids == null) return 0;
        int count = 0;
        for (UUID id : ids) {
            Entity entity = Bukkit.getEntity(id);
            if (entity instanceof ItemDisplay display && ownedBy(display, ownerName)) {
                display.remove();
                ++count;
            }
        }
        return count;
    }

    int clearAll() {
        int count = 0;
        for (String owner : new ArrayList<>(owned.keySet())) count += clear(owner);
        return count;
    }

    private Set<UUID> live(String ownerName) {
        Set<UUID> ids = owned.computeIfAbsent(ownerName, ignored -> new HashSet<>());
        ids.removeIf(id -> !(Bukkit.getEntity(id) instanceof ItemDisplay display) || !ownedBy(display, ownerName));
        return ids;
    }

    private boolean ownedBy(ItemDisplay display, String ownerName) {
        String value = display.getPersistentDataContainer().get(ownerKey, PersistentDataType.STRING);
        return ownerName.equals(value);
    }

    @EventHandler
    public void pluginDisabled(PluginDisableEvent event) {
        clear(event.getPlugin().getName());
    }

    private final class Handle implements WorldDisplay {
        private final String ownerName;
        private final Catalog.Model model;
        private final UUID entityId;
        private final UUID worldId;
        private AnimationPlaybackImpl playback;

        private Handle(String ownerName, Catalog.Model model, UUID entityId, UUID worldId,
                       AnimationPlaybackImpl playback) {
            this.ownerName = ownerName;
            this.model = model;
            this.entityId = entityId;
            this.worldId = worldId;
            this.playback = playback;
        }

        @Override public UUID entityId() {
            return entityId;
        }

        @Override public String modelId() {
            return model.id();
        }

        @Override public boolean isAlive() {
            requireMain();
            Entity entity = Bukkit.getEntity(entityId);
            return entity instanceof ItemDisplay display && display.getWorld().getUID().equals(worldId)
                && ownedBy(display, ownerName);
        }

        @Override public AnimationPlayback playback() {
            return playback;
        }

        @Override public void play(DisplayAnimation animation) {
            requireMain();
            ApiBridge.animation(model, animation.animation());
            ItemDisplay display = display();
            if (display == null) throw new IllegalStateException("ModelUI display is no longer alive");
            AnimationPlaybackImpl next = new AnimationPlaybackImpl(model, ApiBridge.info(model),
                animation, display.getWorld());
            display.setItemStack(next.itemStack());
            playback = next;
        }

        @Override public void scale(float scale) {
            requireMain();
            WorldPreview.scale(scale);
            ItemDisplay display = display();
            if (display == null) throw new IllegalStateException("ModelUI display is no longer alive");
            Transformation old = display.getTransformation();
            display.setTransformation(new Transformation(new Vector3f(old.getTranslation()), old.getLeftRotation(),
                new Vector3f(scale), old.getRightRotation()));
            display.setViewRange(WorldPreview.range(model.blocks(), scale));
        }

        @Override public void remove() {
            requireMain();
            ItemDisplay display = display();
            if (display != null) {
                display.remove();
                Set<UUID> ids = owned.get(ownerName);
                if (ids != null) ids.remove(entityId);
            }
        }

        private ItemDisplay display() {
            Entity entity = Bukkit.getEntity(entityId);
            return entity instanceof ItemDisplay display && display.getWorld().getUID().equals(worldId)
                && ownedBy(display, ownerName) ? display : null;
        }
    }

    static void requireMain() {
        if (!Bukkit.isPrimaryThread()) throw new IllegalStateException("ModelUI display operations must run on the server thread");
    }
}
