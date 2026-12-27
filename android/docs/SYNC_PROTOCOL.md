# Kotatsu-Redo Windows <-> Android Sync & Transfer Protocol (v1)

Both Windows Desktop (`WindowsCompanionServer.kt`) and Native Android (`:android:core:sync`) share exact wire models from `:companionCore` (`CompanionProtocol.kt`).

## 1. Transport & Security
- **Discovery:** UDP broadcast probe `"KOTATSU_DISCOVER_V1"` on port `8766` → PC responds with `CompanionDiscoveryBeacon` JSON (`pcName`, `host`, `port`, `fingerprint`, `hasActiveCode`). Works on Wi-Fi LAN; manual IP:port fallback supports mobile hotspots.
- **Transport:** Mutual cert-pinned HTTPS on configurable port `8443` (default). Server generates/persists an EC `secp256r1` TLS certificate (`CompanionCrypto.loadOrCreateIdentity`).
- **Certificate Pinning:** Android validates the SHA-256 fingerprint of the leaf X.509 cert (`CompanionCrypto.buildPinnedTrustManager`). Arbitrary certificates are never blindly trusted.
- **Authentication:** Short-lived (`5 min`), single-use 8-character pairing code (lockout after 5 failures) exchanged at `POST /api/v1/pair` for a 256-bit random bearer token stored encrypted in `AndroidKeyStore` (`AES/GCM/NoPadding`, `SecureTokenVault`).

## 2. REST API Endpoints
- `POST /api/v1/pair` — Pairing code exchange (`PairExchangeRequest` -> `PairExchangeResponse`)
- `GET /api/v1/status` — PC connectivity & counts (`CompanionServerStatusDto`)
- `GET /api/v1/library/catalog` — Desktop downloaded & local CBZ catalog (`List<CompanionCatalogMangaDto>`)
- `GET /api/v1/library/cover/{mangaId}` — Cert-pinned authenticated cover streaming
- `POST /api/v1/cbz/prepare` — Prepares normalized `.cbz` + `.kotatsu-meta.json` + `ComicInfo.xml` & SHA-256 manifest (`CbzTransferManifest`)
- `GET /api/v1/cbz/download/{transferId}` — HTTP `Range: bytes=start-end` / query offset streaming chunk download (`206 Partial Content`)
- `GET /api/v1/transfers/pending?deviceId=...` — Queued outgoing Windows -> Android pushes
- `POST /api/v1/transfers/status` — Bidirectional progress & pause/cancel control feedback
- `POST /api/v1/cbz/upload/init` — Android -> Windows resumable upload session init (`UploadInitRequest` -> `UploadInitResponse` with `receivedChunkIndices`, duplicate/storage checks)
- `PUT /api/v1/cbz/upload/chunk/{uploadId}/{chunkIndex}` — Idempotent streaming chunk PUT
- `POST /api/v1/cbz/upload/commit/{uploadId}` — Full file size & SHA-256 verification before atomic import into Desktop library
- `POST /api/v1/sync/progress` — Exact reading progress, read chapter keys, and bookmark synchronization (`CompanionSyncRequest` -> `CompanionSyncResponse`)

## 3. Reading Progress Identity & Conflict Rules
- **Series Matching (`CompanionSyncMerger`):**
  1. Exact `archiveSha256` match for local archives
  2. Stable `seriesKey`: `online-series:<SOURCE>:<MANGA_ID>` or `cbz-series:<NORM_TITLE>:<SHA_12>`
  3. Fuzzy fallback resolution (`title`) when mapping online vs local copies
- **Chapter Mapping:** Resolves target chapter by `archiveSha256` → exact `chapterId` → matching `chapterNumber` (±`0.001f`) to preserve exact page spot even across differing chapter IDs.
- **Conflict Resolution:** Newest `updatedAt` wins (`isNewerThan`), `readChapterKeys` sets union together so history is never discarded, and simultaneous edits across distinct `deviceId`s emit a `SyncConflictRecord` selectable in both PC & Android UIs.
