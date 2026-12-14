#!/usr/bin/env python3
"""U2b/D-3: generate DefaultStrategyPack.kt from the developer's reference list.

The reference file (standard pack S, one strategy per line, leaders first)
is NOT stored in this repository - it lives only on the developer's machine
(currently ПАК_S_стандартные_стратегии_v1_22_2026-12-12.txt, 22 strategies).
The generated Kotlin stores the pack XOR-masked on top of Base64, so plain
`strings` or jadx text search over the APK finds no pack fragments. UI refers
to standard pack entries by «№N» codes (see StrategyCodes); the sequences of
arguments are displayed nowhere.

The OLD 30-strategy pack (diagnostics only) lives in LegacyStrategyPack.kt;
its blob is committed once and is not regenerated here.

Usage:
  python3 scripts/gen_pack.py <reference_pack.txt> [--size N] [--version V] [--verify]

  reference_pack.txt  standard pack, one strategy per line, leaders first
  --size N            expected strategy count (default: derived from the
                      reference file; used by --verify as the expectation)
  --version V         pack VERSION constant (default 3; bump it when the
                      pack semantics change so autopilot re-runs)
  --verify            do NOT rewrite anything: decode the blob from the
                      EXISTING app/.../DefaultStrategyPack.kt and compare
                      it with the reference (must be N/N). This is a drift
                      check between the committed blob and the developer's
                      reference file.

Without --verify the script REGENERATES DefaultStrategyPack.kt from the
reference (run it after editing the reference; then bump --version if the
pack semantics changed so autopilot re-runs).

Note: the previous version of this script emitted Kotlin string literals
WITHOUT separating commas -> "Expecting ','" compile errors. Fixed here:
chunks are comma-separated; also added XOR keys echo check.
"""
import base64
import os
import re
import sys

# XOR-mask key constants (must stay in sync with the Kotlin decoder)
K1 = 0x1F3A5C7D
K2 = 0x2B6E9F41
K3 = 0x4C8D2E6A
K4 = 0x5A17E3B2


def key_byte(i: int) -> int:
    a = ((K1 & 0xFFFF) * (i + 17)) & 0xFFFF
    b = ((K2 & 0xFFFF) * i) & 0xFFFF
    c = (K3 >> ((i & 3) * 4)) & 0xFFFF
    d = (K4 >> (i & 7)) & 0xFF
    return (a ^ b ^ c ^ d) & 0xFF


def xor_mask(data: bytes) -> bytes:
    return bytes((b ^ key_byte(i)) & 0xFF for i, b in enumerate(data))


def chunk(s: str, n: int = 96) -> str:
    """Разбивка b64-блоба на строки-литералы, разделённые ЗАПЯТЫМИ."""
    parts = [f'"{s[i:i + n]}"' for i in range(0, len(s), n)]
    return ",\n        ".join(parts)


DST = os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))),
                   "app/src/main/java/io/github/romanvht/byedpi/data/DefaultStrategyPack.kt")

TEMPLATE = '''package io.github.romanvht.byedpi.data

import android.util.Base64
import io.github.romanvht.byedpi.BuildConfig

/**
 * D-3: Встроенный СТАНДАРТНЫЙ пак S (порядок = порядок автоподбора, лидеры
 * первыми). Эталон — файл ПАК_S_стандартные_стратегии_v1_N_ГГГГ-ММ-ДД.txt
 * на машине разработчика (в репозиторий не входит). По этому паку идут:
 * кнопка «Автоподбор» («Стандартные стратегии»), автоподбор при старте,
 * пул ротации после прогона пака, коды «№N» в UI.
 *
 * Прежний пак из 30 стратегий (коды A1..C10) остаётся ТОЛЬКО для режима
 * «Диагностика» и старых профилей сетей — см. LegacyStrategyPack.
 *
 * U2b: строки закодированы (XOR-маска поверх Base64) — наивный поиск по
 * APK (strings/jadx) не находит ни фрагментов аргументов, ни доменов.
 * В UI пак обозначается кодами «№N» (см. StrategyCodes); сами
 * последовательности параметров нигде не отображаются.
 *
 * Честная оговорка: это защита от «дешёвого списывания», не от целевого
 * реверс-инжиниринга (ТСПУ адаптируется к трафику, а не к коду).
 */
object DefaultStrategyPack {

    /** Версия пака: при её изменении автоподбор перезапускается сам. */
    const val VERSION = {VERSION}

    private val B64 = listOf(
        {CHUNKS}
    ).joinToString("")

    // Константы XOR-маски (парные к scripts/gen_pack.py)
    private const val K1 = {K1_HEX}
    private const val K2 = {K2_HEX}
    private const val K3 = {K3_HEX}
    private const val K4 = {K4_HEX}

    /** {SIZE} стратегий; распаковка ленивая, один раз на процесс. */
    val PACK: List<String> by lazy { decode() }

    private fun keyByte(i: Int): Int {
        val a = ((K1 and 0xFFFF) * (i + 17)) and 0xFFFF
        val b = ((K2 and 0xFFFF) * i) and 0xFFFF
        val c = (K3 ushr ((i and 3) * 4)) and 0xFFFF
        val d = (K4 shr (i and 7)) and 0xFF
        return (a xor b xor c xor d) and 0xFF
    }

    private fun decode(): List<String> {
        val raw = Base64.decode(B64, Base64.NO_WRAP)
        val out = ByteArray(raw.size)
        for (i in raw.indices) {
            out[i] = (raw[i].toInt() xor keyByte(i)).toByte()
        }
        val lines = String(out, Charsets.UTF_8).split('\\n')
        if (BuildConfig.DEBUG) {
            check(lines.size == {SIZE}) { "pack: size " + lines.size + " != {SIZE}" }
            check(lines.none { it.isBlank() }) { "pack: blank line" }
        }
        return lines
    }

    /**
     * W4: статичное ядро ротации упразднено — пул теперь динамический
     * (строки-победители последнего прогона в AutopilotManager.State.pool,
     * балл >= max−1, порядок по индексу пака / строки списка).
     *
     * Стелс-порядок при равных баллах: меньше индекс пака => короче
     * полотно / меньше фейков => менее аномальный отпечаток
     * рукопожатия. Реализуется через строгий ">" в pickBest.
     */
    const val THRESHOLD = 24 // из 27; ниже — автоподбор «не уверен»
}
'''


def read_lines(reference_path: str) -> list:
    with open(reference_path, encoding="utf-8") as f:
        lines = [l.rstrip("\n") for l in f]
    return [l for l in lines if l.strip()]


def build(reference_path: str, size: int, version: int) -> str:
    lines = read_lines(reference_path)
    assert len(lines) == size, f"expected {size} strategies, got {len(lines)}"
    data = ("\n".join(lines)).encode("utf-8")
    b64 = base64.b64encode(xor_mask(data)).decode("ascii")
    return (TEMPLATE
            .replace("{CHUNKS}", chunk(b64))
            .replace("{VERSION}", str(version))
            .replace("{SIZE}", str(size))
            .replace("{K1_HEX}", f"0x{K1:08X}")
            .replace("{K2_HEX}", f"0x{K2:08X}")
            .replace("{K3_HEX}", f"0x{K3:08X}")
            .replace("{K4_HEX}", f"0x{K4:08X}"))


def verify(kotlin_path: str, reference_path: str, size: int | None) -> bool:
    """Декодировать блоб из СУЩЕСТВУЮЩЕГО файла и сверить с эталоном.

    Ничего не перезаписывает: прежнее поведение (build -> write -> verify)
    было самоподтверждающимся и не ловило расхождение коммитного блоба
    с эталоном (реальный случай: строка C10).
    """
    src = open(kotlin_path, encoding="utf-8").read()
    body = src.split("private val B64 = listOf(", 1)[1].split(").joinToString", 1)[0]
    chunks = re.findall(r'"([A-Za-z0-9+/=]+)"', body)
    assert len(chunks) >= 2, "no chunks parsed - template broken"
    b64 = "".join(chunks)
    masked = base64.b64decode(b64)
    data = xor_mask(masked)
    decoded = data.decode("utf-8").split("\n")
    ref = read_lines(reference_path)
    if size is not None and len(ref) != size:
        print(f"verify: эталон {len(ref)} строк, ожидание --size {size} - FAIL")
        return False
    match = sum(1 for a, b in zip(decoded, ref) if a == b)
    ok = decoded == ref
    print(f"verify: {match}/{len(ref)} строк совпало; {'OK' if ok else 'FAIL'}")
    if not ok:
        for i, (a, b) in enumerate(zip(decoded, ref)):
            if a != b:
                print(f"  строка {i + 1}: блоб={a!r}")
                print(f"            эталон={b!r}")
        if len(decoded) != len(ref):
            print(f"  число строк: блоб={len(decoded)}, эталон={len(ref)}")
    return ok


def arg_value(name: str, argv: list, default):
    if name in argv:
        i = argv.index(name)
        if i + 1 >= len(argv):
            raise SystemExit(f"{name} требует значение")
        return int(argv[i + 1])
    return default


if __name__ == "__main__":
    if len(sys.argv) < 2:
        print("usage: gen_pack.py <reference_pack.txt> [--size N] [--version V] [--verify]")
        sys.exit(2)
    ref = sys.argv[1]
    size = arg_value("--size", sys.argv, len(read_lines(ref)))
    version = arg_value("--version", sys.argv, 3)
    if "--verify" in sys.argv:
        # Проверка СУЩЕСТВУЮЩЕГО коммитного блоба, без перезаписи.
        sys.exit(0 if verify(DST, ref, size) else 1)
    content = build(ref, size, version)
    open(DST, "w", encoding="utf-8").write(content)
    print(f"записан {DST} ({len(content)} байт; size={size}, VERSION={version})")
