package lab.modelui;

import java.util.*;
import lab.modelui.PreviewViews.Target;
import lab.modelui.PreviewViews.View;
import lab.modelui.api.*;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.Plugin;

final class ModelUIServiceImpl implements ModelUIService {
    record Snapshot(ArtifactStore.Build build, PreviewSessions sessions, ExternalDisplays displays,
                    PackPublisher packs, List<ModelInfo> models) {
        int index(String id) { return build.catalog().find(Objects.requireNonNull(id).strip()); }
        Catalog.Model find(String id) {
            int index = index(id);
            if (index < 0) throw new IllegalArgumentException("unknown ModelUI model: " + id);
            return build.catalog().get(index);
        }
    }

    private volatile Snapshot active;

    ModelUIServiceImpl(Catalog catalog, PreviewSessions sessions, ExternalDisplays displays) {
        this(ArtifactStore.Build.local(catalog), sessions, displays, null);
    }

    ModelUIServiceImpl(ArtifactStore.Build build, PreviewSessions sessions, ExternalDisplays displays, PackPublisher packs) {
        publish(snapshot(build, sessions, displays, packs));
    }

    static Snapshot snapshot(ArtifactStore.Build build, PreviewSessions sessions, ExternalDisplays displays, PackPublisher packs) {
        Catalog catalog = build.catalog();
        return new Snapshot(build, sessions, displays, packs, java.util.stream.IntStream.range(0, catalog.size())
            .mapToObj(index -> ApiBridge.info(catalog.get(index))).toList());
    }

    void publish(Snapshot next) { active = next; }
    void close() { active = null; }
    Snapshot current() {
        Snapshot snapshot = active;
        if (snapshot == null) throw new IllegalStateException("ModelUI is disabled");
        return snapshot;
    }

    @Override public int apiVersion() { return API_VERSION; }
    @Override public List<ModelInfo> models() { return current().models(); }

    @Override public Optional<ModelInfo> model(String id) {
        Snapshot s = current();
        int index = s.index(id);
        return index < 0 ? Optional.empty() : Optional.of(s.models().get(index));
    }

    @Override public Optional<ModelDetails> details(String id) {
        Snapshot s = current();
        int index = s.index(id);
        return index < 0 ? Optional.empty() : Optional.ofNullable(s.build().details().get(s.models().get(index).id()));
    }

    @Override public Optional<ShaderModule> shaderModule() {
        var build = current().build();
        return build.module() == null ? Optional.empty() :
            Optional.of(new ShaderModule(build.pack().hash(), build.module()));
    }

    @Override public Optional<String> resourceVersion() {
        return Optional.ofNullable(current().build().pack()).map(PackPublisher.Published::hash);
    }

    @Override public PackState packState(Player player) {
        ExternalDisplays.requireMain();
        return current().packs().state(player);
    }

    @Override public boolean confirmPack(Player player, String version) {
        ExternalDisplays.requireMain();
        return current().packs().confirm(player, version);
    }

    @Override public boolean openPreview(Player player, String modelId, int animation) {
        ExternalDisplays.requireMain();
        Snapshot s = current();
        Catalog.Model model = s.find(modelId);
        ApiBridge.animation(model, animation);
        if (!player.isOnline() || !player.hasPermission(ModelUIPermissions.PREVIEW) || !s.packs().ready(player)) return false;
        s.sessions().show(player, new Target(View.DIALOG, s.index(modelId)).play(animation));
        return true;
    }

    @Override public ItemStack createItem(String modelId, DisplayAnimation animation, World world) {
        return playback(modelId, animation, world).itemStack();
    }

    @Override public AnimationPlayback playback(String modelId, DisplayAnimation animation, World world) {
        ExternalDisplays.requireMain();
        Snapshot s = current();
        return session(s, s.find(modelId), animation, world);
    }

    private AnimationPlaybackImpl session(Snapshot s, Catalog.Model model, DisplayAnimation animation, World world) {
        ApiBridge.animation(model, animation.animation());
        return new AnimationPlaybackImpl(model, s.models().get(s.index(model.id())), animation, world, () -> active == s);
    }

    @Override public WorldDisplay place(Plugin owner, Location location, String modelId, DisplayAnimation animation,
                                        float scale) {
        ExternalDisplays.requireMain();
        Snapshot s = current();
        WorldPreview.scale(scale);
        Catalog.Model model = s.find(modelId);
        return s.displays().place(owner, location.clone(), model, session(s, model, animation,
            Objects.requireNonNull(location.getWorld())), scale);
    }

    @Override public int clear(Plugin owner) {
        ExternalDisplays.requireMain();
        return current().displays().clear(owner.getName());
    }
}
