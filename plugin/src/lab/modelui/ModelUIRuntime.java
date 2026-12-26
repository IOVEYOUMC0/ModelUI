package lab.modelui;

import java.util.logging.Level;
import org.bukkit.event.HandlerList;
import org.bukkit.plugin.Plugin;
import org.bukkit.scheduler.BukkitTask;

/** Persistent entity owners with generation-specific catalogs and GUI listeners. */
final class ModelUIRuntime {
    private final Plugin plugin;
    private final PackPublisher packs;
    private final WorldPreview world;
    private final ExternalDisplays external;
    private volatile ModelUIServiceImpl api;
    private BukkitTask ticker;

    ModelUIRuntime(Plugin plugin) {
        this.plugin = plugin;
        packs = new PackPublisher(plugin);
        world = new WorldPreview(plugin, packs);
        external = new ExternalDisplays(plugin, plugin.getConfig().getInt("api.max-displays-per-plugin", 256), packs);
    }

    void start(Catalog catalog) {
        var manager = plugin.getServer().getPluginManager();
        var sessions = new PreviewSessions(plugin, catalog, packs);
        api = new ModelUIServiceImpl(ArtifactStore.Build.local(catalog), sessions, external, packs);
        manager.registerEvents(packs, plugin);
        manager.registerEvents(sessions, plugin);
        manager.registerEvents(world, plugin);
        manager.registerEvents(external, plugin);
        external.migrate(catalog);
        ticker = plugin.getServer().getScheduler().runTaskTimer(plugin, () -> {
            external.tick();
            world.tick();
        }, 1, 1);
    }

    void reload(ArtifactStore.Build build, PackPublisher.Delivery delivery) {
        var old = sessions();
        var sessions = new PreviewSessions(plugin, build.catalog(), packs);
        var snapshot = ModelUIServiceImpl.snapshot(build, sessions, external, packs);
        try {
            plugin.getServer().getPluginManager().registerEvents(sessions, plugin);
        } catch (RuntimeException | Error e) {
            HandlerList.unregisterAll(sessions);
            throw e;
        }
        api.publish(snapshot);
        packs.metadata(build.details());
        // Past the commit point. Cleanup and individual network failures cannot roll back a visible generation.
        retire(() -> packs.deploy(delivery));
        retire(old::unregister);
        retire(() -> world.clear(null));
        retire(() -> external.migrate(build.catalog()));
    }

    private void retire(Runnable action) {
        try { action.run(); }
        catch (RuntimeException | LinkageError e) {
            plugin.getLogger().log(Level.SEVERE, "ModelUI post-commit cleanup or delivery failed", e);
        }
    }

    void stop() {
        if (ticker != null) ticker.cancel();
        if (api != null) {
            var old = sessions();
            api.close();
            retire(old::unregister);
        }
        retire(external::clearAll);
        retire(() -> world.clear(null));
        retire(packs::close);
        HandlerList.unregisterAll(external);
        HandlerList.unregisterAll(world);
        HandlerList.unregisterAll(packs);
    }

    void waiting() { packs.waiting(); }
    Catalog catalog() { return api.current().build().catalog(); }
    PreviewSessions sessions() { return api.current().sessions(); }
    WorldPreview world() { return world; }
    ModelUIServiceImpl api() { return api; }
}
