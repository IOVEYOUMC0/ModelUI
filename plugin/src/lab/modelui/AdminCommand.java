package lab.modelui;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.logging.Level;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.command.CommandSender;
import org.bukkit.plugin.Plugin;

/** Administrative catalog reload and offline converter pipeline. */
final class AdminCommand {
    private final Plugin plugin;
    private final ModelUIRuntime runtime;
    private final ConverterService converter;

    AdminCommand(Plugin plugin, ModelUIRuntime runtime, ConverterService converter) {
        this.plugin = plugin;
        this.runtime = runtime;
        this.converter = converter;
    }

    boolean execute(CommandSender sender, String[] args) {
        if (!sender.hasPermission(ModelUIPermissions.RELOAD)) {
            sender.sendMessage(Component.text("没有重载 ModelUI 的权限。", NamedTextColor.RED));
            return true;
        }
        if (args.length != 1) {
            help(sender);
            return true;
        }
        boolean convert = args[0].equalsIgnoreCase("convert") || plugin.getConfig().getBoolean("converter.enabled");
        Path data = ModelUIStorage.data(plugin);
        Path published = ModelUIStorage.published(plugin);
        Path file = ModelUIStorage.activeCatalog(plugin);
        if (convert && (published == null || !data.equals(published.getParent())
                || published.equals(ModelUIStorage.resolve(data, plugin.getConfig().getString("converter.project-root"))))) {
            sender.sendMessage(Component.text("转换输出必须是独立的直接子目录。", NamedTextColor.RED));
            return true;
        }
        converter.run(convert, file, result -> install(sender, published, result));
        return true;
    }

    void startup(Path folder) {
        converter.run(false, folder, result -> install(plugin.getServer().getConsoleSender(), folder, result));
    }

    private void install(CommandSender sender, Path published, ConverterService.Result result) {
        if (result.error() != null) {
            sender.sendMessage(Component.text("ModelUI 重载失败：" + result.error(), NamedTextColor.RED));
            return;
        }
        var build = result.build();
        try {
            if (build.module() != null) build.checkUnchanged(result.staging() == null ? published : result.staging());
            var config = plugin.getConfig();
            var delivery = build.pack() == null ? null : PackPublisher.prepare(build.pack(),
                build.module() == null ? "" : config.getString("converter.resource-pack.url", ""),
                config.getString("converter.resource-pack.prompt", "ModelUI model pack"),
                config.getBoolean("converter.resource-pack.force", false));
            if (build.module() == null && build.catalog().sameAs(runtime.catalog())
                    && runtime.api().resourceVersion().isEmpty()) {
                sender.sendMessage(Component.text("ModelUI 手动目录未变化。", NamedTextColor.GREEN));
                return;
            }
            Runnable commit = () -> runtime.reload(build, delivery);
            if (result.staging() == null) commit.run();
            else converter.cleanup(ArtifactStore.install(result.staging(), published, commit));
            sender.sendMessage(Component.text("ModelUI 已提交。" + (delivery == null ? " 手动管理的目录。"
                : delivery.request() == null ? " 等待外部资源包管理器确认加载。" : " 玩家加载成功后开放模型。"),
                NamedTextColor.GREEN));
        } catch (IOException | RuntimeException | LinkageError error) {
            plugin.getLogger().log(Level.SEVERE, "ModelUI 安装失败", error);
            sender.sendMessage(Component.text("ModelUI 安装失败：" + error, NamedTextColor.RED));
        }
    }

    void help(CommandSender sender) {
        if (!sender.hasPermission(ModelUIPermissions.RELOAD)) return;
        sender.sendMessage(Component.text("/modelui reload    热重载目录；转换器开启时先生成新制品", NamedTextColor.AQUA));
        sender.sendMessage(Component.text("/modelui convert    调用配置的离线构建器并热重载", NamedTextColor.AQUA));
    }

    List<String> complete(CommandSender sender, String[] args) {
        if (!sender.hasPermission(ModelUIPermissions.RELOAD) || args.length > 1) return List.of();
        String prefix = args.length == 0 ? "" : args[0].toLowerCase(Locale.ROOT);
        return List.of("reload", "convert").stream().filter(value -> value.startsWith(prefix)).toList();
    }
}
