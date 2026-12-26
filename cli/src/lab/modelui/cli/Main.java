package lab.modelui.cli;

import lab.modelui.pack.PackBuilder;

import java.nio.file.Path;
import java.time.Duration;
import java.util.Locale;

/** Standalone, Bukkit-free compiler entry point. */
public final class Main {
    private Main() {}

    public static void main(String[] args) {
        int status;
        try { status = run(args); }
        catch (Exception | LinkageError error) {
            System.err.println("{\"level\":\"error\",\"message\":\"" + quote(error.toString()) + "\"}");
            status = 1;
        }
        if (status != 0) System.exit(status);
    }

    static int run(String[] args) throws Exception {
        if (args.length == 0 || args[0].equals("--help") || args[0].equals("-h")) {
            System.out.println("""
                    ModelUI Java compiler
                      build   [--project DIR] [--output DIR] [--jobs N] [--ray-steps N]
                              [--timeout SECONDS] [--memory-mb N] [--cache DIR]
                      native  [--project DIR] [--output ZIP]
                      check   --output DIR
                      version
                    """);
            return 0;
        }
        String command = args[0].toLowerCase(Locale.ROOT);
        Path project = Path.of(".").toAbsolutePath().normalize();
        Path output = null;
        int jobs = PackBuilder.Options.defaults().jobs(), raySteps = 900, timeout = 600;
        long memory = 512;
        Path cache = null;
        for (int i = 1; i < args.length; i++) {
            String key = args[i];
            if (key.equals("--project")) project = Path.of(value(args, ++i));
            else if (key.equals("--output")) output = Path.of(value(args, ++i));
            else if (key.equals("--jobs")) jobs = Integer.parseInt(value(args, ++i));
            else if (key.equals("--ray-steps")) raySteps = Integer.parseInt(value(args, ++i));
            else if (key.equals("--timeout")) timeout = Integer.parseInt(value(args, ++i));
            else if (key.equals("--memory-mb")) memory = Long.parseLong(value(args, ++i));
            else if (key.equals("--cache")) cache = Path.of(value(args, ++i));
            else throw new IllegalArgumentException("unknown option " + key);
        }
        if (command.equals("version")) {
            System.out.println(PackBuilder.VERSION);
            return 0;
        }
        if (command.equals("check")) {
            if (output == null) throw new IllegalArgumentException("check requires --output");
            PackBuilder.verify(output);
            System.out.println("{\"level\":\"info\",\"ok\":true}");
            return 0;
        }
        if (!command.equals("build") && !command.equals("native"))
            throw new IllegalArgumentException("unknown command " + command);
        if (output == null) output = project.resolve(command.equals("native")
                ? "ModelUI-Native.zip" : "dist");
        if(cache!=null && !cache.isAbsolute()) cache=project.resolve(cache).normalize();
        var options = new PackBuilder.Options(jobs, raySteps, Duration.ofSeconds(timeout), Math.multiplyExact(memory,1L << 20), cache);
        var started = System.nanoTime();
        // Interrupting the build thread reaches Budget.check in every model and sample loop.
        Thread buildThread = Thread.currentThread();
        Thread shutdown = new Thread(buildThread::interrupt, "ModelUI cancellation");
        Runtime.getRuntime().addShutdownHook(shutdown);
        try {
            var result = command.equals("native")
                    ? PackBuilder.buildNativeOnly(project, output, options, (done, total, current) ->
                        progress(done, total, current))
                    : PackBuilder.build(project, output, options, (done, total, current) ->
                        progress(done, total, current));
            System.out.println("{\"level\":\"info\",\"ok\":true,\"models\":" + result.models().size()
                    + ",\"outfits\":" + result.outfits() + ",\"packBytes\":" + result.bytes()
                    + ",\"cacheHits\":" + result.cacheHits()
                    + ",\"elapsedMs\":" + result.elapsed().toMillis() + "}");
        } finally {
            try { Runtime.getRuntime().removeShutdownHook(shutdown); } catch (IllegalStateException ignored) {}
        }
        return 0;
    }

    private static void progress(int done, int total, String current) {
        System.out.println("{\"level\":\"progress\",\"completed\":" + done + ",\"total\":" + total
                + ",\"model\":\"" + quote(current) + "\"}");
    }

    private static String value(String[] args, int index) {
        if (index >= args.length) throw new IllegalArgumentException("missing option value");
        return args[index];
    }
    private static String quote(String value) {
        var out=new StringBuilder(value.length()+16);
        for(char c:value.toCharArray()) {
            switch(c) {
                case '\\' -> out.append("\\\\");
                case '"' -> out.append("\\\"");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                case '\b' -> out.append("\\b");
                case '\f' -> out.append("\\f");
                default -> {
                    if(c<0x20) out.append(String.format("\\u%04x",(int)c));
                    else out.append(c);
                }
            }
        }
        return out.toString();
    }
}
