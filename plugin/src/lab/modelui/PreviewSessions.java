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
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.inventory.InventoryOpenEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.Plugin;

public final class PreviewSessions implements Listener {
    private final Plugin plugin;
    private final Catalog catalog;
    private final Map<UUID, Page> dialogs = new HashMap<>();
    private final OrbitPreview orbit;

    PreviewSessions(Plugin plugin, Catalog catalog) {
        this.plugin = plugin;
        this.catalog = catalog;
        orbit = new OrbitPreview(plugin, catalog, this);
        plugin.getServer().getPluginManager().registerEvents(orbit, plugin);
    }

    void closeAll() {
        orbit.closeAll();
        for (Player player : Bukkit.getOnlinePlayers()) {
            if (dialogs.containsKey(player.getUniqueId())) player.closeDialog();
            if (player.getOpenInventory().getTopInventory().getHolder() instanceof Menu) {
                player.closeInventory();
            }
        }
        dialogs.clear();
    }

    void show(Player player, Target target) {
        orbit.stop(player);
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
        orbit.stop(player);
        if (player.getOpenInventory().getTopInventory().getHolder() instanceof Menu) player.closeInventory();
        Page page = new Page(target);
        player.showDialog(camera.dialog(player, catalog, page));
        dialogs.put(player.getUniqueId(), page);
    }

    void slider(Player player, Target target, PreviewSlider slider) {
        orbit.stop(player);
        if (player.getOpenInventory().getTopInventory().getHolder() instanceof Menu) player.closeInventory();
        Page page = new Page(target, slider);
        player.showDialog(slider.dialog(player, catalog, page));
        dialogs.put(player.getUniqueId(), page);
    }

    void orbit(Player player, Target target, PreviewCamera camera) {
        if (dialogs.remove(player.getUniqueId()) != null) player.closeDialog();
        if (player.getOpenInventory().getTopInventory().getHolder() instanceof Menu) player.closeInventory();
        orbit.start(player, target, camera);
    }

    void stop(Player player) {
        orbit.stop(player);
        if (dialogs.remove(player.getUniqueId()) != null) player.closeDialog();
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
            if (page == null || !player.isOnline()) return;
            Action action = page.action(key.value());
            PreviewCamera lens = page.mark(key.value());
            if (action == null && lens == null) return;
            Target current = page.target();
            if (!player.hasPermission(ModelUILab.PERMISSION)) show(player, current.open(View.EXIT));
            else if (lens != null) {
                if (page.continues(key.value())) camera(player, current, lens);
                else slider(player, current, new PreviewSlider(lens, false));
            }
            else if (action == Action.CAMERA) camera(player, current, PreviewCamera.start(current));
            else if (action == Action.SLIDE && page.slider() == null) {
                slider(player, current, new PreviewSlider(PreviewCamera.start(current), false));
            }
            else if (action == Action.BACK) show(player, current);
            else if (page.slider() != null) {
                PreviewSlider dial = page.slider();
                if (action == Action.RESET_SLIDER) {
                    slider(player, current, new PreviewSlider(PreviewCamera.start(current), false));
                    return;
                }
                var response = event.getDialogResponseView();
                PreviewCamera selected = dial.select(response == null ? null : response.getFloat(PreviewSlider.INPUT));
                if (selected == null) return;
                switch (action) {
                    case SLIDE, PRECISION -> slider(player, current,
                        new PreviewSlider(selected, action == Action.PRECISION ? !dial.fine() : dial.fine()));
                    case ZOOM, TURN_WHEEL -> camera(player, current, selected.axis(action == Action.TURN_WHEEL));
                    case ORBIT -> orbit(player, current, selected);
                    default -> { }
                }
            }
            else {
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
            if (!player.isOnline() || player.getOpenInventory().getTopInventory().getHolder() != menu) return;
            menu.pending = false;
            if (!player.hasPermission(ModelUILab.PERMISSION)) player.closeInventory();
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
