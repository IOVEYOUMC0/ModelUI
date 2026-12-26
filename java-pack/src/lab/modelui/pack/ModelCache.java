package lab.modelui.pack;

import lab.modelui.compiler.*;
import lab.modelui.composer.Json;
import java.io.*;
import java.nio.channels.*;
import java.nio.file.*;
import java.nio.file.attribute.FileTime;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.zip.*;
import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageInputStream;

import static java.nio.charset.StandardCharsets.UTF_8;
import static lab.modelui.compiler.Data.*;

/** The cache is optional. Keep only complete, digest-checked entries under our own namespace. */
final class ModelCache {
    static final long CAPACITY=256L<<20, MAX_ENTRY=24L<<20, AGE=30L*86400000;
    private final Path directory;
    private final Budget budget;
    ModelCache(Path cache,Budget budget) throws IOException {
        this.budget=budget;
        directory=cache==null?null:cache.resolve("modelui-v5");
        if(directory!=null) {
            Files.createDirectories(directory);
            require(!Files.isSymbolicLink(directory),"Unsafe cache directory");
        }
    }
    static String key(Inputs in,Map<String,Object> options,int steps) {
        return Inputs.hash(json(map("compiler",PackBuilder.VERSION,"tile",5,"protocol","1.0",
            "client","26.3","pack",List.of(97,1),"backend",str(options,"backend","ray"),
            "options",options,"raySteps",steps,"dependencies",in.dependencies)).getBytes(UTF_8));
    }
    record Entry(Product product,byte[] png) {}
    private static final List<String> NAMES=List.of("image.png","item.json","model.json","report.json");
    private static String checksum(String key,Map<String,byte[]> files) {
        StringBuilder s=new StringBuilder(key);
        for(String name:NAMES) s.append(Inputs.hash(files.get(name)));
        return Inputs.hash(s.toString().getBytes(UTF_8));
    }
    private Map<String,Object> object(byte[] bytes) {
        return obj(Json.parse(new String(bytes,UTF_8),budget::check,500000));
    }
    Entry read(String key) {
        if(directory==null) return null;
        Path file=directory.resolve(key+".zip");
        if(!Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS)) return null;
        try {
            require(Files.size(file)<=MAX_ENTRY,"Oversized cache file");
            var data=new HashMap<String,byte[]>();
            long total=0;
            try(ZipFile zip=new ZipFile(file.toFile())) {
                require(zip.size()==5,"Cache entry count");
                for(String name:List.of("image.png","item.json","model.json","report.json","checksum")) {
                    var entry=zip.getEntry(name);
                    require(entry!=null && entry.getSize()>0 && entry.getSize()<=MAX_ENTRY,"Invalid cache entry");
                    total+=entry.getSize();
                    require(total<=MAX_ENTRY,"Expanded cache limit");
                    budget.check(total*6);
                    try(var stream=zip.getInputStream(entry)) {
                        byte[] raw=new byte[(int)entry.getSize()];
                        for(int at=0;at<raw.length;) {
                            budget.check();
                            int n=stream.read(raw,at,Math.min(65536,raw.length-at));
                            require(n>0,"Truncated cache");
                            at+=n;
                        }
                        require(stream.read()==-1,"Cache size mismatch");
                        data.put(name,raw);
                    }
                }
            }
            require(checksum(key,data).equals(new String(data.get("checksum"),UTF_8)),"Bad cache checksum");
            var report=object(data.get("report.json"));
            var size=rows(report,"size");
            byte[] pixels=data.get("image.png");
            var reader=ImageIO.getImageReadersByFormatName("png").next();
            try(var stream=new MemoryCacheImageInputStream(new ByteArrayInputStream(pixels))) {
                reader.setInput(stream,true,true);
                int w=reader.getWidth(0),h=reader.getHeight(0);
                require(w>0 && h>0 && w<=4096 && h<=4096 && w==integer(size.get(0)) &&
                    h==integer(size.get(1)),"Cached image dimensions");
                // Raw PNG is already covered by the entry checksum. The pack only needs these bytes.
                var entry=new Entry(new Product(null,object(data.get("item.json")),object(data.get("model.json")),report),pixels);
                Files.setLastModifiedTime(file,FileTime.fromMillis(System.currentTimeMillis()));
                return entry;
            } finally { reader.dispose(); }
        } catch(CancellationException error) { throw error; }
        catch(IOException | RuntimeException invalid) {
            budget.check();
            return null; // replaced atomically after successful recompilation
        }
    }
    void write(String key,Product product,byte[] pixels) throws IOException {
        if(directory==null) return;
        var files=new TreeMap<String,byte[]>();
        files.put("image.png",pixels);
        files.put("item.json",Json.write(product.item()).getBytes(UTF_8));
        files.put("model.json",Json.write(product.model()).getBytes(UTF_8));
        files.put("report.json",Json.write(product.report()).getBytes(UTF_8));
        long size=files.values().stream().mapToLong(a->a.length).sum();
        if(size+1024>MAX_ENTRY || size*6>budget.bytes) return;
        files.put("checksum",checksum(key,files).getBytes(UTF_8));
        byte[] bytes=PackBuilder.zip(files);
        Path temp=Files.createTempFile(directory,key+".",".tmp");
        try {
            Files.write(temp,bytes,StandardOpenOption.TRUNCATE_EXISTING);
            locked(()->{
                var target=directory.resolve(key+".zip");
                try { Files.move(temp,target,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING); }
                catch(AtomicMoveNotSupportedException e) { Files.move(temp,target,StandardCopyOption.REPLACE_EXISTING); }
                prune(CAPACITY,512);
            });
        } finally { Files.deleteIfExists(temp); }
    }
    void clean() throws IOException {
        if(directory!=null) locked(()->prune(CAPACITY,512));
    }
    private interface Operation { void run() throws IOException; }
    private void locked(Operation op) throws IOException {
        try(var channel=FileChannel.open(directory.resolve(".lock"),StandardOpenOption.CREATE,
                StandardOpenOption.WRITE,LinkOption.NOFOLLOW_LINKS)) {
            while(true) {
                budget.check();
                try(var lock=channel.tryLock()) {
                    if(lock!=null) { op.run(); return; }
                } catch(OverlappingFileLockException busy) { /* another build in the same JVM */ }
                java.util.concurrent.locks.LockSupport.parkNanos(2_000_000);
            }
        }
    }
    void prune(long capacity,int maxEntries) throws IOException {
        record File(Path path,long time,long bytes) {}
        long now=System.currentTimeMillis();
        var files=new PriorityQueue<File>(Comparator.comparingLong(File::time));
        long total=0;
        try(var paths=Files.newDirectoryStream(directory)) {
            for(Path p:paths) {
                budget.check();
                String name=p.getFileName().toString();
                if(!Files.isRegularFile(p,LinkOption.NOFOLLOW_LINKS)) continue;
                long stamp=Files.getLastModifiedTime(p).toMillis();
                if(name.matches("[a-f0-9]{64}[.][0-9]+[.]tmp") && now-stamp>86400000) {
                    Files.deleteIfExists(p);
                    continue;
                }
                if(!name.matches("[a-f0-9]{64}[.]zip")) continue;
                long bytes=Files.size(p);
                if(now-stamp>AGE || bytes>MAX_ENTRY) { Files.deleteIfExists(p); continue; }
                files.add(new File(p,stamp,bytes));
                total+=bytes;
                while(total>capacity || files.size()>maxEntries) {
                    var old=files.remove();
                    total-=old.bytes();
                    Files.deleteIfExists(old.path());
                }
            }
        }
    }
}
