<div align="center">
  <p>
    <img src="logo2.png" alt="ByeByeDPI Reinforced logo" width="200" />
  </p>
  <h1>ByeByeDPI-REINFORCED</h1>
  <p>
    <b>Reinforced build of ByeDPI for Android</b><br>
    randomization against TSPU adaptation · per-connection kernel jitter · strategy auto-selection · X2 diagnostics
  </p>
  <p>
    <a href="#features">Features</a> ·
    <a href="#usage">Usage</a> ·
    <a href="#building">Building</a> ·
    <a href="#version-history">Version history</a> ·
    <a href="#dependencies">Dependencies</a>
  </p>
  <p>
    <a href="#version-history"><img src="https://img.shields.io/badge/version-2.0.0%20%282000%29-8CD09F?style=flat-square" alt="Version 2.0.0 (2000)" /></a>
    <a href="#features"><img src="https://img.shields.io/badge/core-byedpi%2017.3%20%2B8%20options-171112?style=flat-square" alt="byedpi core 17.3 + 8 options" /></a>
    <img src="https://img.shields.io/badge/platform-Android-FBACBC?style=flat-square" alt="Android" />
    <img src="https://img.shields.io/badge/diagnostics-X2%20protocol-8CD09F?style=flat-square" alt="X2 diagnostics" />
    <img src="https://img.shields.io/badge/license-GPL--3.0-171112?style=flat-square" alt="GPL-3.0" />
    <img src="https://img.shields.io/badge/fork-romanvht%2FByeByeDPI-171112?style=flat-square" alt="Fork of romanvht/ByeByeDPI" />
  </p>
  <p>
    <a href="README.md">Русский</a> |
    English |
    <a href="README-tr.md">Türkçe</a>
  </p>
</div>

---

## What is this

An Android app that runs the [ByeDPI](https://github.com/hufrea/byedpi) engine locally and routes all traffic through it.

This is a fork of [romanvht/ByeByeDPI](https://github.com/romanvht/ByeByeDPI): **46 commits** on top of the 1.8.2 (1820) base, byedpi core 17.3 (`ba53229`). Current version — **2.0.0 (2000)**, updated 2026-12-04.

> **This is not a VPN.** The app uses Android's VPN mode only as a traffic-routing shell for the local engine — nothing is sent to remote servers. Traffic is not encrypted, the real IP address is not hidden: the provider only loses visibility at the website level.

Stable operation may require changing the settings — see the [ByeDPI documentation](https://github.com/hufrea/byedpi/blob/main/README.md) for details.

## Why "reinforced"

TSPU (the traffic-control DPI equipment of Russian providers) increasingly doesn't just block, it **adapts**: it looks for patterns in speed, rhythm and packet counts, "getting used" to a repeating bypass template. REINFORCED's answer is unpredictability at every level — without changing a single strategy line:

| Level | What is randomized |
|---|---|
| Packet | size and content of the fake TLS record |
| Connection | split positions, fake TTL, tlsrec positions, pool SNI choice |
| Session | strategy template recoloring by seed on every engine start |
| Control | the X2 protocol: two runs per strategy — detection of TSPU adaptation |

All new mechanisms are off by default and enabled via toggles; reference diagnostic runs are never randomized.

## Features

### Base (inherited from ByeDPI)

* Service autostart on device boot
* Saving lists of command-line parameters
* Improved Android TV/BOX compatibility
* Per-app split tunneling
* Settings import/export

### Bypass core — 8 new options in the C engine

| Option | What it does |
|---|---|
| `-n pool` | the fake SNI is picked from the built-in pool of "white" domains: google.com, ya.ru, microsoft.com, huggingface.co |
| `-Q m=N:M` | random fake TLS record size on every request; with `-Qr` — random padding as well |
| `-J N` | pseudo-random shift of split positions per connection — DPI signatures tied to exact offsets "go blind" |
| `-k` / `--drop-quic` | silent drop of UDP/443 only: QUIC falls back to TCP/TLS where the defense layers work; DNS (UDP/53) and the rest of UDP keep working |
| `--split-jitter N` | global per-connection jitter of split positions, additive to `-J` |
| `--fake-ttl-rand MIN:MAX` | random fake TTL per connection (sticky) |
| `--tlsrec-jitter N` | jitter of tlsrec positions, decorrelated from split jitter |
| `--pool-random conn` | one SNI from the pool for the whole connection instead of a per-packet choice |

### Auto-selection and rotation

* Built-in **pack of 30 strategies** (codes A1..C10) — baked into the app, strings encoded
* The **"Auto-select" button** on the main screen: pack run → best strategy → VPN on
* **Rotation over a dynamic pool**: after a selection only the strategies scoring "max − 1" rotate — so the blocking never "gets used" to anything
* Silent application only on top of the default or the previously auto-selected line; quiet autotests on every launch are off by default
* Manual mode remains: long-tap the button or use "Selection settings"

### Randomization (chaos)

* The **"Randomization" toggle**: on every engine start the strategy template is recolored by a session seed — split positions ±2–3 bytes, 10–14 splits, `-Q m=` bounds within [200..700], random SNI from the white pool, `-t`/`-J` deviations
* The **"Kernel jitter (experimental)" toggle**: the working start command gets `--split-jitter 2 --fake-ttl-rand 4:12 --tlsrec-jitter 2 --pool-random conn` appended; if the kernel didn't accept the flags — one retry without them and an honest toast
* Guarantees: youtubei groups are never recolored, the common `-An` padding is preserved byte-for-byte, the first 4 tokens of the split ladder are preserved; the recolored template is validated by the same parser — on error it rolls back to the original line
* The X2 report shows it all: the "Randomization: ON, seed=…" line, the "A1+chaos" label

### X2 diagnostics

* The **X2 protocol** — two runs per strategy: comparing the runs detects TSPU adaptation
* Checker of 27 domains + video-start probe (6 start-critical domains) + DNS timings
* A full pack run goes through a foreground service: it survives folding, screen rotation and Doze; the main screen shows a "Testing in progress" banner
* Reports are stored in `X2_diagnostic_tests` with rotation (50 runs); copying and sharing are manual — the app itself sends nothing
* Report privacy: the strategy is shown as a code only — no IMEI, geo, SSID or device model

### Privacy

* Pack strings are encoded (XOR over Base64) — strings and jadx find neither arguments nor domains
* Settings export masks strategy lines with a separate mask; import understands both formats
* Google cloud backups are explicitly disabled (`data_extraction_rules` backs up "nothing")
* App mode — whitelist only; plus a forbidden-packages list: a number of apps get correlated by TSPU through the "app + bypass" bundle, so they are never given the bypass
* Zero network footprint of diagnostics: reports are delivered manually only

### Interface

* Punk power button: red (looking left) = stopped, green (looking right) = running, instant flash on tap
* The palette recolors itself by engine state in all windows: background `#002009`/`#171112`, accents `#8CD09F`/`#FBACBC`
* 5 locales: ru, en, tr, kk, vi (the Kazakh one was made without a native-speaker proofread — fixes welcome)

## Usage

1. Install the APK and connect to the VPN once to accept the system prompt.
2. Tap "Auto-select" — the app runs the strategy pack and enables the best one.
3. Optionally enable "Randomization" and "Kernel jitter" in the settings.

* For autostart to work, enable the corresponding item in the settings: on device boot the service starts by itself (VPN/Proxy — depending on the settings).
* Community guide — [ByeByeDPI-Manual](https://byebyedpi.xyz).
* Found an issue? Settings → Diagnostics → a run → "Copy"/"Share" — and attach the report to an [issue](https://github.com/beratremalik-design/ByeByeDPI_reinforced/issues).

## Building

1. Clone the repository with submodules:

```bash
git clone --recurse-submodules https://github.com/beratremalik-design/ByeByeDPI_reinforced.git
```

2. Run the build script from the repository root:

```bash
./gradlew assembleRelease
```

3. The APK will be in `app/build/outputs/apk/release/`

> P.S.: hev_socks5_tunnel won't build under Windows — use WSL.

## Signature hash

SHA-256:

```
77:45:10:75:AC:EA:40:64:06:47:5D:74:D4:59:88:3A:49:A6:40:51:FA:F3:2E:42:F7:18:F3:F9:77:7A:8D:FB
```

## Version history

**2.0.0 (2000)** — the W series (polishing based on phone field-testing), P9 (session randomization) and P10 (per-connection kernel jitter).

**1.9.9 (1990)** — the first functional block: checklist cleanup, default SNI, strategy pack + auto-selection, diagnostics, UX and privacy polish (the D and U series).

| Series | What it is |
|---|---|
| no prefix | C-core byedpi changes: `-n pool`, `-Q msize`, `-J jitter` |
| D1–D5 | checklist cleanup, default SNI, strategy pack + auto-selection, video-start probe |
| P8 | a spot engine patch: selective QUIC drop (`--drop-quic`) |
| F1 | build fix |
| U1–U9 | UX and privacy polish: branding, strategy codes, defaults, in-settings diagnostics, report storage |
| W1–W12 | polishing based on phone field-testing and the X2 methodology |
| P9 | session randomization of strategy templates (chaos) |
| P10 | per-connection kernel jitter: 4 global options + toggle integration with fallback |

<details>
<summary><b>Series W — 11 items of the "Deficiencies list" of 2026-11-29 + fixes</b></summary>

| Patch | What was done |
|------|-------------|
| W1 | X2 diagnostics in a foreground service (dataSync + wake lock + progress notification): leaving the screen, rotation and Doze no longer interrupt a full pack; the last-report pointer survives a restart; a "Testing in progress" banner on the main screen |
| W2 | Strategy display: reverse replacement of `{sni}` only in the `-n` argument; a one-time legacy-history migration — entries matching the pack are shown as codes |
| W3 | Settings export: applicationId replaced with a neutral brand marker; strategy lines are encoded (XOR+Base64); import understands both formats |
| W4 | Rotation over a dynamic pool built from the last selection's scores (score ≥ max−1, in pack order); the toggle is on by default and activates after the first selection |
| W5 | The "Auto-select" button on the main screen: pack run → best → VPN on; manual mode remains (long tap / "Selection settings") |
| W6 | App mode — whitelist only (one-time migration of non-whitelist installs preserving the choice); a forbidden-packages list (`forbidden_packages.txt`) |
| W7 | The "About" text — honest wording (not a VPN, traffic is not encrypted, the IP is not hidden) |
| W8 | String translations into kk/tr/vi (+68 strings missed in en); the Kazakh one is without a native-speaker proofread — fixes welcome |
| W9 | Version 2.0.0 (2000) |
| W-fix1 | Phone smoke-test fixes (30.11): the full auto-selection cycle now actually connects — TestService state is reset before `onPackTestCompleted`, the `isRunning` guard no longer kills the connection |
| W10 | Main-window punk styling: the main button — two punk artworks (red looking left = off; mirrored green looking right = on) with crossfade, alpha flash and scale pulse; the window recolors by engine state |
| W10-flash | Instant bright flash on tap: the optimistic UI fires in the tap frame without waiting for the broadcast |
| W10-flash2 | Exactly one flash per click: the ripple is removed, a repeat of the already-shown state doesn't cut the animation |
| W12 | Main-window title "BBDPI - REINFORCED"; status line without the mode suffix (a single Connected/Disconnected pair) |
| W11 | Punk palette in all windows: the PunkOn/PunkOff overlay before content inflation — screens, preference fragments, item layouts and dialogs inherit the palette; window chrome is colored programmatically; Material3 DynamicColors neutralized |

Item 1 (notification icon cache on vivo) — outside the series, fixed by cleaning the shell cache (smoke test 30.11).

</details>

<details>
<summary><b>Series P9 — session randomization (4 commits, 2026-12-02)</b></summary>

The point of the series: TSPU sees the same strategy template on every start — P9 makes every start slightly different, strictly within safe bounds, while reference diagnostic runs are never randomized.

| Patch | What was done |
|------|-------------|
| P9/1 | StrategyRandomizer.kt: template recoloring by seed — position jitter ±2–3 bytes (offsets in [1..38]), 10–14 splits, `-Q m=` bounds in [200..700], a white SNI pool, `-t`/`-J` deviations; symmetric validation with rollback to the template; also fixed the ":"-prefix bug in `-H` |
| P9/2 | The "Randomization" (default OFF) and "Kernel jitter (exp.)" toggles; section strings in all 5 locales; both OFF — the previous byte-for-byte behavior |
| P9/3 | StrategyChaos.kt: a SecureRandom seed per engine start → prefs (`byedpi_chaos_last_seed`); the working-start hook is the only recoloring point; pack runs go past the hook with an explicit command (reference) |
| P9/4 | A single X2 with randomization on: one seed for the whole test, the "Randomization: ON, seed=…" line in the report, the "A1+chaos" label, the "+chaos" suffix in the settings summary |

</details>

<details>
<summary><b>Series P10 — per-connection kernel jitter (5 commits, 2026-12-04)</b></summary>

The point of the series: TSPU adapts to stable per-connection patterns — the fixed fake TTL, the same pool SNI, the exact split and tlsrec positions. P10 adds unpredictability along each of these axes at the kernel level, without changing a single strategy line.

| Patch | What was done |
|------|-------------|
| P10/1 | `--split-jitter N` — global per-connection jitter of split positions (additive to `-J`, total amplitude capped at 255; 0 = previous behavior) |
| P10/2 | `--fake-ttl-rand MIN:MAX` — random fake TTL per connection (sticky for all fakes of the connection), overrides `-t`; TCP fakes only |
| P10/3 | `--tlsrec-jitter N` — per-connection jitter of tlsrec positions, a separate hash range — decorrelated from split jitter |
| P10/4 | `--pool-random conn/fake` — sticky pool SNI per connection (conn) or per fake packet (fake — the previous behavior, now explicit) |
| P10/5 | Integration: the working start gets `--split-jitter 2 --fake-ttl-rand 4:12 --tlsrec-jitter 2 --pool-random conn` appended; fallback — one retry without the flags (same seed), the toggle switches itself off, the "kernel without jitter support" toast; the X2 report gets the "Kernel jitter: ON (split±2, ttl 4..12, tlsrec±2, pool:conn)" line |

</details>

## Dependencies

* [ByeDPI](https://github.com/hufrea/byedpi) — the bypass engine
* [hev-socks5-tunnel](https://github.com/heiher/hev-socks5-tunnel)

## Acknowledgments

* [hufrea](https://github.com/hufrea) — for [ByeDPI](https://github.com/hufrea/byedpi)
* [romanvht](https://github.com/romanvht) — for [ByeByeDPI](https://github.com/romanvht/ByeByeDPI), the base of this fork
* [dovecoteescapee](https://github.com/dovecoteescapee) — for the original [ByeDPIAndroid](https://github.com/dovecoteescapee/ByeDPIAndroid) implementation

## License

[GNU GPL-3.0](LICENSE) — same as the base project.
