package lab.modelui;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.logging.Logger;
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
            if (generated != null && Files.isRegularFile(generated.resolve("models.tsv"))) {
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

    static Catalog load(Path file, Logger logger) throws IOException {
        if (!Files.isRegularFile(file)) throw new IOException("找不到图鉴文件 " + file);
        List<String> warnings = new ArrayList<>();
        Catalog catalog = Catalog.load(file, warnings::add);
        for (String warning : warnings) logger.warning(warning);
        return catalog;
    }

    static Catalog startup(Plugin plugin) {
        List<String> warnings = new ArrayList<>();
        Catalog catalog = Catalog.load(activeCatalog(plugin), warnings::add);
        for (String warning : warnings) plugin.getLogger().warning(warning);
        return catalog;
    }
}
