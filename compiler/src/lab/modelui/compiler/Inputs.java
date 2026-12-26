package lab.modelui.compiler;

import lab.modelui.composer.Json;
import java.io.*;
import java.nio.file.*;
import java.security.*;
import java.util.*;
import static lab.modelui.compiler.Data.*;

/** Per-model dependency journal, including absent optional sidecars. */
public final class Inputs {
    public final Path root;
    public final Budget budget;
    public final Map<String,String> dependencies=new TreeMap<>();
    private long read;
    public Inputs(Path root,Budget budget) throws IOException { this.root=root.toRealPath(); this.budget=budget; }
    public static String hash(byte[] bytes) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
        catch(NoSuchAlgorithmException e) { throw new AssertionError(e); }
    }
    public Path local(Path dir,String name) throws IOException {
        require(!name.isBlank() && !name.contains(":") && !name.startsWith("\\") && !Path.of(name).isAbsolute(),"Invalid path "+name);
        Path base=dir.toRealPath(), path=base.resolve(name.replace('\\','/')).normalize();
        require(base.startsWith(root) && path.startsWith(base),"Path escapes model "+name);
        for(Path p=path; !p.equals(base); p=p.getParent()) require(!Files.isSymbolicLink(p),"Symbolic link "+p);
        return path;
    }
    public byte[] bytes(Path file) throws IOException {
        budget.check();
        String id=root.relativize(file).toString().replace('\\','/');
        if(Files.notExists(file)) { dependencies.put(id,"-"); return null; }
        long n=Files.size(file);
        require(Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS) && n<=32L<<20,"Invalid or oversized input "+id);
        read+=n;
        budget.check(read*3);
        try(InputStream in=Files.newInputStream(file,LinkOption.NOFOLLOW_LINKS)) {
            byte[] raw=in.readNBytes((int)n+1);
            require(raw.length==n,"Input changed "+id);
            dependencies.put(id,hash(raw));
            return raw;
        }
    }
    public Map<String,Object> document(Path file) throws IOException {
        byte[] raw=bytes(file);
        if(raw==null) throw new FileNotFoundException(file.toString());
        return obj(Json.parse(new String(raw,java.nio.charset.StandardCharsets.UTF_8)));
    }
}
