package lab.modelui.composer;

import java.io.IOException;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * The compiler of the 26.3 client, set up the way the client does it. Its LWJGL jars are found in a launcher folder and
 * loaded by name, so the composer needs none of them to run.
 */
public final class Shaderc implements AutoCloseable {
    private static final Pattern JAR = Pattern.compile("(lwjgl(?:-shaderc)?)-(\\d+(?:\\.\\d+)*)(-natives-([a-z]+)(-[a-z0-9_]+)?)?\\.jar");
    /** What the client adds on different devices. */
    static final List<Map<String, String>> DEVICES = List.of(
        Map.of("RENDERPEARL_INSTANCE_INDEX_INCLUDES_BASE_INSTANCE", ""),
        Map.of("RENDERPEARL_INSTANCE_INDEX_INCLUDES_BASE_INSTANCE", "", "RENDERPEARL_DEPTH_IS_ZERO_TO_ONE", ""));

    private final URLClassLoader loader;
    private final Class<?> api, memory;
    private final long compiler;
    private final Object release;

    private Shaderc(List<Path> jars, String version) throws ReflectiveOperationException, IOException {
        List<URL> urls = new ArrayList<>();
        for (Path jar : jars) urls.add(jar.toUri().toURL());
        loader = new URLClassLoader(urls.toArray(URL[]::new), ClassLoader.getPlatformClassLoader());
        // LWJGL unpacks its libraries into the current folder when two programs use the temporary folder at the same moment.
        Path folder = Files.createDirectories(Path.of(System.getProperty("java.io.tmpdir"), "modelui-composer", version));
        try (FileChannel turn = FileChannel.open(folder.resolve("lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE)) {
            turn.lock();    // held until the channel closes
            Class<?> settings = loader.loadClass("org.lwjgl.system.Configuration");
            settings.getMethod("set", Object.class).invoke(settings.getField("SHARED_LIBRARY_EXTRACT_PATH").get(null), folder.toString());
            api = loader.loadClass("org.lwjgl.util.shaderc.Shaderc");
            memory = loader.loadClass("org.lwjgl.system.MemoryUtil");
            compiler = (long) call("shaderc_compiler_initialize");
        }
        release = callback("ShadercIncludeResultRelease", args -> null);
    }

    /** Null when the folder holds no LWJGL with ShaderC for this system. */
    public static Shaderc open(Path folder) throws IOException {
        String system = System.getProperty("os.name").toLowerCase(Locale.ROOT), arch = System.getProperty("os.arch").toLowerCase(Locale.ROOT);
        String os = system.contains("win") ? "windows" : system.contains("mac") ? "macos" : "linux";
        String cpu = arch.contains("aarch64") || arch.contains("arm64") ? "-arm64" : "";
        Map<String, Map<String, Path>> versions = new HashMap<>();
        if (folder == null || !Files.isDirectory(folder)) return null;
        try (Stream<Path> files = Files.walk(folder, 8)) {
            for (Path file : (Iterable<Path>) files::iterator) {
                Matcher m = JAR.matcher(file.getFileName().toString());
                if (!m.matches() || m.group(3) != null && !(m.group(4).equals(os) && cpu.equals(m.group(5) == null ? "" : m.group(5)))) continue;
                versions.computeIfAbsent(m.group(2), k -> new HashMap<>()).put(m.group(1) + (m.group(3) == null ? "" : "!"), file);
            }
        }
        String best = versions.keySet().stream().filter(v -> versions.get(v).size() == 4).max(java.util.Comparator.comparing(
            v -> Pattern.compile("\\d+").matcher(v).replaceAll(n -> "0".repeat(Math.max(0, 6 - n.group().length())) + n.group()))).orElse(null);
        if (best == null) return null;
        try {
            synchronized (Shaderc.class) { return new Shaderc(List.copyOf(versions.get(best).values()), best); }
        } catch (ReflectiveOperationException | LinkageError error) {
            throw new IOException("无法加载 LWJGL " + best + "  " + error, error);
        }
    }

    private interface Body { Object run(Object[] args) throws Exception; }

    /** LWJGL callbacks are interfaces with one abstract method, the rest must keep its default. */
    private Object callback(String name, Body body) throws ReflectiveOperationException {
        Class<?> face = loader.loadClass("org.lwjgl.util.shaderc." + name + "I"), type = loader.loadClass("org.lwjgl.util.shaderc." + name);
        InvocationHandler handler = (proxy, method, args) -> method.isDefault() ? InvocationHandler.invokeDefault(proxy, method, args)
            : method.getDeclaringClass() == Object.class ? switch (method.getName()) { case "hashCode" -> System.identityHashCode(proxy); case "equals" -> proxy == args[0]; default -> name; }
            : body.run(args);
        return type.getMethod("create", face).invoke(null, Proxy.newProxyInstance(loader, new Class<?>[] {face}, handler));
    }

    private Object call(String name, Object... args) throws ReflectiveOperationException {
        for (Method m : api.getMethods()) {
            if (!m.getName().equals(name) || m.getParameterCount() != args.length) continue;
            boolean fits = true;
            for (int i = 0; i < args.length && fits; ++i) {
                Class<?> want = m.getParameterTypes()[i], have = args[i].getClass();
                fits = want.isInstance(args[i]) || want == long.class && have == Long.class || want == int.class && have == Integer.class || want == boolean.class && have == Boolean.class;
            }
            if (fits) return m.invoke(null, args);
        }
        throw new NoSuchMethodException(name);
    }

    /** Compiler messages, empty when both stages are fine. */
    String compile(String name, String source, boolean vertex, Map<String, String> defines, Preprocessor.Includes includes) throws IOException {
        List<Runnable> cleanup = new ArrayList<>();
        try {
            long options = (long) call("shaderc_compile_options_initialize");
            cleanup.add(() -> quiet(() -> call("shaderc_compile_options_release", options)));
            call("shaderc_compile_options_set_target_env", options, 0, 4202496);
            call("shaderc_compile_options_set_auto_bind_uniforms", options, true);
            call("shaderc_compile_options_set_preserve_bindings", options, false);
            call("shaderc_compile_options_set_generate_debug_info", options);
            call("shaderc_compile_options_set_optimization_level", options, 0);
            for (var define : defines.entrySet()) call("shaderc_compile_options_add_macro_definition", options, define.getKey(), define.getValue());
            Class<?> struct = loader.loadClass("org.lwjgl.util.shaderc.ShadercIncludeResult");
            Method text = memory.getMethod("memASCII", long.class), utf8 = memory.getMethod("memUTF8", CharSequence.class, boolean.class);
            Method free = memory.getMethod("memFree", ByteBuffer.class);
            Object resolve = callback("ShadercIncludeResolve", args -> {
                String id = (String) text.invoke(null, args[1]), found = includes.get(id.contains(":") ? id : "minecraft:" + id);
                ByteBuffer label = (ByteBuffer) utf8.invoke(null, found == null ? "" : id, false), content = (ByteBuffer) utf8.invoke(null, found == null ? "not found" : found, false);
                Object result = struct.getMethod("calloc").invoke(null);
                struct.getMethod("source_name", ByteBuffer.class).invoke(result, label);
                struct.getMethod("content", ByteBuffer.class).invoke(result, content);
                cleanup.add(() -> quiet(() -> { free.invoke(null, label); free.invoke(null, content); return struct.getMethod("free").invoke(result); }));
                return struct.getMethod("address").invoke(result);
            });
            cleanup.add(() -> quiet(() -> resolve.getClass().getMethod("free").invoke(resolve)));
            call("shaderc_compile_options_set_include_callbacks", options, resolve, release, 0L);
            ByteBuffer code = (ByteBuffer) utf8.invoke(null, source, false);
            cleanup.add(() -> quiet(() -> free.invoke(null, code)));
            ByteBuffer file = (ByteBuffer) utf8.invoke(null, name, true), entry = (ByteBuffer) utf8.invoke(null, "main", true);
            cleanup.add(() -> quiet(() -> { free.invoke(null, file); return free.invoke(null, entry); }));
            long result = (long) call("shaderc_compile_into_spv", compiler, code, vertex ? 0 : 1, file, entry, options);
            cleanup.add(() -> quiet(() -> call("shaderc_result_release", result)));
            if ((int) call("shaderc_result_get_compilation_status", result) == 0) return "";
            String message = String.valueOf(call("shaderc_result_get_error_message", result)).strip();
            return message.isEmpty() ? "编译失败，没有说明" : message;
        } catch (InvocationTargetException error) {
            throw new IOException("ShaderC 调用失败  " + error.getCause(), error);
        } catch (ReflectiveOperationException error) {
            throw new IOException("LWJGL 的接口与预期不同  " + error, error);
        } finally {
            for (int i = cleanup.size(); --i >= 0; ) cleanup.get(i).run();
        }
    }

    private interface Step { Object run() throws ReflectiveOperationException; }
    private static void quiet(Step step) {
        try { step.run(); } catch (ReflectiveOperationException error) { throw new IllegalStateException(error); }
    }

    @Override public void close() throws IOException {
        quiet(() -> call("shaderc_compiler_release", compiler));
        quiet(() -> release.getClass().getMethod("free").invoke(release));
        loader.close();
    }

    static byte[] utf8(String text) { return text.getBytes(StandardCharsets.UTF_8); }
}
