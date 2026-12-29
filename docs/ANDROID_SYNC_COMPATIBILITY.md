# Android Reading Synchronization & Companion App Protocol

Kotatsu-Redo (Fork) supports **three** synchronization and sharing modes with Android:

---

## 1. Kotatsu-Redo Companion Native App (Cert-Pinned HTTPS / LAN v1)

The built-in native Android Companion app (`:androidApp`, applicationId `com.margacis2.kotatsuredofork.companion`, namespace `com.margacis2.kotatsu.companion`) pairs directly with the Windows desktop application over local Wi-Fi or a mobile hotspot—**no cloud server, account login, or internet access required**.

### Architecture & Security
- **Transport:** `HttpsServer` on desktop (`DEFAULT_COMPANION_HTTPS_PORT = 8443`, automatic fallback port if busy) using an ECDSA `secp256r1` (`SHA256withECDSA`) X.509 certificate generated per installation (`CompanionCrypto`).
- **Certificate Pinning:** The server's leaf SHA-256 fingerprint is embedded in the QR payload and UDP discovery beacons; Android pins every request against that exact fingerprint via `X509TrustManager` + `hostnameVerifier`.
- **Pairing (`kotatsu-pair://v1`):**
  - **QR Code:** `kotatsu-pair://v1?h=<hosts>&p=<port>&fp=<sha256>&c=<code>&e=<expiresAt>&n=<pcName>`
  - **Manual Code + Discovery:** 8-character Crockford code (`XXXX-XXXX`, 5-minute expiration, consumed on use, 5-attempt / 60s lockout) with UDP broadcast discovery on port `8766` and manual `IP:Port` fallback.
- **Session Credentials:** Each paired device receives a 256-bit bearer token stored encrypted on Android with Android Keystore (`AES/GCM/NoPadding`) and individually revocable from the **Devices** tab on Windows.

### Protocol v1 Endpoints (`COMPANION_PROTOCOL_VERSION = 1`)
| Endpoint | Method | Purpose |
| :--- | :--- | :--- |
| `/api/v1/pair` | `POST` | Exchanges expiring pairing code + device metadata for per-device bearer token |
| `/api/v1/status` | `GET` | Authenticated health, library counts, and pending outgoing queue count |
| `/api/v1/library/catalog` | `GET` | Lists local/downloaded/imported manga & chapters available on Windows |
| `/api/v1/library/cover/{mangaId}` | `GET` | Streams local/cached manga cover artwork |
| `/api/v1/cbz/prepare` | `POST` | Normalizes a Windows chapter folder or CBZ (`.kotatsu-meta.json` + `ComicInfo.xml`) for transfer |
| `/api/v1/cbz/download/{transferId}` | `GET` | Streaming download supporting HTTP `Range` / query `offset` resume (`256 KB` chunks) |
| `/api/v1/transfers/pending` | `GET` | Polls chapters queued from Windows via **Send to Android** |
| `/api/v1/transfers/status` | `POST` | Reports live bytes/speed/state and receives PC `ACTIVE` / `PAUSED` / `CANCELLED` controls |
| `/api/v1/cbz/upload/init` | `POST` | Starts/resumes an Android→Windows CBZ upload (`READY`, `DUPLICATE_EXISTS`, `SKIPPED`, `INSUFFICIENT_STORAGE`) |
| `/api/v1/cbz/upload/chunk/{uploadId}/{idx}` | `PUT` | Streams an individual 256 KB chunk using sparse seek writes (no whole-file RAM buffering) |
| `/api/v1/cbz/upload/commit/{uploadId}` | `POST` | Verifies full byte length + SHA-256 checksum and imports safely into Windows library |
| `/api/v1/sync/progress` | `POST` | Bidirectional reading progress & bookmark sync returning merged records + conflicts |

### Exact Progress Sync & Conflict Resolution (`CompanionSyncMerger`)
- Synchronizes canonical `seriesKey`, `syncKey`, `archiveSha256`, `mangaId`, `chapterId`, `chapterNumber`, `chapterTitle`, exact `pageIndex`, `totalPages`, `readingDirection`, `readChapterKeys`, bookmarks, and `updatedAt`.
- **Conflict Handling:** Newest timestamp wins without destroying older reading state; competing edits between distinct `deviceId`s trigger a recoverable `SyncConflictRecord` banner (**Keep Local** / **Use Synced Position**) on both Windows and Android.

---

## 2. Kotatsu Sync Server (Cloud / Self-Hosted `kotatsu-syncserver`)
- Compatible with `https://kotatsuredo.app` or any self-hosted `kotatsu-syncserver` instance via `POST /auth`, `GET/POST /resource/favourites`, and `GET/POST /resource/history`.
- Merges favorites, categories, and history using `updated_at` and `deleted_at` timestamps.
- Configure in **Settings → Tracking & Sync → Kotatsu Sync**.

## 3. Legacy Local Wi-Fi Bridge (`LocalLanSyncServer`)
- Built-in local HTTP server on port `8765` (`kotatsu-sync://pair?url=http://<lan-ip>:8765&token=<token>`) exposing `/status`, `/resource/favourites`, `/resource/history`, and `/resource/bookmarks` for external scripts or self-hosted bridges.
