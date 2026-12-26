package lab.modelui;

import java.util.List;
import java.util.logging.Level;
import lab.modelui.api.ModelUIService;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.event.Listener;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.plugin.ServicePriority;

public final class ModelUILab extends JavaPlugin {
    private ModelUIRuntime runtime;
    private ModelUICommand command;
    private ConverterService converter;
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
        saveDefaultConfig();
        converter = new ConverterService(this);
        runtime = new ModelUIRuntime(this);
        Catalog catalog = ModelUIStorage.startup(this);
        runtime.start(catalog);
        command = new ModelUICommand(new PreviewCommand(runtime), new WorldCommand(runtime),
            new AdminCommand(this, runtime, converter));
        getServer().getServicesManager().register(ModelUIService.class, runtime.api(), this, ServicePriority.Normal);
        if (craftEngine != null) getServer().getPluginManager().registerEvents(craftEngine, this);
        getLogger().info("已载入 " + catalog.size() + " 款模型和 " + (catalog.looks() - 1) + " 套时装。");
    }

    @Override public void onDisable() {
        if (runtime != null && runtime.api() != null) {
            getServer().getServicesManager().unregister(ModelUIService.class, runtime.api());
        }
        if (converter != null) converter.close();
        if (runtime != null) runtime.stop();
        craftEngineEnd.run();
    }

    @Override public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        return this.command.execute(sender, args);
    }

    @Override public List<String> onTabComplete(CommandSender sender, Command command, String label, String[] args) {
        return this.command.complete(sender, args);
    }
}
