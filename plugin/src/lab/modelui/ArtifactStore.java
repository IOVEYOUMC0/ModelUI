package lab.modelui;

import java.io.IOException;
import java.nio.file.*;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import java.util.zip.*;
import lab.modelui.api.ModelDetails;
import lab.modelui.composer.Json;
import lab.modelui.composer.Module;

/** Heavy validation runs on the worker. Only sibling renames belong on the commit thread. */
final class ArtifactStore {
    static final String PACK = "ModelUI-Lab.zip", MODULE = "ModelUI-Lab-module.zip";
    static final List<String> ARTIFACTS = List.of(PACK, "models.tsv", "models-report.json", MODULE);
    private static final String CORE = "assets/minecraft/shaders/core/";
    private static final String MANIFEST = "assets/modelui/modelui.json";

    record Stamp(long size, java.nio.file.attribute.FileTime modified, Object key) {}
    private static Map<String, Stamp> stamps(Path directory) throws IOException {
        Map<String, Stamp> stamps = new HashMap<>();
        try (var paths = Files.list(directory)) {
            for (var path : paths.limit(6).toList()) {
                var a = Files.readAttributes(path, java.nio.file.attribute.BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                require(a.isRegularFile(), path.toString());
                stamps.put(path.getFileName().toString(), new Stamp(a.size(), a.lastModifiedTime(), a.fileKey()));
            }
        }
        return Map.copyOf(stamps);
    }

    record Build(Catalog catalog, PackPublisher.Published pack, Module module, Map<String, ModelDetails> details,
                 Map<String, Stamp> validated) {
        void checkUnchanged(Path directory) throws IOException {
            require(validated.equals(stamps(directory)), "staging changed after validation");
        }
        Build { details = Map.copyOf(details); }
        static Build manual(Path file) throws IOException {
            var catalog = Catalog.strict(file);
            return new Build(catalog, new PackPublisher.Published("catalog-" + hash(file, "SHA-256")), null, Map.of(), Map.of());
        }
        static Build local(Catalog catalog) { return new Build(catalog, null, null, Map.of(), Map.of()); }
    }

    static MessageDigest digest(String algorithm) {
        try { return MessageDigest.getInstance(algorithm); }
        catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }

    static String hash(Path file, String algorithm) throws IOException {
        MessageDigest hash = digest(algorithm);
        try (var in = Files.newInputStream(file)) {
            byte[] buffer = new byte[65536];
            for (int n; (n = in.read(buffer)) >= 0;) {
                if(Thread.currentThread().isInterrupted()) throw new java.io.InterruptedIOException();
                hash.update(buffer, 0, n);
            }
        }
        return HexFormat.of().formatHex(hash.digest());
    }

    private static void require(boolean ok, String name) throws IOException {
        if (!ok) throw new IOException("Invalid ModelUI artifact: " + name);
    }

    static Build validate(Path dir) throws IOException {
        require(Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS), dir.toString());
        var validated = stamps(dir);
        require(validated.size() == ARTIFACTS.size() + 1, "unexpected directory contents");
        Path receipt = dir.resolve("build.json");
        require(Files.isRegularFile(receipt, LinkOption.NOFOLLOW_LINKS) && Files.size(receipt) < 4096, "build.json");
        var hashes = Json.object(Json.parse(Files.readString(receipt)), "build.json");
        for (String name : ARTIFACTS) {
            Path file = dir.resolve(name);
            require(Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)
                && Files.size(file) <= (name.endsWith(".zip") ? 512L << 20 : 32L << 20)
                && hash(file, "SHA-256").equals(hashes.get(name)), name);
        }
        var pack = PackPublisher.hash(dir.resolve(PACK));
        require(pack.hash().equals(hashes.get("sha1")), "SHA-1");
        Catalog catalog = Catalog.strict(dir.resolve("models.tsv"));
        var rows = Json.list(Json.parse(Files.readString(dir.resolve("models-report.json"))), "report");
        require(rows.size() == catalog.size() + catalog.looks() - 1, "report size");
        Map<String, ModelDetails> details = new HashMap<>();
        try (ZipFile archive = new ZipFile(dir.resolve(PACK).toFile());
             ZipFile module = new ZipFile(dir.resolve(MODULE).toFile())) {
            var files = verify(archive);
            var assets = verify(module);
            var about = json(archive, MANIFEST);
            var info = json(module, "modelui/module.json");
            require("1".equals(String.valueOf(info.remove("module"))) && info.equals(about), "module protocol");
            var meta = Json.object(json(archive, "pack.mcmeta").get("pack"), "pack");
            require("1.0".equals(about.get("protocol")) && "5".equals(String.valueOf(about.get("tile_version")))
                && "26.3".equals(about.get("client")) && "[97, 1]".equals(String.valueOf(about.get("pack_format")))
                && about.get("pack_format").equals(meta.get("min_format"))
                && about.get("pack_format").equals(meta.get("max_format")), "client protocol");
            for (String stage : List.of("text.vsh","text.fsh","item.vsh","item.fsh","rendertype_outline.vsh","rendertype_outline.fsh"))
                require(files.containsKey(CORE + stage) && assets.containsKey("modelui/vanilla/core/" + stage), stage);
            require(files.containsKey(CORE + "lightmap.fsh") == Boolean.TRUE.equals(about.get("lightmap_telemetry")), "lightmap");
            Set<String> expectedItems = new HashSet<>(catalog.ids());
            for (String path : files.keySet()) {
                if (path.startsWith("assets/modelui/items/"))
                    require(expectedItems.remove(path.substring("assets/modelui/items/".length()).replaceFirst("\\.json$", "")), path);
                if (path.startsWith("assets/modelui/") || path.equals(CORE + "lightmap.fsh"))
                    require(files.get(path).equals(assets.get(path)), path);
                else require(path.equals("pack.mcmeta") || path.matches(CORE + "(text|item|rendertype_outline)\\.[vf]sh"), path);
            }
            for (String path : assets.keySet())
                require(path.startsWith("modelui/vanilla/") || path.equals("modelui/module.json")
                    || assets.get(path).equals(files.get(path)), path);
            for (int i = 0; i < rows.size(); i++) {
                var row = Json.object(rows.get(i), "row");
                if (i >= catalog.size()) {
                    var outfit = catalog.outfit(1 + i - catalog.size());
                    require("outfit".equals(row.get("kind")) && outfit.id().equals(row.get("id"))
                        && outfit.name().equals(row.get("name")) && ("U+%04X".formatted(outfit.point())).equals(row.get("code"))
                        && files.containsKey("assets/modelui/textures/wardrobe/" + outfit.id() + ".png"), outfit.id());
                    continue;
                }
                var model = catalog.get(i);
                String id = model.id();
                require(id.equals(row.get("id")) && model.name().equals(row.get("name"))
                    && model.sprite().asString().equals(row.get("sprite")) && ("modelui:item/" + id).equals(row.get("sprite"))
                    && about.get("tile_version").equals(row.get("tile_version"))
                    && files.containsKey("assets/modelui/textures/item/" + id + ".png")
                    && files.containsKey("assets/modelui/items/" + id + ".json")
                    && files.containsKey("assets/modelui/models/item/" + id + ".json"), id);
                List<ModelDetails.Bounds> animationBounds = new ArrayList<>();
                var animations = Json.list(row.get("animations"), id);
                require(animations.size() == model.clips().size(), id);
                for (int k = 0; k < animations.size(); k++) {
                    var clip = Json.object(animations.get(k), id);
                    animationBounds.add(bounds(clip, id));
                    var motion = model.motions().get(k);
                    String name = ((String) clip.get("name")).replaceAll("[\t\r\n,]", " ").strip();
                    double seconds = number(clip.get("playback_seconds"));
                    double rate = number(clip.get("rate"));
                    require(model.clips().get(k).equals(name.isEmpty() ? String.valueOf(k) : name)
                        && motion.mode().equals(clip.get("mode")) && seconds == (rate == 0 ? 0 : 307200 / rate)
                        && Math.abs(motion.seconds() - seconds) <= seconds * 1e-8, id + " animation " + k);
                }
                var box = bounds(row, id);
                require(Math.abs(model.blocks() - (box.maxY() - box.minY())) <= .0011, id + " height");
                String backend = (String) row.get("backend");
                require(Set.of("ray","mesh","native").contains(backend), id + " backend");
                Set<String> capabilities = new HashSet<>();
                Json.object(row.get("capabilities"), id).forEach((key, value) -> {
                    if (Boolean.TRUE.equals(value)) capabilities.add(key);
                });
                details.put(id, new ModelDetails(backend, capabilities, box, pack.hash(), "1.0", 5, animationBounds));
            }
        }
        return new Build(catalog, pack, Module.open(dir.resolve(MODULE)), details, validated);
    }

    private static ModelDetails.Bounds bounds(Map<String, Object> row, String id) throws IOException {
        var bounds = Json.list(row.get("world_bounds"), id);
        require(bounds.size() == 2, id + " bounds");
        var lo = Json.list(bounds.getFirst(), id);
        var hi = Json.list(bounds.getLast(), id);
        require(lo.size() == 3 && hi.size() == 3, id + " axes");
        return new ModelDetails.Bounds(number(lo.get(0)), number(lo.get(1)), number(lo.get(2)),
            number(hi.get(0)), number(hi.get(1)), number(hi.get(2)));
    }

    private static double number(Object value) { return ((Number) value).doubleValue(); }

    private static Map<String, Object> json(ZipFile file, String name) throws IOException {
        var entry = file.getEntry(name);
        require(entry != null && entry.getSize() <= 65536, name);
        try (var input = file.getInputStream(entry)) {
            return Json.object(Json.parse(new String(input.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8)), name);
        }
    }

    // ZipFile streams alone do not compare the central directory CRC.
    static Map<String, String> verify(ZipFile file) throws IOException {
        Map<String, String> files = new HashMap<>();
        var entries = file.entries();
        byte[] buffer = new byte[65536];
        long total = 0;
        while (entries.hasMoreElements()) {
            ZipEntry entry = entries.nextElement();
            String path = entry.getName();
            require(path.matches("[a-z0-9_./-]+") && !path.startsWith("/") && !path.contains("//")
                && !path.matches("(.*/)?\\.{1,2}(/.*)?") && !files.containsKey(path) && !entry.isDirectory()
                && entry.getSize() > 0 && entry.getSize() <= 128L << 20 && files.size() < 100000, path);
            CRC32 crc = new CRC32();
            MessageDigest sha = digest("SHA-256");
            long size = 0;
            try (var input = file.getInputStream(entry)) {
                for (int n; (n = input.read(buffer)) >= 0;) {
                    if(Thread.currentThread().isInterrupted()) throw new java.io.InterruptedIOException();
                    require((total += n) <= 512L << 20 && (size += n) <= entry.getSize(), path);
                    crc.update(buffer, 0, n);
                    sha.update(buffer, 0, n);
                }
            }
            require(size == entry.getSize() && crc.getValue() == entry.getCrc(), path + " CRC");
            files.put(path, HexFormat.of().formatHex(sha.digest()));
        }
        require(!files.isEmpty(), file.getName());
        return files;
    }

    /** The caller owns cleanup of the returned backup, only after a successful commit. */
    static Path install(Path staging, Path target, Runnable commit) throws IOException {
        Path root = target.toAbsolutePath().normalize().getParent();
        Path incoming = staging.toAbsolutePath().normalize();
        target = target.toAbsolutePath().normalize();
        require(root != null && root.equals(incoming.getParent()) && !incoming.equals(target)
            && Files.isDirectory(incoming, LinkOption.NOFOLLOW_LINKS) && !Files.isSymbolicLink(target), "unsafe swap");
        Path backup = root.resolve(".published-backup-" + UUID.randomUUID());
        boolean moved = Files.exists(target);
        if (moved) {
            require(Files.isDirectory(target) && Files.isRegularFile(target.resolve("models.tsv"))
                && Files.isRegularFile(target.resolve(PACK)), "refusing to replace unrelated directory");
            try (var existing = Files.list(target)) {
                require(existing.allMatch(path -> Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)
                    && (ARTIFACTS.contains(path.getFileName().toString()) || path.getFileName().toString().equals("build.json"))),
                    "unexpected file in output directory");
            }
            move(target, backup);
        }
        boolean installed = false;
        try {
            move(incoming, target);
            installed = true;
            commit.run();
            return moved ? backup : null;
        } catch (IOException | RuntimeException | Error error) {
            try {
                if (installed) move(target, incoming);
                if (moved) move(backup, target);
            } catch (IOException restore) {
                error.addSuppressed(restore);
            }
            throw error;
        }
    }

    static void deleteTree(Path directory, Path allowedRoot) {
        if (directory == null || !allowedRoot.toAbsolutePath().normalize().equals(directory.toAbsolutePath().normalize().getParent())) return;
        if (Files.notExists(directory)) return;
        try {
            List<Path> entries;
            try (var paths = Files.walk(directory)) {
                entries = paths.sorted(Comparator.reverseOrder()).toList();
            }
            for (Path path : entries) Files.deleteIfExists(path);
        } catch (IOException error) {
            System.getLogger("ModelUI").log(System.Logger.Level.WARNING, "Cleanup failed: " + directory, error);
        }
    }

    private static void move(Path source, Path target) throws IOException {
        try { Files.move(source, target, StandardCopyOption.ATOMIC_MOVE); }
        catch (AtomicMoveNotSupportedException error) { Files.move(source, target); }
    }
}
