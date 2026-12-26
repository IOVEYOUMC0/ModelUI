package lab.modelui;

import static lab.modelui.PreviewViews.COPPER;
import static lab.modelui.PreviewViews.MINT;

import java.util.List;
import java.util.Locale;
import java.util.stream.IntStream;
import lab.modelui.PreviewViews.Target;
import lab.modelui.PreviewViews.View;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.command.CommandSender;
import org.bukkit.command.ConsoleCommandSender;
import org.bukkit.entity.Player;

/** Commands that choose a catalog entry and open one of ModelUI's preview surfaces. */
final class PreviewCommand {
    static final List<String> MODES = List.of(
        "menu", "grid", "chest", "dialog", "camera", "player", "wardrobe", "stop", "list");
    private final ModelUIRuntime runtime;

    PreviewCommand(ModelUIRuntime runtime) {
        this.runtime = runtime;
    }

    private static View view(String mode) {
        return switch (mode.toLowerCase(Locale.ROOT)) {
            case "menu" -> View.MENU;
            case "grid" -> View.GRID;
            case "chest" -> View.CHEST;
            case "dialog", "camera" -> View.DIALOG;
            case "player" -> View.PLAYER;
            case "wardrobe" -> View.WARDROBE;
            default -> null;
        };
    }

    private static void error(CommandSender sender, String text) {
        sender.sendMessage(Component.text(text, NamedTextColor.RED));
    }

    boolean execute(CommandSender sender, String[] args) {
        if (!sender.hasPermission(ModelUIPermissions.PREVIEW)) {
            error(sender, "没有使用模型预览的权限。");
            return true;
        }
        Catalog catalog = runtime.catalog();
        String mode = args.length == 0 ? "chest" : args[0];
        if (mode.equalsIgnoreCase("stop") && args.length == 1 && sender instanceof Player player) {
            runtime.sessions().stop(player);
            return true;
        }
        if (mode.equalsIgnoreCase("list") && args.length == 1) {
            list(sender, catalog);
            return true;
        }
        View view = view(mode);
        if (view == null) {
            help(sender);
            return true;
        }
        Player target;
        int idArg;
        int clips = view == View.CHEST || mode.equalsIgnoreCase("dialog") ? 1 : 0;
        if (sender instanceof Player player && args.length <= 2 + clips) {
            target = player;
            idArg = 1;
        } else if (sender instanceof ConsoleCommandSender && args.length >= 2 && args.length <= 3 + clips) {
            target = Bukkit.getPlayerExact(args[1]);
            if (target == null) {
                error(sender, "未找到该在线玩家。");
                return true;
            }
            idArg = 2;
        } else {
            help(sender);
            return true;
        }
        int index = view == View.WARDROBE && catalog.looks() > 1 ? 1 : 0;
        if (args.length > idArg) {
            index = view.player() ? catalog.findOutfit(args[idArg]) : catalog.find(args[idArg]);
        }
        if (index < 0) {
            error(sender, "没有这个" + (view.player() ? "时装" : "模型")
                + "。输入 /modelui list 查看可用 ID。");
            return true;
        }
        Target request = new Target(view, index);
        if (args.length > idArg + 1) {
            Catalog.Model model = catalog.get(index);
            int clip = model.clip(args[idArg + 1]);
            if (clip < 0) {
                noClip(sender, model);
                return true;
            }
            request = request.play(clip);
        }
        if (mode.equalsIgnoreCase("camera")) runtime.sessions().camera(target, request, PreviewCamera.DEFAULT);
        else runtime.sessions().show(target, request);
        if (sender instanceof ConsoleCommandSender) {
            Catalog.Entry model = view.player() ? catalog.outfit(index) : catalog.get(index);
            sender.sendMessage(Component.text("已发送模型预览  " + mode + "  " + model.name(), MINT));
        }
        return true;
    }

    private static void list(CommandSender sender, Catalog catalog) {
        sender.sendMessage(Component.text("模型图鉴  ·  共 " + catalog.size() + " 款", COPPER));
        for (int i = 0; i < catalog.size(); ++i) {
            Catalog.Model model = catalog.get(i);
            sender.sendMessage(Component.text("  " + (i + 1) + "   " + model.name(), MINT)
                .append(Component.text("    " + model.id(), NamedTextColor.GRAY))
                .append(Component.text(model.clips().isEmpty() ? "" : "    " + String.join("、", model.clips()),
                    NamedTextColor.GRAY)));
        }
        sender.sendMessage(Component.text("试衣间  ·  共 " + (catalog.looks() - 1) + " 套", COPPER));
        for (int i = 0; i < catalog.looks(); ++i) {
            Catalog.Outfit look = catalog.outfit(i);
            sender.sendMessage(Component.text("  " + look.name(), MINT)
                .append(Component.text("    " + look.id(), NamedTextColor.GRAY)));
        }
    }

    static void noClip(CommandSender sender, Catalog.Model model) {
        error(sender, "没有这个动作。" + (model.clips().isEmpty() ? "请输入 0–" + (WorldTag.CLIPS - 1) + " 的动作序号。"
            : "可用动作  " + String.join("、", model.clips())));
    }

    static List<String> clipChoices(Catalog catalog, String id) {
        int index = catalog.find(id);
        List<String> clips = index < 0 ? List.of() : catalog.get(index).clips();
        return IntStream.range(0, clips.size())
            .mapToObj(i -> clips.get(i).matches("\\S+") ? clips.get(i) : "" + i).toList();
    }

    void help(CommandSender sender) {
        if (!sender.hasPermission(ModelUIPermissions.PREVIEW)) return;
        String suffix = sender instanceof ConsoleCommandSender ? " <在线玩家> [模型ID]" : " [模型ID]";
        sender.sendMessage(Component.text("模型预览", COPPER));
        sender.sendMessage(Component.text("/modelui menu" + suffix + "    模型中心", MINT));
        sender.sendMessage(Component.text("/modelui grid" + suffix + "    多款模型图鉴", MINT));
        sender.sendMessage(Component.text("/modelui chest" + suffix + " [动作]    箱子预览", MINT));
        sender.sendMessage(Component.text("/modelui dialog" + suffix + " [动作]    原版 Dialog 单款预览", MINT));
        sender.sendMessage(Component.text("/modelui camera" + suffix + "    固定大模型工作室", MINT));
        sender.sendMessage(Component.text("/modelui list    查看模型、动作和时装 ID", MINT));
        if (sender instanceof Player) sender.sendMessage(Component.text("/modelui stop    关闭当前预览", MINT));
        String outfit = suffix.replace("模型ID", "时装ID");
        sender.sendMessage(Component.text("/modelui player" + outfit + "    玩家全身像", MINT));
        sender.sendMessage(Component.text("/modelui wardrobe" + outfit + "    玩家试衣间", MINT));
    }

    List<String> complete(CommandSender sender, String[] args) {
        if (!sender.hasPermission(ModelUIPermissions.PREVIEW)) return List.of();
        Catalog catalog = runtime.catalog();
        String prefix = args.length == 0 ? "" : args[args.length - 1].toLowerCase(Locale.ROOT);
        List<String> choices;
        if (args.length <= 1) choices = MODES;
        else if (view(args[0]) == null) return List.of();
        else if (sender instanceof ConsoleCommandSender && args.length == 2) {
            choices = Bukkit.getOnlinePlayers().stream().map(Player::getName).toList();
        } else if ((sender instanceof ConsoleCommandSender && args.length == 3)
            || (sender instanceof Player && args.length == 2)) {
            choices = view(args[0]).player() ? catalog.outfitIds() : catalog.ids();
        } else if (args.length == (sender instanceof Player ? 3 : 4)
            && (view(args[0]) == View.CHEST || args[0].equalsIgnoreCase("dialog"))) {
            choices = clipChoices(catalog, args[args.length - 2]);
        } else return List.of();
        return choices.stream().filter(value -> value.toLowerCase(Locale.ROOT).startsWith(prefix)).toList();
    }
}
