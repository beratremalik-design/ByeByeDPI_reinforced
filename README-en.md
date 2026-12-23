<div align="center">
  <p>
    <img src="logo2.png" alt="ByeByeDPI Reinforced logo" width="200" />
  </p>
  <h1>ByeByeDPI-REINFORCED</h1>
  <p>
    <b>Reinforced build of ByeDPI for Android</b><br>
    randomization against TSPU adaptation · per-connection kernel jitter · strategy auto-selection · network profiles · X2 diagnostics
  </p>
  <p>
    <a href="#features">Features</a> ·
    <a href="#usage">Usage</a> ·
    <a href="#building">Building</a> ·
    <a href="#version-history">Version history</a> ·
    <a href="#dependencies">Dependencies</a>
  </p>
  <p>
    <a href="#version-history"><img src="https://img.shields.io/badge/version-2.1.0%20%282010%29-8CD09F?style=flat-square" alt="Version 2.1.0 (2010)" /></a>
    <a href="#features"><img src="https://img.shields.io/badge/core-byedpi%2017.3%20%2B9%20options-171112?style=flat-square" alt="byedpi core 17.3 + 9 options" /></a>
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

This is a fork of [romanvht/ByeByeDPI](https://github.com/romanvht/ByeByeDPI): **87 commits** on top of the 1.8.2 (1820) base, byedpi core 17.3 (`ba53229`). Current version — **2.1.0 (2010)**, updated 2026-12-23.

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

### Bypass core — 9 new options in the C engine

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
| `--doh <url>` | target DNS resolution via DNS-over-HTTPS (RFC 8484) right in the kernel: mandatory certificate verification (embedded roots + system store, no insecure mode), a response cache, fallback to the system getaddrinfo — the flag never breaks resolution |

### Auto-selection and rotation

* The built-in **standard pack S of 22 strategies** (codes №1..№22) — baked into the app, strings encoded; it drives auto-selection, rotation and the labels on all screens
* The **"Auto-select" button** on the main screen: pack run → best strategy → VPN on; when the "Own list" is not empty — a source dialog ("Own strategies" or "Standard strategies")
* **Rotation over a dynamic pool**: after a selection only the strategies scoring "max − 1" from the last run's list rotate — so the blocking never "gets used" to anything
* Silent application only on top of the default or the previously auto-selected line; quiet autotests on every launch are off by default
* Manual mode remains: long-tap the button or use "Selection settings"
* The legacy pack of 30 strategies (A1..C10) stays in diagnostics: the full X2 run, the single test and reading of old network profiles

### Selection modes

The main-screen "Editor" button is now the **"Selection modes"** hub — a single strategy-selection section:

* **Standard list** — pack S scores for the current network: the best on top, the current one marked, untested ones grayed out and unclickable; tapping a tested one → confirmation → application through the same contour as auto-selection (network profile, engine restart)
* **Own list** — your own command lines: syntax validation, deduplication, enable switches; disabled lines are skipped in runs; when a run fails completely — a dialog "The best strategy scored N out of X possible"
* **Experimental tests** — a lab for your own strategies: a single or multi run of the selected set (enabled own-list lines c1..cN + session-only lines added right on the screen); a lab options card (DoH, pauses between strategies, randomization, kernel jitter) with a live indicator — the options govern the lab run only and never touch the working toggles or the engine; the best result is highlighted; each result row has an "add to Own list" checkbox
* **Diagnostic list** — the A1..C10 scores of the last completed full X2 run, view-only + an "Open diagnostics" button
* **Command-line editor** — as before

### Network profiles

Strategies and toggles get bound to a network and apply themselves:

* Network identification **without geolocation**: Android 13+ — the SSID via the "Nearby devices" permission (with the neverForLocation flag — no coordinates are read), Android 9–12 — a network fingerprint with no permissions at all (gateway/prefix/DNS, the `net:…` key); identical routers are told apart by manual names
* A profile stores the strategy code / own line, the rotation pool, the randomization / kernel jitter / DoH / DNS toggles and the auto-selection metadata; it applies on engine start and on Wi-Fi switch without reopening the app
* The main window shows a "Connected — profile …" line (tapping it opens the profiles); profile cards: "Apply now / Overwrite from current / Delete", saving the current settings as a profile
* **Export/import** — the same json container as the settings: import with conflict dialogs, "Import profiles" in the new-network dialog with a strict fingerprint check, mass import; export right from the "Network profiles" screen — a button on the card, "⋮ → Export profiles" (multi-select), "Save to file…" or "Share…" (Telegram "Saved messages")
* The default file name = the **profile names** (`Asus-12.json`, `Asus-12_Tp-Link_45.json`): no prefixes, list order, duplicate names collapsed, filesystem-safe sanitization (invalid characters → "_", Windows reserved names protected), a 250-byte UTF-8 cap that never cuts Cyrillic or emoji mid-character

### Network health

* **Passive traffic monitor**: the inbound speed is computed from kernel counters (1 Hz, zero outbound packets — the monitor physically cannot act as a beacon); DROP (sustained speed drop relative to the baseline) and STALL (traffic stalled while demand is alive) banners in the main window, at most one event per episode
* **A probe after engine start**: a short run of weighted domains + RTT through the working engine; a "DPI reconfigured" verdict → advice to run auto-selection, a stale-profile hint; silence means the network is healthy; an anti-beacon probing policy — the probes are not rhythmic
* The **"Check network health"** menu item: the verdict + the passive inbound-speed median over the last 10 active minutes

### Randomization (chaos)

* The **"Randomization" toggle**: on every engine start the strategy template is recolored by a session seed — split positions ±2–3 bytes, 10–14 splits, `-Q m=` bounds within [200..700], random SNI from the white pool, `-t`/`-J` deviations
* The **"Kernel jitter (experimental)" toggle**: the working start command gets `--split-jitter 2 --fake-ttl-rand 4:12 --tlsrec-jitter 2 --pool-random conn` appended; if the kernel didn't accept the flags — one retry without them and an honest toast
* Guarantees: youtubei groups are never recolored, the common `-An` padding is preserved byte-for-byte, the first 4 tokens of the split ladder are preserved; the recolored template is validated by the same parser — on error it rolls back to the original line
* The X2 report shows it all: the "Randomization: ON, seed=…" line, the "№N+chaos" label (legacy lines — "A1+chaos")

### X2 diagnostics

* The **X2 protocol** — two runs per strategy: comparing the runs detects TSPU adaptation
* Checker of 27 domains + video-start probe (6 start-critical domains) + DNS timings
* A full pack run goes through a foreground service: it survives folding, screen rotation and Doze; the main screen shows a "Testing in progress" banner
* The report header carries the run environment: the DNS mode (private-DNS), the fake-SNI, the network identification (nearby/fingerprint/default) and the storage self-check
* Reports are stored in `X2_diagnostic_tests` with rotation (50 runs); copying and sharing are manual — the app itself sends nothing
* Report privacy: the strategy is shown as a code only — no IMEI, geo, SSID or device model

### Privacy

* Pack strings are encoded (XOR over Base64) — strings and jadx find neither arguments nor domains
* Settings and profiles export masks strategy lines with a separate mask (the Standard list only — own lines travel in plain text); import understands both formats
* Network identification without geolocation: `ACCESS_FINE_LOCATION` is never requested — Android 13+ uses the neverForLocation "Nearby devices" permission, Android 9–12 needs no permissions at all; coordinates are never read or stored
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
4. Bind strategies to your networks: the profile line in the main window or "Settings → Network profiles". To move them to a new device — "⋮ → Export profiles" → Telegram → "⋮ → Import profiles" on the new device.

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

**2.1.0 (2010)** — network profiles end-to-end and the unified "Selection modes" hub: the P11 series (kernel DoH resolver), P15/P16 (network profiles and network health), D2–D4 (network identification without geolocation, the standard pack S, network health v2, the passive traffic monitor) and D-5 (Selection modes: the Standard/Own/Experimental/Diagnostic lists; network profiles export/import).

**2.0.0 (2000)** — the W series (polishing based on phone field-testing), P9 (session randomization) and P10 (per-connection kernel jitter).

**1.9.9 (1990)** — the first functional block: checklist cleanup, default SNI, strategy pack + auto-selection, diagnostics, UX and privacy polish (the D and U series).

| Series | What it is |
|---|---|
| no prefix | C-core byedpi changes: `-n pool`, `-Q msize`, `-J jitter` |
| D1–D5 (1.9.9) | checklist cleanup, default SNI, strategy pack + auto-selection, video-start probe |
| P8 | a spot engine patch: selective QUIC drop (`--drop-quic`) |
| F1 | build fix |
| U1–U9 | UX and privacy polish: branding, strategy codes, defaults, in-settings diagnostics, report storage |
| W1–W12 | polishing based on phone field-testing and the X2 methodology |
| P9 | session randomization of strategy templates (chaos) |
| P10 | per-connection kernel jitter: 4 global options + toggle integration with fallback |
| P11 | kernel DoH resolver: `--doh` (RFC 8484, mbedTLS), mandatory certificate verification, getaddrinfo fallback |
| P15 | network profiles: storage, auto-application, the card screen |
| P16 | network health detector: an engine-routed domain probe, banners, a menu item |
| D2 | network identification without geolocation (Nearby / fingerprint), the profile line in the main window, Wi-Fi switch tracking |
| D3 | the standard pack S (22, №1..№22) replaces pack-30; the auto-selection source dialog; the unified strategy label |
| D4 + D4fix | network health v2 (6 domains + RTT), scan hygiene, DNS labels; the profile follows the network, the passive traffic monitor (0 outbound packets) |
| D-5 | the "Selection modes" hub: the Standard/Own/Experimental/Diagnostic lists; network profiles export/import (fix1 — export from the screen and Telegram; fix2 — the file name = the profile names) |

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

<details>
<summary><b>Series P11 — DNS-over-HTTPS in the kernel (4 commits, 2026-12-07)</b></summary>

The point of the series: by default the engine resolves targets through the system getaddrinfo — DNS responses spoofed on the path influence the choice of the connection target. P11 moves target resolution into DoH (RFC 8484) inside the kernel: the traffic to the DNS server is indistinguishable from TLS to a host, and the flag cannot break resolution.

| Patch | What was done |
|------|-------------|
| P11/1 | Vendoring an mbedTLS 3.6.8 subset for the DoH TLS client |
| P11/2 | `--doh <url>`: an RFC 8484 POST over plain TLS bypassing the desync machinery; a cache — TTL from the response (capped at 600 s), 64 entries; mandatory certificate verification: 9 embedded roots + the system store, no insecure mode; an A query first, a single AAAA retry on NODATA; any failure → fallback to getaddrinfo (~3 s per attempt) |
| P11/3 | The app toggle (default OFF) + the endpoint choice (default `https://8.8.8.8/dns-query`; dns.google and 1.1.1.1 presets); `--doh` is appended at the working start only — packs and temporary diagnostic engines go with an explicit command (the reference is untouched) |
| P11/4 | The DNS mode line in the X2 report header (single + fullpack) |

</details>

<details>
<summary><b>Series P15/P16 — network profiles and network health (4 commits, 2026-12-10)</b></summary>

| Patch | What was done |
|------|-------------|
| P15/1 | The profiles core: per-network profiles in `filesDir/network_profiles.json` (strategy code/own line, rotation pool, randomization/jitter/DoH/DNS toggles, auto-selection metadata: date, scores, threshold) |
| P15/2 | The profile is written on auto-selection completion + applied on engine start |
| P15/3 | The "Network profiles" screen in the settings: cards with auto-selection metadata, "Apply now / Overwrite from current / Delete" actions, saving the current settings as a profile |
| P16 | The network health detector: a 4-domain probe through the working engine ~4 s after start (skipped while tests run); ≥2 failures → a "DPI reconfigured, run auto-selection" banner, a score below the profile threshold → a stale-profile hint; silence means healthy; a menu item for an on-demand probe |

</details>

<details>
<summary><b>Series D2 — network identification without geolocation (5 commits, 2026-12-12/13)</b></summary>

| Patch | What was done |
|------|-------------|
| D2/1 | The auto-selection completion contour for ANY run source — with the "Own list" the full cycle is no longer lost: profile → state → VPN |
| D2/2 | Identification without geolocation: `ACCESS_FINE_LOCATION` removed from the manifest forever; Android 13+ — the SSID via "Nearby devices" (neverForLocation), Android 9–12 — a permission-free network fingerprint (gateway/prefix/DNS from DhcpInfo, the `net:<gw>/<prefix>:<dns>` key); manual network names; the identifier is recorded on every engine start and on Wi-Fi switch — "never wait for a scan" |
| D2/3 | The profile line in the main window ("Connected — profile …", tapping it opens the profiles); Wi-Fi switch tracking via NetworkCallback — the profile refreshes without reopening the app; a storage self-check on app start + a line in the X2 report environment |
| D2/4 | The profiles screen for the new scheme: a Nearby request with an explanation, on the screen only, once; the fingerprint path needs no permissions at all; the identification-method line, network renaming, a hint about the identical-router risk |
| D2-fix1 | The silent auto-selection application recognizes arguments already applied by a profile |

</details>

<details>
<summary><b>Series D3/D4 — pack S and network health v2 (9 commits, 2026-12-14/18)</b></summary>

| Patch | What was done |
|------|-------------|
| D3 | The standard pack S (22 strategies, №1..№22) replaces pack-30: it drives auto-selection, rotation and the UI labels; the legacy 30 pack (A1..C10) stays only in diagnostics (the full X2 + the single test) and for reading old profiles; the auto-selection source dialog (own/standard) — the choice activates the list; the unified strategy label ("Standard list: №N" / "Own list: …") in the main window and the settings summary |
| D4/1 | Network health v2: 6 weighted domains + RTT + retry, BLOCKED/STALE verdicts, the RTT baseline and probe cache nodes in the network profile |
| D4/2 | Scan hygiene: random 3–10 s pauses between scan strategies (default ON), a scan budget of 1500 connections/hour with a confirmation |
| D4/3 | DNS labels in full scope: the private-DNS mode in X2 headers/profiles/export, the fake-SNI in profiles/export/autopilot state, the import reads both formats |
| D4fix/1 | The profile follows the network: args-owner tracking, foreign arguments replaced by this network's profile on Wi-Fi switch |
| D4fix/2 | The scan winner is always applied (no more "apply later"); the profile of an existing network is updated without duplicates |
| D4fix/3 | The health banner is shown only within one minute after engine start (no flicker per probe); an anti-beacon probing policy |
| D4fix/4 | A passive traffic monitor replaces the auto RTT probe (user decision): 1 Hz kernel counters, zero outbound packets — it cannot act as a beacon; DROP (sustained <40% of the baseline for 15 s) and STALL (traffic stopped while demand is alive) banners, a unified rolling-10s metric, a cumulative quiet notification |
| D4fix/5 | The "Check network health" menu item shows the passive inbound-speed median over the last 10 active minutes |

</details>

<details>
<summary><b>Series D-5 — "Selection modes" and network profiles export/import (12 commits, 2026-12-19/23)</b></summary>

| Patch | What was done |
|------|-------------|
| D-5/1 | The main-window "Editor" button becomes the "Selection modes" hub: the Standard list (pack S scores for the current network, the best on top, the current one marked, tap → confirm → apply through the same contour as auto-selection), the Diagnostic list (the A1..C10 scores of the last completed full X2 run, view-only), the command-line editor entry; D-5/1fix — the RTT baseline probe no longer collides with the engine; D-5/1fix2 — the post-scan engine auto-start is no longer blocked by the screen lock |
| D-5/2 | The "Own list": user strategies storage (line validation, deduplication, enable switches, `{sni}` substitution at run time); the total-failure dialog "The best strategy scored N out of X possible" (only for runs started from a screen, silent paths untouched); D-5/2fix1 — deletion reworked to an explicit checkbox delete-mode |
| D-5/3 | "Experimental tests": a lab for own strategies — single/multi run mode, an options card built from the registry with a live indicator (DoH, pauses, randomization, kernel jitter), a results table with "add to Own list" checkboxes, the best result highlighted; D-5/3fix1 — the set is own strategies only (the pack removed entirely) + an explicit delete-mode for own lines; D-5/3fix2 — lab options are lab-local: the run tests strategies as-is, the global toggles and the user's engine are neither read nor written; D-5/3fix3 — the start is guarded while the engine is running + full-page scrolling |
| D-5/4 | Network profiles export/import: a `profiles` section in the same json container (format 2.1.0/2010), import with conflict dialogs, "Import" in the new-network dialog with a strict fingerprint check, mass import, masking of the Standard list only; D-5/4fix1 — export right from the "Network profiles" screen: a button on the card, "⋮ → Export profiles" (multi-select), "Save to file…", "Share…" (FileProvider → Telegram "Saved messages"), the card in 2 rows of buttons; D-5/4fix2 — the default file name = the profile names (`Asus-12_Tp-Link_45.json`): no prefixes, filesystem-safe sanitization (invalid characters → "_", Windows reserved names, trailing dots), a 250-byte UTF-8 cap at the whole-name boundary, Cyrillic/emoji never cut |

</details>

## Dependencies

* [ByeDPI](https://github.com/hufrea/byedpi) — the bypass engine
* [hev-socks5-tunnel](https://github.com/heiher/hev-socks5-tunnel)
* [mbedTLS](https://github.com/Mbed-TLS/mbedtls) (a vendored 3.6.8 subset) — the TLS client of the kernel DoH resolver

## Acknowledgments

* [hufrea](https://github.com/hufrea) — for [ByeDPI](https://github.com/hufrea/byedpi)
* [romanvht](https://github.com/romanvht) — for [ByeByeDPI](https://github.com/romanvht/ByeByeDPI), the base of this fork
* [dovecoteescapee](https://github.com/dovecoteescapee) — for the original [ByeDPIAndroid](https://github.com/dovecoteescapee/ByeDPIAndroid) implementation

## License

[GNU GPL-3.0](LICENSE) — same as the base project.
