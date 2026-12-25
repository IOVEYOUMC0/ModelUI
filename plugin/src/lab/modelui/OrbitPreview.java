package lab.modelui;

import static lab.modelui.PreviewViews.COPPER;
import static lab.modelui.PreviewViews.MINT;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import lab.modelui.PreviewViews.Target;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.inventory.InventoryOpenEvent;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerItemHeldEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerSwapHandItemsEvent;
import org.bukkit.plugin.Plugin;
import org.bukkit.scheduler.BukkitTask;

/** Opt-in HUD. Slot changes wrap around the nine-slot hotbar even when no screen is open. */
final class OrbitPreview implements Listener {
    private static final int IDLE_SECONDS = 45;
    private final Plugin plugin;
    private final Catalog catalog;
    private final PreviewSessions sessions;
    private final Map<UUID, Session> active = new HashMap<>();
    private BukkitTask refresh;

    private static final class Session {
        final Target target;
        PreviewCamera camera;
        int idle;
        boolean leaving;

        Session(Target target, PreviewCamera camera) {
            this.target = target;
            this.camera = camera;
        }
    }

    OrbitPreview(Plugin plugin, Catalog catalog, PreviewSessions sessions) {
        this.plugin = plugin;
        this.catalog = catalog;
        this.sessions = sessions;
    }

    void start(Player player, Target target, PreviewCamera camera) {
        Session session = new Session(target, camera);
        active.put(player.getUniqueId(), session);
        draw(player, session);
        if (refresh == null) refresh = Bukkit.getScheduler().runTaskTimer(plugin, this::tick, 20L, 20L);
    }

    private void draw(Player player, Session session) {
        PreviewCamera lens = session.camera;
        // Keep the bitmap font local to the model. Captions inherit vanilla text.
        Component message = Component.empty().append(lens.fixedGlyph(player, catalog, session.target, false, false))
            .append(Component.text(lens.degrees() + "°  " + lens.percent() + "%  ", COPPER))
            .append(Component.text("滚轮旋转 · 潜行缩放 · ", MINT))
            .append(Component.keybind("key.swapOffhand").color(COPPER))
            .append(Component.text(" 返回", MINT));
        player.sendActionBar(message);
    }

    private void tick() {
        active.entrySet().removeIf(entry -> {
            Player player = Bukkit.getPlayer(entry.getKey());
            if (player == null) return true;
            Session session = entry.getValue();
            if (++session.idle > IDLE_SECONDS || !player.hasPermission(ModelUILab.PERMISSION)) {
                player.sendActionBar(Component.empty());
                return true;
            }
            if (!session.leaving) draw(player, session);
            return false;
        });
        if (active.isEmpty()) {
            refresh.cancel();
            refresh = null;
        }
    }

    void stop(Player player) {
        if (active.remove(player.getUniqueId()) != null) player.sendActionBar(Component.empty());
    }

    void closeAll() {
        if (refresh != null) refresh.cancel();
        for (Player player : Bukkit.getOnlinePlayers()) stop(player);
        active.clear();
    }

    static int slotDelta(int from, int to) {
        return Math.floorMod(to - from + 4, 9) - 4;
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onWheel(PlayerItemHeldEvent event) {
        Player player = event.getPlayer();
        Session session = active.get(player.getUniqueId());
        if (session == null) return;
        if (!player.hasPermission(ModelUILab.PERMISSION)) { stop(player); return; }
        event.setCancelled(true);
        if (session.leaving) return;
        int change = slotDelta(event.getPreviousSlot(), event.getNewSlot());
        session.camera = session.camera.axis(!player.isSneaking()).step(change);
        session.idle = 0;
        draw(player, session);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onSwap(PlayerSwapHandItemsEvent event) {
        Player player = event.getPlayer();
        Session session = active.get(player.getUniqueId());
        if (session == null) return;
        event.setCancelled(true);
        if (session.leaving) return;
        session.leaving = true;
        Bukkit.getScheduler().runTask(plugin, () -> {
            if (active.get(player.getUniqueId()) != session) return;
            stop(player);
            if (player.isOnline() && player.hasPermission(ModelUILab.PERMISSION)) {
                sessions.slider(player, session.target, new PreviewSlider(session.camera, false));
            }
        });
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void opened(InventoryOpenEvent event) {
        if (event.getPlayer() instanceof Player player) stop(player);
    }
    @EventHandler public void changedWorld(PlayerChangedWorldEvent event) { stop(event.getPlayer()); }
    @EventHandler public void died(PlayerDeathEvent event) { stop(event.getEntity()); }
    @EventHandler public void quit(PlayerQuitEvent event) { active.remove(event.getPlayer().getUniqueId()); }
}
