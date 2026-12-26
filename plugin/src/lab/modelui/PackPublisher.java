package lab.modelui;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.UUID;
import net.kyori.adventure.text.Component;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

/** Pushes the generated archive to online players when an HTTP location is configured. */
final class PackPublisher {
    record Published(UUID id, byte[] hash) {}

    private PackPublisher() {}

    static Published hash(Path archive) throws IOException {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException(error);
        }
        try (InputStream input = Files.newInputStream(archive)) {
            byte[] buffer = new byte[8192];
            for (int count; (count = input.read(buffer)) >= 0; ) digest.update(buffer, 0, count);
        }
        byte[] hash = digest.digest();
        UUID id = UUID.nameUUIDFromBytes(hash);
        return new Published(id, hash);
    }

    static int publish(Plugin plugin, Path archive, String url, String prompt, boolean force) throws IOException {
        if (url == null || url.isBlank()) return 0;
        Published value = hash(archive);
        Component message = prompt == null || prompt.isBlank() ? Component.empty() : Component.text(prompt);
        int count = 0;
        for (Player player : plugin.getServer().getOnlinePlayers()) {
            player.setResourcePack(value.id(), url, value.hash(), message, force);
            ++count;
        }
        return count;
    }
}
