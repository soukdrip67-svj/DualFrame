# DualFrame

An original Android camera app that records **vertical 9:16 and horizontal
16:9 video simultaneously from one take**, saving two separate MP4 files.
Built for Mo ("Master Mxd"). It does not copy any existing app's name,
branding, UI or code.

- Package: `com.mastermxd.dualframe`
- Version: **2.0** (versionCode 2) — installs as an in-place upgrade over
  the 1.0 MVP (same signing key; verified identical certificate SHA-256)
- minSdk 26, targetSdk 34, portrait only
- Permissions: CAMERA + RECORD_AUDIO only
- No third-party libraries; plain Android views, no AndroidX, no Compose.

## What's new in 2.0

- **Quality selector** — 720p (720×1280 + 1280×720, ~6 Mbps) or 1080p
  (1080×1920 + 1920×1080, ~12 Mbps), persisted.
- **Frame rate selector** — 30 / 60 fps. 60 fps is requested via the AE
  target FPS range and a capture size that can sustain it; if the camera
  does not offer 60, the app falls back and the badge/status say the real
  rate. Encoder frame rate and bitrate follow (60 fps: 8/16 Mbps).
- **Pinch-to-zoom** (digital, `SCALER_CROP_REGION`, up to the device max)
  with a zoom indicator; double-tap resets. Works while recording.
- **Tap-to-focus** with a gold focus ring, AF trigger + AE metering region,
  auto-return to continuous AF after ~4 s.
- **Exposure compensation** slider (settings panel), within the device range.
- **Torch** toggle (back camera only; hidden on front / no-flash devices).
- **Countdown timer** — off / 3 s / 10 s, big on-screen count, tap record
  again to cancel.
- **Rule-of-thirds grid** overlay inside both crop guides (toggle).
- **Photo mode** — one tap renders the current frame into both a 9:16 and a
  16:9 JPEG (quality follows the quality selector), saved to
  `Pictures/DualFrame`.
- **Teleprompter** — paste/type a script, scrolling overlay on the preview
  with adjustable speed and text size; tap the overlay to pause/resume
  scrolling. Never burned into the video.
- **Pause / resume** recording — video timestamps are offset by the paused
  duration and audio is discarded while paused, so both files continue as
  one seamless take with a continuous timeline.
- **Review screen** after each take — play back the vertical or horizontal
  file (toggle), share both files together, delete the take, or record
  another.
- **Polished UI** — dark/gold identity, settings panel, Video/Photo mode
  switch, REC timer, quality/fps badge, low-storage warning (and a hard
  stop below ~150 MB free).

Settings (quality, fps, countdown, grid, prompter script/speed/size) persist
in SharedPreferences.

## Core (unchanged from 1.0)

- Live preview of the full 4:3 camera frame with crop guides:
  gold rectangle = 9:16 vertical crop, white rectangle = 16:9 horizontal.
- Output: `Movies/DualFrame/DualFrame_<timestamp>_vertical_9x16.mp4` and
  `..._horizontal_16x9.mp4`, H.264, AAC audio (44.1 kHz mono, 128 kbps)
  in both files.
- Front/back camera flip (front preview and recording are mirrored).

## Architecture

A camera cannot output two differently cropped encoded streams directly, so
DualFrame renders one stream three ways on the GPU:

```
Camera2 (one 4:3 stream, up to 1920×1440)
   │  SurfaceTexture (external OES texture)
   ▼
OpenGL ES 2.0 renderer (single EGL context, GL thread)
   ├──► preview SurfaceView        (full frame, letterboxed)
   ├──► encoder A input surface    (centre crop → 9:16)
   ├──► encoder B input surface    (centre crop → 16:9)
   └──► FBO (photo mode)           (both crops → JPEG)
AudioRecord ─► AAC MediaCodec ─► samples duplicated into both muxers
```

Key points (all in
`app/src/main/java/com/mastermxd/dualframe/MainActivity.kt`):

- Crop is done in the vertex shader by scaling texture coordinates around
  the centre, after the SurfaceTexture transform matrix — neither output is
  a crop of the other. Zoom/focus/exposure/torch/fps are Camera2 request
  parameters on the single stream, so both outputs inherit them identically.
- `eglPresentationTimeANDROID` stamps frames from the camera sensor
  timestamp minus accumulated paused time, so pause/resume leaves no gap.
- Encoded samples are queued per file until both video and audio track
  formats are known, avoiding the MediaMuxer start race.
- Files go through MediaStore with `IS_PENDING` (scoped storage).
- v1 source is preserved in `v1-backup/` (including a copy of the signing
  keystore); the working keystore is `build-manual/debug.keystore` — keep
  it, future versions must sign with it to upgrade in place.

## Install / upgrade (Samsung)

1. Open `DualFrame-2.0.apk` on the phone. Because it is signed with the
   same key as 1.0 and has a higher versionCode, Android offers
   **Update** — your existing app and settings carry over.
2. If prompted, allow installs from that app (Browser / My Files) and
   choose "Install anyway" on the Play Protect unknown-developer prompt.
3. Open DualFrame; camera/microphone permission is already granted from v1.
4. Videos land in Gallery under **Movies/DualFrame**, photos under
   **Pictures/DualFrame**.

## Build

Normal machine / Android Studio: `./gradlew assembleDebug`

This sandbox blocks Java network access (Gradle cannot download the Android
Gradle Plugin), so the shipped APK was built with the manual pipeline:

```
./build-manual.sh   # aapt2 → kotlinc → d8 → zipalign → apksigner
```

Toolchain in `toolchain/` (official downloads): Temurin JDK 17, Android
platform 34 + build-tools 34.0.0, Kotlin 1.9.24, Gradle 8.7 wrapper.

## Known limitations (honest list)

- **2.0 is not yet device-tested.** 1.0 was confirmed working on Mo's
  Samsung; 2.0 compiles cleanly and the APK manifest/signature are
  verified, but the new features need a real-device pass. Watch especially:
  - 60 fps: whether his Samsung offers it at a 4:3 size, and whether two
    1080p60 encoders sustain without dropped frames (720p60 is the safer
    high-frame-rate mode). In low light AE may still dip below 60.
  - Pinch zoom smoothness and tap-to-focus accuracy (sensor-coordinate
    mapping assumes standard 90°/270° sensor orientation).
  - Pause/resume seam: designed to be gapless, verify no audio click or
    freeze frame at the join.
  - Photo capture renders the preview-resolution frame (up to 1920×1440
    source), not a full-sensor still — good, not flagship-photo quality.
  - Teleprompter overlay covers the top of the preview while shown.
- Portrait holding only; no landscape UI or mid-take rotation handling.
- Audio/video sync aligned to first frame vs audio start; well under
  ~100 ms, not sample-perfect.
- Review playback uses VideoView (looping, tap to pause); no scrub bar.

## 3.0 candidates (explicitly out of scope for 2.0)

1. Front + back concurrent recording (device-gated concurrent cameras).
2. 4K output (needs a larger capture stream + encoder headroom check).
3. Manual ISO / shutter / white balance.
4. In-app trim editor for both files together.
5. Subscriptions / premium tier + release signing + Play Store listing.
