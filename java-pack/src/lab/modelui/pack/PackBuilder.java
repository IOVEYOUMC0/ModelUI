package lab.modelui.pack;

import lab.modelui.compiler.*;
import lab.modelui.composer.*;

import java.awt.image.BufferedImage;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import java.util.zip.*;
import javax.imageio.ImageIO;

import static lab.modelui.compiler.Data.*;

/**
 * Production resource-pack pipeline. The public entry point has no Bukkit types and can be used by
 * the Paper coordinator, a build tool, or the standalone command line.
 */
public final class PackBuilder {
    public static final String VERSION = "2.0.0-java-4";
    public static final String PACK = "ModelUI-Lab.zip";
    public static final String MODULE = "ModelUI-Lab-module.zip";
    public static final String CATALOG = "models.tsv";
    public static final String REPORT = "models-report.json";
    public static final String RECEIPT = "build.json";
    public static final List<String> ARTIFACTS = List.of(PACK, CATALOG, REPORT, MODULE);
    static final String PREFIX = "assets/modelui/";
    static final List<String> INCLUDES = List.of("tile", "wire", "scene", "pose", "trace", "raster",
            "telemetry", "gui_vertex", "gui_fragment", "player", "world_vertex", "world_fragment",
            "entry_text_vertex", "entry_text_fragment", "entry_item_vertex", "entry_item_fragment",
            "entry_outline_vertex", "entry_outline_fragment");
    static final List<String> CONTROLS = List.of("jewel", "portrait", "card", "peek",
            "yaw_left", "yaw_right", "zoom_out", "zoom_in");
    private static final Pattern TAG = Pattern.compile("[a-z0-9_.-]{1,64}");

    public record Options(int jobs, int raySteps, Duration timeout, long memoryBudget, Path cache) {
        public static Options defaults() {
            return new Options(Math.max(1, Math.min(4, Runtime.getRuntime().availableProcessors() / 2)),
                    900, Duration.ofMinutes(10), 512L << 20, null);
        }
        public Options {
            if (jobs < 1 || jobs > 16) throw new IllegalArgumentException("jobs must be in 1..16");
            if (raySteps < 900 || raySteps > 8192 || timeout == null || timeout.isZero() || timeout.isNegative()
                    || memoryBudget < (32L << 20)) throw new IllegalArgumentException("invalid build budget");
        }
    }

    public interface Progress {
        void update(int completed, int total, String current);
        default void diagnostic(String message) {}
    }

    public record Result(List<String> models, int outfits, int bytes, int cacheHits, Duration elapsed) {}
    public record Model(String tag, String label, String file, Map<String,Object> options) {}
    private record Built(Model model, Product product, String sha256, boolean cached) {}
    private record BuiltOutfit(String id,String name,String file,String code,Wardrobe.Result result) {}

    private PackBuilder() {}

    public static Result build(Path project, Path output, Options options,
                               Progress observer) throws IOException {
        Objects.requireNonNull(project, "project");
        Objects.requireNonNull(output, "output");
        Objects.requireNonNull(options, "options");
        long started = System.nanoTime();
        Path root = project.toAbsolutePath().normalize();
        Path target = output.toAbsolutePath().normalize();
        require(Files.isDirectory(root), "project directory is missing: " + root);
        require(!Files.isSymbolicLink(target), "output must not be a symbolic link");
        Files.createDirectories(target);
        try (var existing = Files.list(target)) {
            require(existing.findAny().isEmpty(), "output directory must be new or empty: " + target);
        }
        var cancelled = new Budget(options.timeout(), options.memoryBudget());
        Progress progress = observer == null ? new Progress() {
            public void update(int completed, int total, String current) {}
        } : observer;
        try {
            var models = catalog(root);
            var built = compile(root, models, options, cancelled, progress);
            var outfits = outfits(root, cancelled);
            var module = module(root, built, outfits, options);
            var pack = pack(root, built, outfits, module);
            var catalog = new StringBuilder();
            var report = new ArrayList<Object>();
            for (var item : built) {
                catalog.append(item.model().tag()).append('\t').append(item.model().label()).append('\t')
                        .append("modelui:item/").append(item.model().tag()).append('\t')
                        .append(String.join(",", clipNames(item.product()))).append('\t')
                        .append(String.format(Locale.ROOT, "%.3f", height(item.product()))).append('\t')
                        .append(String.join(",", clipSeconds(item.product()))).append('\t')
                        .append(String.join(",", clipModes(item.product()))).append('\n');
                var row = new LinkedHashMap<String,Object>(item.product().report());
                row.put("id", item.model().tag());
                row.put("name", item.model().label());
                row.put("file", item.model().file());
                row.put("sprite", "modelui:item/" + item.model().tag());
                row.put("tile_version", 5);
                report.add(row);
            }
            for (var outfit : outfits) {
                catalog.append("#outfit\t").append(outfit.id()).append('\t').append(outfit.name())
                        .append('\t').append(outfit.code()).append('\n');
                var row = new LinkedHashMap<String,Object>(outfit.result().report());
                row.put("kind","outfit"); row.put("id",outfit.id()); row.put("name",outfit.name());
                row.put("code","U+"+outfit.code()); row.put("file",outfit.file());
                report.add(row);
            }
            write(target.resolve(CATALOG), catalog.toString().getBytes(StandardCharsets.UTF_8));
            write(target.resolve(REPORT), Json.write(report).getBytes(StandardCharsets.UTF_8));
            write(target.resolve(MODULE), module);
            write(target.resolve(PACK), pack);
            verify(target);
            var receipt = receipt(target);
            write(target.resolve(RECEIPT), Json.write(receipt).getBytes(StandardCharsets.UTF_8));
            int bytes = Math.toIntExact(Files.size(target.resolve(PACK)));
            return new Result(built.stream().map(i -> i.model().tag()).toList(), outfits.size(), bytes,
                    (int) built.stream().filter(Built::cached).count(),
                    Duration.ofNanos(System.nanoTime() - started));
        } catch (IOException | RuntimeException error) {
            // The caller owns the staging parent, so only files created under our own output are removed.
            try (var files = Files.list(target)) {
                for (Path file : files.toList()) if (Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS))
                    Files.deleteIfExists(file);
            } catch (IOException ignored) {}
            throw error;
        }
    }

    /** Static vanilla-only archive. It never compiles or embeds Ray/Mesh descriptors. */
    public static Result buildNativeOnly(Path project, Path output, Options options,
                                         Progress observer) throws IOException {
        Path root = project.toAbsolutePath().normalize();
        Path file = output.toAbsolutePath().normalize();
        require(Files.isDirectory(root) && !Files.isSymbolicLink(file), "invalid native output");
        require(Files.notExists(file), "native output already exists: " + file);
        Files.createDirectories(file.getParent());
        long started = System.nanoTime();
        var budget = new Budget(options.timeout(), options.memoryBudget());
        var selected = catalog(root).stream().filter(m -> "native".equals(str(m.options(), "backend", "ray")))
                .toList();
        require(!selected.isEmpty(), "no model selects backend=native");
        try {
            var files = new TreeMap<String, byte[]>();
            files.put("pack.mcmeta", Json.write(map("pack", map("description", "ModelUI-Lab Native · Minecraft 26.3",
                    "min_format", List.of(97, 1), "max_format", List.of(97, 1)))).getBytes(StandardCharsets.UTF_8));
            for (var model : selected) {
                budget.check();
                var inputs = new Inputs(root, budget);
                var scene = new ModelReader(inputs, inputs.local(root, model.file()), model.options()).load();
                var product = NativeModel.compile(model.tag(), scene, model.options(), budget);
                files.put(PREFIX + "textures/item/" + model.tag() + ".png", png(product.image()));
                files.put(PREFIX + "items/" + model.tag() + ".json",
                        Json.write(product.item()).getBytes(StandardCharsets.UTF_8));
                files.put(PREFIX + "models/item/" + model.tag() + ".json",
                        Json.write(product.model()).getBytes(StandardCharsets.UTF_8));
                if (observer != null) observer.update(1, selected.size(), model.tag());
            }
            byte[] archive = zip(files);
            Files.write(file, archive, StandardOpenOption.CREATE_NEW);
            return new Result(selected.stream().map(Model::tag).toList(), 0, archive.length, 0,
                    Duration.ofNanos(System.nanoTime() - started));
        } catch (IOException | RuntimeException error) {
            Files.deleteIfExists(file);
            throw error;
        }
    }

    static List<Model> catalog(Path root) throws IOException {
        Path gallery = root.resolve("pack/gallery.json");
        var rows = new ArrayList<Object>();
        if (Files.isRegularFile(gallery)) rows.addAll(list(Json.parse(Files.readString(gallery))));
        var names = new HashSet<String>();
        var models = new ArrayList<Model>();
        Path folder = root.resolve("models");
        if (Files.isDirectory(folder)) {
            try (var files = Files.list(folder)) {
                for (Path file : files.filter(Files::isRegularFile)
                        .filter(p -> p.getFileName().toString().endsWith(".bbmodel")
                                || p.getFileName().toString().endsWith(".geo.json"))
                        .sorted(Comparator.comparing((Path p) -> p.getFileName().toString().toLowerCase(Locale.ROOT))
                                .thenComparing(p -> p.getFileName().toString())).toList()) {
                    String filename = file.getFileName().toString();
                    String stem = filename.endsWith(".geo.json") ? filename.substring(0, filename.length() - 9)
                            : filename.substring(0, filename.length() - 8);
                    String tag = stem.matches("[A-Za-z0-9_.-]+") ? stem.toLowerCase(Locale.ROOT)
                            : "bb_" + Inputs.hash(stem.getBytes(StandardCharsets.UTF_8)).substring(0, 10);
                    Path sidecar = file.resolveSibling(stem + ".ui.json");
                    var row = new LinkedHashMap<String,Object>();
                    row.put("id", tag); row.put("name", stem);
                    if (Files.isRegularFile(sidecar)) row.putAll(obj(Json.parse(Files.readString(sidecar))));
                    row.put("file", "models/" + filename);
                    rows.add(row);
                }
            }
        }
        require(!rows.isEmpty(), "gallery contains no models");
        for (Object raw : rows) {
            var row = new LinkedHashMap<String,Object>(obj(raw));
            String tag = str(row,"id","").toLowerCase(Locale.ROOT), label = str(row,"name","").strip();
            String file = str(row,"file","");
            require(TAG.matcher(tag).matches() && names.add(tag), "invalid or duplicate id: " + tag);
            require(!label.isEmpty() && label.codePointCount(0,label.length()) <= 24
                    && label.codePoints().noneMatch(Character::isISOControl), "invalid display name: " + label);
            Path model = root.resolve(file).normalize();
            require(model.startsWith(root) && Files.isRegularFile(model, LinkOption.NOFOLLOW_LINKS)
                    && (file.endsWith(".bbmodel") || file.endsWith(".geo.json") || file.equals("pack/courier.json")),
                    "unsafe or unsupported model path: " + file);
            require(!row.containsKey("attach") || rows(row,"attach").isEmpty(),
                    "Java pack migration does not yet implement attachments: " + file);
            models.add(new Model(tag,label,file,row));
        }
        return List.copyOf(models);
    }

    private static List<Built> compile(Path root, List<Model> models, Options options, Budget budget,
                                       Progress progress) throws IOException {
        var out = new Built[models.size()];
        var pool = Executors.newFixedThreadPool(options.jobs(), Thread.ofPlatform().daemon()
                .name("ModelUI compiler-", 0).factory());
        try {
            var futures = new ArrayList<Future<?>>();
            for (int i = 0; i < models.size(); i++) {
                int index = i;
                futures.add(pool.submit(() -> {
                    budget.check();
                    var model = models.get(index);
                    var input = new Inputs(root, budget);
                    var scene = new ModelReader(input, input.local(root, model.file()), model.options()).load();
                    String hash = buildHash(input, model, options);
                    Product product = readCache(options.cache(), hash);
                    boolean cached = product != null;
                    if (product == null) {
                        if ("native".equals(str(model.options(), "backend", "ray"))) {
                            product = NativeModel.compile(model.tag(), scene, model.options(), budget);
                            var metadata = new LinkedHashMap<String,Object>(product.report());
                            metadata.put("format", scene.format);
                            metadata.put("backend", "native");
                            metadata.put("size", List.of(product.image().getWidth(), product.image().getHeight()));
                            metadata.put("tile_version", 5);
                            metadata.put("input_cubes", scene.boxes.size());
                            metadata.put("primitives", scene.boxes.size());
                            metadata.put("instances", scene.boxes.size());
                            metadata.put("bones", scene.bones.size());
                            metadata.put("native_elements", rows(product.model(), "elements").size());
                            metadata.put("raster_faces", 0);
                            metadata.put("capabilities", map("world", true, "gui", false, "animated", false,
                                    "needs_core_shader_for_world", false, "emissive_faces", false,
                                    "experimental", false));
                            metadata.put("animations", List.of(map("name", "static", "seconds", 0,
                                    "rate", 0, "playback_seconds", 0, "mode", "loop", "windows", 1)));
                            metadata.put("pose", map("samples", 1, "max_error", 0, "tolerance", 0));
                            metadata.put("warnings", scene.warnings);
                            product = new Product(product.image(), product.item(), product.model(), metadata);
                        } else {
                            product = new RayTile(scene, model.options(), budget).compile(model.tag());
                        }
                        writeCache(options.cache(), hash, product);
                    }
                    var row = new LinkedHashMap<String,Object>(product.report());
                    row.put("file",model.file());
                    row.put("sprite","modelui:item/"+model.tag());
                    row.put("tile_version",5);
                    var normalized = new Product(product.image(),product.item(),product.model(),Map.copyOf(row));
                    out[index] = new Built(model,normalized,hash,cached);
                    return null;
                }));
            }
            int completed = 0;
            for (int i = 0; i < futures.size(); i++) {
                try {
                    futures.get(i).get();
                    completed++;
                    progress.update(completed, models.size(), models.get(i).tag());
                } catch (InterruptedException error) {
                    Thread.currentThread().interrupt();
                    futures.forEach(f -> f.cancel(true));
                    throw new CancellationException("Build interrupted");
                } catch (ExecutionException error) {
                    futures.forEach(f -> f.cancel(true));
                    Throwable cause = error.getCause();
                    if (cause instanceof IOException io) throw io;
                    if (cause instanceof RuntimeException runtime) throw runtime;
                    throw new IOException(cause);
                }
            }
        } finally {
            pool.shutdownNow();
        }
        return List.of(out);
    }

    private static String buildHash(Inputs input, Model model, Options options) {
        var digest = new StringBuilder(VERSION).append('\n').append(Json.write(model.options())).append('\n')
                .append(options.jobs()).append(':').append(options.raySteps()).append('\n');
        input.dependencies.forEach((k,v) -> digest.append(k).append('=').append(v).append('\n'));
        return Inputs.hash(digest.toString().getBytes(StandardCharsets.UTF_8));
    }

    private static Product readCache(Path cache,String key) {
        if(cache==null) return null;
        Path file=cache.resolve(key+".zip");
        if(!Files.isRegularFile(file)) return null;
        try(ZipFile zip=new ZipFile(file.toFile())) {
            var names=new HashSet<>(Collections.list(zip.entries()).stream().map(ZipEntry::getName).toList());
            require(names.equals(Set.of("image.png","item.json","model.json","report.json")),"cache entries");
            BufferedImage image=ImageIO.read(new java.io.ByteArrayInputStream(
                    zip.getInputStream(zip.getEntry("image.png")).readAllBytes()));
            if(image==null || image.getWidth()<8 || image.getHeight()<3) return null;
            return new Product(image,
                    obj(Json.parse(new String(zip.getInputStream(zip.getEntry("item.json")).readAllBytes(),StandardCharsets.UTF_8))),
                    obj(Json.parse(new String(zip.getInputStream(zip.getEntry("model.json")).readAllBytes(),StandardCharsets.UTF_8))),
                    obj(Json.parse(new String(zip.getInputStream(zip.getEntry("report.json")).readAllBytes(),StandardCharsets.UTF_8))));
        } catch(IOException|RuntimeException error) { return null; }
    }

    private static void writeCache(Path cache,String key,Product product) throws IOException {
        if(cache==null) return;
        Files.createDirectories(cache);
        var files=new TreeMap<String,byte[]>();
        files.put("image.png",png(product.image()));
        files.put("item.json",Json.write(product.item()).getBytes(StandardCharsets.UTF_8));
        files.put("model.json",Json.write(product.model()).getBytes(StandardCharsets.UTF_8));
        files.put("report.json",Json.write(product.report()).getBytes(StandardCharsets.UTF_8));
        byte[] bytes=zip(files);
        Path temp=Files.createTempFile(cache,key+".", ".tmp");
        try {
            Files.write(temp,bytes,StandardOpenOption.TRUNCATE_EXISTING);
            try { Files.move(temp,cache.resolve(key+".zip"),StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING); }
            catch(AtomicMoveNotSupportedException ignored) {
                Files.move(temp,cache.resolve(key+".zip"),StandardCopyOption.REPLACE_EXISTING);
            }
        } finally { Files.deleteIfExists(temp); }
    }

    private static boolean usesMesh(List<Built> models) {
        return models.stream().anyMatch(i -> "mesh".equals(i.product().report().get("backend")));
    }

    private static List<BuiltOutfit> outfits(Path root, Budget budget) throws IOException {
        Path fashion = root.resolve("fashion");
        if (!Files.isDirectory(fashion)) return List.of();
        var manifests = new ArrayList<Path>();
        try (var dirs = Files.list(fashion)) {
            for (Path dir : dirs.filter(Files::isDirectory).toList()) {
                Path manifest = dir.resolve("manifest.json");
                if (Files.isRegularFile(manifest,LinkOption.NOFOLLOW_LINKS)) manifests.add(manifest);
            }
        }
        manifests.sort(Comparator.comparing(p -> root.relativize(p).toString().replace('\\','/')));
        require(manifests.size() <= 64,"wardrobe has more than 64 entries");
        var out = new ArrayList<BuiltOutfit>();
        var seen = new HashSet<String>();
        for (int i=0;i<manifests.size();i++) {
            budget.check();
            Path manifest = manifests.get(i);
            var row = obj(Json.parse(Files.readString(manifest)));
            require(integer(row.get("version")) == 1,"wardrobe manifest version");
            String id = str(row,"id",manifest.getParent().getFileName().toString());
            String name = str(row,"name",id).strip();
            require(TAG.matcher(id).matches() && !id.equals("none") && seen.add(id),"invalid wardrobe id " + id);
            require(!name.isEmpty() && name.codePointCount(0,name.length()) <= 24
                    && name.codePoints().noneMatch(Character::isISOControl),"invalid wardrobe name " + name);
            String model = str(row,"model","");
            Path source = manifest.getParent().resolve(model).normalize();
            require(source.startsWith(manifest.getParent().normalize()) && Files.isRegularFile(source,LinkOption.NOFOLLOW_LINKS)
                    && (model.endsWith(".bbmodel") || model.endsWith(".geo.json")),"unsafe wardrobe model " + model);
            var result = Wardrobe.compile(root,root.relativize(source).toString().replace('\\','/'),row,budget);
            out.add(new BuiltOutfit(id,name,root.relativize(source).toString().replace('\\','/'),
                    String.format(Locale.ROOT,"%04X",0xE300+i),result));
        }
        return List.copyOf(out);
    }

    private static byte[] module(Path root, List<Built> built, List<BuiltOutfit> outfits, Options options) throws IOException {
        var files = new TreeMap<String,byte[]>();
        try (ZipInputStream in = new ZipInputStream(requireResource("/modelui/base-module.zip"))) {
            for (ZipEntry entry; (entry = in.getNextEntry()) != null;) {
                // The embedded archive supplies vanilla shader bases only. Models are always rebuilt.
                if (entry.getName().startsWith("modelui/vanilla/"))
                    files.put(entry.getName(), in.readAllBytes());
            }
        }
        boolean mesh = usesMesh(built);
        var digestBytes = new ByteArrayOutputStream();
        for (String name : INCLUDES) {
            byte[] source = resource("/modelui/shaders/" + name + ".glsl");
            var prefixed = new ByteArrayOutputStream();
            if (name.equals("trace") && options.raySteps() != 900)
                prefixed.write(("#define LAB_STEPS " + options.raySteps() + "\n").getBytes(StandardCharsets.UTF_8));
            if (mesh && (name.equals("entry_item_vertex") || name.equals("entry_outline_vertex")))
                prefixed.write("#define LAB_ENABLE_RASTER\n".getBytes(StandardCharsets.UTF_8));
            prefixed.write(source);
            byte[] data = prefixed.toByteArray();
            files.put("assets/modelui/shaders/include/" + name + ".glsl", data);
            digestBytes.write(data);
        }
        if (mesh) digestBytes.write("mesh".getBytes(StandardCharsets.UTF_8));
        String renderer = Inputs.hash(digestBytes.toByteArray()).substring(0,16);
        var info = map("protocol","1.0","tile_version",5,"client","26.3",
                "pack_format",List.of(97,1),"renderer",renderer);
        if (mesh) {
            info.put("mesh",true);
            info.put("extensions",map("core/item.vsh",List.of("GL_KHR_shader_subgroup_basic","GL_KHR_shader_subgroup_ballot"),
                    "core/rendertype_outline.vsh",List.of("GL_KHR_shader_subgroup_basic","GL_KHR_shader_subgroup_ballot")));
        }
        files.put("assets/modelui/modelui.json", Json.write(info).getBytes(StandardCharsets.UTF_8));
        files.put("assets/modelui/font/space.json", resource("/modelui/controls/space.json"));
        files.put("assets/modelui/font/controls.json", resource("/modelui/controls/controls.json"));
        for (String control : CONTROLS)
            files.put("assets/modelui/textures/gui/modelui_" + control + ".png",
                    resource("/modelui/controls/modelui_" + control + ".png"));
        for (var item : built) {
            String tag = item.model().tag();
            files.put("assets/modelui/textures/item/" + tag + ".png", png(item.product().image()));
            files.put("assets/modelui/items/" + tag + ".json",
                    Json.write(item.product().item()).getBytes(StandardCharsets.UTF_8));
            files.put("assets/modelui/models/item/" + tag + ".json",
                    Json.write(item.product().model()).getBytes(StandardCharsets.UTF_8));
        }
        if (!outfits.isEmpty()) {
            var providers = new ArrayList<Object>();
            for (var outfit : outfits) {
                files.put("assets/modelui/textures/wardrobe/" + outfit.id() + ".png", png(outfit.result().image()));
                providers.add(map("type","bitmap","file","modelui:wardrobe/" + outfit.id() + ".png",
                        "height",8,"ascent",8,"chars",List.of(new String(Character.toChars(
                                0xE300 + outfits.indexOf(outfit))))));
            }
            files.put("assets/modelui/font/wardrobe.json",
                    Json.write(map("providers",providers)).getBytes(StandardCharsets.UTF_8));
        }
        files.put("modelui/module.json", Json.write(merge(map("module",1), info)).getBytes(StandardCharsets.UTF_8));
        return zip(files);
    }

    private static byte[] pack(Path root, List<Built> built, List<BuiltOutfit> outfits, byte[] module) throws IOException {
        Path temp = Files.createTempFile("modelui-java-module-", ".zip");
        try {
            Files.write(temp, module);
            var composerModule = lab.modelui.composer.Module.open(temp);
            var plan = new Composer(composerModule,List.of(),null).standalone();
            require(plan.ready() && !plan.report().failed(), "Shader Composer rejected the generated module:\n" + plan.report());
            var files = new TreeMap<String,byte[]>(plan.output());
            for (var item : built) {
                String tag = item.model().tag();
                files.put("assets/modelui/textures/item/" + tag + ".png", png(item.product().image()));
                files.put("assets/modelui/items/" + tag + ".json",
                        Json.write(item.product().item()).getBytes(StandardCharsets.UTF_8));
                files.put("assets/modelui/models/item/" + tag + ".json",
                        Json.write(item.product().model()).getBytes(StandardCharsets.UTF_8));
            }
            for (var outfit : outfits)
                files.put("assets/modelui/textures/wardrobe/" + outfit.id() + ".png", png(outfit.result().image()));
            return zip(files);
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    private static Map<String,Object> merge(Map<String,Object> a, Map<String,Object> b) {
        var out = new LinkedHashMap<String,Object>(a);
        out.putAll(b);
        return out;
    }

    static byte[] zip(Map<String,byte[]> files) throws IOException {
        var bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            for (var file : files.entrySet()) {
                ZipEntry entry = new ZipEntry(file.getKey());
                entry.setTime(946_684_800_000L);
                zip.putNextEntry(entry);
                zip.write(file.getValue());
                zip.closeEntry();
            }
        }
        return bytes.toByteArray();
    }

    static byte[] png(BufferedImage image) throws IOException {
        var out = new ByteArrayOutputStream();
        require(ImageIO.write(image,"png",out), "No PNG writer");
        return out.toByteArray();
    }

    private static byte[] resource(String name) throws IOException {
        try (var in = requireResource(name)) { return in.readAllBytes(); }
    }
    private static InputStream requireResource(String name) throws IOException {
        InputStream in = PackBuilder.class.getResourceAsStream(name);
        if (in == null) throw new IOException("Embedded resource " + name + " is missing");
        return in;
    }
    private static void write(Path file, byte[] bytes) throws IOException {
        Files.write(file, bytes, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
    }

    static Map<String,Object> receipt(Path dir) throws IOException {
        var receipt = new TreeMap<String,Object>();
        for (String name : ARTIFACTS) receipt.put(name,digest(dir.resolve(name),"SHA-256"));
        receipt.put("sha1",digest(dir.resolve(PACK),"SHA-1"));
        return receipt;
    }
    static String digest(Path file,String algorithm) throws IOException {
        try {
            var digest = MessageDigest.getInstance(algorithm);
            try (var input = Files.newInputStream(file)) {
                byte[] buffer = new byte[65536];
                for(int n; (n=input.read(buffer))>=0;) digest.update(buffer,0,n);
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (java.security.NoSuchAlgorithmException error) { throw new IOException(error); }
    }

    public static void verify(Path dir) throws IOException {
        Path receipt = dir.resolve(RECEIPT);
        for (String file : ARTIFACTS) require(Files.isRegularFile(dir.resolve(file),LinkOption.NOFOLLOW_LINKS),file);
        try (ZipFile pack = new ZipFile(dir.resolve(PACK).toFile());
             ZipFile module = new ZipFile(dir.resolve(MODULE).toFile())) {
            verifyZip(pack); verifyZip(module);
            require(pack.getEntry("pack.mcmeta") != null && pack.getEntry("assets/modelui/modelui.json") != null,
                    "pack manifest");
            var info = obj(Json.parse(new String(module.getInputStream(module.getEntry("modelui/module.json")).readAllBytes(),StandardCharsets.UTF_8)));
            require("1".equals(String.valueOf(info.get("module"))) && "1.0".equals(info.get("protocol"))
                    && "26.3".equals(info.get("client")) && "5".equals(String.valueOf(info.get("tile_version"))),
                    "module protocol");
            var about = obj(Json.parse(new String(pack.getInputStream(pack.getEntry("assets/modelui/modelui.json")).readAllBytes(),StandardCharsets.UTF_8)));
            var copy = new LinkedHashMap<String,Object>(info); copy.remove("module");
            require(copy.equals(about),"pack and module manifests differ");
            var rows = list(Json.parse(Files.readString(dir.resolve(REPORT))));
            require(!rows.isEmpty() && Files.readAllLines(dir.resolve(CATALOG)).size() == rows.size(), "catalog/report mismatch");
        }
        if (Files.exists(receipt)) require(Json.object(Json.parse(Files.readString(receipt)),"receipt").equals(receipt(dir)),"receipt mismatch");
    }
    private static void verifyZip(ZipFile zip) throws IOException {
        byte[] buffer = new byte[65536];
        var names = new HashSet<String>();
        for (var entries = zip.entries(); entries.hasMoreElements();) {
            var entry = entries.nextElement();
            require(!entry.isDirectory() && !entry.getName().startsWith("/") && !entry.getName().contains("..")
                    && names.add(entry.getName()),"unsafe or duplicate ZIP entry " + entry.getName());
            var crc = new CRC32(); long size = 0;
            try (var in = zip.getInputStream(entry)) {
                for (int n; (n=in.read(buffer))>=0;) { crc.update(buffer,0,n); size+=n; }
            }
            require(size == entry.getSize() && crc.getValue() == entry.getCrc(),"CRC " + entry.getName());
        }
    }
    private static List<String> clipNames(Product product) { return clips(product).stream().map(a->str(a,"name","")).toList(); }
    private static List<String> clipModes(Product product) { return clips(product).stream().map(a->str(a,"mode","loop")).toList(); }
    private static List<String> clipSeconds(Product product) {
        return clips(product).stream().map(a -> String.format(Locale.ROOT, "%.8f",
                get(a,"playback_seconds",get(a,"seconds",0)))).toList();
    }
    private static List<Map<String,Object>> clips(Product product) {
        return rows(product.report(),"animations").stream().map(Data::obj).toList();
    }
    private static double height(Product product) {
        var world = list(product.report().get("world_bounds"));
        var low = vec(world.get(0),3); var high = vec(world.get(1),3);
        return Math.max(.001, Math.round((high[1]-low[1])*1000)/1000.);
    }
}
