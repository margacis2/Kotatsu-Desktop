# Kotatsu-Redo Native Android Architecture

## 1. Module Graph (`settings.gradle.kts`)

```
                      :companionCore (Shared Pure JVM: Protocol, TLS Pinning, SyncMerger, CBZ, ONNX Pixel Core)
                             ▲
        ┌────────────────────┼──────────────────────┬───────────────────────┐
        │                    │                      │                       │
:android:core:common  :android:core:database  :android:core:ai       :android:core:downloads
        ▲                    ▲                      ▲                       ▲
        ├─────── :android:core:design               │                       │
        ├─────── :android:core:network              │                       │
        └─────── :android:core:parser ──────────────┴───────────────────────┘
                             ▲                      ▲
                    :android:core:sync      :android:core:reader
                             ▲                      ▲
        ┌────────────────────┴──────────────────────┴───────────────────────┐
        │                        Feature Modules                             │
        │  home, discovery, search, manga-details, reader, library, history,│
        │  downloads, bookmarks, categories, ai, devices, settings           │
        └───────────────────────────────────────────────────────────────────┘
                                        ▲
                                  :android:app
```

## 2. Module Responsibilities

### `:android:core:common`
- App-wide coroutine dispatchers, formatting utilities, `AppSettings` / theme / reader enums, Comic format & webtoon auto-detector (`ComicFormatDetector`), and shared Android data models bridging DB/Parser/UI.

### `:android:core:design`
- Material 3 color systems (`Ink Obsidian`, `AMOLED Black`, `Paper Light`, `Midnight Blue`, `Sakura Pink`, `System Dynamic`), custom accent colors, typography, edge-to-edge helpers, reduced-motion helpers, reusable `MangaCoverArtwork`, adaptive `MangaCard`, loading/error/empty state components, and compact vector `AppIcons`.

### `:android:core:database`
- Forward-compatible SQLite database (`kotatsu_companion.db`, upgraded from **v1 -> v2**) preserving ALL existing `androidApp` tables (`kv_settings`, `paired_pcs`, `manga`, `chapters`, `reading_progress`, `bookmarks`, `transfers`, `sync_conflicts`, `colorized_pages`) and Keystore-encrypted tokens (`SecureTokenVault` using alias `kotatsu_companion_token_key_v1`).
- Adds full native library tables in v2: `favorites`, `categories`, `manga_categories`, `history`, `cached_manga`, `cached_chapters`, `updates_feed`, `download_queue`, `source_preferences`, `per_manga_reader_prefs`, `backups_meta`.
- Unified reactive `StateFlow` repository (`KotatsuAndroidStore`) so UI never blocks main thread on SQLite I/O.

### `:android:core:network`
- Shared `OkHttpClient` configured for Android: persistent `CookieJar`, DNS-over-HTTPS (Cloudflare / Google / AdGuard), optional HTTP/SOCKS proxy, custom User-Agent, `cf_clearance` cookie injection, FlareSolverr challenge solver hook, Image Proxy URL rewriting, and Coil 3 `ImageLoader` builder (plus authenticated cert-pinned client builder for paired PCs).

### `:android:core:parser`
- `AndroidMangaContext : MangaLoaderContext` integrating `ParsersBundleImpl` (`com.github.Kotatsu-Redo:kotatsu-parsers-redo:e3c7c00ce8`).
- `AndroidMangaRepository`: source catalog, health tracker (`SourceHealthRecord`), Popular/Latest/Recent browsing with filters & tags, concurrent multi-source search via `channelFlow`, manga details & chapter loading, page URL resolution, and throttled favorite update checking.
- Isolated `WebViewJsEvaluator` helper for parsers requiring `evaluateJs(...)` without turning the app into a WebView UI wrapper.

### `:android:core:downloads`
- `DownloadManager` + `WorkManager` foreground download workers for online manga chapters.
- Multi-format local archive importer/extractor (`AndroidArchiveExtractor`):
  - `.cbz` / `.zip` via streaming `CompanionCbzArchive`
  - `.cbr` / `.rar` via `junrar` (safe extraction guarding against path traversal)
  - `.cb7` / `.7z` and `.cbt` / `.tar` via `commons-compress` + `xz`
  - `.pdf` via native Android `android.graphics.pdf.PdfRenderer` (zero extra heavy dependency)
- Streaming `.cbz` export to user-chosen Document URI via Android Storage Access Framework (SAF).

### `:android:core:sync`
- Preserves 100% compatibility with Desktop `WindowsCompanionServer` (`/api/v1/*`, cert-pinned TLS `8443`, UDP `8766` LAN discovery):
  - `CompanionApiClient` (QR pairing, manual 8-char code pairing, status, catalog, progress sync)
  - `TransferManager` + `CompanionTransferWorker` (resumable 256 KB chunked bidirectional transfers, SHA-256 verification, duplicate prompt/policy, storage check)
  - `CompanionBackgroundSyncWorker` (`WorkManager` periodic Wi-Fi sync + immediate launch/reader-exit sync)

### `:android:core:ai`
- `AndroidColorizationManager`: on-demand download/pause/resume/delete/SHA-256 verification for all 13 catalog models, NNAPI/XNNPACK/CPU fallback `OrtSession`, thermal (`PowerManager`) & RAM (`ActivityManager`) guardrails, tile/page processing using `:companionCore`'s `ColorizationPixelCore`, MediaStore export.
- `AndroidPanelDetector` + `AndroidPanelModelManager`: ports Desktop's YOLO & RF-DETR ONNX panel detection & XY-cut reading-order sorting onto Android `Bitmap` + `onnxruntime-android` cleanly without `java.awt`.
- `HalftoneDescreener`: Android `Bitmap`/`IntArray` port for optional screentone smoothing.

### `:android:core:reader`
- `ReaderPageSource` abstraction unifying:
  - Online parser chapter pages (cached incrementally to disk cache & LRU bitmap cache)
  - Local `.cbz` chapters
  - Local extracted/imported `.cbr`/`.cb7`/`.cbt`/`.pdf` chapters
- `ReaderGeometry`: Android port of smart double-page spread pairing (`Cover +1` + wide spread detection), safe solid-margin border auto-crop, and smart edge letterbox background color sampling.

### `:android:feature:*` & `:android:app`
- Modular Jetpack Compose screens for `Home`, `Discover`, `Search`, `MangaDetails`, `Reader`, `Library`, `History`, `Downloads`, `Bookmarks`, `Categories`, `AI Studio`, `Devices`, and `Settings`.
- `:android:app` hosts `KotatsuAndroidApplication`, `MainActivity` with adaptive `NavigationBar` (compact widths) / `NavigationRail` (`width >= 600dp`), `WorkManager` periodic workers, and `ActivityResult` SAF/CameraX launchers.
