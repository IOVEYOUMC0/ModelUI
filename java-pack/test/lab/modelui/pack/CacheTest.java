package lab.modelui.pack;

import java.awt.image.BufferedImage;
import java.nio.file.*;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import lab.modelui.compiler.*;
import static lab.modelui.compiler.Data.*;
import static org.junit.jupiter.api.Assertions.*;

class CacheTest {
    @TempDir Path root;
    final Budget budget=new Budget(Duration.ofSeconds(30),128L<<20);

    @Test void dependencies() throws Exception {
        var in=new Inputs(root,budget);
        var model=map("backend","ray","molang",map("a",1));
        var keys=new HashSet<String>();
        keys.add(ModelCache.key(in,model,900));
        for(var name:List.of("model.bbmodel","skin.png","skin.png.mcmeta","model.animation.json","attachment.bbmodel")) {
            var file=root.resolve(name);
            in.bytes(file);
            keys.add(ModelCache.key(in,model,900));
            in.bytes(Files.writeString(file,"test"));
            keys.add(ModelCache.key(in,model,900));
        }
        keys.add(ModelCache.key(in,model,901));
        model.put("backend","mesh");
        keys.add(ModelCache.key(in,model,900));
        model.put("molang",map("a",2));
        keys.add(ModelCache.key(in,model,900));
        assertEquals(14,keys.size());
        assertEquals(ModelCache.key(in,model,900),ModelCache.key(in,new TreeMap<>(model),900));
    }

    @Test void corruptAndConcurrent() throws Exception {
        var cache=new ModelCache(root,budget);
        var img=new BufferedImage(8,8,BufferedImage.TYPE_INT_ARGB);
        var p=new Product(img,map(),map(),map("size",List.of(8,8)));
        var png=PackBuilder.png(img);
        String key="a".repeat(64);
        try(var pool=Executors.newFixedThreadPool(3)) {
            var futures=new ArrayList<Future<?>>();
            for(int i=0;i<8;i++) futures.add(pool.submit(()->{
                cache.write(key,p,png);
                return null;
            }));
            for(var f:futures) f.get();
        }
        assertArrayEquals(png,cache.read(key).png());
        Path dir=root.resolve("modelui-v5"),file=dir.resolve(key+".zip");
        Files.writeString(file,"bad");
        assertNull(cache.read(key));
        cache.write(key,p,png);
        assertNotNull(cache.read(key));
        cache.write("b".repeat(64),p,png);
        cache.prune(ModelCache.CAPACITY,1);
        try(var files=Files.list(dir)) { assertEquals(1,files.filter(f->f.toString().endsWith(".zip")).count()); }
        cache.prune(1,10);
        cache.write(key,p,png);
        Files.setLastModifiedTime(file,FileTime.fromMillis(1));
        cache.clean();
        assertFalse(Files.exists(file));
        try(var files=Files.list(dir)) { assertTrue(files.noneMatch(f->f.toString().endsWith(".tmp"))); }
    }

    @Test void cancelDuringBuild() throws Exception {
        Path stage=root.resolve("out");
        var interrupted=new java.util.concurrent.atomic.AtomicBoolean();
        var thread=new Thread(()->{
            try {
                PackBuilder.build(Path.of("."),stage,PackBuilder.Options.defaults(),
                    (done,total,name)->Thread.currentThread().interrupt());
            } catch(CancellationException expected) { interrupted.set(true); }
            catch(Exception e) { throw new AssertionError(e); }
        });
        thread.start();
        thread.join(30000);
        assertFalse(thread.isAlive());
        assertTrue(interrupted.get());
        try(var files=Files.list(stage)) { assertTrue(files.findAny().isEmpty()); }
        assertTrue(Thread.getAllStackTraces().keySet().stream().noneMatch(t->t.getName().startsWith("ModelUI compiler-")));
    }
}
