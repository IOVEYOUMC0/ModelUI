package lab.modelui;

import static lab.modelui.PreviewViews.COPPER;
import static lab.modelui.PreviewViews.MINT;

import java.util.List;
import java.util.Locale;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import lab.modelui.PreviewViews.Target;
import lab.modelui.PreviewViews.View;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.command.CommandSender;
import org.bukkit.command.ConsoleCommandSender;
import org.bukkit.entity.Player;

final class GalleryCommand {
    private static final List<String> MODES = List.of("menu", "grid", "chest", "dialog", "camera", "slider", "orbit", "stop", "player", "wardrobe", "world", "list", "help");
    private static final List<String> SPEEDS = List.of("1", "0.25", "0.5", "0.75", "1.5", "2", "3", "0");
    private final Catalog catalog;
    private final PreviewSessions sessions;
    private final WorldPreview world;

    GalleryCommand(Catalog catalog, PreviewSessions sessions, WorldPreview world) {
        this.catalog = catalog;
        this.sessions = sessions;
        this.world = world;
    }

    private static View view(String mode) {
        return switch (mode.toLowerCase(Locale.ROOT)) {
            case "menu" -> View.MENU;
            case "grid" -> View.GRID;
            case "chest" -> View.CHEST;
            case "dialog", "camera", "slider", "orbit" -> View.DIALOG;
            case "player" -> View.PLAYER;
            case "wardrobe" -> View.WARDROBE;
            default -> null;
        };
    }

    boolean execute(CommandSender sender, String[] args) {
        String mode = args.length == 0 ? "chest" : args[0];
        if (mode.equalsIgnoreCase("stop") && args.length == 1 && sender instanceof Player player) {
            sessions.stop(player);
            return true;
        }
        if (mode.equalsIgnoreCase("list") && args.length == 1) {
            sender.sendMessage(Component.text("模型图鉴  ·  共 " + catalog.size() + " 款", COPPER));
            for (int i = 0; i < catalog.size(); ++i) {
                Catalog.Model model = catalog.get(i);
                sender.sendMessage(Component.text("  " + (i + 1) + "   " + model.name(), MINT)
                    .append(Component.text("    " + model.id(), NamedTextColor.GRAY))
                    .append(Component.text(model.clips().isEmpty() ? "" : "    " + String.join("、", model.clips()), NamedTextColor.GRAY)));
            }
            sender.sendMessage(Component.text("试衣间  ·  共 " + (catalog.looks() - 1) + " 套", COPPER));
            for (int i = 0; i < catalog.looks(); ++i) {
                Catalog.Outfit look = catalog.outfit(i);
                sender.sendMessage(Component.text("  " + look.name(), MINT)
                    .append(Component.text("    " + look.id(), NamedTextColor.GRAY)));
            }
            return true;
        }
        if (mode.equalsIgnoreCase("world")) {
            if (args.length < 2 || args.length > 5) help(sender);
            else world(sender, args);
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
                sender.sendMessage(Component.text("未找到该在线玩家。", NamedTextColor.RED));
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
            sender.sendMessage(Component.text("没有这个" + (view.player() ? "时装" : "模型")
                + "。输入 /modelui list 查看可用 ID。", COPPER));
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
        if (mode.equalsIgnoreCase("camera")) sessions.camera(target, request, PreviewCamera.DEFAULT);
        else if (mode.equalsIgnoreCase("slider")) sessions.slider(target, request, new PreviewSlider(PreviewCamera.DEFAULT, false));
        else if (mode.equalsIgnoreCase("orbit")) sessions.orbit(target, request, PreviewCamera.DEFAULT);
        else sessions.show(target, request);
        if (sender instanceof ConsoleCommandSender) {
            Catalog.Entry model = view.player() ? catalog.outfit(index) : catalog.get(index);
            sender.sendMessage(Component.text("已发送模型预览  " + mode + "  " + model.name(), MINT));
        }
        return true;
    }

    private static void error(CommandSender sender, String text) { sender.sendMessage(Component.text(text, NamedTextColor.RED)); }

    // world <id> [clip] [speed] [scale]  |  world clear [all]
    private void world(CommandSender sender, String[] args) {
        if (!sender.hasPermission(ModelUILab.WORLD)) { error(sender, "没有使用世界预览的权限。"); return; }
        if (args[1].equalsIgnoreCase("clear") && args.length <= 3) {
            boolean all = args.length == 3 && args[2].equalsIgnoreCase("all");
            if (args.length == 3 && !all || !all && !(sender instanceof Player)) { help(sender); return; }
            if (all && !sender.hasPermission(ModelUILab.WORLD_CLEAR_ALL)) { error(sender, "没有清除全部世界预览的权限。"); return; }
            int count = world.clear(all ? null : ((Player) sender).getUniqueId());
            sender.sendMessage(Component.text("已移除 " + count + " 个世界预览。", MINT));
            return;
        }
        if (!(sender instanceof Player player)) { error(sender, "世界预览只能由玩家放置。"); return; }
        int index = catalog.find(args[1]);
        if (index < 0) { error(sender, "没有这个模型。输入 /modelui list 查看可用 ID。"); return; }
        Catalog.Model model = catalog.get(index);
        int clip = args.length > 2 ? model.clip(args[2]) : 0;
        if (clip < 0) {
            noClip(sender, model);
            return;
        }
        int speed = args.length > 3 ? WorldTag.speed(args[3]) : 0;
        if (speed < 0) { error(sender, "速度可选 " + String.join("、", SPEEDS) + "，0 为暂停。"); return; }
        float scale = args.length > 4 ? scale(args[4]) : 1;
        if (scale == 0) { error(sender, "缩放范围为 " + WorldPreview.MIN_SCALE + " 到 " + (int) WorldPreview.MAX_SCALE + "。"); return; }
        if (!world.place(player, model, clip, speed, scale)) {
            error(sender, "每人最多放置 " + WorldPreview.LIMIT + " 个，先用 /modelui world clear 清除。");
            return;
        }
        String name = clip < model.clips().size() ? model.clips().get(clip) : "动作 " + clip;
        sender.sendMessage(Component.text("已放置 " + model.name() + "  ·  " + name, COPPER)
            .append(Component.text("    /modelui world clear 移除", MINT)));
    }

    // 0 = invalid
    static float scale(String raw) {
        if (!raw.matches("[0-9]{1,2}(\\.[0-9]{1,3})?|\\.[0-9]{1,3}")) return 0;
        float value = Float.parseFloat(raw);
        return value < WorldPreview.MIN_SCALE || value > WorldPreview.MAX_SCALE ? 0 : value;
    }

    private static void noClip(CommandSender sender, Catalog.Model model) {
        error(sender, "没有这个动作。" + (model.clips().isEmpty() ? "请输入 0–" + (WorldTag.CLIPS - 1) + " 的动作序号。"
            : "可用动作  " + String.join("、", model.clips())));
    }

    private static void help(CommandSender sender) {
        String suffix = sender instanceof ConsoleCommandSender ? " <在线玩家> [模型ID]" : " [模型ID]";
        sender.sendMessage(Component.text("模型图鉴  ·  预览命令", COPPER));
        sender.sendMessage(Component.text("/modelui menu" + suffix + "    模型中心，点击图片切换或查看详情", MINT));
        sender.sendMessage(Component.text("/modelui grid" + suffix + "    多款同屏，左键选中，右键查看详情", MINT));
        sender.sendMessage(Component.text("/modelui chest" + suffix + " [动作]    箱子菜单", MINT));
        sender.sendMessage(Component.text("/modelui dialog" + suffix + " [动作]    原版对话框", MINT));
        sender.sendMessage(Component.text("/modelui camera" + suffix + "    滚轮调节，点数字进滑条，点箭头续滚", MINT));
        sender.sendMessage(Component.text("/modelui slider" + suffix + "    左右拖动旋转", MINT));
        sender.sendMessage(Component.text("/modelui orbit" + suffix + "    HUD 循环滚轮，潜行缩放，交换副手键返回", MINT));
        if (sender instanceof Player) sender.sendMessage(Component.text("/modelui stop    退出取景", MINT));
        String outfit = suffix.replace("模型ID", "时装ID");
        sender.sendMessage(Component.text("/modelui player" + outfit + "    玩家全身像", MINT));
        sender.sendMessage(Component.text("/modelui wardrobe" + outfit + "    箱子试衣间", MINT));
        if (sender instanceof Player) {
            sender.sendMessage(Component.text("/modelui world <模型ID> [动作] [速度] [缩放]    在面前放置世界模型", MINT));
            sender.sendMessage(Component.text("/modelui world clear    移除自己放置的世界模型", MINT));
        } else sender.sendMessage(Component.text("/modelui world clear all    移除全部世界模型", MINT));
        sender.sendMessage(Component.text("/modelui list    查看所有模型和时装", MINT));
    }

    List<String> complete(CommandSender sender, String[] args) {
        if (args.length == 0 || !sender.hasPermission(ModelUILab.PERMISSION)) return List.of();
        String prefix = args[args.length - 1].toLowerCase(Locale.ROOT);
        List<String> choices;
        if (args.length == 1) choices = MODES;
        else if (args[0].equalsIgnoreCase("world")) choices = worldChoices(sender, args);
        else if (view(args[0]) == null) return List.of();
        else if (sender instanceof ConsoleCommandSender && args.length == 2) {
            choices = Bukkit.getOnlinePlayers().stream().map(Player::getName).toList();
        } else if ((sender instanceof ConsoleCommandSender && args.length == 3)
                || (sender instanceof Player && args.length == 2)) {
            choices = view(args[0]).player() ? catalog.outfitIds() : catalog.ids();
        } else if (args.length == (sender instanceof Player ? 3 : 4) && (view(args[0]) == View.CHEST || args[0].equalsIgnoreCase("dialog"))) {
            choices = clipChoices(args[args.length - 2]);
        } else return List.of();
        return choices.stream().filter(s -> s.toLowerCase(Locale.ROOT).startsWith(prefix)).toList();
    }

    private List<String> clipChoices(String id) {
        int index = catalog.find(id);
        List<String> clips = index < 0 ? List.of() : catalog.get(index).clips();
        // A name with a space cannot be one argument. Its number works instead.
        return IntStream.range(0, clips.size()).mapToObj(i -> clips.get(i).matches("\\S+") ? clips.get(i) : "" + i).toList();
    }

    private List<String> worldChoices(CommandSender sender, String[] args) {
        if (!sender.hasPermission(ModelUILab.WORLD)) return List.of();
        boolean clear = args[1].equalsIgnoreCase("clear");
        if (args.length == 3 && clear) return sender.hasPermission(ModelUILab.WORLD_CLEAR_ALL) ? List.of("all") : List.of();
        if (args.length == 2) {
            return Stream.concat(sender instanceof Player ? catalog.ids().stream() : Stream.empty(), Stream.of("clear")).toList();
        }
        if (clear || !(sender instanceof Player)) return List.of();
        return switch (args.length) {
            case 3 -> clipChoices(args[1]);
            case 4 -> SPEEDS;
            case 5 -> List.of("1", "0.5", "2", "4");
            default -> List.of();
        };
    }
}
