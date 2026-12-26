"""Rigid-group planning for a future server-driven Native animation backend.

The scene IR already contains evaluated world matrices for every bone. Cubes following the
same motion up to a fixed bind transform can share one ItemDisplay. This module computes that grouping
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


def _samples(motion):
    """Include one-sided limits. Refine curved intervals to a bounded affine error."""
    if not motion.period:
        return motion.sample(np.zeros(1))
    events = np.asarray([0., motion.period, *motion.knots, *motion.breaks])
    times = np.unique(np.clip(np.r_[events, events - 1e-7, events + 1e-7,
                                    np.linspace(0, motion.period, min(4097, max(17, math.ceil(motion.period*4)+1)))],
                              0., motion.period))
    for _ in range(8):
        p, v = motion.sample(times)
        mid = (times[1:] + times[:-1]) / 2
        q, w = motion.sample(mid)
        err = np.max(np.abs(q - (p[:-1] + p[1:]) / 2), axis=(1, 2, 3))
        split = (err > 1e-5) | ((v[:-1] != w) | (v[1:] != w)).any(axis=1)
        split &= np.diff(times) > 1e-6
        if not split.any():
            return p, v
        times = np.sort(np.r_[times, mid[split]])
        need(len(times)*v.shape[1] <= 1_000_000, "动态 Native 采样超过预算，请拆分动作")
    return motion.sample(times)


def plan(model, motions, options=None):
    """Normalize against one bind pose across ALL clips. A constant right factor can be baked."""
    cfg = policy(options)
    poses, visibility = zip(*(_samples(m) for m in motions))
    pose, visible = np.concatenate(poses), np.concatenate(visibility)
    need(np.isfinite(pose).all(), "动态 Native 变换必须为有限数")
    groups = {}
    for b in sorted({cube.bone for cube in model.cubes}):
        shown = visible[:, b]
        if not shown.any():
            continue
        track = np.broadcast_to(np.eye(4), (int(shown.sum()), 4, 4)).copy()
        track[:, :3] = pose[shown, b]
        axes = track[:, :3, :3]
        lengths = np.linalg.norm(axes, axis=1)
        need(np.all(np.linalg.det(axes) > 1e-9), "动态 Native 不支持负行列式或退化缩放")
        normal = axes / lengths[:, None, :]
        need(np.allclose(normal.transpose(0, 2, 1) @ normal, np.eye(3), atol=1e-6, rtol=0),
             "动态 Native 不能精确烘焙剪切")
        relative = track @ np.linalg.inv(track[0])
        moving = not shown.all() or not np.allclose(relative, np.eye(4), atol=1e-7, rtol=0)
        key = (shown.tobytes(), (np.round(relative, 7) + 0.).tobytes()) if moving else None
        group = groups.setdefault(key, dict(id=len(groups), cubes=[], bones=[], moving=moving))
        group["bones"].append(b)
    result = list(groups.values())
    by_bone = {b: g for g in result for b in g["bones"]}
    for i, cube in enumerate(model.cubes):
        if cube.bone in by_bone:
            by_bone[cube.bone]["cubes"].append(i)
    moving = sum(group["moving"] for group in result)
    actual = 20 / cfg.update_ticks
    return {
        "groups": result, "entities": len(result), "moving_entities": moving,
        "within_limit": len(result) <= cfg.max_entities,
        "policy": {"max_entities": cfg.max_entities, "update_hz": cfg.update_hz, "actual_hz": actual,
                   "update_ticks": cfg.update_ticks, "lod_distance": cfg.lod_distance},
        "transform_updates_per_second": moving * actual,
    }
