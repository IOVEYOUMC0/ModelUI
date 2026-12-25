package lab.modelui.composer;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Stream;

/** The command line. Exit code 0 means done, 1 a conflict and nothing written, 2 a wrong call or a file error. */
public final class Main {
    private static final String HELP = """
        ModelUI 着色器合成器

          standalone --output 新包.zip                   以原版着色器为基础的完整资源包
          inject     --pack 资源包 [--output 新包]        接入已有资源包，省略 --output 时原地更新
          check      --pack 资源包                        只检查能否接入、是否最新，不写文件
          verify     --pack 资源包                        核对手动合并的结果，编译实际生效的着色器，不写文件
          manual     --output 文件夹 [--pack 资源包]      导出渲染模块、接口定义和手动接入说明
          remove     --pack 资源包 [--output 新包]        移除接入，恢复原内容
          rollback   --pack 资源包.zip                    撤销最近一次写入，与 .modelui.bak 对换

        资源包可以是 ZIP 或文件夹。通用选项
          --module 文件      ModelUI-Lab-module.zip，默认在当前目录和程序旁边寻找
          --adapter 文件     针对某个第三方着色器的专用适配器 JSON，可重复
          --libraries 目录   客户端的 libraries 目录，用其中的 ShaderC 做编译验证
          --report 文件      另存 JSON 报告
          --partial          有冲突时仍写入没有冲突的部分
        """;

    private final Map<String, String> options = new LinkedHashMap<>();
    private final List<String> adapters = new ArrayList<>();

    private static final class Wrong extends Exception {
        private static final long serialVersionUID = 1;
        Wrong(String message) { super(message); }
    }

    public static void main(String[] args) {
        System.setOut(new PrintStream(System.out, true, StandardCharsets.UTF_8));
        System.exit(run(args));
    }

    static int run(String... args) {
        try {
            return new Main().go(args);
        } catch (Wrong error) {
            System.out.println(error.getMessage() + "\n\n" + HELP);
        } catch (IOException | IllegalArgumentException | UnsupportedOperationException error) {
            String reason = switch (error) {
                case java.nio.file.AccessDeniedException e -> "没有权限，或文件是只读的、正被占用  ";
                case java.nio.file.NoSuchFileException e -> "找不到  ";
                case java.nio.file.FileAlreadyExistsException e -> "已存在  ";
                default -> "";
            };
            System.out.println("失败  " + reason + (error.getMessage() == null ? error : error.getMessage()));
        }
        return 2;
    }

    private int go(String[] args) throws Wrong, IOException {
        if (args.length == 0) throw new Wrong("缺少命令");
        String command = args[0];
        for (int i = 1; i < args.length; ++i) {
            if (!args[i].startsWith("--")) throw new Wrong("无法识别 " + args[i]);
            String name = args[i].substring(2);
            if (name.equals("partial")) { options.put(name, ""); continue; }
            if (!Set.of("pack", "output", "module", "adapter", "libraries", "report").contains(name) || ++i == args.length) throw new Wrong("无法识别或缺少内容 --" + name);
            if (name.equals("adapter")) adapters.add(Files.readString(Path.of(args[i]))); else options.put(name, args[i]);
        }
        if (command.equals("rollback")) return rollback(path("pack"));
        if (!Set.of("standalone", "inject", "check", "verify", "manual", "remove").contains(command)) throw new Wrong("没有命令 " + command);
        Module module = Module.open(module());
        try (Shaderc compiler = command.equals("remove") ? null : compiler()) {
            Composer composer = new Composer(module, adapters, compiler);
            return switch (command) {
                case "standalone" -> standalone(composer);
                case "manual" -> manual(composer, module);
                case "remove" -> change(composer::remove, true);
                case "verify" -> verify(composer);
                case "check" -> change(root -> composer.inject(root, options.containsKey("partial")), false);
                default -> change(root -> composer.inject(root, options.containsKey("partial")), true);
            };
        }
    }

    private Path path(String option) throws Wrong {
        if (!options.containsKey(option)) throw new Wrong("缺少 --" + option);
        return Path.of(options.get(option)).toAbsolutePath().normalize();
    }

    private Path module() throws Wrong {
        if (options.containsKey("module")) return path("module");
        List<Path> places = new ArrayList<>(List.of(Path.of("ModelUI-Lab-module.zip")));
        try {
            Path home = Path.of(Main.class.getProtectionDomain().getCodeSource().getLocation().toURI()).toAbsolutePath().getParent();
            places.add(home.resolve("ModelUI-Lab-module.zip"));
            if (home.getParent() != null) places.add(home.getParent().resolve("ModelUI-Lab-module.zip"));
        } catch (java.net.URISyntaxException ignored) { }
        return places.stream().filter(Files::isRegularFile).findFirst().orElseThrow(() -> new Wrong("找不到 ModelUI-Lab-module.zip，请用 --module 指定"));
    }

    private Shaderc compiler() throws Wrong, IOException {
        if (options.containsKey("libraries")) {
            Shaderc found = Shaderc.open(path("libraries"));
            if (found == null) throw new IOException(path("libraries") + " 里没有可用的 lwjgl 与 lwjgl-shaderc");
            return found;
        }
        String data = System.getenv("APPDATA"), home = System.getProperty("user.home");
        for (Path folder : new Path[] {data == null ? null : Path.of(data, ".minecraft/libraries"), Path.of(home, ".minecraft/libraries"), Path.of(home, "Library/Application Support/minecraft/libraries")}) {
            Shaderc found = Shaderc.open(folder);
            if (found != null) return found;
        }
        return null;
    }

    private void report(Report report) throws IOException, Wrong {
        System.out.print(report);
        if (options.containsKey("report")) replace(path("report"), report.json().getBytes(StandardCharsets.UTF_8));
    }

    private int standalone(Composer composer) throws Wrong, IOException {
        Path output = path("output");
        Plan plan = composer.standalone();
        if (plan.ready()) {
            Path staged = staged(output);
            try {
                try (FileSystem zip = FileSystems.newFileSystem(staged, Map.of("create", "true"))) { plan.apply(zip.getPath("/")); }
                publish(staged, output);
            } finally { Files.deleteIfExists(staged); }
            plan.report().state = "已写入 " + output;
        }
        report(plan.report());
        return plan.ready() ? 0 : 1;
    }

    private interface Work { Plan plan(Path root) throws IOException; }

    private int change(Work work, boolean write) throws Wrong, IOException {
        Path pack = path("pack"), output = options.containsKey("output") ? path("output") : pack;
        boolean apart = !output.equals(pack);
        if (!Files.exists(pack)) throw new IOException("找不到 " + pack);
        if (Files.isDirectory(pack)) {
            Plan plan = work.plan(pack);
            boolean same = plan.unchanged(pack);
            if (write && plan.ready() && (apart || !same)) {
                if (apart) {
                    if (Files.exists(output)) throw new IOException(output + " 已存在，文件夹模式不会覆盖它");
                    if (real(output).startsWith(pack.toRealPath())) throw new IOException("输出位置 " + output + " 在资源包里面，请放到别处");
                    copy(pack, output);
                }
                plan.apply(output);
            }
            return finish(plan, same && !apart, write, output);
        }
        if (!write) {
            try (FileSystem zip = open(pack)) {
                Plan plan = work.plan(zip.getPath("/"));
                return finish(plan, plan.unchanged(zip.getPath("/")), false, pack);
            }
        }
        // A ZIP is changed as a copy next to the target and moved into place when it is complete.
        checkZip(pack);
        Path staged = staged(output);
        try {
            Files.copy(pack, staged);
            if (!staged.toFile().canWrite()) staged.toFile().setWritable(true);      // the mark of a read-only original came along
            Plan plan;
            boolean same;
            try (FileSystem zip = open(staged)) {
                plan = work.plan(zip.getPath("/"));
                same = plan.unchanged(zip.getPath("/"));
                if (plan.ready() && !same) plan.apply(zip.getPath("/"));
            }
            if (plan.ready() && (apart || !same)) {
                if (!same) keepComment(pack, staged);
                try (FileSystem zip = open(staged)) {
                    if (!plan.unchanged(zip.getPath("/"))) throw new IOException("写入后的核对没有通过，原文件未改动");
                }
                publish(staged, output);
            }
            return finish(plan, same && !apart, true, output);
        } finally { Files.deleteIfExists(staged); }
    }

    private int verify(Composer composer) throws Wrong, IOException {
        Path pack = path("pack");
        if (!Files.exists(pack)) throw new IOException("找不到 " + pack);
        Report report;
        if (Files.isDirectory(pack)) report = composer.verify(pack);
        else try (FileSystem zip = open(pack)) { report = composer.verify(zip.getPath("/")); }
        report.title = "Verify  " + pack;
        report.state = report.failed() ? "没有通过" : "通过";
        report(report);
        return report.failed() ? 1 : 0;
    }

    private int finish(Plan plan, boolean same, boolean write, Path output) throws IOException, Wrong {
        plan.report().title = plan.report().title.split(" ")[0] + "  " + path("pack");      // Inside a ZIP the composer only knows "/"
        plan.report().state = !plan.ready() ? "存在冲突，没有写入任何文件" : same ? "已经是最新，没有改动" : write ? "已写入 " + output : "可以写入，这次只做检查";
        report(plan.report());
        return plan.ready() ? 0 : 1;
    }

    /** Where a path really leads, although its last parts may not exist yet. */
    private static Path real(Path path) throws IOException {
        return Files.exists(path) || path.getParent() == null ? path.toRealPath() : real(path.getParent()).resolve(path.getFileName());
    }

    /** The comment at the very end of a ZIP, with the length before it. Java drops it when it writes the file again. */
    private static byte[] comment(Path zip) throws IOException {
        try (var file = new java.io.RandomAccessFile(zip.toFile(), "r")) {
            byte[] tail = new byte[(int) Math.min(file.length(), 22 + 65535)];
            file.seek(file.length() - tail.length);
            file.readFully(tail);
            for (int at = tail.length - 22; at >= 0; --at) {
                if (tail[at] == 'P' && tail[at + 1] == 'K' && tail[at + 2] == 5 && tail[at + 3] == 6 && at + 22 + (tail[at + 20] & 255 | (tail[at + 21] & 255) << 8) == tail.length) {
                    return java.util.Arrays.copyOfRange(tail, at + 20, tail.length);
                }
            }
            return new byte[2];
        }
    }

    private static void keepComment(Path from, Path to) throws IOException {
        byte[] comment = comment(from);
        if (comment.length == 2 || comment(to).length != 2) return;
        try (var file = new java.io.RandomAccessFile(to.toFile(), "rw")) {
            file.seek(file.length() - 2);
            file.write(comment);
        }
    }

    /** Java reads a ZIP with something in front of it, but never finishes writing one. */
    private static void checkZip(Path zip) throws IOException {
        try (java.io.InputStream in = Files.newInputStream(zip)) {
            byte[] head = in.readNBytes(4);
            if (head.length < 4 || head[0] != 'P' || head[1] != 'K' || !(head[2] == 3 && head[3] == 4 || head[2] == 5 && head[3] == 6)) {
                throw new IOException(zip + " 不是 ZIP，或文件开头有多余的内容。用压缩软件重新打包后再试");
            }
        }
    }

    private static FileSystem open(Path zip) throws IOException {
        checkZip(zip);
        try {
            return FileSystems.newFileSystem(zip);
        } catch (java.nio.file.ProviderNotFoundException | java.util.zip.ZipError error) {
            throw new IOException(zip + " 不是可读的 ZIP");
        }
    }

    private static Path staged(Path output) throws IOException {
        Files.createDirectories(output.getParent());
        Path staged = output.resolveSibling("." + output.getFileName() + "." + ProcessHandle.current().pid() + ".part");
        Files.deleteIfExists(staged);
        return staged;
    }

    /** Whatever was at the target stays beside it as .modelui.bak until the next write. */
    private static void publish(Path staged, Path output) throws IOException {
        if (Files.isDirectory(output)) throw new IOException(output + " 是文件夹");
        if (Files.exists(output)) {
            if (Files.mismatch(staged, output) < 0) return;
            Path copy = output.resolveSibling("." + output.getFileName() + ".modelui.bak.part");
            Files.copy(output, copy, StandardCopyOption.REPLACE_EXISTING);
            move(copy, backup(output));
        }
        move(staged, output);
    }

    private static Path backup(Path file) { return file.resolveSibling(file.getFileName() + ".modelui.bak"); }

    private static void move(Path from, Path to) throws IOException {
        try {
            Files.move(from, to, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException error) {
            Files.move(from, to, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static void replace(Path file, byte[] data) throws IOException {
        Path part = staged(file);
        Files.write(part, data);
        move(part, file);
    }

    private static int rollback(Path pack) throws IOException {
        Path backup = backup(pack);
        if (Files.isDirectory(pack)) throw new IOException("文件夹没有整包备份，请用 remove 移除接入");
        if (!Files.isRegularFile(backup)) throw new IOException("没有备份 " + backup);
        Path aside = pack.resolveSibling("." + pack.getFileName() + ".swap");
        if (Files.exists(pack)) move(pack, aside);
        try {
            move(backup, pack);
        } catch (IOException error) {
            if (Files.exists(aside)) move(aside, pack);
            throw error;
        }
        if (Files.exists(aside)) move(aside, backup);
        System.out.println("已恢复 " + pack + "，再次运行可以换回来");
        return 0;
    }

    private static void copy(Path from, Path to) throws IOException {
        try (Stream<Path> files = Files.walk(from)) {
            for (Path file : (Iterable<Path>) files::iterator) {
                Path target = to.resolve(from.relativize(file).toString());
                if (Files.isDirectory(file)) Files.createDirectories(target); else Files.copy(file, target, StandardCopyOption.COPY_ATTRIBUTES);
            }
        }
    }

    // ---- Manual ----

    private int manual(Composer composer, Module module) throws Wrong, IOException {
        Path output = path("output");
        if (Files.exists(output)) throw new IOException(output + " 已存在，请换一个新文件夹");
        Plan plan;
        if (options.containsKey("pack")) {
            Path pack = path("pack");
            if (Files.isDirectory(pack)) plan = composer.inject(pack, true);
            else try (FileSystem zip = open(pack)) { plan = composer.inject(zip.getPath("/"), true); }
        } else plan = composer.standalone();
        Map<String, byte[]> files = new TreeMap<>();
        module.assets.forEach((name, data) -> files.put("renderer/" + name, data));
        if (plan.ready()) plan.files().forEach((name, data) -> {
            int at = name.indexOf("assets/minecraft/shaders/core/");
            if (at >= 0) files.put("shaders/" + name.substring(at + "assets/minecraft/shaders/core/".length()), data);
        });
        files.put("interface.json", Shaderc.utf8(Json.write(Guide.contract(composer.adapter(), module))));
        files.put("接入说明.md", Shaderc.utf8(Guide.text(composer.adapter(), plan.report())));
        for (var file : files.entrySet()) {
            Path target = output.resolve(file.getKey());
            Files.createDirectories(target.getParent());
            Files.write(target, file.getValue());
        }
        plan.report().state = "已导出 " + output;
        report(plan.report());
        return 0;
    }
}
