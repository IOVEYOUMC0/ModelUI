package lab.modelui.compiler;

import java.awt.image.BufferedImage;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;
import static lab.modelui.compiler.Data.*;

class ProtocolTest {
    @TempDir Path dir;
    Budget budget=new Budget(Duration.ofSeconds(20),128L<<20);
    Map<String,Object> mesh,doc;
    @BeforeEach void fixture() throws Exception {
        var image=new BufferedImage(4,4,BufferedImage.TYPE_INT_ARGB);
        for(int i=0;i<4;i++) for(int j=0;j<4;j++) image.setRGB(i,j,0xff112233);
        ImageIO.write(image,"png",dir.resolve("a.png").toFile());
        mesh=map("uuid","part","type","mesh","origin",List.of(2,0,0),
            "vertices",map("a",List.of(0,0,0),"b",List.of(2,0,0),"c",List.of(2,2,0),"d",List.of(0,2,0)),
            "faces",map("face",map("vertices",List.of("a","b","c","d"),"texture",0,
                "uv",map("a",List.of(0,0),"b",List.of(4,0),"c",List.of(4,4),"d",List.of(0,4)))));
        doc=map("meta",map("format_version","5.0"),"textures",List.of(map("path","a.png")),
            "elements",List.of(mesh),"outliner",List.of(map("uuid","root","children",List.of("part"))));
    }
    Scene read(Map<String,Object> options) throws Exception {
        Path file=Files.writeString(dir.resolve("test.bbmodel"),json(doc));
        return new ModelReader(new Inputs(dir,budget),file,options).load();
    }
    static int texel(BufferedImage image,int x,int y) {
        int argb=image.getRGB(x,y);
        return Integer.reverseBytes(argb)>>>8;
    }
    static int word(BufferedImage image,int at) {
        return texel(image,at%image.getWidth(),2+at/image.getWidth());
    }
    @Test void triangles() throws Exception {
        var scene=read(map());
        assertEquals(2,scene.triangles.size());
        var tile=new RayTile(scene,map(),budget).compile("quad").image();
        assertEquals(14,texel(tile,6,0));
        for(int i:new int[]{0,7}) {
            assertEquals(2,(word(tile,i+4)>>18)&3);
            int at=texel(tile,5,0)+(word(tile,i+4)&262143);
            assertNotEquals(word(tile,at+1),word(tile,at+2));
        }
        var mesh=new RayTile(scene,map("backend","mesh"),budget).compile("quad");
        var elements=rows(mesh.model(),"elements");
        assertEquals(2,elements.size());
        var image=mesh.image();
        var uv=rows(sub(sub(obj(elements.getFirst()),"faces"),"south"),"uv");
        int x=(int)(num(uv.get(0))*image.getWidth()/16),y=(int)(num(uv.get(1))*image.getHeight()/16);
        assertEquals(0xd3a5,texel(image,x,y)>>8);
        assertEquals(0xd3b507,texel(image,x+2,y));
        assertEquals(0xff8080,texel(image,x+1,y+3));
        for(int row=4;row<=5;row++) assertEquals(texel(image,x,y+row),texel(image,x+2,y+row));
        assertThrows(IllegalArgumentException.class,()->NativeModel.compile("quad",scene,map(),budget));
    }
    @Test void armatureReferences() throws Exception {
        var bone=map("uuid","joint","type","armature_bone","origin",List.of(1,0,0),
            "vertex_weights",map("part:a",1,"part:b",1,"part:c",1,"part:d",1));
        doc.put("elements",List.of(mesh,map("uuid","rig","type","armature"),bone));
        doc.put("outliner",List.of(map("uuid","rig","children",List.of(
            map("uuid","joint","children",List.of()),"part"))));
        Scene scene=read(map());
        assertEquals(1,scene.triangles.getFirst().bone());
        assertArrayEquals(new double[]{2,0,0},Geometry.rest(scene).getFirst().vertices[0],1e-9);
        bone.put("vertex_weights",map("part:a",1));
        assertThrows(IllegalArgumentException.class,()->read(map()));
    }
    @Test void timingAndDependencies() throws Exception {
        Files.writeString(dir.resolve("a.png.mcmeta"),json(map("animation",map("height",2,
            "frames",List.of(1,map("index",0,"time",2))))));
        var options=map("texture_clock",map("mode","hold","speed",1.25,"start",.5));
        var scene=read(options);
        var image=new RayTile(scene,options,budget).compile("flip").image();
        assertEquals(3,texel(image,26,0)&255);
        assertEquals(20000,texel(image,48,0));
        assertEquals(32768,texel(image,47,0));
        assertEquals(0x0a8200,texel(image,31,0));
        Files.writeString(dir.resolve("a.png.mcmeta"),json(map("animation",map("height",2,"interpolate",true))));
        assertThrows(IllegalArgumentException.class,()->read(options));
    }
    @Test void stepsVisibilityAndGecko() throws Exception {
        var position=map("0",map("vector",List.of(0,0,0),"lerp_mode","step"),
            "0.375",List.of(2,0,0),"1",map("vector",List.of(4,0,0),"easing","easeInQuad"));
        var clip=map("loop","hold","animation_length",1,"bones",map("root",map("position",position)));
        Files.writeString(dir.resolve("test.animation.json"),json(map("animations",map("idle",clip))));
        var options=map("visibility",map("idle",map("root",map("0",true,"0.5",false,"0.75",true))));
        var scene=read(options);
        var pose=new Animation.Pose(scene);
        var animation=Animation.select(scene,options).getFirst();
        animation.pose(scene,.374999,pose); assertEquals(0,pose.matrix[3],1e-9);
        animation.pose(scene,.375,pose); assertEquals(-2,pose.matrix[3],1e-9);
        animation.pose(scene,.6875,pose); assertEquals(-2.5,pose.matrix[3],1e-9);
        assertFalse(pose.shown[0]);
        var image=new RayTile(scene,options,budget).compile("step").image();
        int clipAt=texel(image,8,0),dir=word(image,clipAt+2);
        assertEquals(8,word(image,clipAt+1)&65535);
        assertEquals(15,word(image,dir+4*4+3)>>12);
        assertEquals(0,word(image,dir+4*2+3)&4095);
    }
    @Test void attachmentAndClock() throws Exception {
        Files.writeString(dir.resolve("child.bbmodel"),json(doc));
        var options=map("attach",List.of(map("to","root","file","child.bbmodel","scale",2,
            "position",List.of(3,0,0),"rotation",List.of(0,0,90))));
        Scene scene=read(options);
        assertEquals(4,scene.triangles.size());
        assertEquals(2,scene.textures.size());
        var part=Geometry.rest(scene).get(2);
        assertArrayEquals(new double[]{3,4,0},part.vertices[0],1e-9);
        new RayTile(scene,options,budget).compile("mounted");
        assertEquals(3,Molang.compile("q.anim_time >= 0.5 && !false ? math.round(2.7) : 0",map()).at(.5));
        assertThrows(IllegalArgumentException.class,()->Molang.compile("q.unknown",map()));
    }
    @Test void globalAndQuaternion() throws Exception {
        var child=map("uuid","joint","children",List.of("part"));
        doc.put("outliner",List.of(map("uuid","root","rotation",List.of(0,0,90),"children",List.of(child))));
        var animator=map("rotation_global",true,"quaternion_interpolation",true,"keyframes",List.of(
            map("time",0,"channel","rotation","data_points",List.of(map("z",170))),
            map("time",1,"channel","rotation","data_points",List.of(map("z",-170)))));
        doc.put("animations",List.of(map("name","idle","length",1,"animators",map("joint",animator))));
        var scene=read(map());
        var pose=new Animation.Pose(scene);
        Animation.select(scene,map()).getFirst().pose(scene,.5,pose);
        assertEquals(-1,pose.matrix[12],1e-8);
        new RayTile(scene,map(),budget).compile("joint");
    }
    @Test void wardrobeLayout() throws Exception {
        var cube=map("uuid","part","type","cube","from",List.of(1,2,3),"to",List.of(3,6,9),
            "faces",map("north",map("texture",0,"uv",List.of(0,0,4,4))));
        doc.put("elements",List.of(cube));
        Files.writeString(dir.resolve("test.bbmodel"),json(doc));
        var image=Wardrobe.compile(dir,"test.bbmodel",map("version",1,"attach","head"),budget).image();
        assertEquals(0xff5dce9a,image.getRGB(0,0));
        assertEquals(0xffd3267b,image.getRGB(1,0));
        int at=16+18+28;
        assertEquals(0xff84888c,image.getRGB(at,0));
        assertEquals(0xff000000,image.getRGB(at+1,0));
        assertEquals(0xff828486,image.getRGB(at+2,0));
        assertEquals(0xff808080,image.getRGB(at+4,0));
        assertEquals(0xfffe0000,image.getRGB(at+6,0));
        assertEquals(0,image.getRGB(at+7,0));
    }
    @Test void molangBindings() {
        var shared=new HashMap<String,Molang.Binding>();
        var expr=Molang.compile("t.x=q.anim_time; v.y=t.x*2; return math.ease_in_quad(1,5,v.y);",map(),shared);
        assertEquals(2,expr.at(.25));
        assertEquals(.5,Molang.compile("variable.y",map(),shared).at(.25));
        assertThrows(IllegalArgumentException.class,()->Molang.compile("temp.x",map(),shared));
        assertThrows(IllegalArgumentException.class,()->Molang.compile("t.x=1;"+"t.x=t.x+t.x;".repeat(12)+"t.x",map()));
    }
    @Test void allocationGuard() throws Exception {
        var file=dir.resolve("a.png");
        var bytes=Files.readAllBytes(file);
        java.nio.ByteBuffer.wrap(bytes).putInt(16,1000000);
        Files.write(file,bytes);
        assertThrows(IllegalArgumentException.class,()->read(map()));
        var tape=new Tape();
        tape.alloc(4);
        assertThrows(IllegalArgumentException.class,()->tape.alloc(Integer.MAX_VALUE));
    }
}
