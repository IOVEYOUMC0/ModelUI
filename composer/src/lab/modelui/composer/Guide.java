package lab.modelui.composer;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** The interface of the renderer as data and as instructions for doing by hand what the injector does. */
final class Guide {
    private Guide() { }

    static Map<String, Object> contract(Adapter adapter, Module module) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("client", adapter.client);
        out.put("module", module.info);
        out.put("varying_locations", adapter.locations);
        Map<String, Object> programs = new LinkedHashMap<>();
        adapter.programs.forEach((name, p) -> {
            Map<String, Object> one = new LinkedHashMap<>();
            one.put("carrier", p.carrier());
            one.put("vertex", stage(p.vertex()));
            one.put("fragment", stage(p.fragment()));
            one.put("own_varyings", p.own().stream().map(r -> range(r)).toList());
            one.put("shared_varyings", p.share().stream().map(s -> {
                Map<String, Object> share = new LinkedHashMap<>();
                share.put("names", s.values().stream().map(v -> v.type() + " " + v.name()).toList());
                share.put("otherwise", range(s.otherwise()));
                return (Object) share;
            }).toList());
            one.put("variants", p.variants().stream().map(v -> {
                Map<String, Object> variant = new LinkedHashMap<>();
                variant.put("name", v.name());
                variant.put("defines", v.defines());
                return (Object) variant;
            }).toList());
            programs.put(name, one);
        });
        out.put("programs", programs);
        return out;
    }

    private static Map<String, Object> range(Adapter.Range r) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("define", r.bind());
        out.put("slots", r.slots());
        out.put("default", r.preferred());
        return out;
    }

    private static Map<String, Object> stage(Adapter.Stage s) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("entry", s.entry());
        out.put("attributes", needs(s.attributes()));
        out.put("outputs", needs(s.outputs()));
        out.put("inputs", needs(s.inputs()));
        out.put("uniforms", needs(s.members()));
        out.put("functions", s.functions().stream().map(f -> f.type() + " " + f.name() + "(" + f.source() + ")").toList());
        return out;
    }

    private static List<Object> needs(List<Adapter.Need> needs) {
        List<Object> out = new ArrayList<>();
        for (Adapter.Need n : needs) {
            Map<String, Object> one = new LinkedHashMap<>();
            if (!n.bind().isEmpty()) one.put("define", n.bind());
            one.put("type", n.type());
            one.put("default", n.name());
            if (n.location() >= 0) one.put("location", n.location());
            if (!n.source().isEmpty()) one.put("include", n.source());
            out.add(one);
        }
        return out;
    }

    static String text(Adapter adapter, Report report) {
        StringBuilder out = new StringBuilder("""
            # 手动接入 ModelUI 渲染模块

            适用于客户端 %s。`renderer/` 原样放进资源包，`shaders/` 是已经合成好的着色器，`interface.json` 列出渲染模块需要的全部接口。
            `shaders/` 里没有的文件存在冲突，按下面的步骤处理。

            ## 每个着色器改两处

            第一处紧接在 `#version` 之后。它只在能承载模型的管线变体里把原来的 main 改名。

            第二处在文件末尾。`#include` 的入口文件提供新的 main，先判断是不是 ModelUI 的数据，不是就调用原来的 main。

            """.formatted(adapter.client));
        adapter.programs.forEach((name, p) -> {
            for (boolean vertex : new boolean[] {true, false}) {
                out.append("### ").append(name).append(vertex ? ".vsh" : ".fsh").append("\n\n```glsl\n// #version 之后\n#if ").append(p.carrier())
                    .append("\n#define LAB_CARRIER\n#define main labBaseMain\n#endif\n\n// 文件末尾\n#ifdef LAB_CARRIER\n#undef main\n// 在这里写需要的 #define LAB_…\n#include <")
                    .append(p.stage(vertex).entry()).append(">\n#endif\n```\n\n");
            }
        });
        out.append("""
            ## 绑定

            原着色器的名字与原版不同时，在第二处 `#include` 之前用 `#define` 指明。可用的名字、类型和默认值见 `interface.json`，常见的有

            | 情况 | 写法 |
            | --- | --- |
            | 顶点属性改了名 | `#define LAB_POSITION inPosition` |
            | 插值位置冲突 | `#define LAB_LOC_WIRE 9`，两个阶段写相同的值 |
            | 顶点阶段已经声明 Sampler0 | `#define LAB_ATLAS_DECLARED` |
            | 原版的 texCoord0 被删掉或改了类型 | `#define LAB_LOC_COORD 9`，两个阶段都写 |
            | 原着色器的宏与渲染模块的名字相同 | 在 `#include` 之前 `#undef` 它 |

            绑定也可以写进专用适配器，让合成器以后自动处理。

            ## 验收

            先运行 `verify --pack 资源包`，它编译客户端实际会加载的着色器，并指出漏接的变体。然后在客户端里检查

            1. 普通文字、文字阴影、头像和原来的特效没有变化
            2. 模型在 GUI 和世界里都能显示，世界里的模型与方块互相遮挡正确
            3. OpenGL 和 Vulkan 各看一次，按 F3+T 重载后再看一次

            ## 本次检查结果

            ```text
            """).append(report).append("```\n");
        return out.toString();
    }
}
