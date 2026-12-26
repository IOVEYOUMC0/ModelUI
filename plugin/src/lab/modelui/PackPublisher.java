package lab.modelui;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Path;
import java.util.*;
import lab.modelui.api.PackState;
import net.kyori.adventure.resource.*;
import net.kyori.adventure.text.Component;
import org.bukkit.entity.ItemDisplay;
import org.bukkit.entity.Player;
import org.bukkit.event.*;
import org.bukkit.event.player.*;
import org.bukkit.event.player.PlayerResourcePackStatusEvent.Status;
import org.bukkit.plugin.Plugin;

/** Main thread only. One request UUID per deployment, including A -> B -> A. */
final class PackPublisher implements Listener {
    record Published(String hash) {}
    record Delivery(UUID id, String version, ResourcePackRequest request) {}
    private final Plugin plugin;
    private final Map<UUID, PackState> states = new HashMap<>();
    private final Map<UUID, ItemDisplay> displays = new HashMap<>();
    private final Map<UUID, Set<UUID>> hidden = new HashMap<>();
    private Delivery current;
    private Map<String, lab.modelui.api.ModelDetails> details = Map.of();

    void metadata(Map<String, lab.modelui.api.ModelDetails> details) { this.details = details; }

    void bounds(ItemDisplay entity, Catalog.Model model, float scale) {
        var value = details.get(model.id());
        entity.setDisplayWidth(0);
        entity.setDisplayHeight(0);
        if (value == null) {
            entity.setViewRange(WorldPreview.range(model.blocks(), scale));
            return;
        }
        var box = value.bounds();
        double x = Math.max(Math.abs(box.minX()), Math.abs(box.maxX()));
        double z = Math.max(Math.abs(box.minZ()), Math.abs(box.maxZ()));
        double width = Math.hypot(x, z) * 2 * scale + .02;
        double height = box.maxY() * scale + .02;
        entity.setViewRange(WorldPreview.range(Math.max(width, box.maxY()*scale - box.minY()*scale), 1));
        // Vanilla's display box starts at the entity's feet. A negative lower bound cannot be covered.
        double limit = plugin.getConfig().getDouble("api.max-culling-extent", 128);
        if (box.minY() >= .001 && entity.getPitch() == 0 && Math.max(width, height) <= limit) {
            entity.setDisplayWidth((float) width);
            entity.setDisplayHeight((float) height);
        }
    }

    PackPublisher(Plugin plugin) { this.plugin = plugin; }

    static Published hash(Path archive) throws IOException {
        return new Published(ArtifactStore.hash(archive, "SHA-1"));
    }

    static Delivery prepare(Published pack, String url, String prompt, boolean force) {
        UUID id = UUID.randomUUID();
        if (url == null || url.isBlank()) return new Delivery(id, pack.hash(), null);
        URI uri = URI.create(url.strip());
        if (uri.getHost() == null || !Set.of("http","https").contains(uri.getScheme().toLowerCase(Locale.ROOT)))
            throw new IllegalArgumentException("Expected HTTP(S) resource pack URL");
        var info = ResourcePackInfo.resourcePackInfo(id, uri, pack.hash());
        var request = ResourcePackRequest.resourcePackRequest().packs(info).replace(false).required(force)
            .prompt(Component.text(prompt == null ? "" : prompt)).build();
        return new Delivery(id, pack.hash(), request);
    }

    PackState state(Player player) {
        return current == null ? PackState.UNMANAGED : states.getOrDefault(player.getUniqueId(), PackState.WAITING);
    }

    boolean ready(Player player) {
        return current == null || state(player) == PackState.LOADED;
    }

    void track(ItemDisplay display) {
        displays.put(display.getUniqueId(), display);
        for (Player player : plugin.getServer().getOnlinePlayers()) refresh(player, display);
    }

    void forget(UUID id) { displays.remove(id); hidden.remove(id); }

    void visible(ItemDisplay display, Player player, boolean visible) {
        var excluded = hidden.computeIfAbsent(display.getUniqueId(), ignored -> new HashSet<>());
        if (visible) excluded.remove(player.getUniqueId());
        else excluded.add(player.getUniqueId());
        refresh(player, display);
    }

    private void refresh(Player player, ItemDisplay entity) {
        if (ready(player) && !hidden.getOrDefault(entity.getUniqueId(), Set.of()).contains(player.getUniqueId()))
            player.showEntity(plugin, entity);
        else player.hideEntity(plugin, entity);
    }

    void waiting() { current = new Delivery(UUID.randomUUID(), null, null); }

    void deploy(Delivery next) {
        Delivery old = current;
        current = next;
        states.clear();
        for (Player player : plugin.getServer().getOnlinePlayers()) send(player, old);
    }

    private void send(Player player, Delivery old) {
        try {
            for (ItemDisplay display : displays.values()) refresh(player, display);
            if (old != null && old.request() != null) player.removeResourcePacks(old.id());
            if (current == null || current.request() == null) return;
            states.put(player.getUniqueId(), PackState.SENT);
            player.sendResourcePacks(current.request());
        } catch (RuntimeException e) {
            states.put(player.getUniqueId(), PackState.FAILED);
            plugin.getLogger().warning("Pack delivery failed for " + player.getUniqueId() + ": " + e);
        }
    }

    boolean confirm(Player player, String version) {
        if (current == null || current.request() != null || current.version() == null || !current.version().equals(version) || !player.isOnline()) return false;
        update(player, PackState.LOADED);
        return true;
    }

    private void update(Player player, PackState state) {
        states.put(player.getUniqueId(), state);
        for (ItemDisplay display : displays.values()) refresh(player, display);
    }

    @EventHandler public void join(PlayerJoinEvent event) { send(event.getPlayer(), null); }
    @EventHandler public void quit(PlayerQuitEvent event) { states.remove(event.getPlayer().getUniqueId()); }

    @EventHandler public void status(PlayerResourcePackStatusEvent event) {
        Player player = event.getPlayer();
        PackState previous = states.get(player.getUniqueId());
        PackState state = transition(current, previous, event.getID(), event.getStatus());
        if (previous != state) update(player, state);
    }

    static PackState transition(Delivery current, PackState previous, UUID id, Status status) {
        if (current == null || current.request() == null || !current.id().equals(id) || previous == null
                || previous == PackState.DECLINED || previous == PackState.FAILED) return previous;
        PackState state = switch (status) {
            case ACCEPTED -> PackState.DOWNLOADING;
            case DOWNLOADED -> PackState.DOWNLOADED;
            case SUCCESSFULLY_LOADED -> PackState.LOADED;
            case DECLINED -> PackState.DECLINED;
            default -> PackState.FAILED;
        };
        if (previous == PackState.LOADED && state != PackState.FAILED) return previous;
        if (previous == PackState.DOWNLOADED && state == PackState.DOWNLOADING) return previous;
        return state;
    }

    void close() {
        displays.clear();
        hidden.clear();
        deploy(null);
    }
}
