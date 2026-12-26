package lab.modelui;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Level;
import java.util.logging.Logger;
import lab.modelui.composer.Composer;
import lab.modelui.composer.Module;
import lab.modelui.composer.Plan;
import lab.modelui.composer.Problem;
import lab.modelui.composer.Shaderc;
import net.momirealms.craftengine.bukkit.api.event.AsyncResourcePackGenerateEvent;
import net.momirealms.craftengine.core.pack.workflow.PackWorkflow;
import net.momirealms.craftengine.core.pack.workflow.PackWorkflowContext;
import net.momirealms.craftengine.core.pack.workflow.PackWorkflowType;
import net.momirealms.craftengine.core.pack.workflow.PackWorkflowValidation;
import net.momirealms.craftengine.core.pack.workflow.PackWorkflows;
import net.momirealms.craftengine.core.plugin.config.ConfigSection;
import net.momirealms.craftengine.core.util.Key;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;

/**
 * The step "modelui:shaders" for CraftEngine's pack workflows. It works on the finished files right before they are
 * zipped, so it sees the shaders of all merged packs. This class is only loaded when CraftEngine is installed.
 */
final class CraftEngineShaders implements Listener {
    static final String STEP = "modelui:shaders", MODULE = "ModelUI-Lab-module.zip";

    private enum Conflict { FAIL, SKIP, PARTIAL }

    private final Path folder;
    private final Logger log;
    private PackWorkflowType<Step> type;
    /** The pack of the last run and what has to be in it. Other workflows may write packs without us. */
    private record Written(Path pack, Composer composer) { }
    private volatile Written last;
    private volatile java.util.function.Supplier<Module> source = () -> null;

    void source(java.util.function.Supplier<Module> source) { this.source = source; }
    /** LWJGL unpacks its libraries each time it is loaded, so one compiler per folder stays until the plugin stops. */
    private final Map<Path, Shaderc> compilers = new ConcurrentHashMap<>();

    private CraftEngineShaders(Path folder, Logger log) {
        this.folder = folder;
        this.log = log;
    }

    /** Has to happen while plugins load. CraftEngine reads its workflows as soon as it is enabled. */
    static CraftEngineShaders register(Path folder, Logger log) {
        CraftEngineShaders shaders = new CraftEngineShaders(folder, log);
        String[] name = STEP.split(":");
        shaders.type = PackWorkflows.register(Key.of(name[0], name[1]), shaders::step);
        return shaders;
    }

    private Step step(ConfigSection section) {
        String wish = section.getString("on-conflict", "fail");
        Conflict conflict;
        try {
            conflict = Conflict.valueOf(wish.toUpperCase(java.util.Locale.ROOT));
        } catch (IllegalArgumentException error) {
            throw new IllegalArgumentException(STEP + " 的 on-conflict 应为 fail、skip 或 partial，收到 " + wish);
        }
        return new Step(conflict, List.copyOf(section.getStringList("adapters")), section.getString("libraries", ""));
    }

    private final class Step implements PackWorkflow {
        private final Conflict conflict;
        private final List<String> adapters;
        private final String libraries;

        Step(Conflict conflict, List<String> adapters, String libraries) {
            this.conflict = conflict;
            this.adapters = adapters;
            this.libraries = libraries;
        }

        @Override public PackWorkflowType<? extends PackWorkflow> type() { return type; }
        @Override public void validate(PackWorkflowValidation validation) { validation.requireGeneratedPack(); }
        @Override public void execute(PackWorkflowContext context) throws Exception { compose(context.generatedPackPath(), conflict, adapters, libraries); }
    }

    private Path inside(String name) throws IOException {
        Path file = folder.resolve(name).normalize();
        if (!Files.exists(file)) throw new IOException(STEP + " 找不到 " + file);
        return file;
    }

    private synchronized void compose(Path pack, Conflict conflict, List<String> adapters, String libraries) throws IOException {
        last = null;
        List<String> texts = new ArrayList<>();
        for (String name : adapters) texts.add(Files.readString(inside(name)));
        Shaderc compiler = compiler(libraries);
        if (compiler == null && !libraries.isEmpty()) log.warning(libraries + " 里没有可用的 LWJGL，跳过编译验证");
        Module built = source.get();
        Composer composer = new Composer(built != null ? built : Module.open(inside(MODULE)), texts, compiler);
        Plan plan = composer.inject(pack, conflict == Conflict.PARTIAL);
        if (!plan.ready()) {
            String text = "ModelUI 着色器没有写入资源包\n" + plan.report();
            if (conflict != Conflict.SKIP) throw new IOException(text + "工作流已停止，原来的资源包保持不变。把 " + STEP + " 的 on-conflict 设为 skip 可以在没有 ModelUI 的情况下继续");
            log.severe(text);
            return;
        }
        plan.apply(pack);
        last = new Written(pack, composer);
        boolean notable = plan.report().problems().stream().anyMatch(p -> p.level() != Problem.Level.NOTE);
        log.log(notable ? Level.WARNING : Level.INFO, "ModelUI 着色器已接入资源包\n" + plan.report());
    }

    private Shaderc compiler(String libraries) throws IOException {
        if (libraries.isEmpty()) return null;
        Path folder = inside(libraries);
        Shaderc compiler = compilers.get(folder);
        if (compiler == null && (compiler = Shaderc.open(folder)) != null) compilers.put(folder, compiler);
        return compiler;
    }

    synchronized void close() {
        source = () -> null;
        for (Shaderc compiler : compilers.values()) try {
            compiler.close();
        } catch (IOException error) {
            log.log(Level.WARNING, "无法关闭 ShaderC", error);
        }
        compilers.clear();
    }

    /** Later steps can undo the work, for instance "validate" writes pack.mcmeta anew. */
    @EventHandler public void done(AsyncResourcePackGenerateEvent event) { inspect(event.resourcePackFolder()); }

    void inspect(Path pack) {
        Written written = last;
        if (written == null || !written.pack.equals(pack)) return;
        last = null;
        try {
            List<String> lost = written.composer.lost(pack);
            if (!lost.isEmpty()) log.severe("ModelUI 的内容在写入资源包之后又被改动，模型不会显示。把 " + STEP + " 放到 validate 之后、optimize 和 zip 之前\n  " + String.join("\n  ", lost));
        } catch (IOException error) {
            log.log(Level.WARNING, "无法核对 ModelUI 的内容", error);
        }
    }
}
