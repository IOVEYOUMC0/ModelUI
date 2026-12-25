"""Third party shader packs in small, written for these tests. Each one changes vanilla in a way real packs do."""

import json
import re

CORE, INCLUDE = "assets/minecraft/shaders/core/", "assets/minecraft/shaders/include/"
MAIN = "void main() {"


class Vanilla:
    """Edits of the installed 26.3 shaders. A marker which is gone fails loudly."""

    def __init__(self, jar):
        self.jar = jar

    def __call__(self, name, *edits):
        text = self.jar.read((INCLUDE if name.endswith(".glsl") else CORE) + name).decode("utf8").replace("\r\n", "\n")
        for old, new in edits:
            assert text.count(old) == 1, (name, old, text.count(old))
            text = text.replace(old, new)
        return text


def meta(minimum=(97, 1), maximum=(97, 1), overlays=(), **pack):
    out = {"pack": {"description": "third party", "min_format": list(minimum), "max_format": list(maximum), **pack}}
    if overlays:
        out["overlays"] = {"entries": list(overlays)}
    return json.dumps(out)


def hud(v):
    """Coloured markers move text and start a rainbow. Uses the locations where the renderer wants to be."""
    marker = """
layout(location = 4) flat out int hudEffect;
layout(location = 5) out vec2 hudPlace;
int hudMarker(vec4 c) { ivec3 i = ivec3(round(c.rgb * 255.0)); return i.r == 254 && i.g < 8 ? i.g : 0; }
"""
    return {
        CORE + "text.vsh": v("text.vsh", (MAIN, marker + MAIN), ("    texCoord0 = UV0;", """    texCoord0 = UV0;
    hudEffect = hudMarker(Color);
    hudPlace = Position.xy;
    if (hudEffect == 1) gl_Position.y += 0.2;
    if (hudEffect > 0) vertexColor = vec4(1.0, 1.0, 1.0, Color.a);""")),
        CORE + "text.fsh": v("text.fsh", (MAIN, """
layout(location = 4) flat in int hudEffect;
layout(location = 5) in vec2 hudPlace;
#include <minecraft:globals.glsl>
""" + MAIN), ("    if (color.a < 0.1) {", """    if (hudEffect == 2) color.rgb *= 0.5 + 0.5 * cos(hudPlace.x * 0.1 + GameTime * 2400.0 + vec3(0.0, 2.0, 4.0));
    if (color.a < 0.1) {""")),
    }


def heads(v):
    """Red 1 to 4 enlarge a glyph. Exactly the colours which ModelUI uses for its views."""
    return {CORE + "text.vsh": v("text.vsh", ("    gl_Position = ProjMat * ModelViewMat * vec4(Position, 1.0);", """    vec3 pos = Position;
    ivec3 rgb = ivec3(round(Color.rgb * 255.0));
    if (rgb.g == 0 && rgb.b == 0 && rgb.r >= 1 && rgb.r <= 4) {
        int corner = gl_VertexIndex % 4;
        if (corner >= 2) pos.x += 8.0 * float(rgb.r);
        if (corner == 1 || corner == 2) pos.y += 8.0 * float(rgb.r);
    }
    gl_Position = ProjMat * ModelViewMat * vec4(pos, 1.0);"""))}


def macros(v):
    """Short macro names which mean something else inside the renderer."""
    names = """
#define tag 3
#define size (vec2(8.0))
#define corner(i) (i)
#define kind Color
#define origin 0.0
#define color2 1
#define saturate(x) clamp(x, 0.0, 1.0)
#define half_ 0.5
#define LAB_POSITION broken
#define PI 3.14159
"""
    return {
        CORE + "text.vsh": v("text.vsh", (MAIN, names + MAIN), ("    texCoord0 = UV0;", "    texCoord0 = UV0 + vec2(origin);\n    vertexColor.a = saturate(vertexColor.a * float(corner(1)));")),
        CORE + "text.fsh": v("text.fsh", (MAIN, names.replace("Color", "0").replace("LAB_POSITION broken", "LAB_MODULATOR broken") + "#define area 5\n#define model 1.0\n#define alpha\n" + MAIN),
                             ("    if (color.a < 0.1) {", "    color.rgb = pow(color.rgb, vec3(saturate(half_ + 0.4))) * model;\n    if (color.a < 0.1) {")),
        CORE + "item.vsh": v("item.vsh", (MAIN, names + MAIN)),
        CORE + "item.fsh": v("item.fsh", (MAIN, "#define point 7\n#define normal 8\n#define glow 9\n#define dir vec3(1.0)\n" + MAIN)),
    }


def renamed(v):
    """Own names for attributes and varyings, and a texCoord0 which carries one more number."""
    vert = v("text.vsh", ("in vec2 UV0;", "in vec2 glyph;"), ("in vec4 Color;", "in vec4 tint;"), ("in vec3 Position;", "in vec3 place;"),
             ("out vec2 texCoord0;", "out vec3 texCoord0;"), ("texCoord0 = UV0;", "texCoord0 = vec3(glyph, tint.a);"),
             ("    vertexColor = Color;", "    vertexColor = tint;"), ("vertexColor = Color * sample", "vertexColor = tint * sample"),
             ("vec4(Position, 1.0)", "vec4(place, 1.0)"), ("fog_spherical_distance(Position)", "fog_spherical_distance(place)"),
             ("fog_cylindrical_distance(Position)", "fog_cylindrical_distance(place)"))
    frag = v("text.fsh", ("in vec2 texCoord0;", "in vec3 texCoord0;"), ("texture(Sampler0, texCoord0).rrrr", "texture(Sampler0, texCoord0.xy).rrrr"),
             ("texture(Sampler0, texCoord0);", "texture(Sampler0, texCoord0.xy);"))
    frag = frag.replace("fragColor", "outColor")
    return {CORE + "text.vsh": vert, CORE + "text.fsh": frag}


def inline(v):
    """Uniform blocks written out by hand, one with an instance name, and the atlas read per vertex."""
    vert = v("text.vsh", ("#include <minecraft:projection.glsl>", "layout(std140) uniform Projection { mat4 ProjMat; } proj;\nuniform sampler2D Sampler0;"),
             ("ProjMat * ModelViewMat", "proj.ProjMat * ModelViewMat"), ("    texCoord0 = UV0;", "    texCoord0 = UV0;\n    vertexColor.rgb *= 0.75 + 0.25 * texelFetch(Sampler0, ivec2(0), 0).a;"))
    return {CORE + "text.vsh": vert}


def includes(v):
    """An include of its own, one which vanilla has too, and helper functions."""
    return {
        "assets/effects/shaders/include/lib/wave.glsl": "#ifndef WAVE\n#define WAVE\nfloat wave(float x) { return sin(x) * 0.5 + 0.5; }\n#endif\n",
        INCLUDE + "fog.glsl": v("fog.glsl").rstrip() + "\nvec4 effects_tint(vec4 c) { return c * vec4(1.0, 0.9, 0.8, 1.0); }\n",
        CORE + "text.fsh": v("text.fsh", (MAIN, "#include <effects:lib/wave.glsl>\n#if defined(IS_GUI) || defined(IS_SEE_THROUGH)\n#include <minecraft:fog.glsl>\n#endif\n" + MAIN),
                             ("    if (color.a < 0.1) {", "    color = effects_tint(color);\n    color.g *= wave(gl_FragCoord.x * 0.2);\n    if (color.a < 0.1) {")),
        CORE + "item.fsh": v("item.fsh", ("    color *= vertexColor * ColorModulator;", "    color *= vertexColor * ColorModulator;\n    #ifndef OIT_ALPHA_ONLY\n    color = effects_tint(color);\n    #endif")),
    }


def branches(v):
    """One main for the GUI and another for the world. No line end after the last brace, Windows line ends."""
    text = v("text.vsh").replace(MAIN, """#ifdef IS_GUI
void main()   // the GUI has its own
{
    gl_Position = ProjMat * ModelViewMat * vec4(Position, 1.0);
    vertexColor = Color * vec4(1.0, 1.0, 0.5, 1.0);
    texCoord0 = UV0;
}
#else
""" + MAIN).rstrip() + "\n#endif"
    return {CORE + "text.vsh": text.replace("\n", "\r\n")}


def early(v):
    """Leaves main before the usual end, and has comments and strings of code which look like entry points."""
    return {CORE + "text.fsh": v("text.fsh", (MAIN, "/* void main() { labBase } */ // void main() { not the end\n" + MAIN + """
    #ifndef OIT_ALPHA_ONLY
    if (vertexColor.r > 0.99 && vertexColor.g < 0.01) {
        fragColor = vec4(0.0, 0.0, 1.0, texture(Sampler0, texCoord0).a);
        return;
    }
    #endif"""))}


def emissive(v):
    """Item texels with alpha 254 glow. The usual trick of item packs."""
    return {CORE + "item.fsh": v("item.fsh", ("    fragColor = calculateFinalColor(color);", """    if (int(round(texture(Sampler0, texCoord0).a * 255.0)) == 254) fragColor = texture(Sampler0, texCoord0);
    else fragColor = calculateFinalColor(color);"""))}


def crowded(v, count=3):
    """More varyings in the item shader, count of them after the vanilla ones."""
    names = "".join(f"layout(location = {7 + i}) {{0}} vec4 extra{i};\n" for i in range(count))
    return {
        CORE + "item.vsh": v("item.vsh", (MAIN, "#ifndef OIT_ALPHA_ONLY\n" + names.replace("{0}", "out") + "#endif\n" + MAIN),
                             ("    texCoord0 = UV0;", "    texCoord0 = UV0;\n    #ifndef OIT_ALPHA_ONLY\n" + "".join(f"    extra{i} = vec4(Position * {i}.5, 1.0);\n" for i in range(count)) + "    #endif")),
        CORE + "item.fsh": v("item.fsh", (MAIN, "#ifndef OIT_ALPHA_ONLY\n" + names.replace("{0}", "in") + "#endif\n" + MAIN),
                             ("    fragColor = calculateFinalColor(color);", "    fragColor = calculateFinalColor(color) + 0.001 * extra0;")),
    }


def outline(v):
    """A pulsing outline."""
    return {CORE + "rendertype_outline.fsh": v("rendertype_outline.fsh", (MAIN, "#include <minecraft:globals.glsl>\n" + MAIN + "\n    float pulse = 0.75 + 0.25 * sin(GameTime * 6000.0);"),
                                               ("ColorModulator.rgb * vertexColor.rgb", "ColorModulator.rgb * vertexColor.rgb * pulse"))}


def flat(v):
    """Items without directional light and text without a colour of its own, so attributes are missing."""
    return {
        CORE + "item.vsh": v("item.vsh", ("layout(location = 6) in vec3 Normal;\n", ""), ("layout(location = 1) in vec4 Color;\n", ""),
                             ("minecraft_mix_light(Light0_Direction, Light1_Direction, Normal, Color)", "vec4(1.0)")),
        CORE + "text.vsh": v("text.vsh", ("layout(location = 1) in vec4 Color;\n", ""), ("vertexColor = Color * sample", "vertexColor = sample"), ("    vertexColor = Color;", "    vertexColor = vec4(1.0);")),
    }


def grouped(v):
    """Varyings as a struct and as an array in text, as blocks in items. Each takes more than one location."""
    text = "struct material { vec4 tint; vec4 rect; };\nlayout(location = 4) {0} material hudFx;\nconst int COUNT = 1 + 1;\nlayout(location = 8) {0} vec4[COUNT] hudList;\n"
    item = "layout(location = 7) {0} HudFx {\n    vec4 tint;\n    vec4 rect;\n} hudFx;\n"
    new = ("#version 330", "#version 450 core")
    return {
        CORE + "text.vsh": v("text.vsh", (MAIN, text.replace("{0}", "out") + MAIN), ("    texCoord0 = UV0;", "    texCoord0 = UV0;\n    hudFx = material(Color, vec4(Position.xy, UV0));\n    hudList = vec4[2](Color, Color);")),
        CORE + "text.fsh": v("text.fsh", (MAIN, text.replace("{0}", "in") + MAIN), ("    if (color.a < 0.1) {", "    color.rgb *= hudFx.tint.rgb * hudList[1].rgb;\n    if (color.a < 0.1) {")),
        CORE + "item.vsh": v("item.vsh", new, (MAIN, item.replace("{0}", "out") + MAIN), ("    texCoord0 = UV0;", "    texCoord0 = UV0;\n    hudFx.tint = vec4(0.5);\n    hudFx.rect = vec4(UV0, UV0);")),
        CORE + "item.fsh": v("item.fsh", new, (MAIN, item.replace("{0}", "in") + MAIN), ("    fragColor = calculateFinalColor(color);", "    fragColor = calculateFinalColor(color) + 0.001 * hudFx.tint;")),
    }


def written(v):
    """Numbers and macros in every way GLSL allows, and an old version of the shader in a comment."""
    top = """/* Until 1.21:
#version 150
*/
#if __VERSION__ < 330 || !defined(GL_core_profile)
#error too old
#endif
const float FAR = 1e3;
const uint PRIME = 0x9E3779B1u;
#define SEND(loc, type, n, part) layout(location = loc) {0} type fx##n##_##part;
#define ALSO SEND
SEND(4, vec4, 1, tint)
ALSO(5, vec4, 2, tint)
"""
    return {
        CORE + "text.vsh": v("text.vsh", (MAIN, top.replace("{0}", "out") + MAIN), ("    texCoord0 = UV0;", "    texCoord0 = UV0;\n    fx1_tint = Color;\n    fx2_tint = vec4(Position, 1.0);")),
        CORE + "text.fsh": v("text.fsh", (MAIN, top.replace("{0}", "in") + MAIN), ("    if (color.a < 0.1) {", "    color.rgb *= fx1_tint.rgb + fx2_tint.rgb / (FAR * float(PRIME));\n    if (color.a < 0.1) {")),
    }


def called_color(v):
    """The colour output is called color, a name which the vanilla main uses for something else."""
    return {CORE + name: re.sub(r"\bfragColor\b", "color", re.sub(r"\bcolor\b", "texel", v(name))) for name in ("text.fsh", "item.fsh", "rendertype_outline.fsh")}


def shared(v):
    """Settings which two files include, and include files whose guard looks different."""
    light = v("light.glsl")
    power = re.search(r"#define MINECRAFT_LIGHT_POWER\s+\S.*\n", light)[0]
    return {
        INCLUDE + "settings.glsl": "#ifndef SETTINGS\n#define SETTINGS\n" + power + "#endif\n",
        INCLUDE + "light.glsl": light.replace(power, "#include <minecraft:settings.glsl>\n"),
        INCLUDE + "fog.glsl": "#define BETTER_FOG 1\n" + re.sub(r"#ifndef (\w+)", r"#if !defined(\1)", v("fog.glsl"), count=1),
        CORE + "item.fsh": v("item.fsh", (MAIN, "#include <minecraft:settings.glsl>\n" + MAIN), ("    fragColor = calculateFinalColor(color);", "    fragColor = calculateFinalColor(color) * MINECRAFT_LIGHT_POWER;")),
    }


ACCEPTED = hud, heads, macros, renamed, inline, includes, branches, early, emissive, crowded, outline, flat, grouped, written, called_color, shared


def refused(v):
    """name: (files, code of the finding)."""
    text, item = v("text.vsh"), v("item.fsh")
    return {
        "old syntax": ({CORE + "text.vsh": text.replace("#include", "#moj_import")}, "base"),
        "no version": ({CORE + "text.vsh": text.replace("#version 330\n", "")}, "version"),
        "main macro": ({CORE + "text.vsh": text.replace(MAIN, "#define main otherMain\n" + MAIN).rstrip() + "\n#undef main\nvoid main() { otherMain(); }\n"}, "main-macro"),
        "two mains": ({CORE + "text.vsh": text + "\nvoid main() { gl_Position = vec4(0.0); }\n"}, "main"),
        "no main": ({CORE + "text.fsh": v("text.fsh", (MAIN, "void draw() {"))}, "main"),
        "open condition": ({CORE + "text.fsh": v("text.fsh") + "\n#ifdef IS_GUI\n"}, "base"),
        "lost include": ({CORE + "text.fsh": v("text.fsh", (MAIN, "#include <gone:x.glsl>\n" + MAIN))}, "base"),
        "too many varyings": (crowded(v, 4), "varying"),
        "same name": ({CORE + "item.vsh": v("item.vsh", (MAIN, "vec4 labCamera(int a) { return vec4(a); }\n" + MAIN))}, "symbol"),
        "builtin": ({CORE + "item.fsh": v("item.fsh", (MAIN, "vec3 mix(vec3 a, vec3 b, float t) { return a; }\n" + MAIN))}, "builtin"),
        "light renamed": ({CORE + "item.vsh": v("item.vsh").replace("lightMapColor", "light"), CORE + "item.fsh": item.replace("lightMapColor", "light")}, "interface"),
        "early depth": ({CORE + "item.fsh": v("item.fsh", (MAIN, "layout(early_fragment_tests) in;\n" + MAIN))}, "depth"),
        "changed fog": ({INCLUDE + "fog.glsl": v("fog.glsl").replace("apply_fog", "other_fog"), CORE + "text.fsh": v("text.fsh").replace("apply_fog", "other_fog"),
                         CORE + "item.fsh": item.replace("apply_fog", "other_fog")}, "function"),
        "sampler type": ({CORE + "text.fsh": v("text.fsh").replace("uniform sampler2D Sampler0", "uniform sampler3D Sampler0")}, "sampler"),
        "other injection": ({CORE + "text.vsh": text.replace(MAIN, "#include <modelui:gui_vertex.glsl>\n" + MAIN)}, "injected"),
        "same type": ({CORE + "text.fsh": v("text.fsh", (MAIN, "struct ray { vec3 dir; };\n" + MAIN))}, "symbol"),
        "same block": ({CORE + "text.vsh": v("text.vsh", (MAIN, "layout(std140) uniform Globals { vec4 other; };\n" + MAIN))}, "symbol"),
        "statement lost": ({CORE + "text.fsh": v("text.fsh", ("uniform sampler2D Sampler0;", "uniform sampler2D Sampler0"))}, "parse"),
    }
