# WEFAX decoder – implementation plan

Status: phase 1 implemented 2026-11-28 (plus APT auto start/stop and IOC from the start tone);
not yet tested on real DWD reception. Still open from phase 2: automatic slant, foreground service. Goal: receive and save DWD weather fax images.

## Signal facts
- HF WEFAX = FM subcarrier: black 1500 Hz, white 2300 Hz, center 1900 Hz (±400 Hz).
  With I/Q: put the marker on the signal center; instantaneous frequency → gray level.
- DWD Pinneberg: 3855, 7880, 13882.5 kHz; 120 LPM, IOC 576 → 1810 px/line (π·576).
  Also support 60/90/240 LPM and IOC 288 (905 px).
- APT start tone: black/white alternating at 300 Hz (IOC 576) / 675 Hz (IOC 288), ~5 s.
  Phasing: ~30 s, each line black with a white pulse (~5% of line) at line start.
  Stop tone: 450 Hz, ~5 s, then black.

## Architecture (mirror the RTTY decoder)
- `app/src/main/cpp/WefaxDecoder.{h,cpp}`:
  - Reuse from `RttyDecoder`: center oscillator + `ComplexFirDecimator` (stage1 ~8 kHz,
    stage2 ~2 kHz keeps ±600 Hz, enough for ±400 + margin). Consider moving those helpers to
    a shared `DspBlocks.h` instead of copying.
  - FM discriminator: `arg(z[n] · conj(z[n-1])) · fs / 2π`, low-pass ~ pixel rate.
  - Map −400..+400 Hz → 0..255. Resample to pixels per line with a double-precision line
    clock: `samplesPerLine = fs2 · 60 / LPM · (1 + slantPpm·1e-6)`.
  - State machine: Idle → (APT start detect | manual start) → Phasing (find line start by
    correlating the white pulse over many lines) → Image → (stop tone | manual stop).
  - APT detection: Goertzel / band energy of the demodulated signal at 300 / 450 / 675 Hz
    over ~1 s windows, require ~3 s.
  - Output: ring of finished rows (uint8) polled by UI; status (state, LPM, line count,
    detected start/stop).
  - Keep raw demodulated samples (or full-rate gray lines) so slant can be fixed after the
    fact without re-receiving.
- `native-lib.cpp`: same pattern as RTTY: `wefaxDecoderEnabled` + params in
  `RenderConfigSnapshot`, call in `processAudioData`, deep zoom when on, overlay band
  center ±400 Hz (black edge / white edge colors), snap to the ~800 Hz wide signal center
  (score = power integrated over center±400), JNI: setWefaxEnabled/Params, start/stop,
  pollRows, getStatus, setSlant.
- Kotlin:
  - WEFAX toggle next to CW/RTTY; one decoder at a time (extend the mutual exclusion in
    `applyCwEnabled` / `applyRttyEnabled`, `decoderOn()`, `updateOverlayInset()`).
  - Bigger panel (half screen portrait): `WefaxImageView` – Bitmap grown line by line,
    scaled to width, auto-scroll to newest line, pinch zoom later.
  - Controls: LPM (60/90/120/240), IOC (288/576), Start/Stop, Auto (APT), slant slider
    (±300 ppm), Invert, Save PNG (SAF `CreateDocument("image/png")`, like `saveLog`).
  - Settings persisted like the RTTY ones (read prefs before toggles fire saves!).

## Phases
1. Manual start/stop, phasing alignment, manual slant, live image, PNG save.
2. APT auto start/stop, automatic slant (estimate drift of phasing pulse / vertical edges),
   optional foreground service for screen-off recording (10–20 min transmissions).

## Testing
- Host test like the RTTY one: generate WEFAX I/Q at 192 kHz from a test image (APT start,
  phasing, image, stop) + noise + mistune + sample-clock error (e.g. 80 ppm); check line
  alignment and slant. Build with NDK clang (`aarch64-linux-android28-clang++.cmd`,
  `-static-libstdc++`) and run on the phone via adb in `/data/local/tmp`
  (`MSYS_NO_PATHCONV=1` in Git Bash). The RTTY harness pattern: synthesize → feed 2048-sample
  hops → measure.
- Real check needs the user's DWD reception.

## Release
- Tag push triggers CI (`.github/workflows/build-apk.yml`), tags `v1.0.N` annotated, message =
  release text. Last: v1.0.13.
