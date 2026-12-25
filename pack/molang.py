"""Bounded Molang expressions, evaluated over numpy arrays of times. No loops, scripts or entity queries."""

import re
from dataclasses import dataclass
from hashlib import blake2b

import numpy as np

from inputs import need, num

NUMBER = r"(?:\d+(?:\.\d*)?|\.\d+)(?:e[+-]?\d+)?"
IDENT = r"[a-z_]\w*(?:\.[a-z_]\w*)*"
TOKEN = re.compile(rf"{NUMBER}|{IDENT}|&&|\|\||\?\?|==|!=|<=|>=|\S", re.ASCII)
CLOCKS = {"query.anim_time", "query.life_time", "query.time_stamp"}
ALIASES = {"q": "query", "v": "variable", "t": "temp", "c": "context"}
CONSTANTS = {"true": 1.0, "false": 0.0, "math.pi": np.pi, "query.delta_time": 0.05}
DICE = 64  # Upper bound of die_roll counts


def _finite(x):
    # NaN marks a failed sample. It spreads through every operator except an untaken branch.
    x = np.asarray(x, float)
    ok = np.abs(x) < 1e6
    return x if ok.all() else np.where(ok, x, np.nan)


def _known(fn):
    return lambda a, b: np.where(np.isnan(a) | np.isnan(b), np.nan, fn(a, b))


OPS = {
    "??": (0, None), "||": (1, None), "&&": (2, None),
    "==": (3, _known(np.equal)), "!=": (3, _known(np.not_equal)),
    "<": (4, _known(np.less)), ">": (4, _known(np.greater)),
    "<=": (4, _known(np.less_equal)), ">=": (4, _known(np.greater_equal)),
    "+": (5, np.add), "-": (5, np.subtract),
    "*": (6, np.multiply), "/": (6, np.divide), "%": (6, np.fmod),
}


def _bounce(x):
    k = 7.5625
    return np.select(
        [x < 1 / 2.75, x < 2 / 2.75, x < 2.5 / 2.75],
        [k * x * x, k * (x - 1.5 / 2.75) ** 2 + .75, k * (x - 2.25 / 2.75) ** 2 + .9375],
        k * (x - 2.625 / 2.75) ** 2 + .984375)


def _back(x, c=1.70158):
    return ((c + 1) * x - c) * x * x


def _elastic(x, turn=3.0):
    inner = -(2.0 ** (10 * x - 10)) * np.sin((x * 10 - 10.75) * 2 * np.pi / turn)
    return np.where((x == 0) | (x == 1), x, inner)


def _curves():
    """math.ease_* from easings.net, the set used by Bedrock and Blockbench."""
    base = {name: (lambda x, p=p: x ** p) for name, p in (("quad", 2), ("cubic", 3), ("quart", 4), ("quint", 5))}
    base |= {"sine": lambda x: 1 - np.cos(x * np.pi / 2), "circ": lambda x: 1 - np.sqrt(1 - x * x),
             "expo": lambda x: np.where(x == 0, 0, 2.0 ** (10 * x - 10)),
             "back": _back, "elastic": _elastic, "bounce": lambda x: 1 - _bounce(1 - x)}
    half = dict(base, back=lambda x: _back(x, 1.70158 * 1.525))
    for name, fn in base.items():
        mid = half[name]
        for kind, curve in (
            ("in", fn), ("out", lambda x, fn=fn: 1 - fn(1 - x)),
            ("in_out", lambda x, fn=mid: np.where(x < .5, fn(2 * x) / 2, 1 - fn(2 - 2 * x) / 2)),
        ):
            yield f"ease_{kind}_{name}", (3, lambda a, b, x, curve=curve: a + (b - a) * curve(x))


FUNCTIONS = {
    "sin": (1, lambda x: np.sin(np.radians(x))),
    "cos": (1, lambda x: np.cos(np.radians(x))),
    "asin": (1, lambda x: np.degrees(np.arcsin(x))),
    "acos": (1, lambda x: np.degrees(np.arccos(x))),
    "atan": (1, lambda x: np.degrees(np.arctan(x))),
    "atan2": (2, lambda y, x: np.degrees(np.arctan2(y, x))),
    "abs": (1, np.abs), "sqrt": (1, np.sqrt), "exp": (1, np.exp), "ln": (1, np.log),
    "floor": (1, np.floor), "ceil": (1, np.ceil), "trunc": (1, np.trunc),
    "round": (1, lambda x: np.floor(x + 0.5)),
    "sign": (1, np.sign), "copy_sign": (2, lambda x, s: np.abs(x) * np.sign(s)),
    "min": (2, np.minimum), "max": (2, np.maximum), "mod": (2, np.fmod), "pow": (2, np.power),
    "clamp": (3, lambda x, lo, hi: np.maximum(lo, np.minimum(x, hi))),
    "lerp": (3, lambda a, b, t: a + (b - a) * t),
    "inverse_lerp": (3, lambda a, b, x: (x - a) / (b - a)),
    "lerprotate": (3, lambda a, b, t: a + ((b - a + 180) % 360 - 180) * t),
    "min_angle": (1, lambda x: (x + 180) % 360 - 180),
    "hermite_blend": (1, lambda t: (3 - 2 * t) * t * t),
    **dict(_curves()),
}
RANDOM = {
    "random": (2, lambda u, lo, hi: lo + (hi - lo) * u[0]),
    "random_integer": (2, lambda u, lo, hi: np.floor(u[0] * (np.floor(hi) - np.ceil(lo) + 1)) + np.ceil(lo)),
    "die_roll": (3, lambda u, n, lo, hi: sum((k < n) * (lo + (hi - lo) * v) for k, v in enumerate(u))),
    "die_roll_integer": (3, lambda u, n, lo, hi: sum(
        (k < n) * (np.floor(v * (np.floor(hi) - np.ceil(lo) + 1)) + np.ceil(lo)) for k, v in enumerate(u))),
}


def canonical(name):
    prefix, dot, suffix = name.lower().partition(".")
    return ALIASES.get(prefix, prefix) + dot + suffix


def context(options):
    values = options.get("molang", {})
    need(isinstance(values, dict) and len(values) <= 256, "molang 需要不超过 256 个数值参数")
    result = {"#seed": int(num(options.get("seed", 0)))}
    for raw, value in values.items():
        name = canonical(raw)
        need(re.fullmatch(IDENT, name, re.ASCII) and "." in name and
             name.split(".")[0] not in ("temp", "math") and name not in CLOCKS and name not in result,
             f"molang 参数名无效或重复 {raw}")
        result[name] = num(value)
    return result


def evaluate(node, env):
    if isinstance(node, float):
        return node
    if isinstance(node, str):
        return env[node]
    if isinstance(node, Expression):
        # A variable written by an earlier channel. The cache keeps reuse linear.
        key = id(node)
        if key not in env:
            env[key] = node.run(env["query.anim_time"], env["query.life_time"], env)
        return env[key]
    op, *args = node
    first = evaluate(args[0], env)
    if op == "?":
        yes, no = evaluate(args[1], env), evaluate(args[2], env)
        return np.where(np.isnan(first), np.nan, np.where(first, yes, no))
    if op in ("||", "&&"):
        second = evaluate(args[1], env)
        second = np.where(np.isnan(second), np.nan, np.not_equal(second, 0))
        taken = np.where(first, 1.0, second) if op == "||" else np.where(np.equal(first, 0), 0.0, second)
        return np.where(np.isnan(first), np.nan, taken)
    return _finite(op(first, *(evaluate(arg, env) for arg in args[1:])))


@dataclass(frozen=True, eq=False)
class Expression:
    assignments: tuple
    value: object
    timed: bool

    def run(self, t, life, cache=None):
        env = {"query.anim_time": t, "query.life_time": life, "query.time_stamp": np.floor(life * 20 + 1e-6)}
        if cache:
            env.update((k, v) for k, v in cache.items() if isinstance(k, int))
        for name, node in self.assignments:
            env[name] = evaluate(node, env)
        result = evaluate(self.value, env)
        if cache is not None:
            cache.update((k, v) for k, v in env.items() if isinstance(k, int))
        return result

    def at(self, t, life=None):
        """Array in, array out with NaN for failed samples. A scalar raises instead."""
        x = np.atleast_1d(np.asarray(t, float))
        life = x if life is None else np.atleast_1d(np.asarray(life, float))
        try:
            with np.errstate(all="ignore"):
                result = np.broadcast_to(np.asarray(self.run(x, life), float), x.shape)
        except RecursionError:
            raise ValueError("表达式引用的变量嵌套过深") from None
        if np.ndim(t):
            return result
        need(np.isfinite(result[0]), "数值超出范围")
        return float(result[0])

    def scaled(self, gain):
        return Expression(self.assignments, (np.multiply, self.value, float(gain)), self.timed)


def negated(value):
    return value.scaled(-1) if isinstance(value, Expression) else -value


class Parser:
    def __init__(self, source, params, shared=None, notes=None):
        need(len(source) <= 1024, "表达式过长")
        tokens = TOKEN.findall(source.lower())
        need(0 < len(tokens) <= 192, "表达式为空或过长")
        self.tokens = tokens + ["", ""]
        self.pos = 0
        self.source, self.params = source, params
        self.shared = {} if shared is None else shared
        self.notes = [] if notes is None else notes
        self.locals = set()
        self.timed = False
        self.rolls = 0

    def take(self, token):
        if self.tokens[self.pos] != token:
            return False
        self.pos += 1
        return True

    def note(self, text):
        if text not in self.notes:
            self.notes.append(text)

    def parse(self):
        assignments = []
        while self.tokens[self.pos + 1] == "=":
            name = canonical(self.tokens[self.pos])
            need(re.fullmatch(r"(temp|variable)\.\w+", name), "仅支持局部赋值")
            self.pos += 2
            assignments.append((name, self.expr()))
            self.locals.add(name)
            if not self.take(";"):
                need(not self.tokens[self.pos], "赋值后需要分号和返回值")
                return self.finish(assignments, name)
            if not self.tokens[self.pos]:
                return self.finish(assignments, 0.0)
        self.take("return")
        result = self.expr()
        self.take(";")
        need(not self.tokens[self.pos], "表达式末尾有多余内容")
        return self.finish(assignments, result)

    def finish(self, assignments, value):
        steps = tuple(assignments)
        for name in dict.fromkeys(name for name, _ in steps if name.startswith("variable.")):
            if name in self.shared:
                self.note(f"{name} 有多处赋值，后续通道按最近一次声明取值")
            need(name in self.shared or len(self.shared) < 256, "共享变量过多")
            self.shared[name] = Expression(steps, name, self.timed)
        return Expression(steps, value, self.timed)

    def dice(self):
        # Deterministic per expression and call site, so every build samples the same value.
        self.note("math.random 类函数按固定种子取定值")
        text = f"{self.params.get('#seed', 0)}:{self.source}:{self.rolls}"
        self.rolls += 1
        need(self.rolls <= 16, "随机函数过多")
        words = b"".join(blake2b(f"{text}:{i}".encode()).digest() for i in range(DICE // 16))
        return np.frombuffer(words, "<u4") / 2**32

    def call(self, name, depth):
        need(name in FUNCTIONS or name in RANDOM, f"不支持函数 math.{name}")
        count, fn = FUNCTIONS.get(name) or RANDOM[name]
        args = [self.expr(0, depth + 1)]
        while self.take(","):
            args.append(self.expr(0, depth + 1))
        need(self.take(")") and len(args) == count, f"math.{name} 参数不正确")
        if name in RANDOM:
            if name.startswith("die_roll"):
                need(isinstance(args[0], float) and 0 <= args[0] <= DICE, f"math.{name} 次数需为 0–{DICE} 的常数")
            roll = self.dice()
            return (lambda *v: fn(roll, *v), *args)
        return (fn, *args)

    def expr(self, priority=0, depth=0):
        need(depth <= 32, "表达式嵌套过深")
        token = self.tokens[self.pos]
        need(token, "缺少操作数")
        self.pos += 1
        name = canonical(token)
        if token in ("+", "-"):
            node = (np.negative if token == "-" else np.positive, self.expr(7, depth + 1))
        elif token == "!":
            node = (lambda x: np.where(np.isnan(x), np.nan, np.equal(x, 0)), self.expr(7, depth + 1))
        elif token == "(":
            node = self.expr(0, depth + 1)
            need(self.take(")"), "缺少右括号")
        elif re.fullmatch(NUMBER, token):
            node = num(token)
        elif token.startswith("math.") and self.take("("):
            node = self.call(token[5:], depth)
        elif name in self.locals or name in CLOCKS:
            self.timed |= name in CLOCKS
            node = name
        elif name in CONSTANTS or name in self.params:
            node = CONSTANTS.get(name, self.params.get(name))
        elif name in self.shared:
            node = self.shared[name]
            self.timed |= node.timed
        elif re.fullmatch(IDENT, name) and self.tokens[self.pos] == "??":
            node = None  # Undefined, so the operand after ?? is used
        else:
            raise ValueError(f"缺少参数或不支持 {token}")
        while (op := self.tokens[self.pos]) in OPS and OPS[op][0] >= priority:
            self.pos += 1
            prec, fn = OPS[op]
            if op == "??":
                other = self.expr(0, depth + 1)
                node = other if node is None else node
                continue
            need(node is not None, "?? 左侧仅支持单个变量")
            node = (fn or op, node, self.expr(prec + 1, depth + 1))
        need(node is not None, "?? 需要加括号")
        if priority == 0 and self.take("?"):
            yes = self.expr(0, depth + 1)
            no = self.expr(0, depth + 1) if self.take(":") else 0.0
            node = ("?", node, yes, no)
        return node


def component(raw, params, shared=None, notes=None):
    """A float, or an Expression when the value depends on time."""
    if isinstance(raw, str) and not raw.strip():
        return 0.0
    if not isinstance(raw, str) or re.fullmatch(rf"[+-]?{NUMBER}", raw.strip().lower()):
        return num(raw)
    try:
        expr = Parser(raw, params, shared, notes).parse()
        if not expr.timed:
            return expr.at(0.0)
        expr.at(np.zeros(1))    # Refuse chains of variables which are too deep to evaluate
        return expr
    except (ArithmeticError, ValueError) as exc:
        raise ValueError(f"Molang 表达式 {exc}") from None


def placeholders(text, params):
    """Blockbench preview variables, one "name = value" per line. The molang option takes precedence."""
    shared = {}
    for line in str(text or "").splitlines()[:256]:
        name, eq, value = line.strip().rstrip(";").partition("=")
        name = canonical(name.strip())
        if not eq or value.startswith("=") or name in params or not re.fullmatch(IDENT, name, re.ASCII):
            continue
        if re.match(r"\s*(toggle|slider|impulse)\(", value):
            value = "0"
        try:
            result = component(value.strip(), params, shared)
        except ValueError:
            continue
        shared[name] = result if isinstance(result, Expression) else Expression((), result, False)
    return shared
