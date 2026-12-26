"""Real OpenGL checks for Mesh lighting/outline and the vanilla Native fallback.

Skipped when tools/bench has no client shader archive or LWJGL runtime. It does not replace
an in-game Minecraft, Sodium or Iris test.
"""

import tempfile
import unittest
from pathlib import Path

import numpy as np
from PIL import Image

from test_extended import cube
from test_render import missing

import encode  # noqa: E402
import gl  # noqa: E402
import make_pack  # noqa: E402
import world  # noqa: E402


def carrier(shape,transform=None):
    vertices=[]
    for element in shape["elements"]:
        lo,hi=element["from"],element["to"]
        for face,bits in (("east",(7,5,4,6)),("south",(3,1,5,7))):
            u,v,U,V=element["faces"][face]["uv"]
            for code,(a,b) in zip(bits,((u,v),(u,V),(U,V),(U,v))):
                pos=np.array([hi[0] if code&4 else lo[0],hi[1] if code&2 else lo[1],hi[2] if code&1 else lo[2]])
                if transform is not None:
                    pos=(transform @ np.array([*pos,1.]))[:3]
                vertices+=gl.vertex(tuple(pos),(0.,0.,0.,1.),(a/16,b/16),(0,10),(240,240),(0,0,1))
    return vertices


@unittest.skipIf(missing(),missing())
class BackendGpuTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.temp=tempfile.TemporaryDirectory(prefix="modelui-backend-gpu-",ignore_cleanup_errors=True)
        cls.addClassCleanup(cls.temp.cleanup)
        work=Path(cls.temp.name); cls.work=work
        for path,source in make_pack.shader_sources(gl.JAR,Path(__file__).resolve().parents[1]/"pack/shaders",False,True):
            target=work/"pack"/path; target.parent.mkdir(parents=True,exist_ok=True); target.write_text(source,"utf8")
        pack=gl.Pack(work/"pack")
        programs={"item":pack.program("item",("ALPHA_CUTOUT 0.1",)),"outline":pack.program("rendertype_outline",())}
        textures={"white":str(work/"white.png")}; Image.new("RGBA",(16,16),(255,)*4).save(work/"white.png")
        light=str(work/"gray.png"); Image.new("RGBA",(16,16),(128,128,128,255)).save(work/"gray.png")
        jobs=[]
        for mode in ("directional","ambient","emissive"):
            model,motion,_=cube("mesh"); options={"backend":"mesh","lighting":mode}
            image,_,space=encode.encode(model,motion,options); p=work/f"{mode}.png"; image.save(p); textures[mode]=str(p)
            assets,_=world.assets(mode,image.size,space,options); shape=next(v for k,v in assets.items() if "models/item" in k)
            vertices,outline=carrier(shape),[]
            if mode=="directional":
                cls.directional_vertices=vertices
            for index in range(0,len(vertices),16):
                pos=vertices[index:index+3]; uv=vertices[index+7:index+9]
                outline+=gl.vertex(pos,(1.,.5,0.,1.),uv)
            blocks=gl.gui_blocks(128,96,0.)
            jobs.append(dict(name=mode,width=128,height=96,draws=[gl.draw(
                "item",vertices,{"Sampler0":mode,"Sampler1":"white","Sampler2":"gray"},blocks,
                attributes=gl.ITEM,depth=True,blend=False,cull=False)],want_depth=True))
            if mode=="directional":
                # Split groups, duplicate roles and interleave faces from different descriptor rectangles.
                lanes = np.array(vertices).reshape(-1, 16)
                for label, ids in (("short", [0,1,2,3]), ("duplicate", [0,1,2,3,4,5,6,6]),
                                   ("mixed", [0,1,2,3,12,13,14,15])):
                    jobs.append(dict(name=label,width=128,height=96,draws=[gl.draw(
                        "item",lanes[ids].ravel().tolist(),{"Sampler0":mode,"Sampler1":"white","Sampler2":"gray"},blocks,
                        attributes=gl.ITEM,depth=True,blend=False,cull=False)],want_depth=True))
                damaged=image.copy()
                code=encode.RASTER_MAGIC<<8|7  # signed -3 bias yields an out-of-range +4 X offset
                for x,y in space["raster"]["blocks"]:
                    damaged.putpixel((x,y),(code&255,code>>8&255,code>>16,255))
                damaged.save(work/"broken.png");textures["broken"]=str(work/"broken.png")
                jobs.append(dict(name="broken",width=128,height=96,draws=[gl.draw(
                    "item",vertices,{"Sampler0":"broken","Sampler1":"white","Sampler2":"gray"},blocks,
                    attributes=gl.ITEM,depth=True,blend=False,cull=False)],want_depth=True))
                jobs.append(dict(name="outline",width=128,height=96,draws=[gl.draw(
                    "outline",outline,{"Sampler0":mode,"Sampler1":"white","Sampler2":"gray"},blocks,
                    attributes=gl.TEXT,depth=True,blend=False,cull=False)],want_depth=True))
        cls.textures=textures
        _,cls.images,_=gl.run(programs,{**textures,"gray":light},jobs,work/"gl")

    def test_incomplete_duplicate_and_mixed_groups(self):
        for label in ("short", "duplicate", "mixed"):
            self.assertEqual(int((self.images[label][..., 3] > 0).sum()), 0, label)

    def test_material_lighting_policies_and_outline(self):
        directional,ambient,emissive,outline=(self.images[n] for n in ("directional","ambient","emissive","outline"))
        for image in (directional,ambient,emissive):
            self.assertGreater(int((image[...,3]>0).sum()),500)
            self.assertGreater(int(image[...,:3].max()),0)
        self.assertLess(int(directional[...,:3].max()),int(ambient[...,:3].max()))
        self.assertLess(int(ambient[...,:3].max()),int(emissive[...,:3].max()))
        self.assertEqual(int((outline[...,3]>0).sum()),int((directional[...,3]>0).sum()))
        self.assertTrue((outline[outline[...,3]>0][:,:3]==(255,127,0)).all())
        self.assertEqual(int((self.images["broken"][...,3]>0).sum()),0,
                         "a signed but malformed carrier must be suppressed, not shown as its tiny proxy")

    def test_native_geometry_uses_the_vanilla_base_path(self):
        model,motion,options=cube("native"); image,_,space=encode.encode(model,motion,options)
        path=self.work/"native.png"; image.save(path); assets,_=world.assets("native",image.size,space,options)
        shape=next(v for k,v in assets.items() if "models/item" in k)
        vertices=[]
        for element in shape["elements"]:
            lo,hi=element["from"],element["to"]; face=element["faces"]["south"]
            u,v,U,V=(x/16 for x in face["uv"])
            for x,y,a,b in ((lo[0],lo[1],u,v),(lo[0],hi[1],u,V),(hi[0],hi[1],U,V),(hi[0],lo[1],U,v)):
                vertices+=gl.vertex((x,y,hi[2]),(1.,1.,1.,1.),(a,b),(0,10),(240,240),(0,0,1))
        program=gl.Pack(self.work/"pack").program("item",("ALPHA_CUTOUT 0.1",))
        draw=gl.draw("item",vertices,{"Sampler0":"native","Sampler1":"white","Sampler2":"white"},
                     gl.gui_blocks(128,96,0.),attributes=gl.ITEM,depth=True,blend=False,cull=False)
        _,images,_=gl.run({"item":program},{**self.textures,"native":str(path)},
                          [dict(name="native",width=128,height=96,draws=[draw],want_depth=True)],self.work/"native-gl")
        self.assertGreater(int((images["native"][...,3]>0).sum()),500)

    def test_standard_modelview_handles_rotation_nonuniform_scale_and_mirror(self):
        def matrix(scale):
            a,b=.47,.31
            rz=np.array([[np.cos(a),-np.sin(a),0,0],[np.sin(a),np.cos(a),0,0],[0,0,1,0],[0,0,0,1]])
            ry=np.array([[np.cos(b),0,np.sin(b),0],[0,1,0,0],[-np.sin(b),0,np.cos(b),0],[0,0,0,1]])
            shift=lambda x,y,z: np.array([[1,0,0,x],[0,1,0,y],[0,0,1,z],[0,0,0,1]],float)
            return shift(64,48,0) @ ry @ rz @ np.diag([*scale,1.]) @ shift(-8,-8,-8)
        model,motion,options=cube("mesh"); image,_,space=encode.encode(model,motion,options)
        assets,_=world.assets("matrix",image.size,space,options); shape=next(v for k,v in assets.items() if "models/item" in k)
        jobs=[]
        for name,scale in (("stretched",(1.3,.65,1.)),("mirrored",(-1.,1.,1.))):
            vertices=carrier(shape,matrix(scale))
            blocks=gl.gui_blocks(128,96,0.)
            jobs.append(dict(name=name,width=128,height=96,draws=[gl.draw(
                "item",vertices,{"Sampler0":"directional","Sampler1":"white","Sampler2":"gray"},blocks,
                attributes=gl.ITEM,depth=True,blend=False,cull=False)],want_depth=True))
        program=gl.Pack(self.work/"pack").program("item",("ALPHA_CUTOUT 0.1",))
        _,images,_=gl.run({"item":program},{**self.textures,"gray":str(self.work/"gray.png")},jobs,self.work/"matrix")
        for name in ("stretched","mirrored"):
            mask=images[name][...,3]>0
            self.assertGreater(int(mask.sum()),500)
            ys,xs=np.where(mask)
            self.assertTrue(35<=xs.mean()<=95 and 25<=ys.mean()<=75)
