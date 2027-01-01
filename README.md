# Kotatsu-Redo (Fork)

An unofficial community-developed desktop fork of [Kotatsu-Redo](https://github.com/Kotatsu-Redo/Kotatsu-Redo) built with **Kotlin** and **Compose Multiplatform**, bringing multi-source manga discovery, library management, offline reading, Android sync compatibility, AI-assisted Panel View, and local ONNX manga colorization to **Windows 10 / 11**.

[![Latest Release](https://img.shields.io/github/v/release/margacis2/Kotatsu-Desktop?include_prereleases&label=latest%20release)](https://github.com/margacis2/Kotatsu-Desktop/releases/latest)
[![Total Downloads](https://img.shields.io/github/downloads/margacis2/Kotatsu-Desktop/total)](https://github.com/margacis2/Kotatsu-Desktop/releases)
![Platform](https://img.shields.io/badge/platform-Windows%2010%2F11%20(x64)%20%7C%20Linux-blue)
![Kotlin](https://img.shields.io/badge/Kotlin-2.5.0-7F52FF?logo=kotlin&logoColor=white)
![Compose Multiplatform](https://img.shields.io/badge/Compose%20Multiplatform-1.13.0-4285F4)
[![License: GPL-3.0](https://img.shields.io/badge/license-GPL--3.0-green)](LICENSE)

**Fork Maintainer Profile:** [github.com/margacis2](https://github.com/margacis2) · **Upstream Project:** [Kotatsu-Redo](https://github.com/Kotatsu-Redo/Kotatsu-Redo)

---

## 📸 Screenshots

| Home Dashboard | Browse & Multi-Source Search |
| :---: | :---: |
| ![Home Dashboard](desktopApp/screenshots/Home.png) | ![Browse and Discovery](desktopApp/screenshots/Browse.png) |
| **Manga Details & Chapters** | **Manga Reader (Single Page)** |
| ![Manga Details](desktopApp/screenshots/MangaDetails.png) | ![Manga Reader](desktopApp/screenshots/Reader.png) |
| **Webtoon Vertical Scroll** | **Panel Reading Mode** |
| ![Webtoon Reader](desktopApp/screenshots/Webtoon.png) | ![Panel Reading Mode](desktopApp/screenshots/PanelView.png) |
| **AI Colorization Model Studio** | **Side-by-Side Original vs AI Colorized** |
| ![AI Colorization Studio](desktopApp/screenshots/AIColorization.png) | ![Original vs Colorized Comparison](desktopApp/screenshots/ColorComparison.png) |
| **Library & Favorites** | **Downloads & Offline Library** |
| ![Library and Favorites](desktopApp/screenshots/Library.png) | ![Offline Downloads](desktopApp/screenshots/Downloads.png) |
| **Reading History** | **Settings Hub** |
| ![Reading History](desktopApp/screenshots/History.png) | ![Settings Hub](desktopApp/screenshots/Settings.png) |

<div align="center">
  <b>About Kotatsu-Redo (Fork)</b><br/>
  <img src="desktopApp/screenshots/About.png" alt="About Kotatsu-Redo (Fork)" width="760"/>
</div>

---

## 📱 Android Companion App Screenshots (`v1.0.5`)

| Home Dashboard | Source Discovery | Manga Details | Simplified Reader |
| :---: | :---: | :---: | :---: |
| ![Android Home](android/screenshots/Home.png) | ![Android Browse](android/screenshots/Browse.png) | ![Android Details](android/screenshots/MangaDetails.png) | ![Android Reader](android/screenshots/Reader.png) |

| Scrollable Reader Settings | AI Colorization & Panel Studio | About & Open-Source Credits |
| :---: | :---: | :---: |
| ![Android Reader Settings](android/screenshots/ReaderSettings.png) | ![Android AI Studio](android/screenshots/AIStudio.png) | ![Android About](android/screenshots/About.png) |

---

## ✨ Features

### 📚 Manga Discovery & Multi-Source Search
- **Kotatsu-Redo Parser Ecosystem:** Powered by `kotatsu-parsers-redo`, supporting online catalog browsing, Popular/Latest/New/Top Rated sorting, content-type filters (`All`, `Manga`, `Comics`, `Manhwa`, `Manhua`, `NSFW`), language filters, and genre chips.
- **Concurrent Global Search:** Query enabled sources concurrently without blocking the UI when individual sources respond slowly, complete with per-source error reporting and retry controls.
- **Source Health & Migration:** Built-in source enable/disable toggles, live availability/latency diagnostics, and **Find Alternatives** source migration.

### 📖 Desktop Reader, Webtoon & Panel Reading Modes
- **Reading Modes:**
  - **Single Page** (with fit modes: `Fit Screen`, `Fit Width`, `Fit Height`, `Original Size`, plus `RTL`/`LTR` direction)
  - **Two-Page Spread** (with spread page offset control)
  - **Webtoon Scroll** (continuous vertical scrolling with auto-detection for Manhwa/Manhua/Webtoons via metadata & tall strip aspect ratio, `↑`/`↓`/`Page Up`/`Page Down` keyboard scrolling, 25%–500% zoom and 20%–100% width scaling, spacing, auto-scroll, and 90° clockwise/counterclockwise image rotation + portrait/landscape orientation handling)
  - **Horizontal Strip**
- **AI-Assisted Panel Reading Mode:**
  - Detects individual comic/manga panels via local ONNX models (`RF-DETR` / `YOLOv26n`) or geometric contour fallback, crops and zooms each panel cleanly at high readability, and follows your selected `LTR` / `RTL` reading direction.
  - Includes an interactive **Overlay & Boundary Editor** to inspect, add, resize, reorder, or delete panel boxes, plus a first-time onboarding guide and persistent panel coordinate caching (`%USERPROFILE%\.kotatsu-desktop.fork\panel_cache`).
- **Desktop Controls & Memory:** Cursor-centered `Ctrl + Scroll` zoom, drag-to-pan, double-click zoom toggle, mouse back/forward navigation, auto-hiding HUD, right-click image preview, page bookmarks, and per-manga reader preferences.

### 🎨 Local AI Black-and-White Manga Colorization (ONNX Runtime)
Runs **100% locally on Windows** (CPU baseline with optional DirectML GPU acceleration and automatic CPU fallback — no cloud APIs or accounts required after model download):
- **14 Verified Open-Source ONNX Models Across 3 Resource Tiers** *(downloaded on demand with SHA-256 verification)*:
  - **Lightweight:** `Mini-UNet MobileNetV3 (v3.0)` (~15.3 MB, Unlicense), `Manga Colorizer v2 (INT8)` (~31.0 MB, MIT)
  - **Balanced:** `Manga Colorization v2 (FP16)` (~58.8 MB, MIT), `Manga Colorization v2 (FP16-Safe)` (~58.9 MB, MIT), `ColorUNet-Manga-61M (FP16)` (~63.1 MB, MIT), `DDColor-Tiny Dual-Decoder` (~117.3 MB, Apache-2.0), `Manga Colorization v2 (FP32)` (~117.3 MB, Apache-2.0)
  - **High Quality:** `ColorUNet-Manga-61M (FP32)` (~125.9 MB, MIT), `ColorUNet-Manga-61M (Reference-Guided)` (~116.7 MB, MIT), `Manga Light Colorizer v6 (GAN)` (~182.5 MB, CC-BY-NC-SA-4.0), `Manga Light Colorizer v6 + SAM 2.1` (~286.4 MB, CC-BY-NC-SA-4.0), `DDColor Artistic (Large)` (~447.9 MB, Apache-2.0), `DDColor Paper (Large)` (~447.9 MB, Apache-2.0), `Sana Manga Coloring (600M DiT INT8)` (~2.52 GB, Apache-2.0)
- **Presets & 8 Color Output Styles:** Content-aware presets (`Auto`, `Manga`, `Manhwa / Webtoon`, `Manhua`, `Comics`, `Illustration`, `Dark Ink Wash`) and visual styles (`Natural Anime`, `Vibrant Anime`, `Soft Pastel`, `Cinematic`, `Watercolor`, `Manga Print Color`, `Dark Fantasy`, `Custom Palette`), plus optional color-reference image guidance.
- **Side-by-Side Comparison & Export:** Interactive **Side-by-Side**, **Before/After Slider**, **Original Only**, **Colorized Only**, and **Model A vs Model B** previews; **Original | AI Colorized** toggle inside the reader; save individual colorized PNG pages or **Export CBZ** of a colorized chapter without modifying original source files.

### 💾 Library, History, Downloads & Android Sync
- **Library & History Management:** Custom categories, right-click context menus with high-res cover preview, reading progress tracking, incognito mode, single/multi-select/clear-all history deletion with undo, and restart persistence.
- **Offline Downloads Manager:** Queue single chapters or batches with pause/resume/retry, speed & storage reporting, `.cbz`/`.zip` archive import, `.cbz` export, and corrupted download verification.
- **Trackers & Android Companion Sync:**
  - Native **Android App** (`android/`, package `com.margacis2.kotatsuredofork.companion`, `v1.0.5`) with standalone multi-source discovery, dedicated Trending-by-Genre screen, Search back-stack & filter memory, QR & manual pairing over cert-pinned TLS (`kotatsu-pair://v1` with Mobile Hotspot & Wi-Fi support), **bidirectional chunked CBZ sharing** (Windows ↔ Android with HTTP `Range`/chunk resume, SHA-256 verification, and non-destructive `.kotatsu_color/` layer bundling so PC-colorized chapters open colored by default on mobile while preserving B&W originals), **exact chapter + page reading progress sync** with target prompt, auto-sync, and encrypted cloud/file handoff, a simplified fullscreen multi-mode mobile reader, **professional AI benchmark & device telemetry report** with searchable manga picker and atomic history persistence, **in-app Review & Bug Report** with optional screenshot upload and Google Sheet integration, and **on-device / PC-offloaded ONNX AI colorization & Hybrid AI Manga Translation**.
  - Two-way tracker integration (**AniList**, **MangaBaka**), **Kotatsu Sync Server** (`kotatsuredo.app` / self-hosted `kotatsu-syncserver`), legacy LAN HTTP bridge ([docs/ANDROID_SYNC_COMPATIBILITY.md](docs/ANDROID_SYNC_COMPATIBILITY.md)), JSON backup/export, and Android Kotatsu `.bk.zip` import.

---

## 💻 Supported Platforms

- **Windows 10 & Windows 11 (x64):** Primary release target with native `.msi` installer (including bundled Java 21 runtime, Desktop/Start Menu shortcuts, and automated upgrade support) and standalone Portable `.zip`.
- **Android 8.0+ (API 26–36, Native App):** Native Kotlin + Jetpack Compose Android app (`:android:app`, `com.margacis2.kotatsuredofork.companion`) for ARM64 / ARMv7 phones & tablets with standalone manga browsing, offline reading, AI colorization, and LAN companion sync.
- **Linux (Source / Gradle):** Compose Multiplatform JVM desktop application (`:desktopApp:run`, `:desktopApp:packageDeb`, `:desktopApp:packageRpm`) with JDK 21+.

---

## 🚀 Installation (v1.0.5)

Download **`v1.0.5`** from the [**Releases Page**](https://github.com/margacis2/Kotatsu-Desktop/releases/latest):

### Windows 10 / 11

#### Option 1: Windows Installer (`.msi` or `.exe`) — *Recommended*
1. Download **`Kotatsu-Redo-Fork-1.0.5-Windows-x64.msi`** (or **`Kotatsu-Redo-Fork-1.0.5-Windows-x64.exe`**).
2. Double-click the installer *(if SmartScreen prompts, click **More info → Run anyway**)*.
   - **Upgrading or uninstalling:** Run the `1.0.5` installer directly—Windows Installer closes any background tray instances automatically, upgrades seamlessly without reboot prompts, and preserves all your data.
3. Launch **Kotatsu-Redo (Fork)** from your Desktop or Start Menu shortcut.

### Android 8.0+ (`.apk`) — `v1.0.5`
1. Download **`Kotatsu-Redo-Fork-1.0.5-Android-arm64-v8a.apk`** *(recommended for modern 64-bit phones/tablets)* from the [`v1.0.5` release](https://github.com/margacis2/Kotatsu-Desktop/releases/tag/v1.0.5).
2. Install on your Android device (package ID: `com.margacis2.kotatsuredofork.companion`).
3. Use standalone or pair with **Kotatsu-Redo (Fork)** on Windows over Wi-Fi / hotspot via QR code or pairing code.

> **User Data Preservation:** Settings, library, history, bookmarks, downloads, cached images, ONNX models, and colorization caches are stored cleanly in **`%USERPROFILE%\.kotatsu-desktop.fork`** (on Windows) / **`~/.kotatsu-desktop.fork`** (on Linux), completely separate from installation binaries. Uninstalling or upgrading via MSI preserves your user data.

---

## ⌨️ Keyboard Shortcuts

| Shortcut | Action |
| :--- | :--- |
| `↑` / `↓` | Smoothly scroll up / down in Webtoon mode (or step page / chapter outside Webtoon mode) |
| `←` / `→` or `Page Up` / `Page Down` | Previous / Next page (or scroll smoothly in Webtoon mode; respects RTL and advances/rewinds chapter at boundaries) |
| `Space` / `Shift + Space` | Next / Previous page (or scroll smoothly in Webtoon mode, configurable in Settings) |
| `Home` / `End` | Jump to first / last page of the chapter |
| `Backspace` / `Alt + ←` | Navigate backward *(automatically disabled while typing or deleting in search/filter fields)* |
| `Esc` | Exit fullscreen, dismiss active overlay/preview, or close the Reader back to Details |
| `Ctrl + +` / `Ctrl + -` / `Ctrl + 0` | Zoom in / Zoom out / Reset zoom *(or use `Ctrl + Mouse Wheel` at cursor)* |
| `Ctrl + R` / `Ctrl + Shift + R` | Rotate page 90° clockwise / counterclockwise |
| `N` / `P` | Next / Previous chapter |
| `B` | Toggle page bookmark |
| `H` | Show / hide Reader HUD |
| `F11` *(and optional `F`)* | Toggle borderless fullscreen |
| `F` / `W` / `G` / `O` | Fit screen / Fit width / Fit height / Original size *(when `F` fullscreen alt is disabled)* |
| `R` | Toggle Right-to-Left / Left-to-Right reading direction |
| `Ctrl + F` | Focus global search bar outside the Reader |

---

## 🔧 Troubleshooting

- **Slow/first-run ONNX model downloads or low-RAM systems:** Open the **AI Manga Colorization Studio**, select the **Lightweight** tier (`Mini-UNet MobileNetV3` or `Manga Colorizer v2 INT8`), and configure CPU threads / tile size under **Settings → Downloads & Storage / AI Colorization**.
- **GPU / Driver rendering glitches on older GPUs:** Launch from PowerShell with software rendering:
  ```powershell
  $env:SKIKO_RENDER_API = "SOFTWARE"
  .\KotatsuDesktop.exe
  ```
- **Portable launch error:** Ensure the entire `Kotatsu-Redo-Fork-1.0.3-Windows-x64-Portable.zip` archive is extracted before launching `KotatsuDesktop.exe`.
- **Upgrading from very old builds (`<= v0.2.0`):** If upgrading from an ancient pre-fork build produces a JVM launcher conflict, uninstall the pre-fork binary in Windows **Apps & Features** first (`%USERPROFILE%\.kotatsu-desktop.fork` remains untouched) and install `Kotatsu-Redo-Fork-1.0.3-Windows-x64.msi`.

---

## 🛠️ Building from Source

### Prerequisites
- **JDK 21** (JetBrains Runtime / Zulu / Temurin 21)
- **WiX Toolset 3.x** (handled automatically via Gradle `:downloadWix`/`:unzipWix` on Windows)
- **Android SDK (API 37.2 build platform)** for compiling `:androidApp` APKs

### Commands
```powershell
# Run desktop app in development mode
.\gradlew :desktopApp:run --no-daemon

# Run companion core, Android unit tests, and desktop verification tests
.\gradlew :companionCore:test :android:app:testDebugUnitTest :shared:jvmTest --no-daemon

# Build standalone portable desktop folder (output: desktopApp/build/compose/releases/main/app/KotatsuDesktop)
.\gradlew :desktopApp:createDistributable --no-daemon

# Build Windows .msi installer (output: desktopApp/build/compose/releases/main/msi/)
.\gradlew :desktopApp:packageMsi --no-daemon

# Build R8-shrunk Android release APKs (arm64-v8a ~20.1 MB, armeabi-v7a ~18.9 MB, universal ~65.4 MB)
.\gradlew :android:app:assembleRelease --no-daemon
```

---

## 🙏 Attribution & Third-Party Licenses

### Original Project
This application is an **unofficial community-developed desktop fork** based on the open-source [**Kotatsu-Redo**](https://github.com/Kotatsu-Redo/Kotatsu-Redo) project (`GPL-3.0`) and its parser library `kotatsu-parsers-redo`.

Credit and appreciation go to the original **Kotatsu** & **Kotatsu-Redo** maintainers and verified contributors, including **Koitharu** (original Kotatsu creator), **ztimms73** (Kotatsu-Redo maintainer), **clquwu**, **Atraphone**, **infyProductions**, **oersen**, **gekka200**, **dragonx943**, **Anonymouss76**, and community translators.

### Fork Maintainer
- **GitHub Profile:** [https://github.com/margacis2](https://github.com/margacis2)
- **Fork Repository:** [https://github.com/margacis2/Kotatsu-Desktop](https://github.com/margacis2/Kotatsu-Desktop)

### Open-Source Libraries & AI Models
- **Kotlin** (`2.5.0`) & **Kotlinx Coroutines / Serialization** — Apache-2.0
- **JetBrains Compose Multiplatform, Material 3 & Skiko** (`1.13.0`) — Apache-2.0
- **kotatsu-parsers-redo** — GPL-3.0
- **Coil 3** (`3.7.0`) & **OkHttp / DoH** (`5.5.1`) — Apache-2.0
- **Microsoft ONNX Runtime** (`1.32.0`, Windows & Android) — MIT
- **ZXing Core, Apache PDFBox, Commons Compress, WebP ImageIO, XZ** — Apache-2.0 / Public Domain
- **SQLite-JDBC & junrar** — Apache-2.0 / Junrar License
- **Jsoup** (`1.24.1`) — MIT
- **Open-Source ONNX Colorization & Panel Models** — Unlicense (`Mini-UNet`), MIT (`MangaColorV2`, `ColorUNet-Manga`), Apache-2.0 (`DDColor`, `Sana Manga Coloring`), CC-BY-NC-SA-4.0 (`Manga Light Colorizer v6` by `sharky172`), YOLO Panel Detector

---

## ⚖️ License & Disclaimer

Licensed under the **GNU General Public License v3.0 ([LICENSE](LICENSE))**.  
All mandatory upstream copyright and license notices are preserved in full.

This project is an unofficial community fork and is not affiliated with or endorsed by the original Kotatsu or Kotatsu-Redo developers. It does not host or distribute any manga content; all online content is retrieved directly by the user from third-party sources.

### Content and Copyright Disclaimer

Kotatsu Desktop is an open-source manga reading application that accesses publicly available content through third-party source parsers.

The application does not host, upload, store, or distribute copyrighted manga content on its own servers. Content is retrieved directly from third-party websites and sources accessible through the internet.

Kotatsu Desktop provides reading, offline library management, AI-assisted translation, image colourization, and cross-device synchronization features.

We are not affiliated with, endorsed by, or responsible for third-party content providers. All copyrights and intellectual property rights belong to their respective owners.

Users are responsible for ensuring that their access to and use of third-party content complies with applicable laws and the terms of the respective websites.
