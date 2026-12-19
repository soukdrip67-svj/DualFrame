# DualFrame — MVP prototype

An original Android camera app that records **vertical 9:16 and horizontal
16:9 video simultaneously from one take**, saving two separate MP4 files.
Built for Mo ("Master Mxd") as a functional prototype of the dual-format
recording idea. It does not copy any existing app's name, branding, UI or
code.

- Package: `com.mastermxd.dualframe`
- Version: 1.0-mvp (versionCode 1)
- minSdk 26, targetSdk 34, portrait only
- No third-party libraries; plain Android views, no AndroidX, no Compose.

## What it does

- Live preview of the full 4:3 camera frame with crop guides:
  gold rectangle = 9:16 vertical crop, white rectangle = 16:9 horizontal crop.
- One record button starts both recordings; stop saves both files.
- Output: `Movies/DualFrame/DualFrame_<timestamp>_vertical_9x16.mp4`
  (1080×1920) and `..._horizontal_16x9.mp4` (1920×1080), H.264 ~12 Mbps,
  30 fps, AAC audio (44.1 kHz mono, 128 kbps) in both files.
- Front/back camera flip (front preview and recording are mirrored).
- Timer, status line with saved filenames, elegant dark/gold UI.

## Architecture

A camera cannot output two differently cropped encoded streams directly, so
DualFrame renders one stream three ways on the GPU:

```
Camera2 (one 4:3 stream, up to 1920×1440)
   │  SurfaceTexture (external OES texture)
   ▼
OpenGL ES 2.0 renderer (single EGL context, GL thread)
   ├──► preview SurfaceView        (full frame, letterboxed)
   ├──► encoder A input surface    (centre crop → 1080×1920)
   └──► encoder B input surface    (centre crop → 1920×1080)
AudioRecord ─► AAC MediaCodec ─► samples duplicated into both muxers
```

Key implementation points (all in
`app/src/main/java/com/mastermxd/dualframe/MainActivity.kt`):

- Crop is done in the vertex shader by scaling texture coordinates around
  the centre, after the SurfaceTexture transform matrix, so both outputs
  are true centre crops of the same full frame — neither is a crop of the
  other.
- Each encoder gets its own EGL window surface on the shared context;
  `eglPresentationTimeANDROID` stamps frames from the camera sensor
  timestamp so both files share one timeline.
- `MediaMuxer` cannot start until every track format is known, so encoded
  samples are queued per file until both the video and audio formats have
  arrived, then flushed. This avoids the classic "muxer not started" race.
- Files are written through MediaStore with `IS_PENDING` (scoped storage),
  published on clean stop. Pre-Android-10 falls back to app-specific storage.
- Capture size: largest 4:3 size up to 1920×1440, degrading gracefully;
  encoder sizes stay 1080×1920 / 1920×1080 regardless.
- Clean stop sequence: audio EOS + drain → video EOS + drain → destroy
  encoder EGL surfaces on the GL thread → stop muxers → publish files.

## Install (Samsung)

1. Copy `DualFrame-MVP.apk` to the phone (or open the download link).
2. Tap the APK. Android will ask to allow installs from that app
   (Browser / My Files): **Settings → Install unknown apps → allow**.
3. Install, open DualFrame, grant **Camera** and **Microphone**.
4. Hold the phone upright, frame inside both guides, tap ●, tap ■ to stop.
5. Both videos appear in Gallery under **Movies/DualFrame**.

It is a debug-signed APK (standard Android debug key), so Play Protect may
show a "unknown developer" prompt — choose "Install anyway" / "More details".

## Build

Normal machine / Android Studio:

```
./gradlew assembleDebug
```

This sandbox could not run Gradle (Java network access is blocked, so the
Android Gradle Plugin cannot download), so the shipped APK was built with
the included manual pipeline, which produces the same app:

```
./build-manual.sh   # aapt2 → kotlinc → d8 → zipalign → apksigner
```

Toolchain used (in `toolchain/`, downloaded from official sources):
Temurin JDK 17, Android platform 34 + build-tools 34.0.0, Kotlin 1.9.24,
Gradle 8.7 (wrapper included for normal builds).

## Known limitations (honest list)

- **Not tested on a real device** — no emulator/device was available in the
  build environment. It compiles cleanly and the APK signature/manifest are
  verified, but first-run behaviour on Mo's Samsung is the real test.
  Things to watch: preview orientation, whether both files play with sound,
  and any encoder rejection on that specific chipset.
- Portrait holding only; no landscape UI, no rotation handling mid-take.
- Fixed 1080p30 / 12 Mbps; no 4K, 60 fps, manual exposure/focus, zoom,
  teleprompter, front+back simultaneous, or project library.
- Audio/video sync is aligned to first-frame vs audio-start; expect
  well under ~100 ms offset, not sample-perfect lip sync.
- Very long recordings queue nothing in memory after muxers start, but
  there is no storage-space pre-check or pause/resume.
- If a device cannot sustain two 1080p encoders, recording may drop frames
  or fail to start; the status line reports the error.

## Next steps

1. Device test on Mo's Samsung; fix orientation/encoder quirks if any.
2. Quality settings (720p/1080p/4K, bitrate), tap-to-focus, exposure lock.
3. Front & back simultaneous mode via concurrent cameras (device-gated).
4. Teleprompter overlay, trim/review screen, share sheet.
5. Release signing + Play Store listing if it becomes a product.
