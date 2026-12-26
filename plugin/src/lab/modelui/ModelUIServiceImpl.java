package lab.modelui;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import lab.modelui.PreviewViews.Target;
import lab.modelui.PreviewViews.View;
import lab.modelui.api.DisplayAnimation;
import lab.modelui.api.AnimationPlayback;
import lab.modelui.api.ModelInfo;
import lab.modelui.api.ModelUIService;
import lab.modelui.api.WorldDisplay;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.Plugin;

final class ModelUIServiceImpl implements ModelUIService {
    private volatile Catalog catalog;
    private volatile PreviewSessions sessions;
    private volatile ExternalDisplays displays;
    private volatile List<ModelInfo> models;
    private volatile Map<String, ModelInfo> byId;

    ModelUIServiceImpl(Catalog catalog, PreviewSessions sessions, ExternalDisplays displays) {
        this.catalog = catalog;
        this.sessions = sessions;
        this.displays = displays;
        snapshot(catalog);
    }

    void reload(Catalog newCatalog, PreviewSessions newSessions, ExternalDisplays newDisplays) {
        catalog = newCatalog;
        sessions = newSessions;
        displays = newDisplays;
        snapshot(newCatalog);
    }

    private void snapshot(Catalog source) {
        List<ModelInfo> next = java.util.stream.IntStream.range(0, source.size())
            .mapToObj(index -> ApiBridge.info(source.get(index))).toList();
        Map<String, ModelInfo> indexes = new LinkedHashMap<>();
        for (ModelInfo model : next) indexes.put(model.id().toLowerCase(Locale.ROOT), model);
        models = next;
        byId = java.util.Collections.unmodifiableMap(indexes);
    }

    @Override public int apiVersion() {
        return API_VERSION;
    }

    @Override public List<ModelInfo> models() {
        return models;
    }

    @Override public Optional<ModelInfo> model(String id) {
        Objects.requireNonNull(id, "id");
        return Optional.ofNullable(byId.get(id.strip().toLowerCase(Locale.ROOT)));
    }

    @Override public boolean openPreview(Player player, String modelId, int animation) {
        ExternalDisplays.requireMain();
        Objects.requireNonNull(player, "player");
        Catalog.Model model = find(modelId);
        ApiBridge.animation(model, animation);
        if (!player.isOnline() || !player.hasPermission(ModelUIPermissions.PREVIEW)) return false;
        sessions.show(player, new Target(View.DIALOG, catalog.find(model.id())).play(animation));
        return true;
    }

    @Override public ItemStack createItem(String modelId, DisplayAnimation animation, World world) {
        return session(modelId, animation, world).itemStack();
    }

    @Override public AnimationPlayback playback(String modelId, DisplayAnimation animation, World world) {
        ExternalDisplays.requireMain();
        return session(modelId, animation, world);
    }

    private AnimationPlaybackImpl session(String modelId, DisplayAnimation animation, World world) {
        Objects.requireNonNull(modelId, "modelId");
        Objects.requireNonNull(animation, "animation");
        Objects.requireNonNull(world, "world");
        Catalog.Model model = find(modelId);
        ApiBridge.animation(model, animation.animation());
        return new AnimationPlaybackImpl(model, ApiBridge.info(model), animation, world);
    }

    @Override public WorldDisplay place(Plugin owner, Location location, String modelId, DisplayAnimation animation,
                                        float scale) {
        ExternalDisplays.requireMain();
        Objects.requireNonNull(modelId, "modelId");
        Objects.requireNonNull(owner, "owner");
        Objects.requireNonNull(location, "location");
        Objects.requireNonNull(location.getWorld(), "location.world");
        Objects.requireNonNull(animation, "animation");
        WorldPreview.scale(scale);
        Catalog.Model model = find(modelId);
        ApiBridge.animation(model, animation.animation());
        return displays.place(owner, location.clone(), model, session(model.id(), animation, location.getWorld()), scale);
    }

    @Override public int clear(Plugin owner) {
        ExternalDisplays.requireMain();
        Objects.requireNonNull(owner, "owner");
        return displays.clear(owner.getName());
    }

    private Catalog.Model find(String id) {
        Objects.requireNonNull(id, "id");
        int index = catalog.find(id.strip());
        if (index < 0) throw new IllegalArgumentException("unknown ModelUI model: " + id);
        return catalog.get(index);
    }
}
