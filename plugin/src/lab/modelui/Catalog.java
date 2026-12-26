package lab.modelui;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Consumer;
import net.kyori.adventure.key.Key;

final class Catalog {
    sealed interface Entry permits Model, Outfit {
        String id();
        String name();

        default String shortName() {
            String name = name();
            return name.codePointCount(0, name.length()) <= 9 ? name :
                name.substring(0, name.offsetByCodePoints(0, 8)) + "…";
        }
    }

    /** Compiled timing for one animation slot. Unknown timing from an older catalog uses zero and DEFAULT. */
    record Motion(double seconds, String mode) {
        Motion {
            if (!Double.isFinite(seconds) || seconds < 0) throw new IllegalArgumentException("动作时长必须是非负有限数");
            if (!mode.isEmpty() && !mode.matches("loop|once|hold")) {
                throw new IllegalArgumentException("动作模式仅支持 loop、once 和 hold");
            }
        }
    }

    /** A sprite of the vanilla items atlas. The clip index is the number in every colour tag; blocks 0 = unknown. */
    record Model(String id, String name, Key sprite, List<String> clips, double blocks, List<Motion> motions) implements Entry {
        /** Compatibility constructor for built-ins and callers without compiled timing metadata. */
        Model(String id, String name, Key sprite, List<String> clips, double blocks) {
            this(id, name, sprite, clips, blocks, java.util.Collections.nCopies(clips.size(), new Motion(0, "")));
        }

        Model {
            clips = List.copyOf(clips);
            motions = List.copyOf(motions);
            if (motions.size() != clips.size()) throw new IllegalArgumentException("动作数量与时长数量不一致");
        }

        Key itemModel() { return Key.key(sprite.namespace(), sprite.value().substring(FOLDER.length())); }

        /** Clip name or number, -1 when this model has no such clip. */
        int clip(String raw) {
            for (int i = 0; i < clips.size(); ++i) if (clips.get(i).equalsIgnoreCase(raw)) return i;
            if (!raw.matches("[0-9]{1,2}")) return -1;
            int at = Integer.parseInt(raw);
            return at < (clips.isEmpty() ? WorldTag.CLIPS : clips.size()) ? at : -1;
        }
    }

    /** Clothes stay a bitmap glyph on the player object. Point 0 is the bare skin. */
    record Outfit(String id, String name, int point) implements Entry {
        String glyph() { return Character.toString(point); }
    }

    private static final String FOLDER = "item/";
    private static final String OUTFIT = "#outfit\t";
    private static final List<Model> DEFAULTS = List.of(
        builtin("courier", "铜翼信使"), builtin("manta", "星潮鳐"), builtin("lantern", "暖光提灯"));
    private static final Outfit SKIN = new Outfit("none", "原皮肤", 0);
    private final java.util.Map<String, Integer> index;
    private final List<Model> models;
    private final List<Outfit> outfits;

    private Catalog(List<Model> models, List<Outfit> outfits) {
        this.models = List.copyOf(models);
        var ids = new java.util.HashMap<String, Integer>();
        for (int i = 0; i < models.size(); i++) ids.put(models.get(i).id().toLowerCase(Locale.ROOT), i);
        index = java.util.Map.copyOf(ids);
        this.outfits = List.copyOf(outfits);
    }

    private static Model builtin(String id, String name) {
        return new Model(id, name, Key.key(PreviewViews.NAMESPACE, FOLDER + id), List.of(), 0);
    }

    static Catalog defaults() { return new Catalog(DEFAULTS, List.of(SKIN)); }

    static Catalog strict(Path file) throws IOException {
        if (!Files.isRegularFile(file, java.nio.file.LinkOption.NOFOLLOW_LINKS))
            throw new IOException("Missing catalog " + file);
        List<String> errors = new ArrayList<>();
        Catalog value = read(file, errors::add, true);
        if (!errors.isEmpty()) throw new IOException(errors.getFirst());
        return value;
    }

    static Catalog load(Path file, Consumer<String> warn) {
        return read(file, warn, false);
    }

    private static Catalog read(Path file, Consumer<String> warn, boolean strict) {
        if (!strict && Files.notExists(file)) return defaults();
        List<Model> entries = new ArrayList<>();
        List<Outfit> outfits = new ArrayList<>(List.of(SKIN));
        Set<Object> seen = new HashSet<>();
        Set<Object> worn = new HashSet<>(Set.of(SKIN.id()));
        try (BufferedReader in = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            int line = 0;
            for (String row; (row = in.readLine()) != null; ) {
                ++line;
                if (line == 1 && row.startsWith("\uFEFF")) row = row.substring(1);
                boolean outfit = row.startsWith(OUTFIT);
                if (row.isBlank() || (!outfit && row.stripLeading().startsWith("#"))) continue;
                try {
                    if (outfit) {
                        Outfit look = outfit(row.substring(OUTFIT.length()).split("\t", -1));
                        claim(worn, look.id(), look.point(), "字形码位");
                        outfits.add(look);
                        continue;
                    }
                    Model model = model(row.split("\t", -1));
                    claim(seen, model.id(), model.sprite(), "贴图");
                    if (model.clips().size() > WorldTag.CLIPS) {
                        warn.accept("models.tsv 第 " + line + " 行只保留前 " + WorldTag.CLIPS + " 个动作");
                        model = new Model(model.id(), model.name(), model.sprite(),
                            List.copyOf(model.clips().subList(0, WorldTag.CLIPS)), model.blocks(),
                            List.copyOf(model.motions().subList(0, WorldTag.CLIPS)));
                    }
                    entries.add(model);
                } catch (IllegalArgumentException error) {
                    warn.accept("models.tsv 第 " + line + " 行已跳过，" + error.getMessage());
                }
            }
        } catch (IOException error) {
            warn.accept("读取 models.tsv 失败，使用内置模型清单。" + error.getMessage());
            return new Catalog(DEFAULTS, List.of(SKIN));
        }
        if (entries.isEmpty()) {
            warn.accept("models.tsv 中没有有效记录，使用内置模型清单。");
            return new Catalog(DEFAULTS, outfits);
        }
        return new Catalog(entries, outfits);
    }

    // A rejected line reserves neither its ID nor its picture.
    private static void claim(Set<Object> seen, String id, Object picture, String kind) {
        String lookup = id.toLowerCase(Locale.ROOT);
        if (seen.contains(lookup)) throw new IllegalArgumentException("重复的模型 ID");
        if (seen.contains(picture)) throw new IllegalArgumentException("重复的" + kind);
        seen.add(lookup);
        seen.add(picture);
    }

    private static String id(String raw) {
        String id = raw.strip();
        if (!id.matches("[a-zA-Z0-9_.-]+")) throw new IllegalArgumentException("ID 仅支持英文、数字、下划线、短横线和点");
        return id;
    }

    private static String name(String raw) {
        String name = raw.strip();
        if (name.isEmpty() || name.codePoints().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("名称不能为空或包含控制字符");
        }
        return name;
    }

    private static Outfit outfit(String[] fields) {
        if (fields.length != 3) throw new IllegalArgumentException("时装应使用 Tab 分隔 ID、名称、十六进制码位三列");
        String id = id(fields[0]), name = name(fields[1]);
        String hex = fields[2].strip().replaceFirst("(?i)^(U\\+|0x)", "");
        if (!hex.matches("[0-9a-fA-F]{1,6}")) throw new IllegalArgumentException("码位应为十六进制数");
        int point = Integer.parseInt(hex, 16);
        if (point < 0xE300 || point > 0xE33F) throw new IllegalArgumentException("时装码位应在 E300–E33F 范围内");
        return new Outfit(id, name, point);
    }

    private static Model model(String[] fields) {
        if (fields.length < 3 || fields.length > 7) {
            throw new IllegalArgumentException("应使用 Tab 分隔 ID、名称、贴图，以及可选的动作、方块高度、动作时长和默认模式");
        }
        String id = id(fields[0]), name = name(fields[1]), sprite = fields[2].strip();
        if (sprite.matches("(?i)(U\\+|0x)?[0-9a-f]{1,6}")) {
            throw new IllegalArgumentException("第三列 " + sprite + " 是旧版字形码位，请换成新版资源包同时生成的 models.tsv（"
                + PreviewViews.NAMESPACE + ":" + FOLDER + "<ID>）");
        }
        if (!sprite.matches("[a-z0-9_.-]+:" + FOLDER + "[a-z0-9_./-]+")) {
            throw new IllegalArgumentException("贴图应写成 " + PreviewViews.NAMESPACE + ":" + FOLDER + "<小写ID>");
        }
        List<String> clips = new ArrayList<>();
        if (fields.length > 3 && !fields[3].isBlank()) {
            // An unnamed clip still occupies its number.
            for (String clip : fields[3].split(",", -1)) clips.add(clip.isBlank() ? "" + clips.size() : clip.strip());
        }
        double blocks = 0;
        if (fields.length > 4 && !fields[4].isBlank()) {
            String height = fields[4].strip();
            if (!height.matches("[0-9]{1,4}(\\.[0-9]+)?") || (blocks = Double.parseDouble(height)) == 0) {
                throw new IllegalArgumentException("方块高度应为正数");
            }
        }
        List<Motion> motions = new ArrayList<>();
        if (!clips.isEmpty() && fields.length > 5 && !fields[5].isBlank()) {
            String[] seconds = fields[5].split(",", -1);
            String[] modes = fields.length > 6 && !fields[6].isBlank() ? fields[6].split(",", -1) : new String[0];
            if (seconds.length != clips.size() || (modes.length != 0 && modes.length != clips.size())) {
                throw new IllegalArgumentException("动作时长和默认模式必须与动作列表逐项对应");
            }
            for (int i = 0; i < clips.size(); ++i) {
                String value = seconds[i].strip();
                if (!value.matches("[0-9]{1,6}(\\.[0-9]+)?(?:[eE][+-]?[0-9]+)?")) {
                    throw new IllegalArgumentException("动作时长应为非负数");
                }
                double parsed = Double.parseDouble(value);
                String mode = modes.length == 0 ? "" : modes[i].strip().toLowerCase(Locale.ROOT);
                motions.add(new Motion(parsed, mode));
            }
        } else {
            for (int i = 0; i < clips.size(); ++i) motions.add(new Motion(0, ""));
        }
        return new Model(id, name, Key.key(sprite), List.copyOf(clips), blocks, motions);
    }

    private static int find(List<? extends Entry> entries, String id) {
        for (int i = 0; i < entries.size(); ++i) if (entries.get(i).id().equalsIgnoreCase(id)) return i;
        return -1;
    }

    boolean sameAs(Catalog other) { return models.equals(other.models) && outfits.equals(other.outfits); }
    int size() { return models.size(); }
    int looks() { return outfits.size(); } // includes the unequipped skin
    Outfit outfit(int index) { return outfits.get(Math.floorMod(index, looks())); }
    List<String> outfitIds() { return outfits.stream().map(Outfit::id).toList(); }
    int findOutfit(String id) { return find(outfits, id); }
    Model get(int index) { return models.get(Math.floorMod(index, size())); }
    int step(int index, int delta) { return Math.floorMod(index + delta, size()); }
    String counter(int index) { return (step(index, 0) + 1) + " / " + size(); }
    List<String> ids() { return models.stream().map(Model::id).toList(); }
    int find(String id) { return id == null ? -1 : index.getOrDefault(id.toLowerCase(Locale.ROOT), -1); }
}
