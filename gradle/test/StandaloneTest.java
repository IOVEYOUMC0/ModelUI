package lab.modelui.checks;

import java.lang.reflect.Modifier;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.*;

/** Gradle runs ordinary Jupiter tests and discovers standalone mains from the same compiled output. */
public class StandaloneTest {
    @TestFactory
    List<DynamicTest> standalone() throws Exception {
        Path root=Path.of(System.getProperty("modelui.tests"));
        List<DynamicTest> tests=new ArrayList<>();
        try(var paths=Files.walk(root)) {
            for(Path path:paths.filter(p->p.toString().endsWith(".class")).sorted().toList()) {
                String name=root.relativize(path).toString().replace(java.io.File.separatorChar, '.');
                if(name.contains("$") || name.endsWith("package-info.class")) continue;
                Class<?> type=Class.forName(name.substring(0,name.length()-6),false,getClass().getClassLoader());
                try {
                    var main=type.getDeclaredMethod("main",String[].class);
                    Assertions.assertTrue(Modifier.isStatic(main.getModifiers()),name);
                    tests.add(DynamicTest.dynamicTest(type.getName(),()->{
                        main.setAccessible(true);
                        try { main.invoke(null,(Object)(name.endsWith(".CraftEngineTest.class")?new String[]{"26.12"}:new String[0])); }
                        catch(java.lang.reflect.InvocationTargetException error) { throw error.getCause(); }
                    }));
                } catch(NoSuchMethodException ignored) {
                    if(type.getSimpleName().endsWith("Test") && !Modifier.isAbstract(type.getModifiers())) {
                        Assertions.assertTrue(Arrays.stream(type.getDeclaredMethods()).anyMatch(m->
                            Arrays.stream(m.getAnnotations()).anyMatch(a->a.annotationType().getName().startsWith("org.junit."))),
                            name+" has neither a main nor a JUnit test");
                    }
                }
            }
        }
        return tests;
    }
}
