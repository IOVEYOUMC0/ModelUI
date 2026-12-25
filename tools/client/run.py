"""启动未修改的原版 26.3 客户端，按 JSON 脚本操作、截图、测帧时间。只离线，只用单人世界。"""
import argparse
import gzip
import json
import os
import re
import shutil
import struct
import subprocess
import sys
import time
import uuid
import zipfile
from pathlib import Path

HERE = Path(__file__).resolve().parent
RUNTIME = Path(os.environ.get("MODELUI_RUNTIME", Path.home() / ".modelui/runtime/26.3/runtime.json"))
_JAVA_HOME = os.environ.get("JAVA_HOME") or os.environ.get("MODELUI_JAVA_HOME")
JAVA = Path(_JAVA_HOME or Path.home() / ".jdks/java-25") / "bin" / ("java.exe" if os.name == "nt" else "java")
CRASHES = {0xC0000005, 0xC0000374, 0xC0000409, 0xC000001D}
OPTIONS = {
    'graphicsPreset': '"custom"', 'fullscreen': 'false', 'guiScale': '3', 'maxFps': '260', 'enableVsync': 'false', 'inactivityFpsLimit': '"minimized"',
    'renderDistance': '4', 'simulationDistance': '5', 'fov': '0.0', 'fovEffectScale': '0.0', 'screenEffectScale': '0.0',
    'damageTiltStrength': '0.0', 'bobView': 'false', 'gamma': '0.5', 'renderClouds': '"false"', 'particles': '2',
    'vignette': 'false',  # 暗角亮度逐刻渐变，会让两次截图不一致
    'chunkSectionFadeInTime': '0.0', 'hideSplashTexts': 'true', 'narrator': '0', 'narratorHotkey': 'false',
    'onboardAccessibility': 'false', 'skipMultiplayerWarning': 'true', 'joinedFirstServer': 'true', 'tutorialStep': 'none',
    'pauseOnLostFocus': 'false', 'showAutosaveIndicator': 'false', 'realmsNotifications': 'false', 'sharePresence': '"none"',
    'autoSuggestions': 'false', 'soundCategory_master': '0.0', 'soundCategory_music': '0.0', 'musicToast': '"never"',
    'lang': 'zh_cn',
}
FLOOR = [('bedrock', 1), ('stone', 62), ('grass_block', 1)]  # y = -64 起，草方块顶面在 y = 0

LOG = {
    'shader': r'shader|pipeline|glsl|spir-?v|program',
    'texture': r'texture|sprite|atlas|mipmap|\.png',
    'model': r'model|blockstate|item definition',
    'font': r'font|glyph|codepoint|unihex',
    'pack': r'pack|resource|datapack|dialog|registr',
    'crash': r'crash|exception|fatal|access_violation',
}
NOISE = r'Perflib|system info for Process|missing Services public key|backend forced to|Can.t keep up'  # 与资源包无关，纯原版也有


def nbt(kind, value):
    if kind in 'bhiqfd':
        return struct.pack('>' + kind, value)
    if kind == 's':
        data = value.encode('utf-8')
        return struct.pack('>H', len(data)) + data
    if kind == 'l':
        sub, items = value
        return bytes([IDS[sub]]) + struct.pack('>i', len(items)) + b''.join(nbt(sub, item) for item in items)
    return b''.join(bytes([IDS[tag[0]]]) + nbt('s', name) + nbt(*tag) for name, tag in value.items()) + b'\0'


IDS = {'b': 1, 'h': 2, 'i': 3, 'q': 4, 'f': 5, 'd': 6, 's': 8, 'l': 9, 'c': 10}


def write_nbt(path, value):
    path.parent.mkdir(parents=True, exist_ok=True)
    with gzip.open(path, 'wb') as stream:
        stream.write(b'\x0a\x00\x00' + nbt('c', value))


def create_world(world, version, datapacks):
    number = version['world_version']
    layers = [{'height': ('i', height), 'block': ('s', 'minecraft:' + block)} for block, height in FLOOR]
    settings = {'biome': ('s', 'minecraft:plains'), 'lakes': ('b', 0), 'features': ('b', 0),
                'layers': ('l', ('c', layers)), 'structure_overrides': ('l', ('s', []))}
    noise = lambda name, source: ('c', {'type': ('s', 'minecraft:noise'), 'settings': ('s', name), 'biome_source': ('c', source)})
    dimension = lambda name, generator: ('c', {'type': ('s', name), 'generator': generator})
    # 三个维度齐全才算稳定世界，否则客户端会弹出实验性设置警告。
    dimensions = {
        'minecraft:overworld': dimension('minecraft:overworld', ('c', {'type': ('s', 'minecraft:flat'), 'settings': ('c', settings)})),
        'minecraft:the_nether': dimension('minecraft:the_nether', noise('minecraft:nether', {
            'type': ('s', 'minecraft:multi_noise'), 'preset': ('s', 'minecraft:nether')})),
        'minecraft:the_end': dimension('minecraft:the_end', noise('minecraft:end', {'type': ('s', 'minecraft:the_end')}))}
    names = []
    for source in datapacks:
        target = world / 'datapacks' / source.name
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copytree(source, target) if source.is_dir() else shutil.copy2(source, target)
        names.append('file/' + source.name)
    write_nbt(world / 'level.dat', {'Data': ('c', {
        'DataVersion': ('i', number), 'version': ('i', 19133), 'LevelName': ('s', 'bench'), 'GameType': ('i', 1),
        'Version': ('c', {'Id': ('i', number), 'Name': ('s', version['id']), 'Series': ('s', 'main'), 'Snapshot': ('b', 0)}),
        'allowCommands': ('b', 1), 'initialized': ('b', 1), 'Difficulty': ('b', 0), 'hardcore': ('b', 0),
        'Time': ('q', 0), 'DayTime': ('q', 6000), 'LastPlayed': ('q', int(time.time() * 1000)),
        'DataPacks': ('c', {'Enabled': ('l', ('s', ['vanilla', *names])), 'Disabled': ('l', ('s', []))})})})
    write_nbt(world / 'data/minecraft/world_gen_settings.dat', {'DataVersion': ('i', number), 'data': ('c', {
        'seed': ('q', 0), 'generate_structures': ('b', 0), 'bonus_chest': ('b', 0), 'dimensions': ('c', dimensions)})})


def expand(steps, scope=()):
    """{"for": "t", "in": [...], "steps": [...]} 在这里展开；"${t}" 整串替换保留类型。"""
    def fill(value):
        if isinstance(value, str):
            for name, item in scope:
                if value == '${%s}' % name:
                    return item
                value = value.replace('${%s}' % name, str(item))
            return value
        if isinstance(value, list):
            return [fill(item) for item in value]
        if isinstance(value, dict):
            return {key: fill(item) for key, item in value.items()}
        return value
    result = []
    for step in steps:
        if 'for' in step:
            for item in fill(step['in']):
                result += expand(step['steps'], (*scope, (step['for'], item)))
        else:
            result.append(fill(step))
    return result


def compile_bench(java, classpath, folder):
    folder.mkdir(parents=True, exist_ok=True)
    args = folder / 'classpath.arg'
    args.write_text('-cp "%s"' % classpath.replace('\\', '/'), encoding='utf-8')
    javac = Path(os.environ.get('MODELUI_JAVAC', java.with_name('javac.exe' if os.name == 'nt' else 'javac')))
    done = subprocess.run([str(javac), '-J-Dfile.encoding=UTF-8', '-encoding', 'UTF-8', '-proc:none', '-d', str(folder), '@' + str(args),
                           str(HERE / 'Bench.java')], capture_output=True, text=True, encoding='utf-8', errors='replace', timeout=180)
    if done.returncode:
        raise SystemExit('Bench.java 编译失败：\n' + done.stdout + done.stderr)


def scan(text):
    """日志里的 WARN/ERROR 按类别归组，去掉调用栈，同一原因只留一条并计数。"""
    found, lines = {name: {} for name in LOG}, text.splitlines()
    head = re.compile(r'^\[\d\d:\d\d:\d\d\]')
    for i, line in enumerate(lines):
        severe = re.search(r'/(WARN|ERROR|FATAL)\]', line) or 'Caught error loading resourcepacks' in line
        if not severe or not head.match(line) or re.search(NOISE, line):
            continue
        block = [line.split(']: ', 1)[-1]]
        for extra in lines[i + 1:i + 60]:
            if head.match(extra):
                break
            if extra.strip() and not re.match(r'\s+(at |\.\.\. )', extra):
                block.append(extra)
        kind = next((name for name, pattern in LOG.items() if re.search(pattern, '\n'.join(block), re.I)), None)
        if kind:
            reason = '\n'.join(block[1:]) or block[0]
            entry = found[kind].setdefault(reason, {'text': '\n'.join(block), 'count': 0})
            entry['count'] += 1
    return {name: list(items.values()) for name, items in found.items() if items}


def gpu_state():
    try:
        done = subprocess.run(['nvidia-smi', '--query-gpu=name,driver_version,utilization.gpu,memory.used,clocks.gr,pstate',
                               '--format=csv,noheader'], capture_output=True, text=True, timeout=10)
        return done.stdout.strip()
    except (OSError, subprocess.TimeoutExpired):
        return ''


def launch(args, runtime, version, steps, attempt):
    game = args.output / 'game'
    if game.exists():
        shutil.rmtree(game)
    (game / 'tmp').mkdir(parents=True)
    (game / 'resourcepacks').mkdir()
    names = []
    for index, pack in enumerate(args.pack):
        name = 'bench%d%s' % (index, '' if pack.is_dir() else '.zip')
        target = game / 'resourcepacks' / name
        shutil.copytree(pack, target) if pack.is_dir() else shutil.copy2(pack, target)
        names.append('file/' + name)
    # 缺 version 时客户端按旧版选项升级，会改掉暗角等设置。
    options = {'version': str(version['world_version']), **OPTIONS, 'resourcePacks': json.dumps(['vanilla', *names]), 'incompatibleResourcePacks': '[]', **args.options}
    (game / 'options.txt').write_text(''.join(f'{key}:{value}\n' for key, value in options.items()), encoding='utf-8')
    create_world(game / 'saves/bench', version, args.datapack)
    script = args.output / 'steps.json'
    script.write_text(json.dumps({'steps': steps, 'stop_on_error': args.stop_on_error}, ensure_ascii=False, indent=1), encoding='utf-8')
    (args.output / 'bench.json').unlink(missing_ok=True)
    sockets = Path(os.environ.get('MODELUI_UDS', str(game / 'tmp')))
    sockets.mkdir(parents=True, exist_ok=True)
    command = [
        # 默认 8 页影子区时，shaderc 编译线程约一半的启动会静默退出（0xC0000005）。上限 38 页可避开，见 README。
        str(args.java), '-Xmx2G', '-XX:StackShadowPages=38', f'-Dmodelui.visible={str(args.visible).lower()}', *args.jvm, '--enable-native-access=ALL-UNNAMED', '-Dfile.encoding=UTF-8', '-Dstdout.encoding=UTF-8', '-Dstderr.encoding=UTF-8',
        f'-Djava.io.tmpdir={game / "tmp"}', f'-Djdk.net.unixdomain.tmpdir={sockets}',
        '-XX:ErrorFile=' + str(game / 'hs_err.log'),
        '-cp', str(args.output / 'classes') + os.pathsep + runtime['original_classpath'],
        'Bench', str(script), str(args.output), str(os.getpid()),
        '--username', 'ModelUIBench', '--uuid', str(uuid.uuid3(uuid.NAMESPACE_DNS, 'modelui-bench')), '--accessToken', '0',
        '--version', version['id'], '--gameDir', str(game), '--assetsDir', runtime['assets'], '--assetIndex', runtime['asset_index'],
        '--width', str(args.width), '--height', str(args.height), '--disableMultiplayer', '--offlineDeveloperMode',
        '--graphicsBackend', args.backend.upper(), '--quickPlaySingleplayer', 'bench']
    env = {**os.environ, 'TEMP': str(game / 'tmp'), 'TMP': str(game / 'tmp'),
           'SDL_WINDOW_ACTIVATE_WHEN_SHOWN': '0', 'SDL_WINDOW_ACTIVATE_WHEN_RAISED': '0'}  # 窗口出现时不抢焦点
    log = args.output / 'client.log'
    start = time.monotonic()
    with log.open('wb') as stream:
        # 驱动进程消失时，Bench 会让客户端自行退出。
        process = subprocess.Popen(command, cwd=game, env=env, stdin=subprocess.DEVNULL, stdout=stream, stderr=subprocess.STDOUT,
                                   creationflags=getattr(subprocess, 'CREATE_NO_WINDOW', 0))
        try:
            code = process.wait(timeout=args.timeout)
            reason = ''
        except subprocess.TimeoutExpired:
            code, reason = None, f'超过 {args.timeout} 秒，已结束客户端'
        finally:
            if process.poll() is None:
                process.kill()
                process.wait()
    text = log.read_text(encoding='utf-8', errors='replace')
    bench = args.output / 'bench.json'
    results = json.loads(bench.read_text(encoding='utf-8')) if bench.is_file() else {'finished': False, 'steps': []}
    bench.unlink(missing_ok=True)
    for folder in ('crash-reports',):
        for report in (game / folder).glob('*.txt'):
            shutil.copy2(report, args.output / f'crash-{attempt}.txt')
    if (game / 'hs_err.log').is_file():
        shutil.copy2(game / 'hs_err.log', args.output / f'hs_err-{attempt}.log')
    results.update(attempt=attempt, exit_code=code, seconds=round(time.monotonic() - start, 1), log=scan(text))
    if reason:
        results['error'] = reason
    selected = results.get('environment', {}).get('packs', [])
    results['pack_loaded'] = all(name in selected for name in names) and 'Caught error loading resourcepacks' not in text
    return results


def main():
    sys.stdout.reconfigure(encoding='utf-8')
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--pack', type=Path, action='append', default=[], help='资源包 zip 或目录，可重复；省略则用纯原版')
    parser.add_argument('--script', type=Path, required=True)
    parser.add_argument('--output', type=Path, required=True)
    parser.add_argument('--backend', choices=['opengl', 'vulkan'], default='opengl')
    parser.add_argument('--datapack', type=Path, action='append', default=[])
    parser.add_argument('--width', type=int, default=1280)
    parser.add_argument('--height', type=int, default=720)
    parser.add_argument('--java', type=Path, default=Path(os.environ.get('MODELUI_JAVA', JAVA)))
    parser.add_argument('--jvm', action='append', default=[], help='附加 JVM 参数，写成 --jvm=-Xint，可重复')
    parser.add_argument('--timeout', type=int, default=300, help='每次启动的总时限（秒）')
    parser.add_argument('--retries', type=int, default=3, help='遇到已知的原生崩溃时最多启动几次')
    parser.add_argument('--lenient', action='store_true', help='日志里的警告和错误只报告，不影响返回值')
    parser.add_argument('--keep', action='store_true', help='保留隔离的游戏目录')
    parser.add_argument('--visible', action='store_true', help='在当前桌面显示窗口。默认放在屏幕外且从不激活，不占用鼠标、键盘和焦点')
    args = parser.parse_args()
    args.output = args.output.resolve()
    args.output.mkdir(parents=True, exist_ok=True)
    args.pack = [pack.resolve() for pack in args.pack]
    script = json.loads(args.script.read_text(encoding='utf-8'))
    if isinstance(script, list):
        script = {'steps': script}
    args.datapack = [path.resolve() for path in args.datapack] + [(args.script.parent / path).resolve() for path in script.get('datapacks', [])]
    for path in (*args.pack, *args.datapack):
        if not path.exists():
            raise SystemExit(f'找不到 {path}')
    args.options = {key: value if isinstance(value, str) else json.dumps(value) for key, value in script.get('options', {}).items()}
    args.stop_on_error = bool(script.get('stop_on_error'))
    steps = expand(script['steps'])
    runtime = json.loads(Path(os.environ.get('MODELUI_RUNTIME', RUNTIME)).read_text(encoding='utf-8'))
    with zipfile.ZipFile(runtime['client']) as client:
        version = json.loads(client.read('version.json'))
    compile_bench(args.java, runtime['original_classpath'], args.output / 'classes')
    before = gpu_state()
    for attempt in range(1, args.retries + 1):
        results = launch(args, runtime, version, steps, attempt)
        crashed = not results.get('finished') and (results['exit_code'] or 0) & 0xFFFFFFFF in CRASHES
        if not crashed:
            break
        print(f'第 {attempt} 次启动时客户端原生崩溃（0x{results["exit_code"] & 0xFFFFFFFF:08X}）', flush=True)
    results.update(backend_requested=args.backend, packs=[str(pack) for pack in args.pack], gpu_before=before)
    if not args.keep:
        shutil.rmtree(args.output / 'game', ignore_errors=True)
        shutil.rmtree(args.output / 'classes', ignore_errors=True)
    env = results.get('environment', {})
    print(f'{env.get("version")} {env.get("backend")} | {env.get("gpu")} | {env.get("driver")} | {env.get("width")}x{env.get("height")} GUI {env.get("gui_scale")}')
    for step in results['steps']:
        data = step.get('result', {})
        if 'frame_ms' in data:
            f, g = data['frame_ms'], data['gpu_ms']
            print(f'  {data["name"]}: 帧 均值 {f["mean"]:.3f} p50 {f["p50"]:.3f} p95 {f["p95"]:.3f} p99 {f["p99"]:.3f} ms'
                  + (f' | GPU 均值 {g["mean"]:.3f} p50 {g["p50"]:.3f} p95 {g["p95"]:.3f} ms (n={g["n"]})' if g['n'] else ' | 无 GPU 计时'))
        if not step['ok']:
            print('  失败', json.dumps(step['step'], ensure_ascii=False)[:160], step['error'])
    for kind, entries in results['log'].items():
        for entry in entries[:3]:
            print(f'  日志 {kind} ×{entry["count"]}: ' + ' | '.join(entry['text'].splitlines()[:3])[:300])
    reasons = [results.get('error'), not results['pack_loaded'] and '资源包未生效',
               not results.get('finished') and '客户端提前退出', results.get('finished') and not results.get('ok') and '有步骤失败',
               not args.lenient and results['log'] and '日志里有警告或错误']
    ok = not any(reasons)
    results['passed'] = ok
    (args.output / 'results.json').write_text(json.dumps(results, ensure_ascii=False, indent=2), encoding='utf-8')
    print('通过' if ok else '失败：' + '，'.join(str(reason) for reason in reasons if reason))
    return 0 if ok else 1


if __name__ == '__main__':
    raise SystemExit(main())
