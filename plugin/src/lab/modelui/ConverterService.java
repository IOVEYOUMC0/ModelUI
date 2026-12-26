package lab.modelui;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import org.bukkit.plugin.Plugin;

/** Coordinates the external Python builder and reports a staging directory back on the server thread. */
final class ConverterService {
    record Result(boolean success, Path staging, String message) {
        static Result failure(String message) {
            return new Result(false, null, message);
        }
    }

    private final Plugin plugin;
    private final AtomicBoolean running = new AtomicBoolean();
    private volatile Process active;
    private volatile boolean closed;

    ConverterService(Plugin plugin) {
        this.plugin = plugin;
    }

    void convert(Consumer<Result> onServerThread) {
        if (closed) return;
        if (!running.compareAndSet(false, true)) {
            onServerThread.accept(Result.failure("转换任务仍在运行。"));
            return;
        }
        if (!plugin.getConfig().getBoolean("converter.enabled", false)) {
            running.set(false);
            onServerThread.accept(Result.failure("converter.enabled 尚未开启。"));
            return;
        }

        Path data = plugin.getDataFolder().toPath().toAbsolutePath().normalize();
        Path root;
        Path staging;
        List<String> command;
        Path log;
        Duration timeout;
        try {
            root = resolve(data, plugin.getConfig().getString("converter.project-root", ""));
            if (!Files.isRegularFile(root.resolve("pack/make_pack.py"))) {
                throw new IOException("项目目录缺少 pack/make_pack.py：" + root);
            }
            String python = plugin.getConfig().getString("converter.python-executable", "python");
            if (python == null || python.isBlank()) throw new IOException("converter.python-executable 为空");
            Path configuredOutput = resolve(data, plugin.getConfig().getString("converter.output-directory", "generated"));
            if (configuredOutput.equals(root) || !configuredOutput.getParent().equals(data)) {
                throw new IOException("converter.output-directory 必须是 ModelUI 数据目录的直接子目录");
            }
            staging = data.resolve(".converter-" + UUID.randomUUID());
            log = data.resolve("converter-last.log");
            command = new ArrayList<>(List.of(python, "-X", "utf8", root.resolve("pack/make_pack.py").toString(),
                "--output", staging.toString()));
            String jar = plugin.getConfig().getString("converter.client-jar", "");
            if (jar != null && !jar.isBlank()) {
                command.add("--jar");
                command.add(resolve(root, jar).toString());
            }
            int seconds = Math.clamp(plugin.getConfig().getInt("converter.timeout-seconds", 600), 10, 3600);
            timeout = Duration.ofSeconds(seconds);
        } catch (IOException | RuntimeException error) {
            running.set(false);
            onServerThread.accept(Result.failure(error.getMessage()));
            return;
        }

        plugin.getServer().getScheduler().runTaskAsynchronously(plugin, () -> {
            Result result;
            try {
                ProcessBuilder builder = new ProcessBuilder(command)
                    .directory(root.toFile()).redirectErrorStream(true).redirectOutput(log.toFile());
                Process process = builder.start();
                active = process;
                boolean ended;
                try {
                    ended = process.waitFor(timeout.toMillis(), java.util.concurrent.TimeUnit.MILLISECONDS);
                    if (!ended) {
                        process.destroy();
                        if (!process.waitFor(2, java.util.concurrent.TimeUnit.SECONDS)) process.destroyForcibly();
                        result = Result.failure("转换超时（" + timeout.toSeconds() + " 秒）。");
                    } else if (process.exitValue() != 0) {
                        result = Result.failure("转换失败，退出码 " + process.exitValue() + "。\n" + tail(log));
                    } else {
                        ArtifactStore.validate(staging);
                        result = new Result(true, staging, tail(log));
                    }
                } catch (InterruptedException error) {
                    process.destroyForcibly();
                    Thread.currentThread().interrupt();
                    result = Result.failure("转换被中断。");
                }
            } catch (IOException | RuntimeException error) {
                result = Result.failure(error.getMessage());
            } finally {
                active = null;
                running.set(false);
            }
            if (!result.success() && result.staging() == null) {
                ArtifactStore.deleteTree(staging, data);
            }
            if (closed) {
                if (result.staging() != null) ArtifactStore.deleteTree(result.staging(), data);
                return;
            }
            Result completed = result;
            plugin.getServer().getScheduler().runTask(plugin, () -> onServerThread.accept(completed));
        });
    }

    void close() {
        closed = true;
        Process process = active;
        if (process != null) process.destroyForcibly();
    }

    private static Path resolve(Path base, String raw) throws IOException {
        if (raw == null || raw.isBlank()) throw new IOException("路径配置为空");
        Path value = Path.of(raw.strip());
        value = value.isAbsolute() ? value : base.resolve(value);
        return value.toAbsolutePath().normalize();
    }

    private static String tail(Path log) {
        try {
            String text = Files.readString(log, java.nio.charset.StandardCharsets.UTF_8);
            return text.length() <= 6000 ? text : text.substring(text.length() - 6000);
        } catch (IOException error) {
            return "";
        }
    }
}
