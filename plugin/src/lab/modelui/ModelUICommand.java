package lab.modelui;

import java.util.List;
import java.util.Locale;
import net.kyori.adventure.text.Component;
import org.bukkit.command.CommandSender;

/** Routes the root command to independent preview, world and administration modules. */
final class ModelUICommand {
    private static final List<String> ROOT = List.of(
        "menu", "grid", "chest", "dialog", "camera", "player", "wardrobe", "world",
        "list", "stop", "reload", "convert", "help");
    private static final List<String> HELP = List.of("preview", "world", "admin");
    private final PreviewCommand preview;
    private final WorldCommand world;
    private final AdminCommand admin;

    ModelUICommand(PreviewCommand preview, WorldCommand world, AdminCommand admin) {
        this.preview = preview;
        this.world = world;
        this.admin = admin;
    }

    boolean execute(CommandSender sender, String[] args) {
        if (args.length == 0) return preview.execute(sender, args);
        return switch (args[0].toLowerCase(Locale.ROOT)) {
            case "help" -> help(sender, args);
            case "world" -> world.execute(sender, args);
            case "reload", "convert" -> admin.execute(sender, args);
            default -> preview.execute(sender, args);
        };
    }

    private boolean help(CommandSender sender, String[] args) {
        if (args.length == 1) {
            sender.sendMessage(Component.text("ModelUI-Lab  ·  分组命令", PreviewViews.COPPER));
            if (sender.hasPermission(ModelUIPermissions.PREVIEW)) {
                sender.sendMessage(Component.text("/modelui <menu|grid|chest|dialog|camera|player|wardrobe>", PreviewViews.MINT)
                    .append(Component.text("    模型与玩家预览", net.kyori.adventure.text.format.NamedTextColor.GRAY)));
                sender.sendMessage(Component.text("/modelui list | stop", PreviewViews.MINT)
                    .append(Component.text("    查看目录或关闭当前预览", net.kyori.adventure.text.format.NamedTextColor.GRAY)));
            }
            world.help(sender);
            admin.help(sender);
            sender.sendMessage(Component.text("/modelui help <preview|world|admin>", PreviewViews.COPPER)
                .append(Component.text("    查看分组帮助", net.kyori.adventure.text.format.NamedTextColor.GRAY)));
            return true;
        }
        switch (args[1].toLowerCase(Locale.ROOT)) {
            case "preview" -> preview.help(sender);
            case "world" -> world.help(sender);
            case "admin" -> admin.help(sender);
            default -> sender.sendMessage(Component.text("帮助分组可选 preview、world、admin。",
                net.kyori.adventure.text.format.NamedTextColor.RED));
        }
        return true;
    }

    List<String> complete(CommandSender sender, String[] args) {
        List<String> root = rootNames(sender);
        if (args.length == 0) return root;
        String mode = args[0].toLowerCase(Locale.ROOT);
        if (args.length == 1) {
            String prefix = mode;
            return root.stream().filter(value -> value.startsWith(prefix)).toList();
        }
        if (mode.equals("world")) return world.complete(sender, args);
        if (mode.equals("reload") || mode.equals("convert")) return List.of();
        if (mode.equals("help")) {
            if (args.length != 2) return List.of();
            String prefix = args[1].toLowerCase(Locale.ROOT);
            return HELP.stream().filter(value -> value.startsWith(prefix)).toList();
        }
        return preview.complete(sender, args);
    }

    private static List<String> rootNames(CommandSender sender) {
        return rootNames(sender::hasPermission);
    }

    static List<String> rootNames(java.util.function.Predicate<String> hasPermission) {
        java.util.ArrayList<String> names = new java.util.ArrayList<>();
        for (String name : ROOT) {
            boolean previewMode = !name.equals("world") && !name.equals("reload") && !name.equals("convert")
                && !name.equals("help");
            if (previewMode && !hasPermission.test(ModelUIPermissions.PREVIEW)) continue;
            if ((name.equals("world")) && !hasPermission.test(ModelUIPermissions.WORLD)) continue;
            if ((name.equals("reload") || name.equals("convert")) && !hasPermission.test(ModelUIPermissions.RELOAD)) continue;
            names.add(name);
        }
        return List.copyOf(names);
    }
}
