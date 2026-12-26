package lab.modelui;

import java.nio.file.Files;
import java.nio.file.Path;
import org.bukkit.plugin.Plugin;

/** Filesystem locations shared by startup, reload and the conversion pipeline. */
final class ModelUIStorage {
    private ModelUIStorage() {}

    static Path data(Plugin plugin) {
        return plugin.getDataFolder().toPath().toAbsolutePath().normalize();
    }

    static Path activeCatalog(Plugin plugin) {
        Path data = data(plugin);
        String output = plugin.getConfig().getString("converter.output-directory", "generated");
        if (plugin.getConfig().getBoolean("converter.enabled", false) && output != null && !output.isBlank()) {
            Path generated = resolve(data, output);
            if (generated != null && data.equals(generated.getParent()) && !Files.isSymbolicLink(generated)
                && Files.isRegularFile(generated.resolve("models.tsv"))) {
                return generated.resolve("models.tsv");
            }
        }
        return data.resolve("models.tsv");
    }

    static Path published(Plugin plugin) {
        return resolve(data(plugin), plugin.getConfig().getString("converter.output-directory", "generated"));
    }

    static Path resolve(Path base, String raw) {
        if (raw == null || raw.isBlank()) return null;
        try {
            Path path = Path.of(raw.strip());
            path = path.isAbsolute() ? path : base.resolve(path);
            return path.toAbsolutePath().normalize();
        } catch (RuntimeException error) {
            return null;
        }
    }

    static boolean needsValidation(Plugin plugin) {
        Path folder = published(plugin);
        if (!plugin.getConfig().getBoolean("converter.enabled") || folder == null
                || !data(plugin).equals(folder.getParent())) return false;
        return Files.exists(folder.resolve("build.json"))
            || (!plugin.getConfig().getString("converter.resource-pack.url", "").isBlank()
                && Files.exists(folder.resolve("models.tsv")));
    }

    static boolean defer(Path file) {
        try {
            return Files.isRegularFile(file) && Files.size(file) > 65536;
        } catch (java.io.IOException e) {
            return true;
        }
    }
}
