"""Developer-facing renderer backend descriptions.

The compiler and resource-pack builder use these records for validation and reports. They are
plain data so server plugins can consume the same names from models-report.json without Java
dependencies on the renderer.
"""

from copy import deepcopy


_BACKENDS = {
    "ray": {
        "name": "ray", "world": True, "gui": True, "needs_core_shader_for_world": True,
        "animated": True, "emissive_faces": True, "triangles": True,
        "lighting": ["directional", "ambient", "emissive"],
    },
    "mesh": {
        "name": "mesh", "world": True, "gui": False, "needs_core_shader_for_world": True,
        "animated": False, "emissive_faces": True, "triangles": True,
        "lighting": ["directional", "ambient", "emissive"], "outline": True,
        "experimental": True, "requires_subgroup": True,
    },
    "native": {
        "name": "native", "world": True, "gui": False, "needs_core_shader_for_world": False,
        "animated": False, "emissive_faces": False, "triangles": False,
        "lighting": ["directional"], "axis_aligned_boxes": True, "animated_textures": False,
    },
}


def names():
    return tuple(_BACKENDS)


def capabilities(name):
    if name not in _BACKENDS:
        raise ValueError("未知渲染后端 " + str(name))
    return deepcopy(_BACKENDS[name])
