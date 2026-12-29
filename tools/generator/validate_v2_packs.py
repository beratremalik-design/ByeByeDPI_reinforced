#!/usr/bin/env python3
"""Валидатор: все реальные стратегии паков (пак S 22 + legacy 30) должны
проходить через assets/generator/param_space.yaml (ассет-копия из репозитория).

Это «испытательный стенд» для спеки v2.1: если чекер проходит 52/52 —
пространство параметров соответствует фактическому синтаксису ядра.
Тот же алгоритм (shellSplit -> getopt-токены -> валидация по типу/special_kind
-> групповые требования/конфликты) перенесён 1:1 в Kotlin
(StrategyParamSpace.fromCli + StrategyConstraintEngine, Шаги 1–2).

Этап 15 (P7) — перенос из эталонной базы в tools/generator/ как отслеживаемый
инструментарий. Изменения против эталона — только источники данных:
- SPACE — АССЕТ-КОПИЯ app/src/main/assets/generator/param_space.yaml (та же,
  что упакуется в APK): задача = сверка ассета с эталонным алгоритмом.
- ПАК S (22) — декодируется из производственного блоба DefaultStrategyPack.kt
  (B64 + xorMask, ключи K1..K4 извлекаются из того же файла регэкспом —
  один источник правды; строки РАСШИФРОВКИ в репозиторий не попадают,
  КОНФИДЕНЦИАЛЬНО — аварийный путь из ЖУРНАЛА §8, сверка 22/22).
- legacy 30 — открытый текст app/src/test/resources/generator/default_pack_30.txt
  (та же фикстура, что в юнит-тестах).

Алгоритм валидации (shell_split/getopt_tokens/cform_decode/check_value/
validate_line) — без изменений от эталона v2.1 (аудит ядра 2026-12-24):
- shell_split — точный порт ArgumentsUtils.shellSplit (Kotlin): бэкслеш
  внутри кавычек эскейпит только кавычку, иначе копируется буквально;
  пустые токены легальны и пропускаются (ядро: GNU-permutation неопций);
- POOL_OR_SNI принимает wildcard-шаблоны ?/#/* (copy_name, packets.c:163 —
  они ЕСТЬ в ядре, утверждение v2.0 снято);
- PORT_RANGE/ROUND_RANGE проверяют границы min/max (1..65535 / 1..INT_MAX);
- -A: p=<float> — только последний токен; -B: N >= 1 (группа N-1).

Запуск:  python3 tools/generator/validate_v2_packs.py   (из корня репо)
         ./gradlew verifyGeneratorAssets                (эталонные юнит-тесты
                                                         + регрессия 52/52)
"""
import base64
import re
import sys
from pathlib import Path

import yaml

HERE = Path(__file__).resolve().parent
REPO = HERE.parents[1]

SPACE = REPO / "app/src/main/assets/generator/param_space.yaml"
PACK_S_KT = REPO / "app/src/main/java/io/github/romanvht/byedpi/data/DefaultStrategyPack.kt"
PACK30 = REPO / "app/src/test/resources/generator/default_pack_30.txt"

# ---------------------------------------------------------------- shellSplit
def shell_split(string: str):
    r"""Порт Kotlin ArgumentsUtils.shellSplit (1:1, v2.1).

    Отличия от упрощённого порта v2.0:
    - бэкслеш внутри кавычек эскейпит ТОЛЬКО саму кавычку (иначе копируется
      буквально) — cform-эскейпы (\xHH, \r) в кавычках до ядра доезжают;
    - закрытие кавычки на границе пробела/конца строки создаёт ПУСТОЙ токен
      ("") — как в Kotlin; такие токены пропускаются в getopt_tokens
      (ядро их игнорирует: GNU-permutation неопций в конец argv).
    Примечание: Kotlin Character.isWhitespace ≈ Python str.isspace
    (расхождение только на U+00A0 и подобных — стратегии ASCII).
    """
    tokens, current = [], []
    quote_char = " "
    quoting = False
    escaping = False
    last_close_quote_index = None  # sentinel (в Kotlin Int.MIN_VALUE)
    for i, c in enumerate(string):
        if escaping:
            current.append(c)
            escaping = False
        elif c == "\\" and quoting:
            if i + 1 < len(string) and string[i + 1] == quote_char:
                escaping = True
            else:
                current.append(c)
        elif quoting and c == quote_char:
            quoting = False
            last_close_quote_index = i
        elif not quoting and c in ("'", '"'):
            quoting = True
            quote_char = c
        elif not quoting and c.isspace():
            if current or last_close_quote_index == i - 1:
                tokens.append("".join(current))
                current = []
        else:
            current.append(c)
    if current or last_close_quote_index == len(string) - 1:
        tokens.append("".join(current))
    return tokens

# ----------------------------------------------------------------- валидация
CFORM_RE = re.compile(r"^(?:[!-~]|\\(?:x[0-9A-Fa-f]{2}|[0-7]{1,3}|[rntfbva]))$")
POS_T_RE = re.compile(r"^-?\d+(?:(?::[1-9]\d*)(?::\d+)?)?(?:\+[shn][emrs]?)?$")

def cform_decode(v: str):
    """Декодирование cform (порт parse_cform)."""
    out = bytearray()
    i = 0
    esc = {"r": 13, "n": 10, "t": 9, "\\": 92, "f": 12, "b": 8, "v": 11, "a": 7}
    while i < len(v):
        c = v[i]
        if c != "\\":
            out.append(ord(c) & 0xFF); i += 1; continue
        i += 1
        if i >= len(v):
            break
        e = v[i]
        if e in esc:
            out.append(esc[e]); i += 1; continue
        m = re.match(r"x([0-9A-Fa-f]{2})", v[i:])
        if m:
            out.append(int(m.group(1), 16)); i += 3; continue
        m = re.match(r"([0-7]{1,3})", v[i:])
        if m:
            out.append(int(m.group(1), 8) & 0xFF); i += len(m.group(1)); continue
        out.append(92)  # неизвестный эскейп: '\' копируется буквально
    return bytes(out)

def check_value(pname, value, errors):
    p = PARAMS[pname]
    t = p["type"]
    sk = p.get("special_kind")
    if t == "BOOL_FLAG":
        if value is not None:
            errors.append(f"{pname}: булев флаг со значением {value!r}")
        return
    if value is None:
        errors.append(f"{pname}: ожидалось значение, получен голый флаг")
        return
    if t == "INT_RANGE":
        if not re.fullmatch(r"-?\d+", value):
            errors.append(f"{pname}: не целое число: {value!r}"); return
        v = int(value)
        if not (p["min"] <= v <= p["max"]):
            errors.append(f"{pname}: {v} вне [{p['min']}..{p['max']}]")
        return
    if t == "ENUM":
        if value not in p["values"]:
            errors.append(f"{pname}: {value!r} не в {p['values']}")
        return
    if t == "MULTI_ENUM":
        bad = [x for x in value.split(",") if x not in p["values"]]
        if bad:
            errors.append(f"{pname}: элементы {bad} не в {p['values']}")
        return
    pat = p.get("pattern")
    if sk == "RANGE_PAIR":
        m = re.fullmatch(r"(\d+)(?::(\d+))?", value)
        if not m:
            errors.append(f"{pname}: формат MIN[:MAX], получено {value!r}"); return
        lo = int(m.group(1)); hi = int(m.group(2)) if m.group(2) else lo
        if not (p["min"] <= lo <= p["max"] and p["min"] <= hi <= p["max"]):
            errors.append(f"{pname}: {lo}:{hi} вне [{p['min']}..{p['max']}]")
        elif hi < lo:
            errors.append(f"{pname}: hi < lo ({lo}:{hi})")
        return
    if sk == "POOL_OR_SNI":
        if value == p.get("pool_keyword") or value == p.get("app_template"):
            return
        # v2.1: wildcard-форма ?/#/* существует (copy_name, packets.c:163),
        # но применяется только при наличии хотя бы одного символа ?/#/* —
        # иначе значение обязано быть строгим доменом (безточечный/двухточечный
        # мусор вроде '.a'/'a..b' отвергается).
        wp = p.get("wildcard_pattern")
        if wp and any(c in value for c in "?#*") \
                and re.fullmatch(wp, value):
            return
        if re.fullmatch(p["domain_pattern"], value):
            return
        errors.append(f"{pname}: не pool/домен/wildcard/{{sni}}: {value!r}")
        return
    if sk == "TLS_MOD":
        if not re.fullmatch(pat, value):
            errors.append(f"{pname}: не соответствует {pat}: {value!r}"); return
        for tok in value.split(","):
            m = re.fullmatch(r"m=(\d+)(?::(\d+))?", tok)
            if m:
                n = int(m.group(1)); mx = int(m.group(2)) if m.group(2) else n
                if mx < n:
                    errors.append(f"{pname}: m={n}:{mx} — M<N")
        return
    if sk == "POS_T":
        if not re.fullmatch(POS_T_RE, value):
            errors.append(f"{pname}: не pos_t ({POS_T_RE.pattern}): {value!r}"); return
        if pname == "tlsrec":
            m = re.match(r"^(\d+)", value)
            if m and int(m.group(1)) > 65535:
                errors.append(f"{pname}: pos > 65535")
        return
    if sk == "CFORM_CHAR":
        if not CFORM_RE.match(value):
            errors.append(f"{pname}: не одиночный cform-байт: {value!r}"); return
        b = cform_decode(value)
        if len(b) != 1:
            errors.append(f"{pname}: cform декодируется в {len(b)} байт: {value!r}")
        return
    if sk == "PORT_RANGE":  # v2.1: границы 1..65535 (case 'V', USHRT_MAX)
        if not re.fullmatch(pat, value):
            errors.append(f"{pname}: формат PORT[-PORT], получено {value!r}")
            return
        toks = value.split("-") if "-" in value else [value, value]
        for tok in toks:
            v = int(tok)
            if not (p["min"] <= v <= p["max"]):
                errors.append(f"{pname}: порт {v} вне [{p['min']}..{p['max']}]")
        return
    if sk == "ROUND_RANGE":  # v2.1: границы 1..INT_MAX (case 'R')
        if not re.fullmatch(pat, value):
            errors.append(f"{pname}: формат N[-M], получено {value!r}")
            return
        for tok in value.split("-"):
            v = int(tok)
            if not (p["min"] <= v <= p["max"]):
                errors.append(f"{pname}: {v} вне [{p['min']}..{p['max']}]")
        return
    if pat and not re.fullmatch(pat, value):
        errors.append(f"{pname}: не соответствует {pat}: {value!r}")

GROUP_REQUIRE = {
    "fake-sni": "fake", "fake-tls-mod": "fake", "md5sig": "fake",
    "fake-offset": "fake", "fake-data": "fake", "ttl": "fake",
}
GROUP_REQ_ANY = {
    "oob-data": ["oob", "disoob"],
    "jitter": ["split", "disorder", "oob", "disoob", "fake"],
}

def validate_line(line):
    """Валидация v2: жёсткие ошибки — неизвестный флаг, битое значение,
    mutual exclusion fake-ttl-rand×ttl. Требования 'X без Y в группе' —
    group_context_warnings (предупреждения, НЕ ошибки)."""
    errors, ctx_warnings = [], []
    tokens = shell_split(line)
    if not tokens:
        return errors, ctx_warnings
    pairs = getopt_tokens(tokens)
    for flag, value in pairs:
        pname = FLAGS.get(flag)
        if pname is None:
            errors.append(f"неизвестный флаг {flag!r}")
            continue
        check_value(pname, value, errors)
    # группы: базовая; каждое -A открывает новую (значение принадлежит новой)
    groups = [{}]
    strategy_keys = {}
    for flag, value in pairs:
        pname = FLAGS.get(flag)
        if pname is None:
            continue
        p = PARAMS[pname]
        if pname == "auto":
            groups.append({"auto": value})
            continue
        if p.get("scope") in ("global", "server"):
            strategy_keys.setdefault(pname, value if value is not None else True)
        else:
            if p.get("multi"):
                groups[-1].setdefault(pname, []).append(value if value is not None else True)
            else:
                groups[-1][pname] = value if value is not None else True
    # group_context_warnings (v2: предупреждения, не ошибки)
    for gi, g in enumerate(groups):
        for req, needs in GROUP_REQUIRE.items():
            if req in g and needs not in g:
                ctx_warnings.append(f"группа {gi}: {req} без {needs} (инертна в группе)")
        for r, opts in GROUP_REQ_ANY.items():
            if r in g and not any(o in g for o in opts):
                ctx_warnings.append(f"группа {gi}: {r} без любого из {opts} (инертна в группе)")
    if "fake-ttl-rand" in strategy_keys and any("ttl" in g for g in groups):
        errors.append("стратегия: fake-ttl-rand вместе с ttl (жёсткое исключение v2)")
    return errors, ctx_warnings

# ------------------------------------------------------------- getopt tokens
def getopt_tokens(tokens):
    """(flag, value) по getopt-семантике: короткие с прикреплённым значением,
    кластеризация булевых, --opt=value / --opt value."""
    out = []
    i = 0
    while i < len(tokens):
        t = tokens[i]
        if t == "":
            # Пустой токен — артефакт кавычек (""); ядро его игнорирует
            # (GNU-permutation неопций), v2.1 пропускает молча.
            i += 1
            continue
        if t == "--":
            # POSIX-терминатор: getopt_long останавливает разбор опций,
            # остаток строки — неопции, ядро их игнорирует (GNU-permutation).
            # v2.1: парсинг завершается, '--' и хвост не попадают в пары.
            break
        if t.startswith("--"):
            if "=" in t:
                name, val = t.split("=", 1)
                out.append((name, val)); i += 1
            else:
                pname = FLAGS.get(t)
                if pname and PARAMS[pname]["type"] == "BOOL_FLAG":
                    out.append((t, None)); i += 1
                elif i + 1 < len(tokens):
                    out.append((t, tokens[i + 1])); i += 2
                else:
                    out.append((t, None)); i += 1
            continue
        if t.startswith("-") and len(t) > 1:
            j = 1
            took_next = False
            while j < len(t):
                short = "-" + t[j]
                pname = FLAGS.get(short)
                if pname is None:
                    out.append((short, None)); j += 1; continue
                if PARAMS[pname]["type"] == "BOOL_FLAG":
                    out.append((short, None)); j += 1; continue
                rest = t[j + 1:]
                if rest:
                    out.append((short, rest))
                elif i + 1 < len(tokens):
                    out.append((short, tokens[i + 1])); took_next = True
                else:
                    out.append((short, None))
                break
            i += 1
            if took_next:
                i += 1
            continue
        out.append((t, None))
        i += 1
    return out

# ----------------------------------------------------------------- источники
def _pack_s22_from_blob():
    """Декодирование пака S (22) из производственного блоба DefaultStrategyPack
    (Kotlin): B64-список и ключи K1..K4 извлекаются из того же файла регэкспом —
    один источник правды, дублей констант нет. XOR-логика — точный порт
    DefaultStrategyPack.keyByte/xorMask; подпись Int на результат XOR в низких
    8 битах не влияет (знак-расширение затрагивает только старшие биты).
    Кросс-сверка с эталонной РАСШИФРОВКОЙ выполнена в S1/S3/S5–S7 (22/22).
    """
    src = PACK_S_KT.read_text(encoding="utf-8")
    m = re.search(r"val B64 = listOf\((.*?)\)\.joinToString", src, re.S)
    if not m:
        raise RuntimeError(f"{PACK_S_KT}: блок B64 не найден")
    b64 = "".join(re.findall(r'"([^"]*)"', m.group(1)))
    keys = {}
    for name in ("K1", "K2", "K3", "K4"):
        km = re.search(rf"const val {name} = 0x([0-9A-Fa-f]+)", src)
        if not km:
            raise RuntimeError(f"{PACK_S_KT}: константа {name} не найдена")
        keys[name] = int(km.group(1), 16)
    raw = base64.b64decode(b64)
    k1, k2, k3, k4 = keys["K1"], keys["K2"], keys["K3"], keys["K4"]
    out = bytearray(len(raw))
    for i in range(len(raw)):
        a = ((k1 & 0xFFFF) * (i + 17)) & 0xFFFF
        b = ((k2 & 0xFFFF) * i) & 0xFFFF
        c = (k3 >> ((i & 3) * 4)) & 0xFFFF   # ushr == shr: K3 положительно
        d = (k4 >> (i & 7)) & 0xFF
        out[i] = raw[i] ^ ((a ^ b ^ c ^ d) & 0xFF)
    lines = [l.strip() for l in out.decode("utf-8").split("\n") if l.strip()]
    if len(lines) != 22:
        raise RuntimeError(f"pack S decode: {len(lines)} строк вместо 22")
    return [(f"S №{i + 1}", l) for i, l in enumerate(lines)]

def load_packs():
    packs = _pack_s22_from_blob()
    for i, line in enumerate(open(PACK30, encoding="utf-8"), 1):
        line = line.strip()
        if line:
            packs.append((f"legacy {i}", line))
    return packs

with open(SPACE, encoding="utf-8") as _f:
    _doc = yaml.safe_load(_f)
PARAMS = {p["name"]: p for p in _doc["parameters"]}
FLAGS = {f: p["name"] for p in _doc["parameters"] for f in p["flags"]}

if __name__ == "__main__":
    packs = load_packs()
    failed = 0
    total_warn = 0
    for label, line in packs:
        errors, ctx = validate_line(line)
        total_warn += len(ctx)
        if errors:
            failed += 1
            print(f"FAIL {label}:")
            for e in errors:
                print(f"   - {e}")
    print(f"ИТОГО: {len(packs) - failed}/{len(packs)} стратегий прошли по {SPACE.name}")
    print(f"Предупреждений контекста групп (инертные опции — v2 считает их легальными): {total_warn}")
    sys.exit(1 if failed else 0)
