# Changelog

All notable changes to **OpalDesk** will be documented in this file.

> **Provenance**: OpalDesk (`v0.0.1+`) is an independent project forked and evolved from [duppjuzo/ExtBridge](https://github.com/duppjuzo/ExtBridge) (`v3.5.3`, MIT License). To avoid version-line pollution or signing conflicts with upstream ExtBridge, OpalDesk uses an independent package ID (`io.github.lengsukq.opaldesk`), independent runtime namespace, independent signing identity, and an independent version line starting at `v0.0.1`.

---

## [1.0.26] - 2026-11-30

### New Features & UX Enhancements
- **Unified Global Search & App Launcher**: Merged the App Drawer directly into Global Search (`OpalSpotlightOverlay` + `UnifiedAppLauncherPanel`), removed the redundant Dock App Drawer button, and added a dedicated Notification Center bell button with unread badge on the Dock.
- **Per-App Window Bounds Memory & Simplified Profiles**: Removed the manual Auto/Desktop/Portrait/Tablet profile switcher in favor of automatic per-app last window size/bounds memory (`Profile.AUTO`).
- **Streamlined Settings & Menus**: Simplified verbose descriptions and redundant entries across DeX Settings, Control Center, Desktop Right-Click Menu, and Global Search for a cleaner desktop UI.
- **Customizable Dock Auto-Hide Delay & Scroll Protection**: Added a 2–10s customizable auto-hide delay (`DockAppearancePolicy` / `DockCustomizationPrefs`) and fixed Dock auto-hide triggering prematurely while scrolling bottom-bar widgets (`PointerEventPass.Initial`).
- **Dock-Anchored Notification Center**: Anchored `DesktopNotificationCenterPopover` to the active Dock edge (matching Control Center) instead of a fixed top-right corner.

### Fullscreen, Windowing & Daemon Stability Fixes
- **Fullscreen 2nd-Level Page Letterbox Fix (Android 14–17)**: Added `AppOrientationCompatHelper` using rootless AOSP `platform_compat` (`OVERRIDE_ANY_ORIENTATION_TO_USER`, `OVERRIDE_ENABLE_COMPAT_IGNORE_REQUESTED_ORIENTATION`, disabling `OVERRIDE_UNDEFINED_ORIENTATION_TO_PORTRAIT`, and `UNIVERSAL_RESIZABLE_BY_DEFAULT` on API 36+) so portrait-locked 2nd-level pages (e.g. PiliPlus video detail, WeChat, Pinduoduo) fill the full landscape VirtualDisplay without black pillarbox bars, with clean reset on daemon shutdown.
- **Quick Split-Screen Top-Bar Gap Fix**: Aligned `:bridge` `DisplayGeometryUtil.TOP_BAR_HEIGHT_DP` to `0` (matching `:helper`) so quick split-screen and window clamping use the full top edge with zero leftover top-bar gap.
- **Yuyan IME Z-Order Fix**: Raised `OpalCompositorImeOverlay` (`zIndex(10_065f)`) above the Global Search scrim so the soft keyboard always stays visible and interactive when tapping the search bar.
- **Shell Group Preservation & Media/Input Reliability**: Preserved standard shell supplementary groups (`AID_INET 3003`) on root drop (`OpalDeskDaemon` / `start_opaldesk.sh`), improved media session monitoring and external display/mouse routing stability.

---

## [1.0.25] - 2026-11-29

### New Features & UX Enhancements
- **4-Edge Dock Positioning & Swipeable 2-Slot Dock Widgets**: Added Top/Bottom/Left/Right Dock placement, swipeable infinite-loop 2-slot Dock widgets (Perf & Power Monitor, Time & Status Pill, Battery & Fast Charge, Mini Media Controls, Time & Weather Pill, Net Speed & Refresh) configurable in the Widget Store, single Gaussian feathered soft glass desktop icon shadows, and removed the redundant Dock Back button.
- **Redesigned Exposé Overview & VSync Smooth Mouse Wheel Scrolling**: Redesigned the Liquid Glass Mission Control Exposé window switcher (`ExposeWindowSwitcher`) and added `SmoothScrollEngine` (`Choreographer` VSync exponential ease-out for mechanical mouse wheels with direct zero-latency pass-through for precision trackpads and deduplicated `hoverPrime` events).
- **Resize & Fullscreen DPI Stability**: Added `DisplayGeometryUtil.stabilizeResizeBufferSpec` across `CompositorLayoutManager` resize, maximize, fullscreen, and orientation switches to eliminate sudden 2× DPI jumps and unnecessary app density reconfigurations.

### Streaming, Input & Stability Fixes
- **OpalCast Video Stream Resilience & Anti-Corruption**: Split UDP video and audio sequence counters (`videoFrameSeqCounter` / `audioFrameSeqCounter`), expanded FEC shard limits (`MAX_DATA_SHARDS = 192`, `MAX_PARITY_SHARDS = 32`), enforced sticky TCP GOP delivery when a frame falls back off UDP, gated broken P-frame chains on UDP frame gaps and out-of-order timestamps (`lastQueuedVideoTsUs`) with automatic IDR refresh, tightened encoder GOP interval to 3s with limited color range, and removed Qualcomm `picture-order=1` / `32767` operating-rate overrides that caused macroblock corruption on tablet/car SoCs.
- **OpalCast Audio Fidelity & Jitter Resilience**: Doubled remote AAC-LC bitrate to `256 kbps` and doubled `AudioRecord` capture buffers (`AudioStreamCapturer`); added independent UDP audio sequence tracking (`lastDeliveredAudioSeq`), expanded jitter-resilient receiver `AudioTrack` ring buffers (~120ms / ≥2× `minBufferSize`) and audio frame queues (capacity 12, prefill 2, idle pause 320ms), and switched `AudioTrack` to standard media playback mode so tablets and car head-units keep native EQ/Dolby DSP without FastMixer resampling distortion.
- **Local DeX IME & Android 16 Gesture Navigation Fix**: Dispatched local DeX physical keys to the Yuyan IME companion plugin over Binder (`unpin onPause`, enforced `HIDE` policy) and preserved `Display.DEFAULT_DISPLAY` top focus when launching virtual cast `OpalDesk-Remote` so system swipe-up Recents gestures stay intact on Android 16.

---

## [1.0.24] - 2026-11-28

### New Features & UX Enhancements
- **Built-in DeX Settings App & Dock Floating Orb Mode**: Added a full responsive DeX Settings window (single-pane phone / dual-pane tablet & PC) with instant search, Dock size/style/glass customization, Floating Orb mode with edge snapping, hidden-dock space reclamation, and auto-dismissing popovers.
- **Liquid-Glass Desktop Widgets & Widget Store**: Added customizable desktop widgets (Clock + Hitokoto, Weather, System Monitor, Calendar, Quick Tiles, Media, Infinite-Loop Hub Carousel) with backdrop blur and per-slot sync.
- **Global Persisted Window Header Button Swap (All Slots)**: Added a global `AppPrefs` setting (`Swap Window Header Buttons`) accessible in both DeX Settings → Windows & Multitasking and Console Settings, swapping the left 3 traffic-light buttons with the right 5 utility buttons (mirroring Close to the outer top-right corner) across all 5 slots and fullscreen control bars.
- **Host-Side Key/Mouse Bindings, Built-in FAQ & Wireless Streaming Turbo (P0–P3)**: Added customizable key/mouse binding editor, in-app FAQ troubleshooting center, open cast bitrate selector, force phone speaker playback, portrait 4-column desktop grid, fullscreen traffic-light controls, and form-factor profile icons.

### Unified Input, Power/Thermal & Stability Fixes
- **Unified DeX Local-First IME Architecture**: Standardized soft-keyboard and hardware-keyboard routing across local DeX, external monitors, wireless casting, and `OpalCast` / macOS / Windows receivers; eliminated `FLAG_NOT_FOCUSABLE` vs `NativeImeBridgeView.showIme()` focus race and `imeDisplayId <= 0` drops.
- **Android 16 `input_timeout_no_focus` ANR Crash Fix**: Enforced `isForegroundActivityWindow = true` for `DesktopActivity` and direct-extended `ExternalDesktopActivity` so foreground Activity windows never set `FLAG_NOT_FOCUSABLE`, eliminating 5-second `Input dispatching timed out (Application does not have a focused window)` crashes.
- **Power & Thermal Optimizations**: Released LTPO/VRR adaptive downclocking in Auto FPS mode (`preferredDisplayModeId = 0`, `FRAME_RATE_COMPATIBILITY_DEFAULT`), added 45-second idle `VirtualDisplay` auto-release for minimized windows with snapshot preservation, slowed daemon background task reconciliation from 2s to 10s, throttled `ACTION_HOVER_MOVE` IPC to 60Hz (16ms), and gated 5 continuous 120Hz `rememberInfiniteTransition` widget loops & high-frequency timers.
- **Cross-Device Reliability**: Fixed vivo backlight wake restore, excluded external touchscreens from wake-monitor false triggers, prevented local search-box key-up focus theft, and fixed SwiftPM lowercased `zh-hans.lproj` localization lookup on macOS.

---

## [0.0.1] - 2026-11-22

### Brand Independence & Coexistence Isolation
- Rebranded the entire multi-platform stack to **OpalDesk**:
  - Android package ID & namespace migrated to `io.github.lengsukq.opaldesk` (`versionCode = 1`, `versionName = "0.0.1"`).
  - Daemon entry point renamed to `io.github.lengsukq.opaldesk.daemon.OpalDeskDaemon` (`opaldesk.jar`), with isolated Binder descriptor, ContentProvider authority, Intent actions, `SharedPreferences`, and `/data/local/tmp/opaldesk.*` runtime paths — enabling side-by-side coexistence with upstream `ExtBridge`.
  - macOS native Swift 6 client rebranded to `OpalDesk.app` (`io.github.lengsukq.opaldesk.mac`), using `OpalCast` wire protocol (`OPD1`), `_opaldesk._tcp` Bonjour discovery, `opaldesk_stream` USB abstract socket, and `~/Library/Application Support/OpalDesk/` trust storage.
- Redesigned cross-platform **OpalDesk** visual identity:
  - Generated new Liquid Glass / opalescent multi-pane desktop app icons across macOS (`AppIcon.icns`) and Android (`mipmap-{hdpi,xhdpi,xxhdpi,xxxhdpi}` + `mipmap-anydpi-v26` Adaptive Icon + monochrome notification vector `ic_stat_opaldesk.xml`).
- Rewrote `README.md`, `docs/USER_GUIDE.md`, `LICENSE`, and `THIRD_PARTY_NOTICES.md` with clear attribution to `duppjuzo/ExtBridge`.

### Core Platform Capabilities (Initial OpalDesk Baseline)
- **On-Device LocalDeX Mode**: Zero-copy `SurfaceView` standalone desktop directly on the Android display (`LocalDexActivity` + `LocalDexController`), supporting touch, stylus, mouse, keyboard, custom DPI, and app-icon shortcut launch.
- **Liquid Glass × Desktop Window Engine & Workbench Rail**: Rewritten Android desktop shell featuring real-time freeform window dragging/resizing, multi-slot tiling layouts, floating taskbar, quick settings, widget board, and left/top Workbench app rail with live `TaskSnapshot` previews.
- **Native macOS Client (`OpalDesk.app`)**: Pure Swift 6 / SwiftUI remote display canvas with VideoToolbox hardware decode, AudioToolbox AAC-LC playback, TLS 1.3 TOFU + 6-digit PIN pairing, USB & Wi-Fi transport, UHID/System input backends, bidirectional text/PNG clipboard sync, and file transfer.
- **Physical Type-C / HDMI Display & Enhanced Mirror Mode**: Full support for external physical monitors, 21:9 ultrawide EDID auto-fit, 4-way rotation, one-tap main-screen blackout, and customizable mirror info sidebar with AppWidgets.

### Reliability & UX Fixes (Ported from Upstream `v3.5.4`–`v3.5.5` & Extended to macOS)
- **3-Tier Wireless ADB Delivery & Toybox Compatibility**:
  - Upgraded wireless activation to **Tier 1 `adb push` → Tier 2 `adb shell cat >` stdin stream → Tier 3 multi-user/multi-split `pm path` fallback**.
  - Removed all Toybox-incompatible `unzip -tq` calls across Android `DaemonBootstrapScripts`, `start_opaldesk.sh`, and macOS `AdbDaemonBootstrapper.swift` (replaced with `PK` magic + SHA-256 + `--verify-helper`).
  - Added pure-JVM deterministic ZIP header normalization (clearing `d8` streaming `0x0008` bit) in `:bridge:dexBridgeJar` and `androidResources { noCompress += "jar" }` in `:helper`.
- **Shizuku / Sui 4th Activation Channel**:
  - Added `ShizukuBootstrap.kt` (`dev.rikka.shizuku:13.1.5`) alongside Wireless Debugging, Root, and PC ADB in a 4-tab `ActivationSheet`, with stdin jar staging, Sui root privilege drop, and optional auto-activation on launch.
- **Miuix 0.9.4 Overlay Input Cursor Fix**:
  - Added cursor-safe `OpalTextField` (backed by local `TextFieldValue` state and stale-echo deduplication) and replaced all 11 `TextField` instances across sheets, dialogs, search bars, and remote IME dock to eliminate the 1-frame cursor-jump-to-start bug.
