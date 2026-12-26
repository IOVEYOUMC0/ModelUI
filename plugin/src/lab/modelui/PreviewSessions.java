package lab.modelui;

import io.papermc.paper.connection.PlayerGameConnection;
import io.papermc.paper.dialog.Dialog;
import io.papermc.paper.event.player.PlayerCustomClickEvent;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import lab.modelui.PreviewViews.Action;
import lab.modelui.PreviewViews.Chest;
import lab.modelui.PreviewViews.Grid;
import lab.modelui.PreviewViews.Menu;
import lab.modelui.PreviewViews.Page;
import lab.modelui.PreviewViews.Target;
import lab.modelui.PreviewViews.View;
import net.kyori.adventure.key.Key;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.HandlerList;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.inventory.InventoryOpenEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.Plugin;

public final class PreviewSessions implements Listener {
    private final Plugin plugin;
    private final Catalog catalog;
    private final Map<UUID, Page> dialogs = new HashMap<>();

    private final PackPublisher packs;
    private boolean retired;

    PreviewSessions(Plugin plugin, Catalog catalog, PackPublisher packs) {
        this.packs = packs;
        this.plugin = plugin;
        this.catalog = catalog;
    }

    void closeAll() {
        for (Player player : Bukkit.getOnlinePlayers()) {
            // No Paper API identifies a later dialog opened by another plugin.
            if (player.getOpenInventory().getTopInventory().getHolder() instanceof Menu) {
                player.closeInventory();
            }
        }
        dialogs.clear();
    }

    void unregister() {
        retired = true;
        dialogs.clear();
        HandlerList.unregisterAll(this);
        closeAll();
    }

    void show(Player player, Target target) {
        if (retired || !packs.ready(player)) {
            player.sendMessage("请先成功加载当前版本的模型资源包。");
            return;
        }
        UUID owner = player.getUniqueId();
        Page previous = dialogs.remove(owner);
        boolean inMenu = player.getOpenInventory().getTopInventory().getHolder() instanceof Menu;
        switch (target.view()) {
            case MENU, DIALOG, PLAYER -> {
                if (inMenu) player.closeInventory();
                Page page = new Page(target.view().player() ? Wardrobe.resolve(player, target) : target);
                Dialog dialog = switch (target.view()) {
                    case MENU -> PreviewViews.menu(player, catalog, page);
                    case PLAYER -> Wardrobe.dialog(player, catalog, page);
                    default -> PreviewViews.dialog(catalog, page);
                };
                player.showDialog(dialog);
                dialogs.put(owner, page);
            }
            case CHEST, GRID, WARDROBE, EXIT -> {
                // NONE keeps the cursor in place on dialog-to-dialog transitions.
                // Explicitly leave the dialog before opening a container or exiting.
                if (previous != null) player.closeDialog();
                switch (target.view()) {
                    case CHEST -> player.openInventory(new Chest(owner, catalog, target).getInventory());
                    case GRID -> player.openInventory(new Grid(owner, catalog, target).getInventory());
                    case WARDROBE -> player.openInventory(new Wardrobe.Chest(player, catalog,
                        Wardrobe.resolve(player, target)).getInventory());
                    case EXIT -> { if (inMenu) player.closeInventory(); }
                }
            }
        }
    }

    void camera(Player player, Target target, PreviewCamera camera) {
        if (player.getOpenInventory().getTopInventory().getHolder() instanceof Menu) player.closeInventory();
        if (retired || !packs.ready(player)) return;
        Page page = new Page(target, camera);
        player.showDialog(camera.dialog(player, catalog, page));
        dialogs.put(player.getUniqueId(), page);
    }

    void stop(Player player) {
        dialogs.remove(player.getUniqueId()); // May have been superseded by another plugin.
    }

    @EventHandler public void dialogClick(PlayerCustomClickEvent event) {
        Key key = event.getIdentifier();
        if (!key.namespace().equals(PreviewViews.NAMESPACE) || !(event.getCommonConnection() instanceof PlayerGameConnection game)) return;
        // Resolve the per-player page on the server thread. A replacement page
        // gets a new key before the next queued click can run.
        Bukkit.getScheduler().runTask(plugin, () -> {
            Player player = game.getPlayer();
            UUID owner = player.getUniqueId();
            Page page = dialogs.get(owner);
            if (retired || page == null || !player.isOnline() || !packs.ready(player)) return;
            Action action = page.action(key.value());
            if (action == null) return;
            Target current = page.target();
            if (!player.hasPermission(ModelUIPermissions.PREVIEW)) show(player, current.open(View.EXIT));
            else if (action == Action.CAMERA) camera(player, current, PreviewCamera.start(current));
            else if (action == Action.BACK) show(player, current);
            else {
                PreviewCamera moved = page.camera() == null ? null : page.camera().apply(action);
                if (moved != null) {
                    camera(player, current, moved);
                    return;
                }
                Target next = action.target(catalog, current);
                show(player, next != null ? next : current.open(View.EXIT));
            }
        });
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void click(InventoryClickEvent event) {
        if (!(event.getView().getTopInventory().getHolder() instanceof Menu menu)) return;
        boolean denied = event.isCancelled();
        event.setCancelled(true);
        if (denied || menu.pending || !(event.getWhoClicked() instanceof Player player)
                || !menu.owner.equals(player.getUniqueId())) return;
        Target target = menu.click(catalog, event.getRawSlot(), event.getClick());
        if (target == null) return;
        menu.pending = true;
        Bukkit.getScheduler().runTask(plugin, () -> {
            if (retired || !packs.ready(player) || !player.isOnline() || player.getOpenInventory().getTopInventory().getHolder() != menu) return;
            menu.pending = false;
            if (!player.hasPermission(ModelUIPermissions.PREVIEW)) player.closeInventory();
            else show(player, target);
        });
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void drag(InventoryDragEvent event) {
        if (event.getView().getTopInventory().getHolder() instanceof Menu) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void opened(InventoryOpenEvent event) {
        dialogs.remove(event.getPlayer().getUniqueId());
    }

    @EventHandler public void quit(PlayerQuitEvent event) {
        dialogs.remove(event.getPlayer().getUniqueId());
    }
}
