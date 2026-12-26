package lab.modelui;

import java.util.*;
import lab.modelui.api.*;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.entity.*;
import org.bukkit.event.*;
import org.bukkit.event.entity.EntityRemoveEvent;
import org.bukkit.event.server.PluginDisableEvent;
import org.bukkit.plugin.Plugin;
import org.bukkit.util.Transformation;
import org.joml.Quaternionf;
import org.joml.Vector3f;

/** Entity identity and owner indexes are updated together, on the primary thread. */
final class ExternalDisplays implements Listener {
    private final int limit, total;
    private final PackPublisher packs;
    private final Plugin plugin;
    private final Map<String, Set<UUID>> owned = new HashMap<>();
    private final Map<UUID, Handle> handles = new HashMap<>();
    private Catalog catalog;

    ExternalDisplays(Plugin plugin, int limit, PackPublisher packs) {
        this.plugin = plugin;
        this.packs = packs;
        total = plugin.getConfig().getInt("api.max-displays-total", 1024);
        if (limit < 1 || total < 1) throw new IllegalArgumentException("display limits must be positive");
        this.limit = limit;
    }

    WorldDisplay place(Plugin owner, Location location, Catalog.Model model, AnimationPlaybackImpl playback, float scale) {
        if (!owner.isEnabled()) throw new IllegalStateException("owner disabled");
        String name = owner.getName();
        if (handles.size() >= total || owned.getOrDefault(name, Set.of()).size() >= limit)
            throw new IllegalStateException("ModelUI display budget exhausted");
        ItemDisplay entity = location.getWorld().spawn(location, ItemDisplay.class, display -> {
            display.setVisibleByDefault(false);
            display.setPersistent(false);
            display.setItemStack(playback.itemStack());
            display.setItemDisplayTransform(ItemDisplay.ItemDisplayTransform.NONE);
            display.setBillboard(Display.Billboard.FIXED);
            display.setTransformation(new Transformation(new Vector3f(), new Quaternionf(),
                new Vector3f(scale), new Quaternionf()));
            display.setViewRange(WorldPreview.range(model.blocks(), scale));
        });
        if (!entity.isValid()) throw new IllegalStateException("display spawn cancelled");
        Handle handle = new Handle(name, model, entity, playback);
        handles.put(handle.id, handle);
        owned.computeIfAbsent(name, ignored -> new HashSet<>()).add(handle.id);
        packs.bounds(entity, model, scale);
        packs.track(entity);
        return handle;
    }

    private void forget(UUID id) {
        Handle handle = handles.remove(id);
        if (handle == null) return;
        packs.forget(id);
        var ids = owned.get(handle.owner);
        ids.remove(id);
        if (ids.isEmpty()) owned.remove(handle.owner);
    }

    int clear(String owner) {
        var ids = List.copyOf(owned.getOrDefault(owner, Set.of()));
        for (UUID id : ids) {
            Handle handle = handles.get(id);
            if (handle != null) handle.remove();
        }
        return ids.size();
    }

    int clearAll() {
        int count = handles.size();
        for (String owner : List.copyOf(owned.keySet())) clear(owner);
        return count;
    }

    void tick() {
        for (Handle h : handles.values()) {
            if (h.next == Long.MAX_VALUE || !h.entity.isValid() || h.entity.getWorld().getGameTime() < h.next) continue;
            try {
                h.apply(h.playback);
            } catch (RuntimeException error) {
                h.next = Long.MAX_VALUE;
                plugin.getLogger().warning("Cannot update " + h.id + ": " + error);
            }
        }
    }

    void migrate(Catalog next) {
        catalog = next;
        for (Handle h : List.copyOf(handles.values())) {
            try {
                int index = next.find(h.model.id());
                if (index < 0) throw new IllegalStateException("model removed");
                Catalog.Model model = next.get(index);
                var old = h.playback;
                int slot = remap(model, old.animation());
                if (slot < 0) throw new IllegalStateException("animation removed or ambiguous");
                h.set(model, remap(old.state(), slot), old.startedAt());
                if (h.resume != null) h.resume = remap(h.resume, slot);
            } catch (RuntimeException e) {
                plugin.getLogger().warning("Retiring display " + h.id + " (" + h.owner + "): " + e);
                h.remove();
            }
        }
    }

    static int remap(Catalog.Model model, AnimationInfo old) {
        if (old.name().isEmpty()) return model.clips().isEmpty() ? old.index() : -1;
        int slot = -1;
        for (int i = 0; i < model.clips().size(); i++) {
            if (!model.clips().get(i).equalsIgnoreCase(old.name())) continue;
            if (slot >= 0) return -1;
            slot = i;
        }
        return slot;
    }

    private static DisplayAnimation remap(DisplayAnimation old, int slot) {
        return new DisplayAnimation(slot, old.speed(), old.playback(), old.phase());
    }

    @EventHandler public void pluginDisabled(PluginDisableEvent event) { clear(event.getPlugin().getName()); }
    @EventHandler public void removed(EntityRemoveEvent event) {
        if (!(event.getEntity() instanceof ItemDisplay display)) return;
        Handle h = handles.get(display.getUniqueId());
        if (h != null && !h.teleporting) forget(h.id);
    }

    private final class Handle implements WorldDisplay {
        final String owner;
        final UUID id;
        final ItemDisplay entity;
        Catalog.Model model;
        AnimationPlaybackImpl playback;
        DisplayAnimation resume;
        long elapsed, next;
        boolean transformed, teleporting;

        Handle(String owner, Catalog.Model model, ItemDisplay entity, AnimationPlaybackImpl playback) {
            this.owner = owner;
            this.model = model;
            this.entity = entity;
            id = entity.getUniqueId();
            this.playback = playback;
            next = playback.nextUpdateTick();
        }

        @Override public UUID entityId() { return id; }
        @Override public String modelId() { requireMain(); return model.id(); }
        @Override public boolean isAlive() {
            requireMain();
            return handles.get(id) == this && entity.isValid();
        }
        private ItemDisplay display() {
            if (!isAlive()) throw new IllegalStateException("ModelUI display retired");
            return entity;
        }

        @Override public AnimationPlayback playback() { requireMain(); return playback; }

        private void apply(AnimationPlaybackImpl value) {
            entity.setItemStack(value.itemStack());
            playback = value;
            next = value.nextUpdateTick();
        }

        private void set(Catalog.Model target, DisplayAnimation choice, long start) {
            ApiBridge.animation(target, choice.animation());
            var world = display().getWorld();
            Catalog generation = catalog;
            apply(new AnimationPlaybackImpl(target, ApiBridge.info(target), choice, world,
                () -> catalog == generation && handles.get(id) == this, start));
            model = target;
            if (!transformed) packs.bounds(entity, model, entity.getTransformation().getScale().x);
        }

        @Override public void play(DisplayAnimation choice) {
            set(model, choice, display().getWorld().getGameTime());
            resume = null;
        }

        @Override public void switchModel(String id, DisplayAnimation choice) {
            requireMain();
            int index = catalog.find(id);
            if (index < 0) throw new IllegalArgumentException("unknown model " + id);
            set(catalog.get(index), choice, display().getWorld().getGameTime());
            resume = null;
        }

        @Override public void pause() {
            long now = display().getWorld().getGameTime();
            if (playback.state().speed() == DisplayAnimation.Speed.PAUSED) return;
            elapsed = now - playback.startedAt();
            resume = playback.state();
            set(model, DisplayAnimation.paused(resume.animation(), playback.progress()), now);
        }

        @Override public void resume() {
            long now = display().getWorld().getGameTime();
            if (resume == null) return;
            set(model, resume, now - elapsed);
            resume = null;
        }

        @Override public boolean move(Location location) {
            long age = display().getWorld().getGameTime() - playback.startedAt();
            teleporting = true;
            try {
                if (!entity.teleport(location)) return false;
            } finally {
                teleporting = false;
            }
            set(model, playback.state(), entity.getWorld().getGameTime() - age);
            return true;
        }

        @Override public void transform(Transformation value, int ticks) {
            if (ticks < 0 || !value.getTranslation().isFinite() || !value.getScale().isFinite()
                    || !value.getLeftRotation().isFinite() || !value.getRightRotation().isFinite())
                throw new IllegalArgumentException("invalid transform");
            display().setInterpolationDuration(ticks);
            entity.setInterpolationDelay(0);
            transformed = true;
            entity.setDisplayWidth(0);
            entity.setDisplayHeight(0);
            entity.setTransformation(value);
            entity.setViewRange(WorldPreview.range(model.blocks(), value.getScale().length()));
        }

        @Override public void scale(float scale) {
            WorldPreview.scale(scale);
            Transformation old = display().getTransformation();
            entity.setTransformation(new Transformation(new Vector3f(old.getTranslation()), old.getLeftRotation(),
                new Vector3f(scale), old.getRightRotation()));
            if (!transformed) packs.bounds(entity, model, scale);
            else entity.setViewRange(WorldPreview.range(model.blocks(), scale));
        }

        @Override public void brightness(Display.Brightness value) { display().setBrightness(value); }
        @Override public void visible(Player player, boolean visible) { packs.visible(display(), player, visible); }

        @Override public void remove() {
            requireMain();
            if (handles.get(id) != this) return;
            forget(id);
            entity.remove();
        }
    }

    static void requireMain() {
        if (!Bukkit.isPrimaryThread()) throw new IllegalStateException("ModelUI display operations require the server thread");
    }
}
