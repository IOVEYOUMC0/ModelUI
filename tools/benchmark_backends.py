"""CPU build-time and resource-size comparison for Ray, Mesh and Native.

This deliberately does not report GPU time. Use tools/client/measure.py on the actual client for
frame time. The synthetic scene is deterministic so data-size and build-time claims are repeatable.
"""

import argparse
import json
import statistics
import sys
import time
from pathlib import Path

import numpy as np
from PIL import Image

ROOT=Path(__file__).resolve().parents[1]
sys.path.insert(0,str(ROOT/"pack"))

import encode  # noqa: E402
import ir  # noqa: E402
import make_pack  # noqa: E402
import world  # noqa: E402


def sample(cubes=24):
    rng=np.random.default_rng(20261225)
    pixels=rng.integers(0,256,(32,32,4),dtype=np.uint8)
    pixels[...,3]=255
    faces=[ir.Face(0,(0,0,32,32)) for _ in range(6)]
    boxes=[]
    for i in range(cubes):
        x,y,z=(i%6)*4,(i//6%3)*4+2,i//18*4
        boxes.append(ir.Cube(f"c{i}",0,(x,y,z),(x+3,y+3,z+3),(0,0,0),(0,0,0),faces))
    return ir.Model(bones=[ir.Bone("root")],cubes=boxes,textures=[ir.Texture(Image.fromarray(pixels,"RGBA"))])


def run(cubes,repeats):
    rows=[]
    for backend in ("ray","mesh","native"):
        options={} if backend=="ray" else {"backend":backend}
        samples=[]
        image=report=space=None
        for _ in range(repeats+1):
            model=sample(cubes)
            motions=ir.build_motions(model,options)
            start=time.perf_counter()
            image,report,space=encode.encode(model,motions,options)
            samples.append((time.perf_counter()-start)*1000)
        samples=samples[1:]
        png=make_pack.png(image)
        asset_bytes=0
        if backend in ("mesh","native"):
            assets,_=world.assets("sample",image.size,space,options)
            asset_bytes=len(json.dumps(assets,separators=(",",":")).encode())
        rows.append({
            "backend":backend,"seconds_median":round(statistics.median(samples),3),
            "data_png_bytes":len(png),"decoded_rgba_bytes":image.width*image.height*4,
            "size":[image.width,image.height],"asset_json_bytes":asset_bytes,
            "primitives":report["primitives"],"instances":report["instances"],
            "raster_faces":report["raster_faces"],
            "native_elements":report.get("native_elements",0),
        })
    # A static vanilla reference contains only one compact cube model and the original texture.
    model=sample(cubes)
    original=make_pack.png(model.textures[0].image)
    vanilla_elements=[{
        "from":[float(i%6*4),float((i//6%3)*4),float(i//18*4)],
        "to":[float(i%6*4+3),float((i//6%3)*4+3),float(i//18*4+3)],
        "faces":{name:{"uv":[0,0,16,16],"texture":"#0"} for name in
                 ("east","west","up","down","south","north")},
    } for i in range(cubes)]
    vanilla=json.dumps({"textures":{"0":"sample"},"elements":vanilla_elements},separators=(",",":")).encode()
    rows.append({"backend":"vanilla-static","seconds_median":None,"data_png_bytes":len(original),
                 "decoded_rgba_bytes":32*32*4,"size":[32,32],"asset_json_bytes":len(vanilla),
                 "primitives":cubes*6,"instances":None,"raster_faces":0,"native_elements":cubes})
    return {"cubes":cubes,"repeats":repeats,"backends":rows}


def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--cubes",type=int,default=24)
    parser.add_argument("--repeats",type=int,default=5)
    parser.add_argument("--json",action="store_true")
    args=parser.parse_args()
    if not 1<=args.cubes<=500 or not 1<=args.repeats<=50:
        parser.error("cubes 需要 1–500，repeats 需要 1–50")
    result=run(args.cubes,args.repeats)
    if args.json:
        print(json.dumps(result,ensure_ascii=False,indent=2))
        return
    print("backend          median ms    PNG B   decoded B   geometry JSON B")
    for row in result["backends"]:
        median="-" if row["seconds_median"] is None else f"{row['seconds_median']:.3f}"
        print(f"{row['backend']:16} {median:>9} {row['data_png_bytes']:8} {row['decoded_rgba_bytes']:11} {row['asset_json_bytes']:15}")


if __name__=="__main__":
    main()
