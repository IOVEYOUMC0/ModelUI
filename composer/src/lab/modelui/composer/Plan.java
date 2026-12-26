package lab.modelui.composer;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributeView;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** The finished result of one run. Either all of it reaches the pack or nothing. */
public final class Plan {
    private static final FileTime STAMP = FileTime.fromMillis(946_684_800_000L);     // equal input gives equal output

    private final Report report;
    private final Map<String, byte[]> files;
    private final List<String> stale;
    private final boolean fresh;

    Plan(Report report, Map<String, byte[]> files, List<String> stale, boolean fresh) {
        this.report = report;
        this.files = files;
        this.stale = stale;
        this.fresh = fresh;
    }

    public Report report() { return report; }
    /** False after a conflict. Then there is nothing to write. */
    public boolean ready() { return files != null; }
    Map<String, byte[]> files() { return files; }
    /** Read-only snapshot for an in-memory producer such as the Java pack builder. */
    public Map<String, byte[]> output() {
        return files == null ? null : java.util.Collections.unmodifiableMap(new TreeMap<>(files));
    }

    /** Whether the pack already is the way this plan wants it. */
    public boolean unchanged(Path root) throws IOException {
        if (files == null) return false;
        for (String name : stale) if (Files.exists(root.resolve(name))) return false;
        for (var entry : files.entrySet()) {
            Path file = root.resolve(entry.getKey());
            if (!Files.isRegularFile(file) || !Arrays.equals(Files.readAllBytes(file), entry.getValue())) return false;
        }
        return true;
    }

    /** Writes the plan. After an error every touched file has its old content again. */
    public void apply(Path root) throws IOException {
        if (files == null) throw new IllegalStateException("有冲突，没有可写入的内容");
        if (fresh && Files.exists(root.resolve(Meta.PATH))) throw new IOException(root + " 已有资源包");
        Map<Path, byte[]> before = new LinkedHashMap<>();
        List<Path> folders = new ArrayList<>();
        try {
            // The metadata goes last, so that a client never sees an overlay without its files.
            List<String> names = new ArrayList<>(files.keySet());
            names.remove(Meta.PATH);
            names.add(Meta.PATH);
            for (String name : names) {
                Path file = root.resolve(name);
                byte[] data = files.get(name), old = Files.isRegularFile(file) ? Files.readAllBytes(file) : null;
                if (old != null && Arrays.equals(old, data)) continue;
                for (Path folder = file.getParent(); folder != null && !Files.exists(folder); folder = folder.getParent()) folders.add(folder);
                Files.createDirectories(file.toAbsolutePath().getParent());
                before.put(file, old);
                Files.write(file, data);
                stamp(file);
            }
            if (archive(root)) for (Path folder : folders) stamp(folder);
            for (String name : stale) {
                Path file = root.resolve(name);
                if (!Files.isRegularFile(file)) continue;
                before.put(file, Files.readAllBytes(file));
                Files.delete(file);
                prune(root, file.getParent());
            }
        } catch (IOException | RuntimeException error) {
            for (var entry : before.entrySet()) try {
                if (entry.getValue() == null) Files.deleteIfExists(entry.getKey());
                else {
                    Files.createDirectories(entry.getKey().toAbsolutePath().getParent());
                    Files.write(entry.getKey(), entry.getValue());
                }
            } catch (IOException | UncheckedIOException second) { error.addSuppressed(second); }
            folders.sort((a, b) -> b.getNameCount() - a.getNameCount());
            for (Path folder : folders) try { Files.deleteIfExists(folder); } catch (IOException second) { error.addSuppressed(second); }
            throw error;
        }
    }

    private static boolean archive(Path path) { return path.getFileSystem() != FileSystems.getDefault(); }

    /** An archive keeps the time of creation and of the last access as well. */
    private static void stamp(Path path) throws IOException {
        if (archive(path)) Files.getFileAttributeView(path, BasicFileAttributeView.class).setTimes(STAMP, STAMP, STAMP);
        else Files.setLastModifiedTime(path, STAMP);
    }

    /** Removes the folders which became empty. */
    private static void prune(Path root, Path folder) throws IOException {
        while (folder != null && !folder.equals(root)) {
            try (var inside = Files.list(folder)) { if (inside.findAny().isPresent()) return; }
            Files.delete(folder);
            folder = folder.getParent();
        }
    }
}
