import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import com.mojang.blaze3d.platform.InputConstants;
import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.platform.Window;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.systems.TimerQuery;
import com.mojang.serialization.JsonOps;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import net.minecraft.client.Minecraft;
import net.minecraft.client.MouseHandler;
import net.minecraft.client.Screenshot;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.debug.DebugScreenEntries;
import net.minecraft.client.gui.components.debug.DebugScreenEntryList;
import net.minecraft.client.gui.components.toasts.Toast;
import net.minecraft.client.gui.components.toasts.ToastManager;
import net.minecraft.client.gui.screens.BackupConfirmScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.dialog.DialogScreen;
import net.minecraft.client.gui.screens.inventory.ContainerScreen;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.client.input.MouseButtonInfo;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.commands.CommandSource;
import net.minecraft.core.Holder;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.ComponentSerialization;
import net.minecraft.server.dialog.Dialog;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.permissions.PermissionSet;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.SimpleMenuProvider;
import net.minecraft.world.inventory.ChestMenu;
import net.minecraft.world.inventory.MenuType;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.storage.ServerLevelData;

/** Starts the unmodified client in this JVM and drives it with a JSON script. */
public final class Bench {
    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().setPrettyPrinting().create();
    private static final int IDLE_FPS = 60;
    private static Minecraft mc;
    private static Path out;
    private static final JsonObject results = new JsonObject();
    private static final JsonArray steps = new JsonArray();
    private static final Hook hook = new Hook();

    /**
     * Keep every window of this process outside the screen, inactive and off the taskbar, from the moment it
     * exists. A hidden Windows desktop would be cleaner, but OpenGL contexts cannot be created there.
     */
    private static final class Aside {
        private static final java.lang.foreign.ValueLayout.OfInt INT = java.lang.foreign.ValueLayout.JAVA_INT;
        private static final java.lang.foreign.ValueLayout.OfLong LONG = java.lang.foreign.ValueLayout.JAVA_LONG;
        private final java.lang.foreign.MemorySegment owner = java.lang.foreign.Arena.global().allocate(INT);
        private final java.lang.foreign.MemorySegment rect = java.lang.foreign.Arena.global().allocate(INT, 4);
        private final java.lang.invoke.MethodHandle next = bind("FindWindowExW", LONG, LONG, LONG, LONG, LONG);
        private final java.lang.invoke.MethodHandle process = bind("GetWindowThreadProcessId", INT, LONG, java.lang.foreign.ValueLayout.ADDRESS);
        private final java.lang.invoke.MethodHandle visible = bind("IsWindowVisible", INT, LONG);
        private final java.lang.invoke.MethodHandle bounds = bind("GetWindowRect", INT, LONG, java.lang.foreign.ValueLayout.ADDRESS);
        private final java.lang.invoke.MethodHandle style = bind("GetWindowLongPtrW", LONG, LONG, INT);
        private final java.lang.invoke.MethodHandle restyle = bind("SetWindowLongPtrW", LONG, LONG, INT, LONG);
        private final java.lang.invoke.MethodHandle move = bind("SetWindowPos", INT, LONG, LONG, INT, INT, INT, INT, INT);
        private final int self = (int) ProcessHandle.current().pid();
        private final java.lang.invoke.MethodHandle forward = bind("CallWindowProcW", LONG, LONG, LONG, INT, LONG, LONG);
        private final java.lang.invoke.MethodHandle property = bind("GetPropW", LONG, LONG, java.lang.foreign.ValueLayout.ADDRESS);
        private final java.lang.foreign.MemorySegment ready = java.lang.foreign.Arena.global().allocateFrom("SDL_WindowData", StandardCharsets.UTF_16LE);
        private final Set<Long> kept = new java.util.HashSet<>();
        private long known, original;

        private static java.lang.invoke.MethodHandle bind(String name, java.lang.foreign.MemoryLayout result, java.lang.foreign.MemoryLayout... arguments) {
            var user = java.lang.foreign.SymbolLookup.libraryLookup("user32", java.lang.foreign.Arena.global());
            return java.lang.foreign.Linker.nativeLinker().downcallHandle(user.find(name).orElseThrow(), java.lang.foreign.FunctionDescriptor.of(result, arguments));
        }

        /** Hooks of the calling thread, installed before it creates the window: born outside, kept outside, never activated. */
        void hook() throws Throwable {
            var linker = java.lang.foreign.Linker.nativeLinker();
            var shape = java.lang.foreign.FunctionDescriptor.of(LONG, INT, LONG, LONG);
            var type = java.lang.invoke.MethodType.methodType(long.class, int.class, long.class, long.class);
            var lookup = java.lang.invoke.MethodHandles.lookup();
            var kernel = java.lang.foreign.SymbolLookup.libraryLookup("kernel32", java.lang.foreign.Arena.global());
            int thread = (int) linker.downcallHandle(kernel.find("GetCurrentThreadId").orElseThrow(), java.lang.foreign.FunctionDescriptor.of(INT)).invokeExact();
            var set = bind("SetWindowsHookExW", LONG, INT, java.lang.foreign.ValueLayout.ADDRESS, LONG, INT);
            for (var entry : java.util.Map.of(5, "born", 4, "sent").entrySet()) {
                var stub = linker.upcallStub(lookup.findVirtual(Aside.class, entry.getValue(), type).bindTo(this), shape, java.lang.foreign.Arena.global());
                if ((long) set.invokeExact((int) entry.getKey(), stub, 0L, thread) == 0) throw new IllegalStateException("hook refused");
            }
        }

        private static java.lang.foreign.MemorySegment at(long address, long size) { return java.lang.foreign.MemorySegment.ofAddress(address).reinterpret(size); }

        // WH_CBT. Returning 1 refuses the activation.
        private long born(int code, long window, long data) {
            if (code == 5) return 1;
            if (code == 3) {
                var create = at(at(data, 8).get(LONG, 0), 80);
                if (create.get(LONG, 24) == 0) {   // top level: y, x
                    create.set(INT, 40, -30000);
                    create.set(INT, 44, -30000);
                }
            }
            return 0;
        }

        // WH_CALLWNDPROC. SDL has set up its own window procedure once the window carries this property.
        private long sent(int code, long own, long data) {
            try {
                var message = at(data, 32);
                long target = message.get(LONG, 24);
                if (code >= 0 && !kept.contains(target) && (long) property.invokeExact(target, ready) != 0) {
                    var type = java.lang.invoke.MethodType.methodType(long.class, long.class, int.class, long.class, long.class);
                    var stub = java.lang.foreign.Linker.nativeLinker().upcallStub(
                        java.lang.invoke.MethodHandles.lookup().findVirtual(Aside.class, "handle", type).bindTo(this),
                        java.lang.foreign.FunctionDescriptor.of(LONG, LONG, INT, LONG, LONG), java.lang.foreign.Arena.global());
                    kept.add(target);
                    original = (long) style.invokeExact(target, -4);
                    long before = (long) restyle.invokeExact(target, -4, stub.address());
                }
                return 0;
            } catch (Throwable error) {
                return fail(error);
            }
        }

        // The window procedure. WM_WINDOWPOSCHANGING points to the position which is about to apply.
        private long handle(long target, int message, long own, long data) {
            try {
                if (message == 0x46) {
                    var place = at(data, 40);
                    place.set(INT, 16, -30000);
                    place.set(INT, 20, -30000);
                    place.set(INT, 32, place.get(INT, 32) | 0x10);
                }
                return (long) forward.invokeExact(original, target, message, own, data);
            } catch (Throwable error) {
                return fail(error);
            }
        }

        private static long fail(Throwable error) {
            System.out.println("[bench] cannot keep the window aside, stopping: " + error);
            Runtime.getRuntime().halt(97);
            return 0;
        }

        void keep() throws Throwable {
            if (known != 0) { place(known); return; }
            for (long window = 0; (window = (long) next.invokeExact(0L, window, 0L, 0L)) != 0; ) {
                int thread = (int) process.invokeExact(window, owner);
                if (owner.get(INT, 0) != self || (int) visible.invokeExact(window) == 0) continue;
                place(window);
                known = window;
            }
        }

        private void place(long window) throws Throwable {
            if ((int) bounds.invokeExact(window, rect) == 0) { known = 0; return; }
            if (rect.getAtIndex(INT, 0) <= -20000) return;
            long quiet = 0x08000000L | 0x80L, now = (long) style.invokeExact(window, -20);   // NOACTIVATE, TOOLWINDOW
            if ((now & quiet) != quiet) { long before = (long) restyle.invokeExact(window, -20, now & ~0x40000L | quiet); }
            int done = (int) move.invokeExact(window, 1L, -30000, -30000, 0, 0, 0x4000 | 0x10 | 0x1);   // bottom, async, no activation, same size
        }
    }

    /** The client locks and moves the cursor only while it believes its window has the focus. */
    private static void unfocus() throws Exception {
        Minecraft client = Minecraft.getInstance();
        Window window = client == null ? null : client.getWindow();
        if (window == null) return;
        if (focused == null) {
            focused = Window.class.getDeclaredField("focused");
            focused.setAccessible(true);
        }
        focused.setBoolean(window, false);
        if (!grabbed && client.mouseHandler != null && client.mouseHandler.isMouseGrabbed()) {
            grabbed = true;
            System.out.println("[bench] WARNING the client grabbed the mouse");
        }
    }

    private static java.lang.reflect.Field focused;
    private static boolean grabbed;

    public static void main(String[] args) throws Exception {
        // args: script.json, output dir, driver pid, vanilla client arguments
        JsonObject script = JsonParser.parseString(Files.readString(Path.of(args[0]))).getAsJsonObject();
        out = Path.of(args[1]);
        long driver = Long.parseLong(args[2]);
        daemon("bench-driver", () -> {
            while (ProcessHandle.of(driver).map(ProcessHandle::isAlive).orElse(false)) Thread.sleep(500);
            Runtime.getRuntime().halt(98);
        });
        daemon("bench", () -> drive(script));
        if (System.getProperty("os.name").startsWith("Windows") && !Boolean.getBoolean("modelui.visible")) {
            Aside aside = new Aside();
            Thread keeper = new Thread(() -> {
                try {
                    while (true) { aside.keep(); unfocus(); Thread.sleep(1); }
                } catch (Throwable error) {
                    System.out.println("[bench] cannot keep the window aside, stopping: " + error);
                    Runtime.getRuntime().halt(97);
                }
            }, "bench-aside");
            keeper.setDaemon(true);
            keeper.start();
            try {
                aside.hook();
            } catch (Throwable error) {
                throw new IllegalStateException("cannot keep the window aside", error);
            }
        } else daemon("bench-focus", () -> { while (true) { unfocus(); Thread.sleep(2); } });
        net.minecraft.client.main.Main.main(Arrays.copyOfRange(args, 3, args.length));
    }

    interface Job { void run() throws Exception; }

    private static void daemon(String name, Job job) {
        Thread thread = new Thread(() -> {
            try { job.run(); } catch (Throwable error) { error.printStackTrace(); }
        }, name);
        thread.setDaemon(true);
        thread.start();
    }

    // ---- client access ----

    private static Object field(Object owner, String name) throws Exception {
        Field f = owner.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f.get(owner);
    }

    private static <T> T await(CompletableFuture<T> future, long seconds) throws Exception {
        try { return future.get(seconds, TimeUnit.SECONDS); }
        catch (java.util.concurrent.ExecutionException error) {
            if (error.getCause() instanceof Exception cause) throw cause;
            throw error;
        }
    }

    private static <T> CompletableFuture<T> on(java.util.concurrent.Executor executor, Callable<T> job) {
        CompletableFuture<T> future = new CompletableFuture<>();
        executor.execute(() -> {
            try { future.complete(job.call()); } catch (Throwable error) { future.completeExceptionally(error); }
        });
        return future;
    }

    private static <T> T client(Callable<T> job) throws Exception { return await(on(mc, job), 60); }
    private static <T> T server(Callable<T> job) throws Exception { return await(on(mc.getSingleplayerServer(), job), 60); }
    private static ServerPlayer player() { return mc.getSingleplayerServer().getPlayerList().getPlayers().getFirst(); }

    private static void until(String what, double seconds, BooleanSupplier done) throws Exception {
        long end = System.nanoTime() + (long) (seconds * 1e9);
        while (!done.getAsBoolean()) {
            if (System.nanoTime() > end) throw new IllegalStateException("等待超时：" + what);
            Thread.sleep(2);
        }
    }

    private static void frames(int count) throws Exception {
        long target = hook.frame + count;
        until(count + " 帧", 10 + count / 5.0, () -> hook.frame >= target);
    }

    private static void ticks(int count) throws Exception {
        IntegratedServer server = mc.getSingleplayerServer();
        int target = server.getTickCount() + count;
        until(count + " 刻（暂停界面会停住服务端）", 10 + count / 10.0, () -> server.getTickCount() >= target);
        frames(2);
    }

    /** A never-drawn toast is the only public per-frame callback. It fills all five slots, so no real toast shows. */
    private static final class Hook implements Toast {
        volatile long frame;
        double mouseX, mouseY;
        private Field xpos, ypos;
        private TimerQuery timer;
        private List<Object> enabled;
        private int rotation = -1;
        private long last;
        private int skip, count;
        private long[] cpu, render, gpu;
        private int gpuCount;
        private volatile CompletableFuture<Void> done;

        @SuppressWarnings("unchecked")
        void install() throws Exception {
            xpos = MouseHandler.class.getDeclaredField("xpos");
            ypos = MouseHandler.class.getDeclaredField("ypos");
            xpos.setAccessible(true);
            ypos.setAccessible(true);
            timer = (TimerQuery) field(mc, "timerQuery");
            enabled = (List<Object>) field(mc.debugEntries, "currentlyEnabled");
            mc.gui.toastManager().addToast(this);
        }

        CompletableFuture<Void> measure(int warmup, int frames) {
            skip = warmup;
            count = gpuCount = 0;
            cpu = new long[frames];
            render = new long[frames];
            gpu = new long[frames];
            done = new CompletableFuture<>();
            mc.schedule(this::arm);
            return done;
        }

        // The client only runs its own GPU timer while this debug entry is on. It is on at the start
        // of the frame and off again before the HUD is extracted, so its text is never drawn.
        private void arm() { if (done != null) enabled.add(DebugScreenEntries.GPU_UTILIZATION); }

        @Override public void update(ToastManager manager, long visible) {
            long now = System.nanoTime();
            ++frame;
            try {
                Window window = mc.getWindow();
                unfocus();
                xpos.setDouble(mc.mouseHandler, mouseX * window.getScreenWidth() / window.getGuiScaledWidth());
                ypos.setDouble(mc.mouseHandler, mouseY * window.getScreenHeight() / window.getGuiScaledHeight());
                if (done != null) sample(now);
            } catch (Exception error) {
                throw new IllegalStateException(error);
            }
            last = now;
        }

        private void sample(long now) throws Exception {
            enabled.remove(DebugScreenEntries.GPU_UTILIZATION);
            int current = (Integer) field(timer, "currentRotationIndex");
            boolean fresh = rotation >= 0 && current != rotation;
            long value = fresh ? ((long[]) field(timer, "results"))[rotation] : 0;
            rotation = current;
            if (skip > 0) {
                --skip;
            } else {
                if (fresh && gpuCount < gpu.length) gpu[gpuCount++] = value;
                cpu[count] = now - last;
                render[count++] = mc.getFrameTimeNs();
                if (count == cpu.length) {
                    rotation = -1;
                    CompletableFuture<Void> finished = done;
                    done = null;
                    finished.complete(null);
                    return;
                }
            }
            mc.schedule(this::arm);
        }

        void cancel() { done = null; }
        @Override public Visibility getWantedVisibility() { return Visibility.SHOW; }
        @Override public void extractRenderState(GuiGraphicsExtractor graphics, Font font, long visible) { }
        @Override public int occcupiedSlotCount() { return 5; }
    }

    // ---- script ----

    private static void drive(JsonObject script) throws Exception {
        results.addProperty("finished", false);
        results.add("steps", steps);
        try {
            until("客户端启动", 120, () -> (mc = Minecraft.getInstance()) != null && mc.isGameLoadFinished());
            // Datapack registries (dialogs) make the disposable world "experimental": skip its backup prompt.
            until("世界加载", 60, () -> mc.level != null || mc.gui.screen() instanceof BackupConfirmScreen);
            if (mc.gui.screen() instanceof BackupConfirmScreen prompt)
                client(() -> { ((BackupConfirmScreen.Listener) field(prompt, "onProceed")).proceed(false, false); return null; });
            until("进入世界", 60, () -> mc.level != null && mc.player != null && mc.getSingleplayerServer() != null
                && mc.gui.screen() == null && mc.gui.overlay() == null);
        } catch (Exception error) {
            results.addProperty("error", error.getMessage() + "，界面 " + (mc == null ? "无" : String.valueOf(mc.gui.screen())));
            if (mc != null) try { shot("load-failed.png"); } catch (Exception ignored) { }
            finish();
            return;
        }
        try {
            client(() -> { hook.install(); mc.getFramerateLimitTracker().setFramerateLimit(IDLE_FPS); return null; });
            for (String rule : List.of("send_command_feedback", "advance_time", "advance_weather", "spawn_mobs", "log_admin_commands"))
                command("gamerule " + rule + " false");
            command("time set noon");
            command("weather clear");
            tp(0, 0, 0, 0, 0);
            ticks(20);
            results.add("environment", environment());
            save();
        } catch (Exception error) {
            error.printStackTrace();
            results.addProperty("error", "初始化失败：" + error);
            finish();
            return;
        }
        boolean ok = true, stop = script.has("stop_on_error") && script.get("stop_on_error").getAsBoolean();
        for (JsonElement element : script.getAsJsonArray("steps")) {
            JsonObject step = element.getAsJsonObject(), result = new JsonObject();
            result.add("step", step);
            long start = System.nanoTime();
            try {
                JsonObject data = step(step);
                if (data != null) result.add("result", data);
                result.addProperty("ok", true);
            } catch (Throwable error) {
                result.addProperty("ok", false);
                result.addProperty("error", String.valueOf(error.getMessage() == null ? error : error.getMessage()));
                System.out.println("[bench] 步骤失败 " + step + "\n" + error);
                if (!step.has("optional")) ok = false;
            }
            result.addProperty("ms", (System.nanoTime() - start) / 1_000_000);
            steps.add(result);
            save();
            if (!ok && stop) break;
        }
        results.addProperty("ok", ok);
        results.addProperty("finished", true);
        finish();
    }

    private static synchronized void save() throws Exception {
        Path file = out.resolve("bench.json"), temp = out.resolve("bench.json.tmp");
        Files.writeString(temp, GSON.toJson(results), StandardCharsets.UTF_8);
        Files.move(temp, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
    }

    private static void finish() throws Exception {
        save();
        System.out.println("[bench] 完成");
        if (mc != null) mc.execute(mc::stop);
        Thread.sleep(30_000);
        Runtime.getRuntime().halt(0);
    }

    private static JsonObject environment() throws Exception {
        return client(() -> {
            var device = RenderSystem.getDevice().getDeviceInfo();
            var json = new JsonObject();
            json.addProperty("version", net.minecraft.SharedConstants.getCurrentVersion().name());
            json.addProperty("backend", device.backendName());
            json.addProperty("gpu", device.name());
            json.addProperty("driver", device.driverInfo());
            json.addProperty("java", System.getProperty("java.version"));
            json.add("packs", GSON.toJsonTree(mc.getResourcePackRepository().getSelectedIds()));
            json.addProperty("vsync", mc.options.enableVsync().get());
            json.addProperty("fov", mc.options.fov().get());
            json.addProperty("render_distance", mc.options.renderDistance().get());
            view(json);
            return json;
        });
    }

    private static void view(JsonObject json) {
        Window window = mc.getWindow();
        json.addProperty("width", window.getWidth());
        json.addProperty("height", window.getHeight());
        json.addProperty("gui_scale", window.getGuiScale());
    }

    private static JsonObject step(JsonObject s) throws Exception {
        String key = s.keySet().iterator().next();
        JsonElement value = s.get(key);
        switch (key) {
            case "command" -> { return command(value.getAsString()); }
            case "commands" -> { for (JsonElement c : value.getAsJsonArray()) command(c.getAsString()); }
            case "tp", "camera" -> {
                JsonArray a = value.getAsJsonArray();
                double y = a.get(1).getAsDouble() - (key.equals("camera") ? 1.62 : 0);
                tp(a.get(0).getAsDouble(), y, a.get(2).getAsDouble(),
                    a.size() > 3 ? a.get(3).getAsFloat() : 0, a.size() > 4 ? a.get(4).getAsFloat() : 0);
            }
            case "wait_ticks" -> ticks(value.getAsInt());
            case "wait_frames" -> frames(value.getAsInt());
            case "wait_ms" -> Thread.sleep(value.getAsLong());
            case "screenshot" -> { frames(s.has("frames") ? s.get("frames").getAsInt() : 3); return shot(value.getAsString()); }
            case "open_dialog" -> dialog(value);
            case "open_container_title" -> container(value, s);
            case "close_screen" -> close();
            case "gui_scale" -> {
                client(() -> { mc.options.guiScale().set(value.getAsInt()); mc.resizeGui(); return null; });
                frames(2);
                return client(() -> { var json = new JsonObject(); view(json); return json; });
            }
            case "window" -> { return window(value.getAsJsonArray().get(0).getAsInt(), value.getAsJsonArray().get(1).getAsInt()); }
            case "hide_hud" -> client(() -> { if (mc.gui.hud.isHidden() != value.getAsBoolean()) mc.gui.hud.toggle(); return null; });
            case "time" -> command("time set " + value.getAsString());
            case "game_time" -> { return gameTime(value.getAsLong()); }
            case "freeze" -> {
                boolean freeze = value.getAsBoolean();
                command("tick " + (freeze ? "freeze" : "unfreeze"));
                until("tick freeze", 5, () -> mc.level.tickRateManager().runsNormally() != freeze);
                frames(2);
            }
            case "tick_step" -> {
                long target = mc.level.getGameTime() + value.getAsInt();
                command("tick step " + value.getAsInt());
                until("单步推进", 5 + value.getAsInt() / 5.0, () -> mc.level.getGameTime() >= target && !mc.level.tickRateManager().runsNormally());
                frames(2);
            }
            case "hover" -> { point(value); frames(2); }
            case "click" -> {
                point(value);
                int button = s.has("button") ? s.get("button").getAsInt() : InputConstants.MOUSE_BUTTON_LEFT;
                client(() -> {
                    var event = new MouseButtonEvent(hook.mouseX, hook.mouseY, new MouseButtonInfo(button, 0));
                    screen().mouseClicked(event, false);
                    if (mc.gui.screen() != null) mc.gui.screen().mouseReleased(event);
                    return null;
                });
                frames(3);
            }
            case "drag" -> drag(value.getAsJsonArray());
            case "scroll" -> {
                if (s.has("at")) point(s.get("at"));
                client(() -> screen().mouseScrolled(hook.mouseX, hook.mouseY, 0, value.getAsDouble()));
                frames(2);
            }
            case "measure" -> { return measure(value.getAsJsonObject()); }
            case "reload" -> { client(() -> { mc.reloadResourcePacks(); return null; }); Thread.sleep(200); until("资源重载", 90, () -> mc.gui.overlay() == null); }
            case "log" -> System.out.println("[bench] " + value.getAsString());
            default -> throw new IllegalArgumentException("未知步骤 " + key);
        }
        return null;
    }

    private static Screen screen() {
        Screen screen = mc.gui.screen();
        if (screen == null) throw new IllegalStateException("当前没有打开的界面");
        return screen;
    }

    private static void point(JsonElement value) {
        hook.mouseX = value.isJsonArray() ? value.getAsJsonArray().get(0).getAsDouble() : 0;
        hook.mouseY = value.isJsonArray() ? value.getAsJsonArray().get(1).getAsDouble() : 0;
    }

    private static void drag(JsonArray a) throws Exception {
        double x = a.get(0).getAsDouble(), y = a.get(1).getAsDouble(), dx = a.get(2).getAsDouble() - x, dy = a.get(3).getAsDouble() - y;
        client(() -> screen().mouseClicked(new MouseButtonEvent(x, y, new MouseButtonInfo(InputConstants.MOUSE_BUTTON_LEFT, 0)), false));
        for (int i = 1; i <= 8; ++i) {
            hook.mouseX = x + dx * i / 8;
            hook.mouseY = y + dy * i / 8;
            client(() -> screen().mouseDragged(new MouseButtonEvent(hook.mouseX, hook.mouseY, new MouseButtonInfo(InputConstants.MOUSE_BUTTON_LEFT, 0)), dx / 8, dy / 8));
            frames(1);
        }
        client(() -> screen().mouseReleased(new MouseButtonEvent(hook.mouseX, hook.mouseY, new MouseButtonInfo(InputConstants.MOUSE_BUTTON_LEFT, 0))));
        frames(2);
    }

    private static JsonObject command(String text) throws Exception {
        List<String> messages = new ArrayList<>();
        int[] outcome = {-1, 0};
        CommandSource sink = new CommandSource() {
            @Override public void sendSystemMessage(Component message) { messages.add(message.getString()); }
            @Override public boolean acceptsSuccess() { return true; }
            @Override public boolean acceptsFailure() { return true; }
            @Override public boolean shouldInformAdmins() { return false; }
        };
        server(() -> {
            var source = player().createCommandSourceStack().withSource(sink).withPermission(PermissionSet.ALL_PERMISSIONS)
                .withCallback((success, value) -> { outcome[0] = success ? 1 : 0; outcome[1] = value; });
            mc.getSingleplayerServer().getCommands().performPrefixedCommand(source, text);
            return null;
        });
        if (outcome[0] < 1) throw new IllegalStateException("命令失败：" + text + " → " + String.join(" ", messages));
        var json = new JsonObject();
        json.addProperty("value", outcome[1]);
        json.addProperty("message", String.join("\n", messages));
        return json;
    }

    private static void tp(double x, double y, double z, float yaw, float pitch) throws Exception {
        server(() -> {
            ServerPlayer p = player();
            p.getAbilities().flying = p.getAbilities().mayfly;
            p.onUpdateAbilities();
            p.teleportTo(p.level(), x, y, z, Set.of(), yaw, pitch, true);
            return null;
        });
        until("传送", 10, () -> mc.player.position().distanceToSqr(x, y, z) < 1e-4 && Math.abs(mc.player.getYRot() - yaw) % 360 < 0.01);
        client(() -> { mc.mouseHandler.releaseMouse(); return null; });
        ticks(5);
        until("区块编译", 20, () -> mc.levelExtractor.countRenderedSections() > 0 && mc.levelRenderer.hasRenderedAllSections());
        frames(5);
    }

    private static JsonObject gameTime(long time) throws Exception {
        // A frozen client renders at partial tick 1, so store one tick less to get GameTime = time / 24000.
        long raw = mc.level.tickRateManager().runsNormally() ? time : Math.floorMod(time - 1, 24000L);
        server(() -> { ((ServerLevelData) mc.getSingleplayerServer().overworld().getLevelData()).setGameTime(raw); return null; });
        client(() -> { mc.level.setTimeFromServer(raw); return null; });
        frames(2);
        var json = new JsonObject();
        json.addProperty("client_game_time", mc.level.getGameTime());
        return json;
    }

    private static void dialog(JsonElement value) throws Exception {
        if (value.isJsonPrimitive()) {
            Screen before = mc.gui.screen();
            command("dialog show @s " + value.getAsString());
            until("对话框打开", 5, () -> mc.gui.screen() instanceof DialogScreen<?> && mc.gui.screen() != before);
        } else {
            Screen before = mc.gui.screen();
            server(() -> {
                var ops = mc.getSingleplayerServer().registryAccess().createSerializationContext(JsonOps.INSTANCE);
                player().openDialog(Holder.direct(Dialog.DIRECT_CODEC.parse(ops, value).getOrThrow()));
                return null;
            });
            until("对话框打开", 5, () -> mc.gui.screen() instanceof DialogScreen<?> && mc.gui.screen() != before);
        }
        frames(3);
    }

    private static void container(JsonElement title, JsonObject s) throws Exception {
        int rows = s.has("rows") ? s.get("rows").getAsInt() : 6;
        List<MenuType<ChestMenu>> types = List.of(MenuType.GENERIC_9x1, MenuType.GENERIC_9x2, MenuType.GENERIC_9x3,
            MenuType.GENERIC_9x4, MenuType.GENERIC_9x5, MenuType.GENERIC_9x6);
        Screen before = mc.gui.screen();
        server(() -> {
            var ops = mc.getSingleplayerServer().registryAccess().createSerializationContext(JsonOps.INSTANCE);
            Component text = ComponentSerialization.CODEC.parse(ops, title).getOrThrow();
            var box = new SimpleContainer(rows * 9);
            if (s.has("items")) for (var entry : s.getAsJsonObject("items").entrySet()) {
                JsonElement item = entry.getValue();
                if (item.isJsonPrimitive()) { var id = new JsonObject(); id.add("id", item); item = id; }
                box.setItem(Integer.parseInt(entry.getKey()), ItemStack.CODEC.parse(ops, item).getOrThrow());
            }
            player().openMenu(new SimpleMenuProvider((id, inventory, p) -> new ChestMenu(types.get(rows - 1), id, inventory, box, rows), text));
            return null;
        });
        until("箱子打开", 5, () -> mc.gui.screen() instanceof ContainerScreen && mc.gui.screen() != before);
        ticks(2);
    }

    private static void close() throws Exception {
        client(() -> {
            if (mc.player.containerMenu != mc.player.inventoryMenu) mc.player.closeContainer();
            mc.gui.setScreen(null);
            mc.mouseHandler.releaseMouse();
            return null;
        });
        hook.mouseX = hook.mouseY = 0;
        ticks(2);
    }

    private static JsonObject window(int width, int height) throws Exception {
        client(() -> { mc.getWindow().setWindowed(width, height); return null; });
        try { until("窗口尺寸", 5, () -> mc.getWindow().getWidth() == width && mc.getWindow().getHeight() == height); }
        catch (IllegalStateException error) {
            throw new IllegalStateException("窗口只能到 " + mc.getWindow().getWidth() + "×" + mc.getWindow().getHeight());
        }
        frames(5);
        return client(() -> { var json = new JsonObject(); view(json); return json; });
    }

    private static JsonObject shot(String name) throws Exception {
        CompletableFuture<NativeImage> future = new CompletableFuture<>();
        client(() -> { Screenshot.takeScreenshot(mc.gameRenderer.mainRenderTarget(), future::complete); return null; });
        var json = new JsonObject();
        try (NativeImage image = await(future, 20)) {
            Path file = out.resolve(name);
            Files.createDirectories(file.getParent());
            image.writeToFile(file);
        }
        client(() -> {
            view(json);
            if (mc.level != null) json.addProperty("game_time", mc.level.getGameTime());
            if (mc.player != null) {
                var at = mc.gameRenderer.mainCamera().position();
                json.addProperty("camera", at.x + " " + at.y + " " + at.z + " " + mc.player.getYRot() + " " + mc.player.getXRot());
            }
            json.addProperty("screen", mc.gui.screen() == null ? "" : mc.gui.screen().getClass().getSimpleName());
            return null;
        });
        return json;
    }

    private static JsonObject measure(JsonObject spec) throws Exception {
        String name = spec.has("name") ? spec.get("name").getAsString() : "measure" + steps.size();
        int count = spec.has("frames") ? spec.get("frames").getAsInt() : 600, warmup = spec.has("warmup") ? spec.get("warmup").getAsInt() : 200;
        double limit = spec.has("max_seconds") ? spec.get("max_seconds").getAsDouble() : 60;
        var tracker = mc.getFramerateLimitTracker();
        client(() -> { System.gc(); tracker.setFramerateLimit(260); return null; });
        CompletableFuture<Void> done = client(() -> hook.measure(warmup, count));
        try { done.get((long) (limit * 1000), TimeUnit.MILLISECONDS); }
        catch (java.util.concurrent.TimeoutException error) { throw new IllegalStateException("测量未在 " + limit + " 秒内取满 " + count + " 帧"); }
        finally { client(() -> { hook.cancel(); tracker.setFramerateLimit(IDLE_FPS); mc.debugEntries.rebuildCurrentList(); return null; }); }
        var json = new JsonObject();
        json.addProperty("name", name);
        view(json);
        json.addProperty("screen", mc.gui.screen() == null ? "" : mc.gui.screen().getClass().getSimpleName());
        json.addProperty("throttle", tracker.getThrottleReason().name());
        json.add("frame_ms", stats(hook.cpu, count));
        json.add("render_cpu_ms", stats(hook.render, count));
        json.add("gpu_ms", stats(hook.gpu, hook.gpuCount));
        var raw = new JsonObject();
        raw.add("frame_ms", raw(hook.cpu, count));
        raw.add("render_cpu_ms", raw(hook.render, count));
        raw.add("gpu_ms", raw(hook.gpu, hook.gpuCount));
        Files.writeString(out.resolve("measure-" + name + ".json"), raw.toString(), StandardCharsets.UTF_8);
        return json;
    }

    private static JsonArray raw(long[] values, int count) {
        var array = new JsonArray();
        for (int i = 0; i < count; ++i) array.add(new JsonPrimitive(values[i] / 1e6));
        return array;
    }

    private static JsonObject stats(long[] values, int count) {
        var json = new JsonObject();
        json.addProperty("n", count);
        if (count == 0) return json;
        double[] sorted = new double[count];
        double sum = 0, square = 0;
        for (int i = 0; i < count; ++i) sum += sorted[i] = values[i] / 1e6;
        double mean = sum / count;
        for (double v : sorted) square += (v - mean) * (v - mean);
        Arrays.sort(sorted);
        json.addProperty("mean", mean);
        json.addProperty("std", Math.sqrt(square / count));
        json.addProperty("min", sorted[0]);
        for (int p : new int[] {50, 95, 99}) json.addProperty("p" + p, sorted[(int) Math.min(count - 1, Math.round(p / 100.0 * (count - 1)))]);
        json.addProperty("max", sorted[count - 1]);
        return json;
    }
}
