"""Offline checks for the source checkout. Starts no server or game client."""

import argparse
import io
import os
import sys
import time
import unittest
from concurrent.futures import ProcessPoolExecutor, as_completed
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
TESTS = ROOT / "tests"
CHUNK = 8       # Tests per job, for classes which share no expensive setup
sys.path[:0] = [str(ROOT / "pack"), str(ROOT / "tools"), str(TESTS)]
sys.dont_write_bytecode = True

from make_pack import ARTIFACTS, validate_artifacts  # noqa: E402

INSTALLED = {
    "plugins/ModelUILab.jar": "plugin/ModelUILab.jar",
    "plugins/ModelUILab/models.tsv": "models.tsv",
    "plugins/ModelUILab/ModelUI-Lab-module.zip": "ModelUI-Lab-module.zip",
    "resourcepacks/ModelUI-Lab.zip": "ModelUI-Lab.zip",
}


def cases(suite):
    for item in suite:
        if isinstance(item, unittest.TestSuite):
            yield from cases(item)
        else:
            yield item


def jobs():
    """Test ids in groups for the worker processes, and the modules which cannot be imported."""
    groups, broken = {}, []
    for case in cases(unittest.TestLoader().discover(str(TESTS))):
        if type(case).__module__ == "unittest.loader":
            broken.append(case)
        else:
            groups.setdefault(type(case), []).append(case.id())
    out = []
    for kind, ids in groups.items():
        shared = kind.setUpClass.__func__ is not unittest.TestCase.setUpClass.__func__
        size = len(ids) if shared else CHUNK
        out += [(shared, ids[i : i + size]) for i in range(0, len(ids), size)]
    # Classes with their own setup take longest, so they start first.
    return [ids for shared, ids in sorted(out, key=lambda job: not job[0])], broken


def run(ids):
    clock = time.perf_counter()
    stream = io.StringIO()
    result = unittest.TextTestRunner(stream, buffer=True).run(unittest.defaultTestLoader.loadTestsFromNames(ids))
    problems = [(str(test), trace) for test, trace in result.failures + result.errors]
    problems += [(str(test), "预期失败却通过") for test in result.unexpectedSuccesses]
    return result.testsRun, problems, [(str(test), reason) for test, reason in result.skipped], time.perf_counter() - clock


def run_tests(workers):
    """Returns the number of tests, the problems and the skipped tests."""
    todo, broken = jobs()
    total, skipped = 0, []
    problems = [(str(case), str(getattr(case, "_exception", "无法导入"))) for case in broken]
    with ProcessPoolExecutor(workers) as pool:
        running = {pool.submit(run, ids): ids for ids in todo}
        for job in as_completed(running):
            count, bad, left, seconds = job.result()
            total, problems, skipped = total + count, problems + bad, skipped + left
            name = running[job][0].rsplit(".", 1)[0]
            print(f"{'失败' if bad else '跳过' if left and len(left) >= count else '通过'}  {name}  {len(running[job])} 项  {seconds:.1f} s", flush=True)
    return total, problems, skipped


def check_artifacts():
    """None when the published files are valid, else why they were not checked."""
    lost = [name for name in ARTIFACTS if not (ROOT / name).is_file()]
    if lost:
        return "根目录没有整套制品，缺少 " + "、".join(lost) + "。先运行 build-resource-pack.cmd"
    validate_artifacts(ROOT)
    return None


def check_installed(folders):
    """Copies in a server or client folder must equal the files of this checkout."""
    for folder in folders:
        found = [name for name in INSTALLED if (folder / name).is_file()]
        if not found:
            raise ValueError(f"{folder} 里没有 " + "、".join(INSTALLED))
        for name in found:
            if (folder / name).read_bytes() != (ROOT / INSTALLED[name]).read_bytes():
                raise ValueError(f"{folder / name} 与本目录的 {INSTALLED[name]} 不一致")
            print("一致 ", folder / name)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--jobs", type=int, default=min(8, os.cpu_count() or 1), help="并行进程数")
    parser.add_argument("--strict", action="store_true", help="有任何跳过项也算失败")
    parser.add_argument("--installed", type=Path, nargs="+", metavar="目录", help="另外核对服务端或客户端目录里的已安装副本")
    args = parser.parse_args()
    # One thread per process. The workers inherit this.
    os.environ.update(OPENBLAS_NUM_THREADS="1", PYTHONDONTWRITEBYTECODE="1", PYTHONUTF8="1")
    clock = time.perf_counter()
    total, problems, skipped = run_tests(max(1, args.jobs))
    for name, check in (("制品", check_artifacts), ("已安装副本", lambda: check_installed(args.installed or []))):
        try:
            reason = check()
        except Exception as error:      # Any broken file is a finding, not a crash of this script
            problems.append((name, f"{type(error).__name__}  {error}"))
            continue
        if reason:
            skipped.append((name, reason))
    skipped.append(("Java 测试", "由 composer/build.ps1 和 plugin/build.ps1 编译时执行，这里不运行"))
    for name, trace in problems:
        print(f"\n失败  {name}\n{trace.rstrip()}")
    print()
    reasons = {}
    for name, reason in skipped:
        reasons.setdefault(reason, []).append(name)
    for reason, names in reasons.items():
        print(f"未检查  {names[0]}{f' 等 {len(names)} 项' if len(names) > 1 else ''}  {reason}")
    print(f"{total} 项测试，{len(problems)} 个问题，{len(skipped)} 项未检查，{time.perf_counter() - clock:.0f} 秒")
    if problems or not total or args.strict and skipped:
        raise SystemExit(1)


if __name__ == "__main__":
    main()
