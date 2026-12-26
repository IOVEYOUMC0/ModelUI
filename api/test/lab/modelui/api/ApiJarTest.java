package lab.modelui.api;

import java.net.*;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ApiJarTest {
    @Test void metadataLoadsFromApiJarAlone() throws Exception {
        var jar=Path.of(System.getProperty("modelui.jar")).toUri().toURL();
        try(var loader=new URLClassLoader(new URL[]{jar},ClassLoader.getPlatformClassLoader())) {
            assertTrue(loader.loadClass("lab.modelui.api.ModelDetails").isRecord());
            var bounds=loader.loadClass("lab.modelui.api.ModelDetails$Bounds");
            assertNotNull(bounds.getConstructors()[0].newInstance(0.,0.,0.,1.,2.,3.));
            assertThrows(ClassNotFoundException.class,()->loader.loadClass("lab.modelui.compiler.RayTile"));
            assertThrows(ClassNotFoundException.class,()->loader.loadClass("lab.modelui.ConverterService"));
        }
    }
}
