"""Rigid-group planning for a future server-driven Native animation backend.

The scene IR already contains evaluated world matrices for every bone. Cubes following the
same matrices in every motion can share one ItemDisplay. This module computes that grouping
and the requested update/LOD policy without spawning entities.
"""

import math
from dataclasses import dataclass

import numpy as np

from inputs import need, num


@dataclass(frozen=True)
class Policy:
    max_entities: int = 64
    update_hz: float = 10.0
    lod_distance: float = 48.0

    @property
    def update_ticks(self):
        return max(1, math.ceil(20.0 / self.update_hz))


def policy(options=None):
    options=options or {}
    need(isinstance(options,dict) and set(options)<={"max_entities","update_hz","lod_distance"},
         "dynamic_native 仅支持 max_entities、update_hz 和 lod_distance")
    entities=num(options.get("max_entities",64))
    need(entities==int(entities) and 1<=entities<=1024,"max_entities 应为 1–1024 的整数")
    hz=num(options.get("update_hz",10))
    need(0<hz<=20,"update_hz 应大于 0 且不超过 20")
    distance=num(options.get("lod_distance",48))
    need(0<distance<=256,"lod_distance 应大于 0 且不超过 256")
    return Policy(int(entities),hz,distance)


def _samples(motions):
    rows=[]
    for motion in motions:
        if motion.period:
            times=np.linspace(0,motion.period,9,endpoint=False)
            pose,visible=motion.sample(times)
            rows.append((pose,visible))
        else:
            pose,visible=motion.sample(np.zeros(1))
            rows.append((pose,visible))
    return rows


def plan(model,motions,options=None):
    """Group cubes whose planted world matrices and visibility agree in every motion."""
    cfg=policy(options)
    samples=_samples(motions)
    groups={}
    for index,cube in enumerate(model.cubes):
        keys=[]
        for pose,visible in samples:
            pose=np.asarray(pose)
            key=np.concatenate((pose[:,cube.bone].reshape(len(pose),12),
                                np.asarray(visible)[:,cube.bone,None].astype(float)),axis=1)
            keys.append(np.round(key,6).tobytes())
        groups.setdefault(tuple(keys),[]).append(index)
    result=[]
    for i,(key,cubes) in enumerate(groups.items()):
        # A group moving anywhere in any motion is dynamic. Static groups can all share one
        # display because their relative positions remain fixed in the same item model.
        moving=False
        for (pose,visible) in samples:
            b=model.cubes[cubes[0]].bone
            sequence=np.asarray(pose)[:,b]
            if len(sequence)>1 and not np.allclose(sequence,sequence[0],atol=1e-6): moving=True
            if not np.all(visible[:,b]): moving=True
        result.append({"id":i,"cubes":cubes,"moving":moving,
                       "bones":sorted({model.cubes[c].bone for c in cubes})})
    moving=sum(group["moving"] for group in result)
    return {
        "groups":result,"entities":len(result),"moving_entities":moving,
        "within_limit":len(result)<=cfg.max_entities,
        "policy":{"max_entities":cfg.max_entities,"update_hz":cfg.update_hz,
                  "update_ticks":cfg.update_ticks,"lod_distance":cfg.lod_distance},
        # Upper bound before display interpolation or a future delta encoder.
        "transform_updates_per_second":moving*cfg.update_hz,
    }
