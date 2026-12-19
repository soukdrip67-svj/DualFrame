# DualFrame

Android app by Mohammed Ameen recording vertical 9:16 and horizontal 16:9 video in one take, for creators who shoot once and post everywhere.

Package: `com.mastermxd.dualframe`

## Versions
- **MVP 1.0** - core dual recording, tested on Samsung Galaxy S23 Ultra, works as intended. Source in `versions/v1-mvp/`
- **2.0** - 720p/1080p, 30/60fps, pinch zoom, tap-to-focus, exposure, torch, countdown, grid, photo mode, teleprompter, review/share, pause/resume. Source in `versions/v2/`
- **2.1** - flagship UI overhaul, frosted-glass controls, dark/gold system. Current source in `app/`

APK builds are in `releases/` on the GitHub Releases page. Design previews in `previews/`.

## How it works
Camera2 4:3 stream, OpenGL centre-crops live-encoded to 1080x1920 + 1920x1080 MP4s with shared AAC audio, front/back toggle, crop guides, saves to Movies/DualFrame.
