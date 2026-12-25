package lab.modelui;

import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.file.FileSystem;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import lab.modelui.composer.ComposerTest;
import net.momirealms.craftengine.core.pack.workflow.PackWorkflowContext;

/**
 * Real CraftEngine classes parse a workflow with our step and run it on a pack in memory. Generating needs a server, so
 * the workflows begin with load_zip, and a stand-in for the context does what the other steps would do. Everything which the module itself does not use is reached by name.
 */
public final class CraftEngineTest {
    private static final String CORE = "net.momirealms.craftengine.core.", SHADER = "assets/minecraft/shaders/core/", OURS = "modelui_26_3/";
    private static final String META = "{\"pack\":{\"description\":\"CraftEngine\",\"min_format\":[97,1],\"max_format\":[97,1]},\"overlays\":{\"entries\":[{\"directory\":\"ce_overlay_97.1-97.1\",\"min_format\":[97,1],\"max_format\":[97,1]}]}}";
    private static final List<LogRecord> LOG = new ArrayList<>();
    private static final Map<String, Object> LOAD = Map.of("type", "load_zip", "path", "./in.zip");
    private static int cases;

    private static void check(boolean value, Object label) {
        if (!value) throw new AssertionError(label + "\n" + LOG.stream().map(r -> r.getLevel() + " " + r.getMessage()).toList());
        ++cases;
    }

    private static Object call(Object target, Class<?> type, String name, Object... args) throws Exception {
        for (Method m : type.getMethods()) if (m.getName().equals(name) && m.getParameterCount() == args.length) try {
            return m.invoke(target, args);
        } catch (IllegalArgumentException wrongOverload) {
            continue;
        } catch (InvocationTargetException error) {
            if (error.getCause() instanceof Exception cause) throw cause;
            throw error;
        }
        throw new NoSuchMethodException(type + "." + name);
    }

    private static Map<String, String> read(Path root) throws Exception {
        Map<String, String> out = new TreeMap<>();
        try (var files = Files.walk(root)) { for (Path file : (Iterable<Path>) files.filter(Files::isRegularFile)::iterator) out.put(root.relativize(file).toString(), Files.readString(file)); }
        return out;
    }

    private static CraftEngineShaders shaders;
    private static Path folder;

    private record Run(Map<String, String> files, Exception error, List<Level> levels) {
        @Override public String toString() { return files.keySet() + " " + error + " " + levels; }
    }

    /** Runs the steps on a pack with these extra files. "validate" writes the metadata again, as the real one does. */
    private static Run run(Map<String, String> extra, Object... steps) throws Exception {
        LOG.clear();
        Class<?> value = Class.forName(CORE + "plugin.config.ConfigValue"), sequence = Class.forName(CORE + "pack.workflow.PackWorkflowSequence"), validation = Class.forName(CORE + "pack.workflow.PackWorkflowValidation");
        Object rules = validation.getConstructor(Path.class, Map.class).newInstance(folder, Map.of());
        try (FileSystem memory = (FileSystem) call(null, Class.forName("com.google.common.jimfs.Jimfs"), "newFileSystem", call(null, Class.forName("com.google.common.jimfs.Configuration"), "unix"))) {
            Path root = memory.getPath("/pack");
            InvocationHandler handler = (proxy, method, args) -> switch (method.getName()) {
                case "generatedPackPath" -> root;
                case "loadZip" -> {
                    for (var file : extra.entrySet()) {
                        Files.createDirectories(root.resolve(file.getKey()).getParent());
                        Files.writeString(root.resolve(file.getKey()), file.getValue());
                    }
                    yield Files.writeString(root.resolve("pack.mcmeta"), META) == null;
                }
                case "validatePack" -> Files.writeString(root.resolve("pack.mcmeta"), META) == null ? null : null;
                case "zip" -> { shaders.inspect(root); yield null; }
                default -> throw new UnsupportedOperationException(method.getName());
            };
            Object context = Proxy.newProxyInstance(CraftEngineTest.class.getClassLoader(), new Class<?>[] {PackWorkflowContext.class}, (proxy, method, args) -> {
                Object result = handler.invoke(proxy, method, args);
                return method.getReturnType() == void.class ? null : result;
            });
            Exception error = null;
            try {
                Object parsed = call(null, sequence, "fromConfig", "test", call(null, value, "of", "workflows.test", Map.of("trigger", "reload_pack", "steps", List.of(steps))), rules);
                call(parsed, sequence, "execute", context);
            } catch (Exception problem) {
                error = problem;
            }
            return new Run(Files.exists(root) ? read(root) : Map.of(), error, LOG.stream().map(LogRecord::getLevel).toList());
        }
    }

    public static void main(String[] args) throws Exception {
        folder = Files.createTempDirectory("modelui-ce-");
        Logger log = Logger.getAnonymousLogger();
        log.setUseParentHandlers(false);
        log.addHandler(new Handler() {
            @Override public void publish(LogRecord record) { LOG.add(record); }
            @Override public void flush() { }
            @Override public void close() { }
        });
        Path module = folder.resolve(CraftEngineShaders.MODULE), adapter = folder.resolve("light.json");
        try {
            try (OutputStream file = Files.newOutputStream(module); ZipOutputStream zip = new ZipOutputStream(file)) {
                for (var entry : ComposerTest.module().entrySet()) {
                    zip.putNextEntry(new ZipEntry(entry.getKey()));
                    zip.write(entry.getValue().getBytes(java.nio.charset.StandardCharsets.UTF_8));
                }
            }
            shaders = CraftEngineShaders.register(folder, log);
            steps(module, adapter);
            pictures();
        } finally {
            Files.deleteIfExists(module);
            Files.deleteIfExists(adapter);
            Files.delete(folder);
        }
        System.out.println("CraftEngine " + args[0] + ": " + cases + " checks passed");
    }

    private static void steps(Path module, Path adapter) throws Exception {
        String vsh = ComposerTest.module().get("modelui/vanilla/core/text.vsh"), item = ComposerTest.module().get("modelui/vanilla/core/item.fsh");
        Map<String, String> plain = Map.of("assets/x/a.txt", "a"), hud = Map.of(SHADER + "text.vsh", vsh.replace("UV0;\n}", "UV0;\n    gl_Position = vec4(1.0);\n}")),
            broken = Map.of(SHADER + "item.fsh", item.replace("lightMapColor", "light"));
        Map<String, Object> ours = Map.of("type", CraftEngineShaders.STEP);

        Run good = run(plain, LOAD, "validate", ours, Map.of("type", "zip", "path", "./x.zip"));
        check(good.error == null && good.levels.equals(List.of(Level.INFO)), good);
        check(good.files.get("assets/x/a.txt").equals("a") && good.files.containsKey(OURS + SHADER + "text.vsh") && good.files.get("pack.mcmeta").contains("modelui_26_3"), good.files.keySet());
        check(good.files.get("pack.mcmeta").indexOf("ce_overlay") < good.files.get("pack.mcmeta").indexOf("modelui_26_3"), "our overlay comes last");
        check(run(plain, LOAD, "validate", CraftEngineShaders.STEP, Map.of("type", "zip", "path", "./x.zip")).error == null, "the short form without options");

        Run merged = run(hud, LOAD, "validate", ours);
        check(merged.error == null && merged.files.get(OURS + SHADER + "text.vsh").contains("gl_Position = vec4(1.0);") && merged.files.get(SHADER + "text.vsh").equals(hud.get(SHADER + "text.vsh")), merged);
        // Later layers win in the client, so the overlay of CraftEngine is the base and not the file below it.
        Map<String, String> layered = new TreeMap<>(hud);
        layered.put("ce_overlay_97.1-97.1/" + SHADER + "text.vsh", vsh.replace("UV0;\n}", "UV0 * 3.0;\n}"));
        check(run(layered, LOAD, "validate", ours).files.get(OURS + SHADER + "text.vsh").contains("UV0 * 3.0;"), "overlay as base");

        Run early = run(plain, LOAD, ours, "validate", Map.of("type", "zip", "path", "./x.zip"));
        check(early.error == null && early.levels.equals(List.of(Level.INFO, Level.SEVERE)) && LOG.getLast().getMessage().contains("validate 之后"), early);

        run(plain, LOAD, "validate", ours);
        Run other = run(plain, LOAD, "validate", Map.of("type", "zip", "path", "./x.zip"));
        check(other.error == null && other.levels.isEmpty(), "a pack without our step is not our business " + other);

        Run failed = run(broken, LOAD, "validate", ours);
        check(failed.error != null && failed.error.getMessage().contains("lightMapColor") && failed.files.keySet().stream().noneMatch(n -> n.startsWith(OURS)) && failed.files.get("pack.mcmeta").equals(META), failed);
        Run skipped = run(broken, LOAD, "validate", Map.of("type", CraftEngineShaders.STEP, "on-conflict", "skip"), Map.of("type", "zip", "path", "./x.zip"));
        check(skipped.error == null && skipped.levels.equals(List.of(Level.SEVERE)) && skipped.files.get("pack.mcmeta").equals(META), skipped);
        Run partial = run(broken, LOAD, "validate", Map.of("type", CraftEngineShaders.STEP, "on-conflict", "partial"));
        check(partial.error == null && partial.files.containsKey(OURS + SHADER + "text.vsh") && !partial.files.containsKey(OURS + SHADER + "item.fsh"), partial);
        Files.writeString(adapter, "{\"client\": \"26.3\", \"programs\": {\"core/item\": {\"fragment\": {\"LAB_LIGHT\": \"light\"}}}}");
        Run adapted = run(broken, LOAD, "validate", Map.of("type", CraftEngineShaders.STEP, "adapters", List.of("light.json")));
        check(adapted.error == null && adapted.files.get(OURS + SHADER + "item.fsh").contains("#define LAB_LIGHT light\n"), adapted);

        check(run(plain, ours, LOAD).error != null, "before generate");
        check(run(plain, LOAD, Map.of("type", "zip", "path", "./x.zip"), ours).error != null, "after zip");
        check(run(plain, LOAD, Map.of("type", CraftEngineShaders.STEP, "on-conflict", "maybe")).error != null, "unknown option");
        check(run(plain, LOAD, Map.of("type", CraftEngineShaders.STEP, "adapters", List.of("gone.json"))).error != null, "missing adapter");
        try {
            CraftEngineShaders.register(folder, Logger.getAnonymousLogger());
            check(false, "registered twice");
        } catch (RuntimeException expected) { ++cases; }
    }

    /** The optimize step may repack pictures. Data textures have to keep every value, even below full transparency. */
    private static void pictures() throws Exception {
        Class<?> optimizer = Class.forName(CORE + "util.PngOptimizer");
        if (optimizer.getConstructors().length < 2) {
            System.out.println("Picture optimizer not tested, before 26.10 it needs a running server");
            return;
        }
        Random random = new Random(5);
        for (int colours : new int[] {2, 16, 200, 100000}) for (boolean clear : new boolean[] {false, true}) {
            int[] table = random.ints(colours).toArray();
            BufferedImage image = new BufferedImage(64, 48, BufferedImage.TYPE_INT_ARGB);
            for (int i = 0; i < 64 * 48; ++i) image.setRGB(i % 64, i / 64, table[random.nextInt(colours)] | (clear ? random.nextInt(5) == 0 ? 0 : 0x05000000 : 0xFF000000));
            ByteArrayOutputStream png = new ByteArrayOutputStream(), small = new ByteArrayOutputStream();
            javax.imageio.ImageIO.write(image, "png", png);
            Object source = call(null, optimizer, "readPng", new ByteArrayInputStream(png.toByteArray()));
            Object one = optimizer.getConstructor(BufferedImage.class, int.class).newInstance(source, 0);
            call(one, optimizer, "write", small);
            BufferedImage back = javax.imageio.ImageIO.read(new ByteArrayInputStream(small.toByteArray()));
            for (int i = 0; i < 64 * 48; ++i) if (back.getRGB(i % 64, i / 64) != image.getRGB(i % 64, i / 64)) {
                throw new AssertionError("pixel " + i + " " + Integer.toHexString(image.getRGB(i % 64, i / 64)) + " became " + Integer.toHexString(back.getRGB(i % 64, i / 64)) + " with " + colours + " colours");
            }
            ++cases;
        }
    }
}
