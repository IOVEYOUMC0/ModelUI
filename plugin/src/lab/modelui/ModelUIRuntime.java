package lab.modelui;

import org.bukkit.event.HandlerList;
import org.bukkit.plugin.Plugin;

/** Owns the hot-reloadable catalog, previews, temporary displays and public API state. */
final class ModelUIRuntime {
    private final Plugin plugin;
    private Catalog catalog;
    private PreviewSessions sessions;
    private WorldPreview world;
    private ExternalDisplays external;
    private ModelUIServiceImpl api;

    ModelUIRuntime(Plugin plugin) {
        this.plugin = plugin;
    }

    void start(Catalog next) {
        if (catalog != null) throw new IllegalStateException("runtime already started");
        catalog = next;
        sessions = new PreviewSessions(plugin, next);
        world = new WorldPreview(plugin);
        external = new ExternalDisplays(plugin, plugin.getConfig().getInt("api.max-displays-per-plugin", 256));
        if (api == null) api = new ModelUIServiceImpl(next, sessions, external);
        else api.reload(next, sessions, external);
        plugin.getServer().getPluginManager().registerEvents(sessions, plugin);
        plugin.getServer().getPluginManager().registerEvents(world, plugin);
        plugin.getServer().getPluginManager().registerEvents(external, plugin);
    }

    void reload(Catalog next) {
        stop();
        catalog = null;
        start(next);
    }

    void stop() {
        if (sessions != null) sessions.unregister();
        if (external != null) {
            external.clearAll();
            HandlerList.unregisterAll(external);
        }
        if (world != null) {
            world.clear(null);
            HandlerList.unregisterAll(world);
        }
        sessions = null;
        external = null;
        world = null;
    }

    Catalog catalog() {
        if (catalog == null) throw new IllegalStateException("runtime is not started");
        return catalog;
    }

    PreviewSessions sessions() {
        return sessions;
    }

    WorldPreview world() {
        return world;
    }

    ModelUIServiceImpl api() {
        return api;
    }
}
