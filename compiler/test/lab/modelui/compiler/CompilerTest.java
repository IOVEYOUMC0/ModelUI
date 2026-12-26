package lab.modelui.compiler;

import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import static lab.modelui.compiler.Data.*;

public final class CompilerTest {
    public static void main(String[] args) throws Exception {
        var budget=new Budget(Duration.ofSeconds(90),256L<<20);
        var inputs=new Inputs(Path.of("."),budget);
        var options=map("animation","static","backend","native");
        Scene scene=new ModelReader(inputs,inputs.local(inputs.root,"examples/lantern.bbmodel"),options).load();
        var nativeModel=NativeModel.compile("lantern",scene,options,budget);
        require(scene.boxes.size()==38 && rows(nativeModel.model(),"elements").size()==38,"Lost Native cubes");
        require(!json(nativeModel.model()).contains("tintindex"),"Unexpected shader dependency");
        for(String backend:List.of("mesh","native","ray")) {
            options.put("backend",backend);
            var product=new RayTile(scene,options,budget).compile("lantern");
            require((product.image().getRGB(2,0)>>16&255)==5,"Bad tile version");
            require(rows(product.model(),"elements").size()==(backend.equals("native")?38:backend.equals("mesh")?228:1),"Bad carrier");
        }
        for(String file:List.of("examples/lantern.bbmodel","examples/manta.bbmodel","pack/courier.json")) {
            Scene model=new ModelReader(inputs,inputs.local(inputs.root,file),map()).load();
            var result=new RayTile(model,map(),budget).compile("test");
            System.out.println(file+" "+result.report().get("pose")+" "+result.report().get("instances"));
            require(get(sub(result.report(),"pose"),"max_error",100)<.05,"Pose tolerance");
        }
        Path bedrock=Files.createTempDirectory(Path.of("build"),"java-bedrock-");
        var pixels=new java.awt.image.BufferedImage(16,16,java.awt.image.BufferedImage.TYPE_INT_ARGB);
        javax.imageio.ImageIO.write(pixels,"png",bedrock.resolve("pet.png").toFile());
        Files.writeString(bedrock.resolve("pet.geo.json"),
                "{\"format_version\":\"1.12.0\",\"minecraft:geometry\":[{\"description\":"
                        +"{\"identifier\":\"geometry.pet\",\"texture_width\":16,\"texture_height\":16},\"bones\":["
                        +"{\"name\":\"tail\",\"parent\":\"body\",\"pivot\":[2,1,0]},{\"name\":\"body\","
                        +"\"pivot\":[0,0,0],\"cubes\":[{\"origin\":[1,0,0],\"size\":[2,3,4],\"uv\":[0,0]}]}]}]}",
                java.nio.charset.StandardCharsets.UTF_8);
        Files.writeString(bedrock.resolve("pet.animation.json"),
                "{\"animations\":{\"animation.pet.idle\":{\"loop\":\"hold_on_last_frame\","
                        +"\"bones\":{\"tail\":{\"rotation\":{\"0\":[0,0,0],\"1\":[90,0,0]}}}}}}",
                java.nio.charset.StandardCharsets.UTF_8);
        var bedrockInput=new Inputs(bedrock,budget);
        var pet=new ModelReader(bedrockInput,bedrockInput.local(bedrock,"pet.geo.json"),map()).load();
        require(pet.boxes.size()==1 && pet.bones.size()==2 && pet.bones.getFirst().name().equals("body"),
                "Bedrock hierarchy");
        require(Math.abs(pet.boxes.getFirst().centre()[0]+2)<1e-9,"Bedrock X mirror");
        var petClips=Animation.select(pet,map("animation","animation.pet.idle"));
        require(petClips.size()==1 && petClips.getFirst().mode.equals("hold") && petClips.getFirst().length==1,
                "GeckoLib sidecar");
        require(Math.abs(Molang.compile("v.a*math.sin(q.anim_time*90)",map("a",3)).at(1)-3)<1e-7,"Molang");
        try { inputs.local(inputs.root,"../outside.png"); throw new AssertionError(); }
        catch(IllegalArgumentException expected) { }
        budget.cancel();
        try { budget.check(); throw new AssertionError(); }
        catch(java.util.concurrent.CancellationException expected) { }
        System.out.println("Java model reader, Native, animation and cancellation checks passed");
    }
}
