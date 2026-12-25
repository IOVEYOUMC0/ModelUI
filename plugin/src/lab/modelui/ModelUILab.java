package lab.modelui;

import java.util.List;
import java.util.logging.Level;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.event.Listener;
import org.bukkit.plugin.java.JavaPlugin;

public final class ModelUILab extends JavaPlugin {
    static final String PERMISSION = "modelui.preview";

    static final String WORLD = "modelui.world";
    static final String WORLD_CLEAR_ALL = "modelui.world.clearall";

    private PreviewSessions sessions;
    private WorldPreview world;
    private GalleryCommand gallery;
    private Listener craftEngine;      // Not by its own type, its class needs CraftEngine
    private Runnable craftEngineEnd = () -> { };

    @Override public void onLoad() {
        if (getServer().getPluginManager().getPlugin("CraftEngine") == null) return;
        try {
            CraftEngineShaders shaders = CraftEngineShaders.register(getDataFolder().toPath(), getLogger());
            craftEngine = shaders;
            craftEngineEnd = shaders::close;
            getLogger().info("已向 CraftEngine 注册工作流步骤 " + CraftEngineShaders.STEP);
        } catch (LinkageError | RuntimeException error) {
            // Older than 26.9.1, or this plugin was reloaded without a restart. Everything else still works.
            getLogger().log(Level.WARNING, "未能向 CraftEngine 注册工作流步骤，可以改用命令行合成器", error);
        }
    }

    @Override public void onEnable() {
        Catalog catalog = Catalog.load(getDataFolder().toPath().resolve("models.tsv"), getLogger()::warning);
        sessions = new PreviewSessions(this, catalog);
        world = new WorldPreview(this);
        gallery = new GalleryCommand(catalog, sessions, world);
        getServer().getPluginManager().registerEvents(sessions, this);
        getServer().getPluginManager().registerEvents(world, this);
        if (craftEngine != null) getServer().getPluginManager().registerEvents(craftEngine, this);
        getLogger().info("已载入 " + catalog.size() + " 款模型和 " + (catalog.looks() - 1) + " 套时装。");
    }

    @Override public void onDisable() {
        if (sessions != null) sessions.closeAll();
        if (world != null) world.clear(null);
        craftEngineEnd.run();
    }

    @Override public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        return gallery.execute(sender, args);
    }

    @Override public List<String> onTabComplete(CommandSender sender, Command command, String label, String[] args) {
        return gallery.complete(sender, args);
    }
}
