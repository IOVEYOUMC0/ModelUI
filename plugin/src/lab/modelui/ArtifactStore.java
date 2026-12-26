package lab.modelui;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.zip.ZipFile;

/** Validates a generated pack and swaps it into the published directory. */
final class ArtifactStore {
    static final List<String> ARTIFACTS = List.of(
        "ModelUI-Lab.zip", "models.tsv", "models-report.json", "ModelUI-Lab-module.zip");

    private ArtifactStore() {}

    static void validate(Path directory) throws IOException {
        for (String name : ARTIFACTS) {
            if (!Files.isRegularFile(directory.resolve(name))) {
                throw new IOException("converter did not generate " + name);
            }
        }
        for (String name : List.of("ModelUI-Lab.zip", "ModelUI-Lab-module.zip")) {
            try (ZipFile archive = new ZipFile(directory.resolve(name).toFile())) {
                if (archive.size() == 0) throw new IOException(name + " is empty");
            }
        }
    }

    static Path install(Path staging, Path published) throws IOException {
        Path root = published.toAbsolutePath().normalize().getParent();
        Path incoming = staging.toAbsolutePath().normalize();
        Path target = published.toAbsolutePath().normalize();
        if (root == null || incoming.getParent() == null || target.getParent() == null
            || !incoming.startsWith(root) || !target.getParent().equals(root)) {
            throw new IOException("staging and published directories must share a parent");
        }
        validate(incoming);
        Path backup = root.resolve(".published-backup-" + UUID.randomUUID());
        boolean moved = false;
        boolean installed = false;
        try {
            if (Files.exists(target)) {
                move(target, backup);
                moved = true;
            }
            move(incoming, target);
            installed = true;
            if (moved) deleteTree(backup, root);
            return target;
        } catch (IOException error) {
            if (installed && Files.exists(target)) deleteTree(target, root);
            if (moved && Files.exists(backup)) {
                try {
                    move(backup, target);
                } catch (IOException restore) {
                    error.addSuppressed(restore);
                }
            }
            throw error;
        }
    }

    static void deleteTree(Path directory, Path allowedRoot) {
        Path target = directory.toAbsolutePath().normalize();
        Path root = allowedRoot.toAbsolutePath().normalize();
        if (!target.startsWith(root) || target.equals(root)) return;
        if (!Files.exists(target)) return;
        try (var paths = Files.walk(target)) {
            paths.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException ignored) {
                    // A later converter run will use another staging directory.
                }
            });
        } catch (IOException ignored) {
            // Best-effort cleanup only.
        }
    }

    private static void move(Path source, Path target) throws IOException {
        try {
            Files.move(source, target, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException error) {
            Files.move(source, target);
        }
    }
}
