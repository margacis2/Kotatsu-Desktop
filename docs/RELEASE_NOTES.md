# Kotatsu-Redo (Fork) v0.4.9 – Windows & Android Companion Release Notes

## What's New in v0.4.9
- **Expanded AI Manga Colorization Catalog (14 Models)**: Integrated **Manga Light Colorizer v6 + SAM 2.1**, **Sana Manga Coloring (600M DiT INT8)**, **ColorUNet-Manga-61M (Reference-Guided)**, and **Manga Colorization v2 (FP32)** with automatic **Manga Light v6** recommendation and real/zero SAM feature support.
- **Batch White & Blank Page Resilience**: Fixed batch colorization halting on solid-white divider pages, blank spreads, or undecodable frames across both Desktop and Android so multi-page jobs proceed uninterrupted.
- **Webtoon Reading, Auto-Detection & Compact Windowing**: Added Manhwa/Manhua/Webtoon format auto-detection (`ComicFormatDetector` + tall strip aspect-ratio detection) defaulting to Webtoon Scroll when unconfigured, `↑`/`↓`/`Page Up`/`Page Down` smooth Webtoon scrolling, 25%–500% zoom + 20%–100% strip width scaling, compact `420×420 dp` minimum window sizing, and a horizontally scrollable top HUD bar.
- **Android Companion Application (`0.4.9-companion`)**: Added `:companionCore` and `:androidApp` featuring cert-pinned QR/manual LAN pairing, chunked resumable bidirectional CBZ transfers with SHA-256 verification, exact chapter+page progress sync, mobile multi-mode reader, and on-device ONNX Runtime colorization.

---

# Kotatsu-Redo (Fork) v0.4.8 – Windows Release Notes

## Overview
- **Branding & Identity**: Rebranded visible desktop branding, taskbar/tray titles, splash screen, shortcuts, and Windows Apps & Features metadata to **Kotatsu-Redo (Fork)** while keeping `%USERPROFILE%\.kotatsu-desktop` and MSI `UpgradeCode` compatibility intact.
- **About & Upstream Attribution**: Added a complete offline **About Kotatsu-Redo (Fork)** screen crediting the upstream **Kotatsu-Redo** project (`https://github.com/Kotatsu-Redo/Kotatsu-Redo`), verified contributors, open-source libraries, and the fork repository (`https://github.com/margacis2/Kotatsu-Desktop`).
- **AI Manga Colorization (ONNX Runtime)**: Supports optional local CPU/DirectML ONNX colorization models across 3 resource tiers, 8 visual color styles, reference color palette hints, before/after comparison slider/side-by-side preview, cached output toggles, and colorized chapter `.cbz` export.
- **Advanced Desktop Reader & Panel View**: Supports Single Page, Double-Page Spread, Webtoon/Vertical Scroll (with rotation & orientation controls), Horizontal Strip, and AI-assisted Panel View with RTL/LTR reading order and manual boundary overlay.
- **Windows Integration & Installer**: Working `0.4.7 → 0.4.8` MSI upgrades with downgrade protection (`JpPreventDowngrading`), shared Back/`Backspace`/`Alt+Left`/`Escape` debounced navigation, multi-resolution `.ico` assets, and standalone Portable ZIP builds.

## Build & Installation
- **Run from source**: `.\gradlew :desktopApp:run`
- **Run tests**: `.\gradlew :shared:jvmTest`
- **Build Portable Windows App**: `.\gradlew :desktopApp:createDistributable` (output in `desktopApp/build/compose/releases/main/app/KotatsuDesktop`)
- **Build Windows MSI Installer** *(requires WiX Toolset 3.x)*: `.\gradlew :desktopApp:packageMsi` (output in `desktopApp/build/compose/releases/main/msi`)
