"""Stage an exported Blockbench model for ModelUI's offline catalog builder.

This is an integration helper for external plugins. It copies one model, its local textures and an optional
GeckoLib animation sidecar into a model directory, writes the sibling .ui.json, and validates the selected
animations with the same readers used by pack/make_pack.py. It validates encoding before publishing the input files.
"""

from __future__ import annotations

import json
import re
import shutil
from dataclasses import dataclass
from pathlib import Path, PurePosixPath
from tempfile import TemporaryDirectory

import bb
import ir
import encode
import display
import world
import molang
from inputs import need


MAX_ACTIONS = 16


@dataclass(frozen=True)
class Staged:
    model: Path
    settings: Path
    animation_file: Path | None
    primary: str
    animations: tuple[str, ...]
    skipped: tuple[str, ...]
    copied: tuple[Path, ...]
    warnings: tuple[str, ...]


def _destination(output: Path, relative: PurePosixPath) -> Path:
    root = output.resolve()
    target = root / Path(*relative.parts)
    need(target.resolve() == target, f"导入不允许链接重定向：{relative}")
    need(target.is_relative_to(root), f"导入路径越出输出目录：{relative}")
    return target


def _existing(path: Path, data: bytes, force: bool, relative: Path) -> None:
    need(not path.exists() or force or path.read_bytes() == data,
         f"目标已存在且内容不同：{relative}；确认覆盖时加 --force")


def _local_textures(source, doc, model_id):
    textures = doc.get("textures") or []
    need(isinstance(textures, list), "textures 必须为数组")
    root = source.resolve().parent
    found = {}
    for row in textures:
        need(isinstance(row, dict), "textures 的每一项必须为对象")
        try:
            _, path = bb.decode(row, source)
        except (OSError, ValueError):
            # Unused texture slots may contain stale references. bb.load below still
            # rejects a missing texture if a face actually selects it.
            continue
        if path is None:
            continue
        relative = path.resolve().relative_to(root).as_posix()
        scoped = f"textures/{model_id}/{relative}"
        row["relative_path"] = scoped
        row["source"] = scoped
        row.pop("path", None)
        found[scoped] = path.resolve()
    return [(PurePosixPath(name), path) for name, path in sorted(found.items())]


def _clip_names(model) -> list[str]:
    return list(model.clips)


def _primary(requested: str | None, names: list[str]) -> str:
    if requested is not None:
        need(requested == "static" or requested in names,
             f"未找到主动作 {requested}，可选 " + "、".join(names[:12]))
        return requested
    return next((name for name in names if name.lower() == "idle"),
                next((name for name in names if name.lower().endswith(".idle")),
                     names[0] if names else "static"))


def _extensions(primary: str, names: list[str], raw: str | None) -> tuple[list[str], list[str]]:
    if raw is None or not raw.strip():
        return [], []
    if raw.strip().lower() == "all":
        requested = [name for name in names if name != primary]
        selected, skipped = requested[:MAX_ACTIONS - 1], requested[MAX_ACTIONS - 1:]
        return selected, skipped
    requested = [name.strip() for name in raw.split(",")]
    need(requested and all(requested), "--animations 使用逗号分隔的动作名，或使用 all")
    need(len(set(requested)) == len(requested), "--animations 含有重复动作")
    for name in requested:
        need(name in names, f"未找到动作 {name}，可选 " + "、".join(names[:12]))
    selected = [name for name in requested if name != primary]
    need(len(selected) <= MAX_ACTIONS - 1, f"单个模型最多选择 {MAX_ACTIONS} 条动作（含主动作）")
    return selected, []


def stage(source: Path, output: Path, *, model_id: str | None = None, name: str | None = None,
          animation_file: Path | None = None, animation: str | None = None,
          animations: str | None = None, parameters: dict[str, float] | None = None,
          tolerance: float | None = None, window: float | None = None,
          force: bool = False) -> Staged:
    """Validate and copy one external model into ``output`` without publishing a resource pack."""
    source, output = Path(source).resolve(), Path(output).resolve()
    need(source.is_file() and source.suffix.lower() == ".bbmodel", "来源需要 .bbmodel 文件")
    model_id = (model_id or source.stem).lower()
    need(re.fullmatch(r"[a-z0-9_.-]{1,64}", model_id) and model_id not in (".","..") and not model_id.endswith("."), "模型 ID 仅支持 1–64 位小写英文、数字、下划线、短横线和点")
    name = name or source.stem
    need(0 < len(name) <= 24 and not any(ord(char) < 32 or 127 <= ord(char) < 160 for char in name),
         "展示名需为 1–24 字符且不含控制字符")
    if animation_file is not None:
        animation_file = Path(animation_file).resolve()
        need(animation_file.is_file() and animation_file.suffix.lower() == ".json", "动画侧车需要 JSON 文件")
        payload = json.loads(animation_file.read_text("utf-8-sig"))
        need(isinstance(payload, dict) and isinstance(payload.get("animations"), dict) and payload["animations"],
             "动画侧车需要非空 animations 对象")

    output.mkdir(parents=True, exist_ok=True)
    with TemporaryDirectory(dir=output, prefix=".modelui-import-") as temp:
        root = Path(temp)
        staged_model = root / f"{model_id}.bbmodel"
        doc = bb.read_doc(source)
        textures = _local_textures(source, doc, model_id)
        if textures:
            staged_model.write_text(json.dumps(doc, ensure_ascii=False), "utf8")
        else:
            shutil.copy2(source, staged_model)

        copied: dict[PurePosixPath, Path] = {
            PurePosixPath(staged_model.name): staged_model,
        }
        for relative, path in textures:
            target = _destination(root, relative)
            target.parent.mkdir(parents=True, exist_ok=True)
            shutil.copy2(path, target)
            copied[relative] = target
            meta = path.with_name(path.name + ".mcmeta")
            if meta.is_file():
                need(meta.resolve().is_relative_to(source.parent), "纹理元数据越出源目录")
                meta_relative = PurePosixPath(relative.as_posix() + ".mcmeta")
                meta_target = _destination(root, meta_relative)
                shutil.copy2(meta, meta_target)
                copied[meta_relative] = meta_target

        settings = {"id": model_id, "name": name, "file": str(PurePosixPath(f"{model_id}.bbmodel"))}
        if parameters:
            settings["molang"] = {str(key): float(value) for key, value in parameters.items()}
            molang.context(settings)
        if tolerance is not None:
            need(0.002 <= tolerance <= 1, "tolerance 应在 0.002–1 数据单位之间")
            settings["tolerance"] = tolerance
        if window is not None:
            need(0.1 <= window <= 10, "window 应在 0.1–10 秒之间")
            settings["window"] = window
        staged_animation = None
        if animation_file is not None:
            staged_animation = root / f"{model_id}.animations.json"
            shutil.copy2(animation_file, staged_animation)
            copied[PurePosixPath(staged_animation.name)] = staged_animation
            settings["animation_file"] = staged_animation.name

        model = bb.load(staged_model, settings)
        names = _clip_names(model)
        selected_primary = _primary(animation, names)
        extensions, skipped = _extensions(selected_primary, names, animations)
        settings["animation"] = selected_primary
        if extensions:
            settings["animations"] = extensions
        motions = ir.build_motions(model, settings)
        need(motions, "没有生成可用的动作")

        image, _, space = encode.encode(model, motions, settings, display.writer(settings))
        world.assets(model_id, image.size, space, settings)
        ui = root / f"{model_id}.ui.json"
        ui.write_text(json.dumps(settings, ensure_ascii=False, indent=2) + "\n", encoding="utf8")
        copied[PurePosixPath(ui.name)] = ui

        planned = []
        for relative, path in copied.items():
            target = _destination(output, relative)
            _existing(target, path.read_bytes(), force, relative)
            planned.append((relative, path, target))

        final, undo = {}, []
        try:
            for relative, path, target in planned:
                target.parent.mkdir(parents=True, exist_ok=True)
                backup = root / "previous" / relative
                if target.exists():
                    backup.parent.mkdir(parents=True, exist_ok=True)
                    target.replace(backup)
                undo.append((target, backup))
                path.replace(target)
                final[relative] = target
        except BaseException:
            for target, backup in reversed(undo):
                if backup.exists():
                    backup.replace(target)
                else:
                    target.unlink(missing_ok=True)
            raise

        warnings = tuple(dict.fromkeys(model.warnings))
        return Staged(
            final[PurePosixPath(staged_model.name)],
            final[PurePosixPath(ui.name)],
            final.get(PurePosixPath(staged_animation.name)) if staged_animation is not None else None,
            selected_primary,
            tuple(extensions),
            tuple(skipped),
            tuple(final.values()),
            warnings,
        )
