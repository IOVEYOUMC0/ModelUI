package lab.modelui.compiler;

import java.awt.image.BufferedImage;
import java.util.*;

/** Owned by one compilation. Coordinates are in author pixels, matrices are row-major affine 3x4. */
public final class Scene {
    public record Bone(String id,String name,int parent,double[] pivot,double[] rotation) {}
    public record Face(int image,double[] uv,int turn) {}
    public record Box(int bone,double[] centre,double[] half,double[] transform,Face[] faces,boolean glow) {}
    public record Triangle(int bone,double[][] points,Face face,boolean glow) {}
    public record Locator(String name,int bone,double[] position,double[] rotation) {}
    public final List<Triangle> triangles=new ArrayList<>();
    record Attachment(int shift,double scale,Animation animation) {}
    final List<Attachment> attachments=new ArrayList<>();
    public final List<Locator> locators=new ArrayList<>();
    public record Texture(BufferedImage pixels,double uScale,double vScale,int frames,double fps) {}
    public static final List<String> SIDES=List.of("east","west","up","down","south","north");
    public final List<Bone> bones = new ArrayList<>();
    public final List<Box> boxes = new ArrayList<>();
    public final List<Texture> textures = new ArrayList<>();
    public final Map<String,Animation> clips = new LinkedHashMap<>();
    public final List<String> warnings = new ArrayList<>();
    public String format;
    public int bone(String name) {
        int found=-1;
        for(int i=0;i<bones.size();i++) {
            var bone=bones.get(i);
            if(bone.id().equals(name)) return i;
            if(bone.name().equals(name)) found=found==-1 ? i : -2;
        }
        Data.require(found>=0,"Unknown or ambiguous bone "+name);
        return found;
    }
}
