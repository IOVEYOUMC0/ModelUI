"""Stage an external .bbmodel and optional GeckoLib sidecar for the ModelUI pack builder."""

import argparse
import math
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT / "pack"))

from external import stage  # noqa: E402


def main() -> int:
    parser = argparse.ArgumentParser(
        description="Copy and validate an external model under a ModelUI project's models directory.")
    parser.add_argument("source", type=Path, help="external .bbmodel exported by another plugin")
    parser.add_argument("--id", dest="model_id", help="ModelUI catalog ID; defaults to the source filename")
    parser.add_argument("--name", help="display name; defaults to the source filename")
    parser.add_argument("--animation-file", type=Path, help="GeckoLib-compatible animation JSON sidecar")
    parser.add_argument("--animation", help="primary animation; defaults to idle or the first animation")
    parser.add_argument("--animations", help="additional comma-separated animations, or 'all' up to 16 total")
    parser.add_argument("--parameter", action="append", default=[], metavar="QUERY=VALUE",
                        help="fixed Molang value baked into this variant; bare names become query.<name>")
    parser.add_argument("--tolerance", type=float, help="pose error target in data units, 0.002 through 1")
    parser.add_argument("--window", type=float, help="animation sampling window in seconds, 0.1 through 10")
    parser.add_argument("--output", type=Path, default=ROOT / "models", help="destination directory")
    parser.add_argument("--force", action="store_true", help="replace different files already at the destination")
    args = parser.parse_args()
    try:
        parameters = {}
        for raw in args.parameter:
            key, separator, value = raw.partition("=")
            if not separator or not key.strip():
                raise ValueError("--parameter 需要 QUERY=VALUE")
            key = key.strip()
            if "." not in key:
                key = "query." + key
            number = float(value)
            if not math.isfinite(number):
                raise ValueError("Molang 参数必须是有限数值")
            parameters[key] = number
        result = stage(
            args.source,
            args.output,
            model_id=args.model_id,
            name=args.name,
            animation_file=args.animation_file,
            animation=args.animation,
            animations=args.animations,
            parameters=parameters,
            tolerance=args.tolerance,
            window=args.window,
            force=args.force,
        )
    except (OSError, ValueError, KeyError, TypeError) as error:
        parser.exit(1, f"无法导入：{error}\n")

    print(f"模型  {result.model}")
    print(f"配置  {result.settings}")
    print("动作  " + "、".join((result.primary, *result.animations)))
    if result.skipped:
        print("超出 16 条而未选择  " + "、".join(result.skipped))
    for warning in result.warnings:
        print("提示  " + warning)
    print("下一步：python -X utf8 pack/make_pack.py")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
