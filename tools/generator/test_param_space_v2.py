#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Unit-тесты эталонного алгоритма валидации стратегий v2.1.

Проверяют:
1. shell_split — точный порт ArgumentsUtils.shellSplit (Kotlin);
2. getopt_tokens — getopt-семантику (кластеризация, --opt=value, пустые токены);
3. cform_decode — нотацию parse_cform ядра;
4. check_value — каждый special_kind и тип, включая правки v2.1:
   wildcards -n (?/#/*), p= последним токеном в -A, -B N >= 1,
   границы PORT_RANGE 1..65535 и ROUND_RANGE 1..INT_MAX;
5. validate_line — группы -A, жёсткое исключение fake-ttl-rand x ttl,
   контекстные предупреждения;
6. регрессию 52/52 реальных стратегий паков (золотой стенд);
7. полноту пространства: все флаги таблицы options[] ядра присутствуют.

Запуск:  python3 tools/generator/test_param_space_v2.py  (или pytest tools/generator/test_param_space_v2.py)
         ./gradlew verifyGeneratorAssets   (то же из Gradle, этап 15)
"""
import re
import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import validate_v2_packs as V  # noqa: E402


def check(pname, value):
    """Вернуть список ошибок check_value для одной пары (имя, значение)."""
    errors = []
    V.check_value(pname, value, errors)
    return errors


def validate(line):
    return V.validate_line(line)


# ---------------------------------------------------------------- shellSplit
class TestShellSplit(unittest.TestCase):
    def test_simple(self):
        self.assertEqual(V.shell_split("-s1 -d 2 -k"), ["-s1", "-d", "2", "-k"])

    def test_quoted_spaces(self):
        self.assertEqual(
            V.shell_split('-H ":a.com b.com" -s1'),
            ["-H", ":a.com b.com", "-s1"],
        )

    def test_single_quotes(self):
        self.assertEqual(
            V.shell_split("-n 'x.y' -n \"z.w\""), ["-n", "x.y", "-n", "z.w"]
        )

    def test_backslash_preserved_inside_quotes(self):
        # КЛЮЧЕВАЯ правка v2.1: бэкслеш НЕ перед кавычкой копируется
        # буквально (cform-эскейпы доезжают до ядра).
        self.assertEqual(V.shell_split('-l ":a\\tb"'), ["-l", ":a\\tb"])
        self.assertEqual(V.shell_split('-l ":h\\x2Ei"'), ["-l", ":h\\x2Ei"])

    def test_escaped_quote_inside_quotes(self):
        self.assertEqual(V.shell_split('-l ":ab\\"cd"'), ["-l", ':ab"cd'])
        self.assertEqual(V.shell_split("-l ':ab\\'cd'"), ["-l", ":ab'cd"])

    def test_empty_token_between_quotes_and_space(self):
        self.assertEqual(V.shell_split('"" x'), ["", "x"])
        self.assertEqual(V.shell_split('x ""'), ["x", ""])

    def test_adjacent_quotes_merge(self):
        self.assertEqual(V.shell_split('\'a\'"b"'), ["ab"])

    def test_unterminated_quote_keeps_token(self):
        self.assertEqual(V.shell_split('-H ":abc'), ["-H", ":abc"])

    def test_quote_alone_is_empty_token(self):
        self.assertEqual(V.shell_split('""'), [""])


# --------------------------------------------------------------- getopt
class TestGetoptTokens(unittest.TestCase):
    def test_attached_short_value(self):
        self.assertEqual(V.getopt_tokens(["-s1"]), [("-s", "1")])

    def test_short_value_next_token(self):
        self.assertEqual(V.getopt_tokens(["-d", "2"]), [("-d", "2")])

    def test_long_space_and_eq(self):
        self.assertEqual(
            V.getopt_tokens(["--split", "3", "--fake-ttl-rand=4:12"]),
            [("--split", "3"), ("--fake-ttl-rand", "4:12")],
        )

    def test_bool_clustering(self):
        self.assertEqual(
            V.getopt_tokens(["-Sa1"]),
            [("-S", None), ("-a", "1")],
        )

    def test_long_only_bool(self):
        self.assertEqual(V.getopt_tokens(["-k"]), [("-k", None)])
        self.assertEqual(
            V.getopt_tokens(["--fake-ttl-rand", "4:12", "--pool-random", "conn"]),
            [("--fake-ttl-rand", "4:12"), ("--pool-random", "conn")],
        )

    def test_empty_tokens_skipped(self):
        self.assertEqual(V.getopt_tokens(["", "-s1", ""]), [("-s", "1")])

    def test_unknown_long_consumes_value(self):
        self.assertEqual(V.getopt_tokens(["--foo", "bar"]), [("--foo", "bar")])

    def test_terminator(self):
        # POSIX '--': getopt останавливает разбор, хвост игнорируется ядром
        self.assertEqual(V.getopt_tokens(["--", "-s1"]), [])
        self.assertEqual(validate("-- -s1")[0], [])


# ---------------------------------------------------------------- cform
class TestCformDecode(unittest.TestCase):
    def test_plain(self):
        self.assertEqual(V.cform_decode("a"), b"a")

    def test_hex(self):
        self.assertEqual(V.cform_decode("\\x41"), b"A")
        self.assertEqual(V.cform_decode("\\x2e"), b".")

    def test_octal(self):
        self.assertEqual(V.cform_decode("\\101"), b"A")
        self.assertEqual(V.cform_decode("\\0"), b"\x00")

    def test_escapes(self):
        self.assertEqual(V.cform_decode("\\r\\n"), b"\r\n")
        self.assertEqual(V.cform_decode("\\t"), b"\t")
        self.assertEqual(V.cform_decode("\\\\"), b"\\")

    def test_unknown_escape_is_literal(self):
        self.assertEqual(V.cform_decode("\\z"), b"\\z")
        self.assertEqual(V.cform_decode("\\8"), b"\\8")

    def test_octal_wrap_like_hh_format(self):
        # %3hho в sscanf заворачивает 511 -> 255, как и & 0xFF
        self.assertEqual(V.cform_decode("\\777"), b"\xff")


# ----------------------------------------------------------- check_value
class TestPosT(unittest.TestCase):
    def test_ok(self):
        for v in ["0", "1", "-16", "1+s", "1+n", "1+se", "1+sm", "1+sr", "1+ss",
                  "1:3+hm", "-16:2+hm", "1:4:4+ns", "3:2:1", "100"]:
            self.assertEqual(check("split", v), [], msg=v)
            self.assertEqual(check("fake", v), [], msg=v)

    def test_repeats_zero_rejected(self):
        self.assertTrue(check("split", "1:0"))
        self.assertTrue(check("split", "1:0:2"))

    def test_bad_flags(self):
        # F2='h' не существует (только e,m,r,s)
        self.assertTrue(check("split", "1+sh"))
        # мусорный хвост: ядро бы приняло, v2.1 отвергает (тихая потеря)
        self.assertTrue(check("split", "1+sx"))
        self.assertTrue(check("split", "1+sey"))
        # F1 отсутствует
        self.assertTrue(check("split", "1+"))
        # F1='x' не существует
        self.assertTrue(check("split", "1+x"))
        # нечисловое
        self.assertTrue(check("split", "abc"))
        # второй пропуск без повторов: pos::skip недопустим (repeats обязателен)
        self.assertTrue(check("split", "1::2"))

    def test_tlsrec_65535(self):
        self.assertEqual(check("tlsrec", "65535"), [])
        self.assertEqual(check("tlsrec", "-100"), [])
        self.assertTrue(check("tlsrec", "65536"))

    def test_fake_offset_single_value(self):
        self.assertEqual(check("fake-offset", "1+s"), [])


class TestRangePair(unittest.TestCase):
    def test_ok(self):
        self.assertEqual(check("fake-ttl-rand", "4:12"), [])
        self.assertEqual(check("fake-ttl-rand", "4"), [])      # = 4:4
        self.assertEqual(check("fake-ttl-rand", "255:255"), [])

    def test_bounds_and_order(self):
        self.assertTrue(check("fake-ttl-rand", "12:4"))        # hi < lo
        self.assertTrue(check("fake-ttl-rand", "0:10"))        # 0 вне 1..255
        self.assertTrue(check("fake-ttl-rand", "4:256"))
        self.assertTrue(check("fake-ttl-rand", "4:12:5"))      # лишняя пара


class TestTlsMod(unittest.TestCase):
    def test_ok(self):
        for v in ["r", "o", "r,o", "m=100", "m=100:200", "m=0",
                  "o,m=300:500", "r,o,m=200"]:
            self.assertEqual(check("fake-tls-mod", v), [], msg=v)

    def test_m_lt_n_rejected(self):
        self.assertTrue(check("fake-tls-mod", "m=200:100"))

    def test_forms_0_1_do_not_exist(self):
        # вымысел v1: форм «0»/«1» не существует
        self.assertTrue(check("fake-tls-mod", "0"))
        self.assertTrue(check("fake-tls-mod", "1"))

    def test_no_comma_rejected(self):
        # 'ro' ядро молча обрезает до 'r'; v2.1 отвергает
        self.assertTrue(check("fake-tls-mod", "ro"))
        self.assertTrue(check("fake-tls-mod", "m=100 r"))


class TestCformChar(unittest.TestCase):
    def test_ok(self):
        for v in ["a", "Z", "0", "~", "\\x41", "\\101", "\\r", "\\n",
                  "\\t", "\\x2e"]:
            self.assertEqual(check("oob-data", v), [], msg=v)

    def test_lone_backslash_rejected(self):
        # ядро: parse_cform вернёт 0 байт -> invalid; валидатор согласен
        self.assertTrue(check("oob-data", "\\"))

    def test_multi_char_rejected(self):
        # ядро приняло бы 'ab' (хвост молча игнорируется) — v2.1 отвергает
        self.assertTrue(check("oob-data", "ab"))
        self.assertTrue(check("oob-data", "\\r\\n"))

    def test_bad_hex(self):
        self.assertTrue(check("oob-data", "\\x4G"))
        self.assertTrue(check("oob-data", "\\x1"))

    def test_empty(self):
        self.assertTrue(check("oob-data", ""))


class TestPoolOrSni(unittest.TestCase):
    def test_ok(self):
        for v in ["pool", "ya.ru", "google.com", "a.b.c", "{sni}",
                  "go?gle.com", "y#.ru", "a*", "?????.com", "x*#?y.ru"]:
            self.assertEqual(check("fake-sni", v), [], msg=v)

    def test_wildcards_now_exist(self):
        # v2.0 считал wildcard-ы несуществующими — исправлено (copy_name,
        # packets.c:163). Каждая из ?/#/* валидна.
        self.assertEqual(check("fake-sni", "?"), [])
        self.assertEqual(check("fake-sni", "#"), [])
        self.assertEqual(check("fake-sni", "*"), [])

    def test_bad(self):
        for v in ["UPPER.RU", "123!!@#", "-bad", "", "a..b", ".a", "a."]:
            self.assertTrue(check("fake-sni", v), msg=v)


class TestAutoProfile(unittest.TestCase):
    def test_ok(self):
        for v in ["t", "n", "t,r,s", "c,n", "t,p=1.5", "p=1.5", "p=1",
                  "t,r,s,c,n", "p=0.5"]:
            self.assertEqual(check("auto", v), [], msg=v)

    def test_p_must_be_last(self):
        # v2.1: после p=<float> любая запятая -> ядро invalid (main.c:921-927)
        self.assertTrue(check("auto", "p=1.5,t"))
        self.assertTrue(check("auto", "t,p=1.5,r"))
        self.assertTrue(check("auto", "p=1,t,r"))

    def test_word_values_do_not_exist(self):
        # вымысел v1: torst/redirect/ssl_err/none не являются значениями
        for v in ["torst", "redirect", "ssl_err", "none"]:
            self.assertTrue(check("auto", v))

    def test_bad(self):
        self.assertTrue(check("auto", ""))
        self.assertTrue(check("auto", "p=1.5.2"))
        self.assertTrue(check("auto", "x"))
        self.assertTrue(check("auto", "t,,r"))


class TestCopyGroup(unittest.TestCase):
    def test_ok(self):
        self.assertEqual(check("copy", "i"), [])
        self.assertEqual(check("copy", "1"), [])
        self.assertEqual(check("copy", "22"), [])

    def test_zero_rejected(self):
        # ядро ищет группу id == val-1; '-B 0' -> id -1 -> invalid
        self.assertTrue(check("copy", "0"))
        self.assertTrue(check("copy", "-1"))
        self.assertTrue(check("copy", "x"))


class TestPortRoundRanges(unittest.TestCase):
    def test_pf_ok(self):
        self.assertEqual(check("pf", "443"), [])
        self.assertEqual(check("pf", "100-200"), [])
        self.assertEqual(check("pf", "65535"), [])

    def test_pf_bounds(self):
        # v2.1: 65536 ядро отвергает (USHRT_MAX), валидатор теперь тоже
        self.assertTrue(check("pf", "65536"))
        self.assertTrue(check("pf", "1-65536"))
        self.assertTrue(check("pf", "0"))
        self.assertTrue(check("pf", "100-"))

    def test_round_ok(self):
        self.assertEqual(check("round", "1"), [])
        self.assertEqual(check("round", "5-10"), [])
        self.assertEqual(check("round", "2147483647"), [])

    def test_round_bounds(self):
        # v2.1: > INT_MAX ядро отвергает (strtol overflow), валидатор тоже
        self.assertTrue(check("round", "2147483648"))
        self.assertTrue(check("round", "0"))
        self.assertTrue(check("round", "5-0"))


class TestIntRanges(unittest.TestCase):
    def test_ttl(self):
        self.assertEqual(check("ttl", "1"), [])
        self.assertEqual(check("ttl", "255"), [])
        self.assertTrue(check("ttl", "0"))
        self.assertTrue(check("ttl", "256"))
        self.assertTrue(check("ttl", "abc"))

    def test_tlsminor(self):
        self.assertEqual(check("tlsminor", "1"), [])
        self.assertEqual(check("tlsminor", "255"), [])
        self.assertTrue(check("tlsminor", "0"))
        # вымысел v1: 0..4 — фактически 1..255
        self.assertEqual(check("tlsminor", "200"), [])

    def test_buf_size(self):
        self.assertEqual(check("buf-size", "16384"), [])
        self.assertEqual(check("buf-size", "536870911"), [])
        self.assertTrue(check("buf-size", "536870912"))  # > INT_MAX/4
        self.assertTrue(check("buf-size", "0"))

    def test_max_conn(self):
        self.assertEqual(check("max-conn", "32767"), [])
        self.assertTrue(check("max-conn", "32768"))

    def test_cache_merge(self):
        self.assertEqual(check("cache-merge", "0"), [])
        self.assertEqual(check("cache-merge", "32"), [])
        self.assertTrue(check("cache-merge", "33"))

    def test_udp_fake(self):
        self.assertEqual(check("udp-fake", "0"), [])
        self.assertEqual(check("udp-fake", "5"), [])
        self.assertTrue(check("udp-fake", "-1"))

    def test_jitter_bounds(self):
        self.assertEqual(check("jitter", "0"), [])
        self.assertEqual(check("jitter", "255"), [])
        self.assertTrue(check("jitter", "256"))
        self.assertTrue(check("jitter", "-1"))
        # вымысел v1: 0..8; фактически 0..255
        self.assertEqual(check("jitter", "100"), [])


class TestMultiEnumEnum(unittest.TestCase):
    def test_proto(self):
        self.assertEqual(check("proto", "t,h,u"), [])
        self.assertEqual(check("proto", "i"), [])
        self.assertTrue(check("proto", "thu"))   # без запятых — отвергнуто
        self.assertTrue(check("proto", "t,h,x"))

    def test_auto_mode(self):
        self.assertEqual(check("auto-mode", "o,s,n"), [])
        self.assertTrue(check("auto-mode", "osn"))

    def test_mod_http(self):
        self.assertEqual(check("mod-http", "h,d"), [])
        self.assertEqual(check("mod-http", "r"), [])
        self.assertTrue(check("mod-http", "s"))

    def test_pool_random(self):
        self.assertEqual(check("pool-random", "conn"), [])
        self.assertEqual(check("pool-random", "fake"), [])
        self.assertTrue(check("pool-random", "conn,fake"))
        self.assertTrue(check("pool-random", "x"))


class TestBoolTimeoutMisc(unittest.TestCase):
    def test_bool_flag(self):
        self.assertEqual(check("md5sig", None), [])
        self.assertTrue(check("md5sig", "1"))       # булев флаг со значением
        self.assertEqual(check("drop-quic", None), [])

    def test_timeout_triple(self):
        self.assertEqual(check("timeout", "30"), [])
        self.assertEqual(check("timeout", "3.5"), [])
        self.assertEqual(check("timeout", "30:10:5:1000000"), [])
        self.assertTrue(check("timeout", "-1"))
        self.assertTrue(check("timeout", "30:"))

    def test_hosts_list_spaces(self):
        self.assertEqual(check("hosts", ":a.com b.com c.com"), [])
        self.assertEqual(check("hosts", ":a.com"), [])
        self.assertEqual(check("hosts", "/data/hosts.txt"), [])

    def test_fake_data(self):
        self.assertEqual(check("fake-data", ":http\\x2F1"), [])
        self.assertEqual(check("fake-data", "/data/fake.bin"), [])

    def test_file_paths(self):
        self.assertEqual(check("ipset", "/data/ipset.txt"), [])
        self.assertEqual(check("cache-file", "-"), [])
        self.assertEqual(check("cache-file", "/data/cache.bin"), [])
        self.assertEqual(check("protect-path", "/data/protect.sock"), [])

    def test_doh_url(self):
        self.assertEqual(check("doh", "https://8.8.8.8/dns-query"), [])
        self.assertTrue(check("doh", "http://8.8.8.8/dns-query"))


# ------------------------------------------------------------ validate_line
class TestValidateLine(unittest.TestCase):
    def test_plain_ok(self):
        self.assertEqual(validate("-s1")[0], [])
        self.assertEqual(validate("-s1 -d3+s -s5")[0], [])

    def test_unknown_flag(self):
        errors, _ = validate("-z 1")
        self.assertTrue(any("неизвестный" in e for e in errors))

    def test_fake_ttl_rand_conflicts_ttl(self):
        errors, _ = validate("--fake-ttl-rand 4:12 -t 8")
        self.assertTrue(any("fake-ttl-rand" in e and "ttl" in e for e in errors))

    def test_group_boundaries(self):
        errors, _ = validate("-An -o1 -At,r,s -d1 -An -o1")
        self.assertEqual(errors, [])

    def test_group_context_warnings_not_errors(self):
        errors, warnings = validate("-t 10")
        self.assertEqual(errors, [])
        self.assertTrue(any("ttl без fake" in w for w in warnings))

        errors, warnings = validate("-J 3")
        self.assertEqual(errors, [])
        self.assertTrue(any("jitter" in w for w in warnings))

        errors, warnings = validate("-S")
        self.assertEqual(errors, [])
        self.assertTrue(any("md5sig" in w for w in warnings))

    def test_multi_fake_sni(self):
        self.assertEqual(validate("-f1 -n pool -n ya.ru")[0], [])

    def test_wildcard_sni_full_line(self):
        self.assertEqual(validate("-f1 -n go?gle.com")[0], [])

    def test_v21_hard_cases(self):
        self.assertTrue(validate("-V 65536")[0])
        self.assertTrue(validate("-B 0")[0])
        self.assertTrue(validate("-A t,p=1.5,r")[0])
        self.assertEqual(validate("-A t,p=1.5")[0], [])

    def test_bool_flag_with_value(self):
        self.assertTrue(validate("--drop-quic=1")[0])

    def test_empty_line(self):
        self.assertEqual(validate(""), ([], []))

    def test_bare_value_requires_flag(self):
        errors, _ = validate("naked_value")
        self.assertTrue(any("неизвестный" in e for e in errors))


# ---------------------------------------------------------- pack regression
class TestPackRegression(unittest.TestCase):
    def test_pack_count(self):
        self.assertEqual(len(V.load_packs()), 52)

    def test_all_52_pass(self):
        packs = V.load_packs()
        failures = []
        total_warn = 0
        for label, line in packs:
            errors, warn = validate(line)
            total_warn += len(warn)
            if errors:
                failures.append((label, errors))
        self.assertEqual(failures, [])
        # зафиксированная статистика инертных ручек паков
        self.assertEqual(total_warn, 54)

    def test_known_strategies(self):
        packs = dict(V.load_packs())
        self.assertIn("S №1", packs)
        self.assertIn("legacy 1", packs)


# ------------------------------------------------------- spec completeness
class TestSpecCompleteness(unittest.TestCase):
    CORE_FLAGS = [
        # серверные/глобальные
        "-i", "-p", "-I", "-b", "-c", "-x", "-g", "-N", "-X", "-U", "-E",
        "-P",
        # desync-ядро
        "-A", "-L", "-y", "-u", "-K", "-H", "-j", "-V", "-R", "-B", "-T",
        "-s", "-d", "-o", "-q", "-f", "-S", "-n", "-t", "-O", "-l", "-Q",
        "-e", "-M", "-r", "-m", "-J", "-a", "-k", "-Y", "-Z", "-W", "-C",
        "-#", "-/", "-F",
        # long-only (P10/P11)
        "--split-jitter", "--fake-ttl-rand", "--tlsrec-jitter",
        "--pool-random", "--doh",
    ]

    def test_all_core_flags_in_space(self):
        missing = [f for f in self.CORE_FLAGS if f not in V.FLAGS]
        self.assertEqual(missing, [])

    def test_meta_flags_excluded_consciously(self):
        # -h/--help, -v/--version, -D/--daemon, -w/--pidfile — не параметры
        # стратегий (DAEMON не определён на Android); их отсутствие норма.
        for f in ["-h", "-v", "-D", "-w"]:
            self.assertNotIn(f, V.FLAGS)

    def test_v21_markers(self):
        self.assertEqual(V._doc["version"], "2.1")
        self.assertIn("wildcard_pattern", V.PARAMS["fake-sni"])
        self.assertEqual(V.PARAMS["protect-path"]["sampling_weight"], 0.0)
        self.assertEqual(V.PARAMS["pf"]["max"], 65535)
        self.assertEqual(V.PARAMS["round"]["max"], 2147483647)

    def test_snipool_matches_kernel(self):
        # packets.c:56-59
        self.assertEqual(
            V._doc["sni_pool"],
            ["google.com", "ya.ru", "microsoft.com", "huggingface.co"],
        )


if __name__ == "__main__":
    unittest.main(verbosity=2)
