import com.google.gson.*;
import java.nio.*;
import java.nio.file.*;
import java.util.*;
import javax.imageio.ImageIO;
import org.lwjgl.BufferUtils;
import org.lwjgl.glfw.GLFW;
import org.lwjgl.opengl.*;
import static org.lwjgl.opengl.GL45C.*;

/** Generic offscreen executor. All scene logic lives in gl.py. Draw order inside a job is kept. */
public class GlBench {
    static int shader(int type, String name, String source) {
        int id = glCreateShader(type);
        glShaderSource(id, source);
        glCompileShader(id);
        if (glGetShaderi(id, GL_COMPILE_STATUS) == 0) throw new IllegalStateException(name + "\n" + glGetShaderInfoLog(id));
        return id;
    }
    static float[] floats(JsonArray a) {
        float[] r = new float[a.size()];
        for (int i = 0; i < r.length; i++) r[i] = a.get(i).getAsFloat();
        return r;
    }
    record Draw(int program, int vao, int count, int[] textures, int[] units, List<int[]> blocks, boolean depth, boolean blend, boolean cull) {}
    record Job(String name, int fbo, int width, int height, float[] clear, List<Draw> draws, int repeat, String out, List<Long> times, int color, int depthTex, String depthOut) {}

    static void save(String file, Job j, int texture, int format, int type) throws Exception {
        ByteBuffer b = BufferUtils.createByteBuffer(j.width * j.height * 4);
        glGetTextureImage(texture, 0, format, type, b);
        byte[] raw = new byte[b.capacity()];
        b.get(raw);
        Files.write(Path.of(file), raw);
    }

    public static void main(String[] args) throws Exception {
        JsonObject root = JsonParser.parseString(Files.readString(Path.of(args[0]))).getAsJsonObject();
        if (!GLFW.glfwInit()) throw new IllegalStateException("glfwInit");
        GLFW.glfwWindowHint(GLFW.GLFW_VISIBLE, 0);
        GLFW.glfwWindowHint(GLFW.GLFW_CONTEXT_VERSION_MAJOR, 4);
        GLFW.glfwWindowHint(GLFW.GLFW_CONTEXT_VERSION_MINOR, 5);
        GLFW.glfwWindowHint(GLFW.GLFW_OPENGL_PROFILE, GLFW.GLFW_OPENGL_CORE_PROFILE);
        long window = GLFW.glfwCreateWindow(64, 64, "ModelUI bench", 0, 0);
        if (window == 0) throw new IllegalStateException("GL 4.5 context unavailable");
        GLFW.glfwMakeContextCurrent(window);
        GL.createCapabilities();
        glClipControl(GL_LOWER_LEFT, GL_ZERO_TO_ONE);
        glDisable(GL_DITHER);
        Map<String, Integer> programs = new HashMap<>(), textures = new HashMap<>();
        JsonObject compile = new JsonObject(), listing = new JsonObject();
        for (var e : root.getAsJsonObject("programs").entrySet()) {
            JsonObject p = e.getValue().getAsJsonObject();
            long t0 = System.nanoTime();
            int id = glCreateProgram();
            glAttachShader(id, shader(GL_VERTEX_SHADER, e.getKey() + ".vsh", Files.readString(Path.of(p.get("vsh").getAsString()))));
            glAttachShader(id, shader(GL_FRAGMENT_SHADER, e.getKey() + ".fsh", Files.readString(Path.of(p.get("fsh").getAsString()))));
            glLinkProgram(id);
            if (glGetProgrami(id, GL_LINK_STATUS) == 0) throw new IllegalStateException(e.getKey() + " link\n" + glGetProgramInfoLog(id));
            // NVIDIA binaries contain an assembly listing. Its size and vec4 temporaries rank variants.
            java.nio.ByteBuffer binary = org.lwjgl.system.MemoryUtil.memAlloc(Math.max(1, glGetProgrami(id, org.lwjgl.opengl.GL41C.GL_PROGRAM_BINARY_LENGTH)));
            int[] length = {0}, format = {0};
            org.lwjgl.opengl.GL41C.glGetProgramBinary(id, length, format, binary);
            byte[] raw = new byte[length[0]];
            binary.get(0, raw);
            JsonArray cost = new JsonArray();
            for (String text : new String(raw, java.nio.charset.StandardCharsets.ISO_8859_1).split("!!NV(?=[vf]p5)")) {
                if (!text.startsWith("vp5") && !text.startsWith("fp5")) continue;
                String body = text.substring(0, Math.max(0, text.indexOf("\nEND\n")));
                int registers = 0, lines = 0;
                var match = java.util.regex.Pattern.compile("\\bR(\\d+)").matcher(body);
                while (match.find()) registers = Math.max(registers, 1 + Integer.parseInt(match.group(1)));
                for (String line : body.split("\n")) if (line.matches("[A-Z][A-Z0-9.]+ .*;")) lines++;
                cost.add(lines);
                cost.add(registers);
            }
            listing.add(e.getKey(), cost);
            org.lwjgl.system.MemoryUtil.memFree(binary);
            compile.addProperty(e.getKey(), (System.nanoTime() - t0) / 1e6);
            programs.put(e.getKey(), id);
        }
        for (var e : root.getAsJsonObject("textures").entrySet()) {
            var im = ImageIO.read(Path.of(e.getValue().getAsString()).toFile());
            int w = im.getWidth(), h = im.getHeight();
            int[] argb = im.getRGB(0, 0, w, h, null, 0, w);
            ByteBuffer b = BufferUtils.createByteBuffer(w * h * 4);
            for (int c : argb) b.put((byte) (c >> 16)).put((byte) (c >> 8)).put((byte) c).put((byte) (c >>> 24));
            b.flip();
            int t = glCreateTextures(GL_TEXTURE_2D);
            glTextureStorage2D(t, 1, GL_RGBA8, w, h);
            glTextureSubImage2D(t, 0, 0, 0, w, h, GL_RGBA, GL_UNSIGNED_BYTE, b);
            glTextureParameteri(t, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
            glTextureParameteri(t, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
            textures.put(e.getKey(), t);
        }
        List<Job> jobs = new ArrayList<>();
        Map<String, int[]> targets = new HashMap<>();
        // Position3 Color4 UV0(2) UV1(2) UV2(2) Normal3 as floats; integer attributes are converted.
        final int STRIDE = 16;
        for (var item : root.getAsJsonArray("jobs")) {
            JsonObject j = item.getAsJsonObject();
            int w = j.get("width").getAsInt(), h = j.get("height").getAsInt();
            // One target per size. One per job fills the video memory, then the driver draws into system memory, 10 to 100 times slower.
            int[] target = targets.computeIfAbsent(w + "x" + h, size -> {
                int color = glCreateTextures(GL_TEXTURE_2D), depth = glCreateTextures(GL_TEXTURE_2D), fbo = glCreateFramebuffers();
                glTextureStorage2D(color, 1, GL_RGBA8, w, h);
                glTextureStorage2D(depth, 1, GL_DEPTH_COMPONENT32F, w, h);
                glNamedFramebufferTexture(fbo, GL_COLOR_ATTACHMENT0, color, 0);
                glNamedFramebufferTexture(fbo, GL_DEPTH_ATTACHMENT, depth, 0);
                return new int[]{fbo, color, depth};
            });
            List<Draw> draws = new ArrayList<>();
            for (var di : j.getAsJsonArray("draws")) {
                JsonObject d = di.getAsJsonObject();
                int program = programs.get(d.get("program").getAsString());
                float[] v = floats(d.getAsJsonArray("vertices"));
                int n = v.length / STRIDE, vbo = glCreateBuffers(), ebo = glCreateBuffers(), vao = glCreateVertexArrays();
                ByteBuffer data = BufferUtils.createByteBuffer(n * 64);
                for (int i = 0; i < v.length; i++) {
                    int k = i % STRIDE;
                    if (k >= 9 && k < 13) data.putInt((int) v[i]); else data.putFloat(v[i]);
                }
                data.flip();
                glNamedBufferStorage(vbo, data, 0);
                int[] index = new int[n / 4 * 6];
                for (int q = 0, o = 0; q < n; q += 4) for (int k : new int[]{0, 1, 2, 2, 3, 0}) index[o++] = q + k;
                glNamedBufferStorage(ebo, index, 0);
                glVertexArrayVertexBuffer(vao, 0, vbo, 0, 64);
                glVertexArrayElementBuffer(vao, ebo);
                for (var a : d.getAsJsonObject("attributes").entrySet()) {
                    int loc = Integer.parseInt(a.getKey());
                    int[] f = switch (a.getValue().getAsString()) {
                        case "Position" -> new int[]{3, 0, 0};
                        case "Color" -> new int[]{4, 12, 0};
                        case "UV0" -> new int[]{2, 28, 0};
                        case "UV1" -> new int[]{2, 36, 1};
                        case "UV2" -> new int[]{2, 44, 1};
                        case "Normal" -> new int[]{3, 52, 0};
                        default -> throw new IllegalArgumentException(a.getKey());
                    };
                    glEnableVertexArrayAttrib(vao, loc);
                    if (f[2] == 1) glVertexArrayAttribIFormat(vao, loc, f[0], GL_INT, f[1]);
                    else glVertexArrayAttribFormat(vao, loc, f[0], GL_FLOAT, false, f[1]);
                    glVertexArrayAttribBinding(vao, loc, 0);
                }
                List<Integer> tex = new ArrayList<>();
                glUseProgram(program);
                for (var s : d.getAsJsonObject("samplers").entrySet()) {
                    int loc = glGetUniformLocation(program, s.getKey());
                    if (loc < 0) continue;
                    glUniform1i(loc, tex.size());
                    tex.add(textures.get(s.getValue().getAsString()));
                }
                List<int[]> blocks = new ArrayList<>();
                int binding = 0;
                for (var b : d.getAsJsonObject("blocks").entrySet()) {
                    int id = glGetUniformBlockIndex(program, b.getKey());
                    if (id == GL_INVALID_INDEX) continue;
                    // Values are floats; a string "i:3" is written as a raw integer.
                    JsonArray values = b.getValue().getAsJsonArray();
                    int size = Math.max(values.size() * 4, glGetActiveUniformBlocki(program, id, GL_UNIFORM_BLOCK_DATA_SIZE));
                    ByteBuffer u = BufferUtils.createByteBuffer(size);
                    for (var x : values) {
                        String s = x.getAsString();
                        if (s.startsWith("i:")) u.putInt(Integer.parseInt(s.substring(2))); else u.putFloat(x.getAsFloat());
                    }
                    u.clear();
                    int ubo = glCreateBuffers();
                    glNamedBufferStorage(ubo, u, 0);
                    glUniformBlockBinding(program, id, binding);
                    blocks.add(new int[]{binding++, ubo});
                }
                draws.add(new Draw(program, vao, index.length, tex.stream().mapToInt(x -> x).toArray(), null, blocks,
                    d.get("depth").getAsBoolean(), d.get("blend").getAsBoolean(), d.get("cull").getAsBoolean()));
            }
            jobs.add(new Job(j.get("name").getAsString(), target[0], w, h, floats(j.getAsJsonArray("clear")), draws,
                j.get("repeat").getAsInt(), j.has("out") ? j.get("out").getAsString() : null, new ArrayList<>(), target[1], target[2],
                j.has("depth_out") ? j.get("depth_out").getAsString() : null));
        }
        int rounds = jobs.stream().mapToInt(Job::repeat).max().orElse(1);
        int query = glCreateQueries(GL_TIME_ELAPSED);
        // Round-robin, so every variant sees the same clock and thermal state.
        for (int round = 0; round < rounds; round++) {
            for (Job j : jobs) {
                if (round >= j.repeat) continue;
                glBindFramebuffer(GL_FRAMEBUFFER, j.fbo);
                glViewport(0, 0, j.width, j.height);
                glDepthMask(true);
                glClearNamedFramebufferfv(j.fbo, GL_COLOR, 0, j.clear);
                glClearNamedFramebufferfv(j.fbo, GL_DEPTH, 0, new float[]{0});
                glFinish();
                glBeginQuery(GL_TIME_ELAPSED, query);
                for (Draw d : j.draws) {
                    if (d.depth) { glEnable(GL_DEPTH_TEST); glDepthFunc(GL_GEQUAL); } else glDisable(GL_DEPTH_TEST);
                    if (d.blend) { glEnable(GL_BLEND); glBlendFuncSeparate(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA, GL_ONE, GL_ONE_MINUS_SRC_ALPHA); } else glDisable(GL_BLEND);
                    if (d.cull) glEnable(GL_CULL_FACE); else glDisable(GL_CULL_FACE);
                    glUseProgram(d.program);
                    glBindVertexArray(d.vao);
                    for (int i = 0; i < d.textures.length; i++) glBindTextureUnit(i, d.textures[i]);
                    for (int[] b : d.blocks) glBindBufferBase(GL_UNIFORM_BUFFER, b[0], b[1]);
                    // Blocks of one program are rebound per draw; binding slots were assigned per draw.
                    glDrawElements(GL_TRIANGLES, d.count, GL_UNSIGNED_INT, 0);
                }
                glEndQuery(GL_TIME_ELAPSED);
                j.times.add(glGetQueryObjecti64(query, GL_QUERY_RESULT));
                if (round < j.repeat - 1) continue;
                if (j.out != null) save(j.out, j, j.color, GL_RGBA, GL_UNSIGNED_BYTE);
                if (j.depthOut != null) save(j.depthOut, j, j.depthTex, GL_DEPTH_COMPONENT, GL_FLOAT);
            }
        }
        JsonArray results = new JsonArray();
        for (Job j : jobs) {
            JsonObject r = new JsonObject();
            r.addProperty("name", j.name);
            JsonArray t = new JsonArray();
            j.times.forEach(t::add);
            r.add("ns", t);
            results.add(r);
        }
        int error = glGetError();
        if (error != 0) throw new IllegalStateException("GL error " + error);
        JsonObject out = new JsonObject();
        out.addProperty("renderer", glGetString(GL_RENDERER));
        out.addProperty("version", glGetString(GL_VERSION));
        out.add("compile_ms", compile);
        out.add("listing", listing);   // vertex lines, temporaries, fragment lines, temporaries
        out.add("jobs", results);
        Files.writeString(Path.of(args[1]), out.toString());
        GLFW.glfwTerminate();
    }
}
