"""Shared limits and local input conventions for the offline model readers."""

import json
from contextvars import ContextVar

input_digest = ContextVar("input_digest", default=None)


def read_bytes(path):
    data = path.read_bytes()
    digest = input_digest.get()
    if digest is not None:
        digest.update(len(data).to_bytes(8, "big"))
        digest.update(data)
    return data

import math


def need(q, msg):
    if not q:
        raise ValueError(msg)


def num(x):
    try:
        v = float(x)
    except (ValueError, TypeError, OverflowError):
        raise ValueError("只支持数值，无法解析表达式 " + str(x)[:60]) from None
    need(math.isfinite(v) and abs(v) < 1e6, "数值超出范围")
    return v


def vec(a):
    need(isinstance(a, (list, tuple)) and len(a) == 3, "需要 XYZ 数组")
    return tuple(map(num, a))


def read_doc(file):
    need(file.stat().st_size < 32 * 1024 * 1024, "单个工程不可超过 32 MiB")
    doc = json.loads(read_bytes(file).decode("utf-8-sig"))
    need(isinstance(doc, dict), f"{file.name} 需要 JSON 对象")
    return doc


def is_geo(path):
    return path.name.lower().endswith(".geo.json")


def model_stem(path):
    return path.name[: -len(".geo.json")] if is_geo(path) else path.stem


def local_file(model, relative, suffix):
    """Resolve a sibling or descendant, excluding absolute paths and symlink escapes."""
    if not isinstance(relative, str) or not relative or ":" in relative or relative.startswith(("/", "\\")):
        return None
    root = model.resolve().parent
    path = (root / relative).resolve()
    if path.suffix.lower() == suffix and path.is_relative_to(root) and path.is_file():
        return path
    return None
