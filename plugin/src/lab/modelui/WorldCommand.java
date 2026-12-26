package lab.modelui;

import static lab.modelui.PreviewViews.COPPER;
import static lab.modelui.PreviewViews.MINT;

import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

/** The {@code /modelui world} module for placing and clearing temporary world previews. */
final class WorldCommand {
    private static final List<String> SPEEDS = List.of("1", "0.25", "0.5", "0.75", "1.5", "2", "3", "0");
    private final ModelUIRuntime runtime;

    WorldCommand(ModelUIRuntime runtime) {
        this.runtime = runtime;
    }

    private static void error(CommandSender sender, String text) {
        sender.sendMessage(Component.text(text, NamedTextColor.RED));
    }

    boolean execute(CommandSender sender, String[] args) {
        Catalog catalog = runtime.catalog();
        WorldPreview world = runtime.world();
        if (args.length < 2 || args.length > 5) {
            help(sender);
            return true;
        }
        if (!sender.hasPermission(ModelUIPermissions.WORLD)) {
            error(sender, "没有使用世界预览的权限。");
            return true;
        }
        if (args[1].equalsIgnoreCase("clear") && args.length <= 3) {
            boolean all = args.length == 3 && args[2].equalsIgnoreCase("all");
            if (args.length == 3 && !all || !all && !(sender instanceof Player)) {
                help(sender);
                return true;
            }
            if (all && !sender.hasPermission(ModelUIPermissions.WORLD_CLEAR_ALL)) {
                error(sender, "没有清除全部世界预览的权限。");
                return true;
            }
            int count = world.clear(all ? null : ((Player) sender).getUniqueId());
            sender.sendMessage(Component.text("已移除 " + count + " 个世界预览。", MINT));
            return true;
        }
        if (!(sender instanceof Player player)) {
            error(sender, "世界预览只能由玩家放置。");
            return true;
        }
        if (!runtime.api().current().packs().ready(player)) {
            error(sender, "请先成功加载当前版本的模型资源包。");
            return true;
        }
        int index = catalog.find(args[1]);
        if (index < 0) {
            error(sender, "没有这个模型。输入 /modelui list 查看可用 ID。");
            return true;
        }
        Catalog.Model model = catalog.get(index);
        int clip = args.length > 2 ? model.clip(args[2]) : 0;
        if (clip < 0) {
            PreviewCommand.noClip(sender, model);
            return true;
        }
        int speed = args.length > 3 ? WorldTag.speed(args[3]) : 0;
        if (speed < 0) {
            error(sender, "速度可选 " + String.join("、", SPEEDS) + "，0 为暂停。");
            return true;
        }
        float scale = args.length > 4 ? scale(args[4]) : 1;
        if (scale == 0) {
            error(sender, "缩放范围为 " + WorldPreview.MIN_SCALE + " 到 " + (int) WorldPreview.MAX_SCALE + "。");
            return true;
        }
        if (!world.place(player, model, clip, speed, scale)) {
            error(sender, "每人最多放置 " + WorldPreview.LIMIT + " 个，先用 /modelui world clear 清除。");
            return true;
        }
        String name = clip < model.clips().size() ? model.clips().get(clip) : "动作 " + clip;
        sender.sendMessage(Component.text("已放置 " + model.name() + "  ·  " + name, COPPER)
            .append(Component.text("    /modelui world clear 移除", MINT)));
        return true;
    }

    static float scale(String raw) {
        if (!raw.matches("[0-9]{1,2}(\\.[0-9]{1,3})?|\\.[0-9]{1,3}")) return 0;
        float value = Float.parseFloat(raw);
        return value < WorldPreview.MIN_SCALE || value > WorldPreview.MAX_SCALE ? 0 : value;
    }

    void help(CommandSender sender) {
        if (!sender.hasPermission(ModelUIPermissions.WORLD)) return;
        if (sender instanceof Player) {
            sender.sendMessage(Component.text("/modelui world <模型ID> [动作] [速度] [缩放]    在面前放置模型", MINT));
            sender.sendMessage(Component.text("/modelui world clear    移除自己放置的模型", MINT));
        } else {
            sender.sendMessage(Component.text("/modelui world clear all    移除全部世界模型", MINT));
        }
    }

    List<String> complete(CommandSender sender, String[] args) {
        if (!sender.hasPermission(ModelUIPermissions.WORLD) || args.length < 2) return List.of();
        Catalog catalog = runtime.catalog();
        boolean clear = args[1].equalsIgnoreCase("clear");
        List<String> choices;
        if (args.length == 3 && clear) {
            choices = sender.hasPermission(ModelUIPermissions.WORLD_CLEAR_ALL) ? List.of("all") : List.of();
        } else if (args.length == 2) {
            choices = Stream.concat(sender instanceof Player ? catalog.ids().stream() : Stream.empty(),
                Stream.of("clear")).toList();
        } else if (clear || !(sender instanceof Player)) return List.of();
        else choices = switch (args.length) {
            case 3 -> PreviewCommand.clipChoices(catalog, args[1]);
            case 4 -> SPEEDS;
            case 5 -> List.of("1", "0.5", "2", "4");
            default -> List.of();
        };
        String prefix = args[args.length - 1].toLowerCase(Locale.ROOT);
        return choices.stream().filter(value -> value.toLowerCase(Locale.ROOT).startsWith(prefix)).toList();
    }
}
