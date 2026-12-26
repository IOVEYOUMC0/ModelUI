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
        if (args[0].equalsIgnoreCase("convert") || plugin.getConfig().getBoolean("converter.enabled", false)) {
            convert(sender);
        } else {
            reloadExisting(sender);
        }
        return true;
    }

    private void convert(CommandSender sender) {
        sender.sendMessage(Component.text("开始生成模型资源包，完成后将热重载目录。", NamedTextColor.GOLD));
        converter.convert(result -> {
            if (!result.success()) {
                sender.sendMessage(Component.text("ModelUI 转换失败。\n" + result.message(), NamedTextColor.RED));
                return;
            }
            Path data = ModelUIStorage.data(plugin);
            Path published = ModelUIStorage.published(plugin);
            if (published == null || !data.equals(published.getParent())) {
                ArtifactStore.deleteTree(result.staging(), data);
                sender.sendMessage(Component.text("converter.output-directory 必须是数据目录的直接子目录。",
                    NamedTextColor.RED));
                return;
            }
            try {
                Catalog next = ModelUIStorage.load(result.staging().resolve("models.tsv"), plugin.getLogger());
                ArtifactStore.install(result.staging(), published);
                runtime.reload(next);
            } catch (IOException | RuntimeException error) {
                ArtifactStore.deleteTree(result.staging(), data);
                plugin.getLogger().log(Level.SEVERE, "无法安装自动生成的 ModelUI 制品", error);
                sender.sendMessage(Component.text("ModelUI 新制品安装失败，旧版本保持不变：" + error.getMessage(),
                    NamedTextColor.RED));
                return;
            }
            String url = plugin.getConfig().getString("converter.resource-pack.url", "");
            try {
                int pushed = PackPublisher.publish(plugin, published.resolve("ModelUI-Lab.zip"), url,
                    plugin.getConfig().getString("converter.resource-pack.prompt", "ModelUI model pack"),
                    plugin.getConfig().getBoolean("converter.resource-pack.force", false));
                sender.sendMessage(Component.text("ModelUI 已生成并热重载。", NamedTextColor.GREEN)
                    .append(Component.text(url == null || url.isBlank()
                        ? " 未配置资源包 URL，客户端不会自动下载。"
                        : " 已向 " + pushed + " 名在线玩家发送资源包。", NamedTextColor.GRAY)));
            } catch (IOException error) {
                sender.sendMessage(Component.text("模型目录已热重载，但资源包推送失败：" + error.getMessage(),
                    NamedTextColor.RED));
            }
        });
    }

    private void reloadExisting(CommandSender sender) {
        try {
            runtime.reload(ModelUIStorage.load(ModelUIStorage.activeCatalog(plugin), plugin.getLogger()));
            sender.sendMessage(Component.text("ModelUI 目录已重新载入。", NamedTextColor.GREEN));
        } catch (IOException | RuntimeException error) {
            sender.sendMessage(Component.text("重载失败，旧目录保持不变：" + error.getMessage(), NamedTextColor.RED));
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
