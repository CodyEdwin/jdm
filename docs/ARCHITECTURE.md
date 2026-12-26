# JDM Architecture

This document describes how JDM is put together: the download engine, persistence, local API, desktop UI and Firefox extension, plus the concurrency and security rules that hold the pieces together.

## High-level view

```text
                        ┌────────────────────────────── JVM process (Jdm) ─────────────────────────────┐
                        │                                                                                │
  Firefox extension ────┼── HTTP 127.0.0.1 + token ──▶ ApiServer ─┐                                       │
  CLI (--add/--list) ───┼── HTTP 127.0.0.1 + token ──▶ (JDK HttpServer, virtual threads)                │
  curl / scripts ───────┘                                         │                                       │
                                                                 ▼                                       │
  FlatLaf Swing UI ──(direct calls + 500 ms polling)──▶ DownloadManager ◀── DownloadListener events    │
                                                         │  ├─ queue (LinkedHashMap, creation order)     │
                                                         │  ├─ activeTasks (id → DownloadTask)           │
                                                         │  ├─ SpeedLimiter (global token bucket)        │
                                                         │  ├─ HttpProbe + HttpClient                    │
                                                         │  └─ DownloadRepository (SQLite, WAL)          │
                                                         │                                               │
                                                         ▼                                               │
  per download: DownloadTask ─▶ N worker threads ─▶ HTTP Range GETs ─▶ ~/.jdm/parts/<id>/seg-N.part    │
                                                         │                                               │
  completion: validate parts ─▶ merge + SHA-256 ─▶ no-clobber publish ─▶ output file                  │
                        └────────────────────────────────────────────────────────────────────────────────┘
```

JDM is a single Maven module (`dev.jdm`). There are no background daemons, native messaging hosts, databases servers or cloud dependencies.

## Source map

| Package / file | Responsibility |
| --- | --- |
| `dev.jdm.Jdm` | Entry point. Parses `--home`, `--add`, `--list`, `--headless`, `--help`, `--version`; boots GUI + engine + API or the headless engine + API. |
| `dev.jdm.api.ApiServer` | Loopback HTTP server, routing, token auth, JSON mapping and validation. |
| `dev.jdm.engine.DownloadManager` | Public engine facade: enqueue, queue dispatch, pause/resume/retry/remove, config updates, shutdown, listeners. |
| `dev.jdm.engine.DownloadTask` | One run of one download: probe, planning, worker threads, retries, merge, checksum, move, cleanup. |
| `dev.jdm.engine.HttpSupport` | URL validation, header sanitisation, manual redirect following, range formatting, `Content-Range` parsing, HTTP client setup. |
| `dev.jdm.engine.HttpProbe` | One-byte range GET probe with HEAD fallback; produces `ProbeResult`. |
| `dev.jdm.engine.DownloadException`, `HttpStatusException` | Retryability-aware checked failures. |
| `dev.jdm.core.Download` | Thread-safe mutable download record; validates state transitions and produces immutable `DownloadSnapshot`s. |
| `dev.jdm.core.AppConfig` | JSON configuration, clamping, token generation, atomic owner-only save, pairing code. |
| `dev.jdm.core.SpeedLimiter` | Shared token-bucket bandwidth limiter. |
| `dev.jdm.core.Segment` | Byte range + progress. |
| `dev.jdm.repo.DownloadRepository` | SQLite schema and CRUD (downloads + segments). |
| `dev.jdm.util.*` | Filename sanitising/collision handling, Content-Disposition parsing, SHA-256, pairing code, formatting, JSON, file-tree deletion. |
| `dev.jdm.ui.*` | `MainFrame`, `DownloadTableModel`, `AddDownloadDialog`, `SettingsDialog`, `UiTheme`, `Icons`, `ClipboardSupport`, `RoundedPanel`. |
| `extension/*` | Firefox MV3 WebExtension: pure shared logic (`core.js`), background event page, popup, options. |

## Download engine

### States and queue

`DownloadStatus` has five values: `QUEUED`, `DOWNLOADING`, `PAUSED`, `COMPLETED`, `FAILED`. Removal (`DELETE`/Remove) deletes the record and parts instead of storing a cancelled state.

- `downloads` is a `LinkedHashMap<String, Download>` guarded by `DownloadManager.lock`. New downloads append at the end, so dispatch is FIFO in creation order.
- `activeTasks` maps download IDs to `ActiveTask { download, DownloadTask task, CountDownLatch done }`.
- `dispatch()` reserves queue slots **inside the lock** (so concurrent enqueues/finishes cannot exceed `maxConcurrentDownloads`), marks downloads `DOWNLOADING`, then persists and submits them to a cached daemon thread pool.
- When a task finishes, `runActive` removes it from `activeTasks`, counts down its latch, notifies listeners (only if the download is still present and the outcome is not `CANCELLED`), and calls `dispatch()` for the next queued item.
- Listener callbacks run on engine threads and must not assume the Swing EDT. `MainFrame` marshals tray notifications through `SwingUtilities.invokeLater` and otherwise polls `list()`.

### Probing

`HttpProbe.probe(url, headers)` sends `GET` with `Range: bytes=0-0` (30 s timeout, manual redirects, browser-like headers):

| Probe response | Interpretation |
| --- | --- |
| `206` with valid `Content-Range: bytes 0-0/N` | Size `N`, ranges supported if `N > 0`. Filename from `Content-Disposition` else final URL path. |
| `200` | Server ignored ranges → size from `Content-Length` (or `-1`), single-stream download. |
| `416` with `Content-Range: bytes */0` | Empty file (`size = 0`, no segments). |
| other `2xx` | Size from `Content-Length` if present, single-stream. |
| `400/403/405/406/416/501` | Retry the same URL as `HEAD`; accept 2xx HEAD metadata (`Accept-Ranges` decides range support). If HEAD also fails, surface the original GET status. |
| non-retryable `4xx` | `HttpStatusException`, marked non-retryable. |
| `408/425/429/5xx` (except 501/505) | `HttpStatusException`, retryable. |

Network `IOException`s are wrapped as retryable `DownloadException`s. Probe retries use the same backoff policy as workers: up to `maxRetries` retries (so `maxRetries + 1` attempts).

Why GET first instead of HEAD? Many CDNs reject or misreport HEAD; a one-byte range GET both verifies real range behaviour and retrieves validators. The response body is closed immediately.

### Planning segments

`DownloadTask.planSegments(probe, config, forceSingleStream)`:

- `size == 0` → no segments (an empty file is still merged/checksummed/moved).
- Range-capable, `size >= minSegmentSizeBytes` (default 256 KiB), `connectionsPerDownload > 1`, and not forced single-stream:
  - `count = min(connectionsPerDownload, max(1, size / 65536))` (never more than 64 KiB per segment)
  - remainder bytes are spread one each over the first segments so lengths sum exactly to `size`.
- Everything else → one segment `[0, size-1]` or `[0, -1]` for unknown length.

Probe metadata is applied to `Download` (size, ranges, ETag, Last-Modified, resolved filename). The final output path is reserved via `DownloadManager.reserveTargetPath`: under the manager lock it chooses a path with `FileNames.unique` (also treating paths already assigned to other download records, including not-yet-finished ones, as taken) **and stores it on the download before releasing the lock**. Two concurrent probes therefore cannot both reserve the same path; publication at completion repeats the check for external races.

### Workers

Each pending segment runs on its own daemon thread named `jdm-seg-<shortId>-<index>`, registered in the task's thread sets so pause/cancel/abort can interrupt it.

Per attempt, a worker:

1. Opens `~/.jdm/parts/<download-id>/seg-<index>.part` with `RandomAccessFile` (creating directories).
   - Known end: uses `min(checkpoint downloaded, actual file length)` as the resume offset, truncates any extra bytes written after the last checkpoint, seeks, and updates in-memory segment progress.
   - Unknown end: truncates the part and starts from zero (chunked streams cannot be resumed).
2. Sends `GET` with:
   - `Range: bytes=<segment.start + downloaded>-<segment.end>` when the segment has a known end;
   - `If-Range` on **every** ranged request (including offset 0 and retries): the strong stored ETag, or `Last-Modified` when the ETag is weak/missing. Weak ETags (`W/"…"`) are never sent in `If-Range` (RFC 9110 forbids it). This means an entity change between probing and the first segment request produces a `200` full response instead of `206` bytes from the new entity;
   - stored headers (Cookie, Referer, User-Agent, …) and forced `Accept-Encoding: identity`.
3. Handles the response:
   - **`206`**: validates `Content-Range` start == requested offset, end within the planned segment, and total == planned size (if both known). If the stored ETag and the response ETag differ under weak comparison (ignoring a `W/` prefix), it aborts with `EntityChangedException`; this covers servers that ignore `If-Range` and weak-only ETag servers where `If-Range` cannot be sent. Streams exactly the expected number of bytes through the speed limiter, writing 64 KiB buffer chunks, updating progress after each write. A short body is a retryable failure.
   - **`200`**: allowed only when the planned download is a single full segment starting at 0. A present `Content-Length` is checked against the planned size; validators are refreshed; the part is truncated to zero and the full body is written from offset 0. If the planned size is known but the `200` has **no** `Content-Length` (chunked replacement), the body is read to EOF rather than truncated at the stale size, and a final length different from the planned size raises `EntityChangedException` (fresh probe + restart). In a multi-segment plan a `200` means the server ignored ranges → `RangeUnsupportedException`.
   - **`416`**: `EntityChangedException` (the remote entity shrank/changed).
   - **`408/425/429/5xx`**: retryable segment failure; other statuses: permanent failure.
4. Classifies `IOException` during connect/send/read as retryable; write failures to the part file are permanent ("Cannot write to temporary download file"). Interrupts are mapped by control flags (cancel → pause → abort → unexpected interrupt = pause).
5. Retries retryable failures with exponential backoff `min(30 s, retryBaseDelayMillis × 2^(attempt-1))`; if bytes were written before the failure, the retry counter resets because forward progress was made. When retries are exhausted the segment fails permanently.

A failure (range ignored, entity changed, permanent HTTP error) sets `abortRequested`, interrupts the other workers and is re-raised after all workers exit. `AbortException`s from the interrupted siblings are ignored; the first real error wins.

### Orchestration loop

`DownloadTask.runWorkersAndWait` starts workers, then loops every ≤200 ms:

- Samples aggregate progress every 250 ms to update `speedBps`, and persists a checkpoint once per `checkpointIntervalMillis` (default 500 ms, clamped to ≥ 250 ms; the configured value is normalised on load).
- On the first worker error, sets `abortRequested` and interrupts workers.
- On pause/cancel, lets workers exit and only then propagates the signal, so all files are closed and final progress can be checkpointed.
- Clears the orchestrator's own interrupt flag while waiting (control flags carry the state), avoiding busy-spins after pause interrupts the orchestrator thread.

Restart loop in `run()`:

- `RangeUnsupportedException` → `forceSingleStream = true`, reset progress/path, re-probe and retry. The next plan creates one full-file segment; a `200` response is then accepted.
- `EntityChangedException` (from `If-Range` mismatch, 416, 206 ETag/total mismatch, size mismatch, or an unknown-length replacement body whose length differs) → reset progress, re-probe and retry (multi-segment if still advertised and no range rejection occurred).
- More than 3 restarts → permanent failure ("Server ignored byte-range requests repeatedly" / "Remote file changed repeatedly while downloading").

Combined with `If-Range` on every ranged request and the 206 ETag check, a same-size entity change between probing and segment requests cannot mix old and new bytes as long as the server supplies a strong ETag/Last-Modified (used in `If-Range`) or echoes a different ETag on 206 (weak comparison, so weak-only ETags are covered too). A server that supplies no ETag and no Last-Modified at all can still change undetected unless an expected SHA-256 is supplied.

### Pause, resume, cancel, retry

- **Pause** (`DownloadManager.pause`):
  - Queued: set `PAUSED`, persist, notify — no worker involvement.
  - Downloading: call `requestPause()` (sets flag, interrupts all task threads) outside the lock, wait on the task's `done` latch (60 s bound, in 200 ms slices), then report whether the download is `PAUSED`. The task catches `PauseException`, sets speed 0, marks `PAUSED` and persists exact segment progress + part files (or clean parts when the merge temp is removed mid-merge).
- **Resume** (`resume`): only `PAUSED` without an active task; marks `QUEUED`, persists, dispatches. Existing segments/part files are reused on the next run.
- **Retry** (`retry`): only `FAILED`; while holding the manager lock it deletes old parts and merge temp, resets metadata/progress/path, marks `QUEUED`, persists, and only then releases the lock, notifies and dispatches. Cleanup before publication prevents a concurrent enqueue/updateConfig dispatch from racing the delete. It always re-probes and starts from scratch.
- **Remove** (`remove`): requests cancel (interrupts task threads), waits for `done`, deletes the DB row, removes the record from memory, deletes parts directory and any merge temp. With `deleteFile=true` and a previously `COMPLETED` record, the output file is deleted too (best effort, warning on failure). If the task completes in the tiny race before cancel takes effect, removal still deletes the record and optionally the output.
- A `CANCELLED` outcome never persists state or notifies listeners; the wrapper skips notifications when the record is no longer in the map.

### Completion pipeline

`DownloadTask.finalizeDownload()`:

1. Validates every expected segment part exists and (for known lengths) has exactly the expected size. Missing/truncated parts produce a permanent error asking for retry.
2. Streams parts in index order into `<download-dir>/.jdm-<id>-merge.tmp`, updating a `MessageDigest` SHA-256 as it copies and checking control flags between chunks. The temp lives in the destination folder so it is on the same filesystem as the final file.
3. Checks total bytes against the expected size; mismatch is treated as an entity change (which can restart).
4. Verifies the optional expected SHA-256 (constant-time comparison). On mismatch: delete parts + merge temp, clear segments, fail with `"SHA-256 checksum mismatch: expected … but got …"`. No output file is produced.
5. **No-clobber publication** (`publishCompletedFile`) under a JVM-wide publication lock: picks the previously reserved `filePath`, or a new collision-free name via `uniqueTargetPath` if it exists or is reserved by another record. It then calls `Files.createLink(finalPath, mergeTemp)`: hard-link creation is atomic and fails with `FileAlreadyExistsException` if the target exists, unlike POSIX `ATOMIC_MOVE`/`rename(2)` which silently replaces it. On success the merge temp name is deleted (the final link is already complete). If links are unsupported on the filesystem, a serialized non-replacing `Files.move` is used instead. `FileAlreadyExistsException` from either path picks the next unique name, up to 10 attempts.
6. Updates `fileName`/`filePath`, marks `COMPLETED` (size, downloaded=size, checksum, completedAt, segments cleared, speed 0), persists the snapshot, deletes the parts directory, and removes any lingering merge temp in `finally` (including after pause/cancel/failure).

Peak disk usage is roughly twice the file size during the merge (all parts plus the merge temp). Parts are removed right after completion. Two downloads with the same filename cannot overwrite each other: target reservation happens during planning and publication repeats the check atomically.

### Failures and retryability

- Automatic: probe retries and per-segment retries described above. Retry counts reset after partial progress.
- Permanent (no automatic retry): `4xx` other than 408/425/429, exhausted retries, size/entity restart limit, missing parts, checksum mismatch, filesystem write failures.
- User-facing `FAILED.error` contains a readable message such as `HTTP 404 Not Found (host)` or `Network error: Connection refused (after 4 attempts)`.
- A failed download keeps its parts unless the failure was a checksum mismatch, so a user retry (which resets everything) or API inspection sees a consistent record. `FAILED` never auto-retries on restart.

### Shutdown and startup

- `DownloadManager.shutdown()` sets `shuttingDown`, requests pause on every active task, waits for them, then for each still-`PAUSED` download that was active at shutdown and `autoResume` is on, marks it `QUEUED` and persists. User-paused downloads are untouched. The executor is shut down and SQLite closed under the manager lock.
- Startup (`loadExisting`) reads all rows:
  - `DOWNLOADING` rows (process crashed/killed mid-transfer) → `QUEUED` if auto-resume, else `PAUSED`.
  - `QUEUED` rows stay queued if auto-resume is on, else become `PAUSED`.
  - `PAUSED`, `COMPLETED`, `FAILED` unchanged.
  - Then `dispatch()` starts queued work.
- Crash consistency: speed is sampled every 250 ms and checkpoints are persisted according to `checkpointIntervalMillis` (default 500 ms). On resume, each part is truncated to the persisted `downloaded` count, discarding any bytes written after the last checkpoint, then re-fetched. A crash during merge leaves a `.jdm-<id>-merge.tmp` that is deleted on the next attempt/cleanup; publication via hard link means the final name appears only once the complete merged file exists, so a completed file is never half-written or overwritten.

## Persistence (SQLite)

`DownloadRepository` opens `~/.jdm/jdm.db` with `journal_mode=WAL`, `synchronous=NORMAL`, `foreign_keys=ON`, `busy_timeout=5000`.

```sql
CREATE TABLE downloads (
  id TEXT PRIMARY KEY, url TEXT NOT NULL, file_name TEXT, file_name_hint TEXT,
  directory TEXT NOT NULL, file_path TEXT, size INTEGER NOT NULL DEFAULT -1,
  downloaded INTEGER NOT NULL DEFAULT 0, status TEXT NOT NULL, error TEXT,
  created_at INTEGER NOT NULL, completed_at INTEGER NOT NULL DEFAULT 0,
  etag TEXT, last_modified TEXT, supports_ranges INTEGER NOT NULL DEFAULT 0,
  headers_json TEXT, checksum_sha256 TEXT, expected_sha256 TEXT,
  connection_count INTEGER NOT NULL DEFAULT 0, speed_bps INTEGER NOT NULL DEFAULT 0
);
CREATE TABLE segments (
  download_id TEXT NOT NULL, idx INTEGER NOT NULL,
  start_offset INTEGER NOT NULL, end_offset INTEGER NOT NULL, downloaded INTEGER NOT NULL,
  PRIMARY KEY (download_id, idx),
  FOREIGN KEY (download_id) REFERENCES downloads(id) ON DELETE CASCADE
);
```

- `save(snapshot)` runs a single transaction: upsert the download row and replace its segment rows. All `DownloadRepository` methods are `synchronized` on the repository instance.
- `findAll()` orders by `created_at ASC, rowid ASC` (stable FIFO). Unknown status values or corrupt headers JSON raise `SQLException` rather than silently guessing.
- `headers` are stored as a JSON object; request order is preserved in memory via a `LinkedHashMap`.
- Segment rows are removed when a download completes (the snapshot has no segments) and when `DELETE` removes the download.

## Concurrency and locking rules

- **Lock order:** `DownloadManager.lock` → (`Download` monitor, `DownloadRepository` monitor). Tasks never acquire the manager lock while holding a `Download` monitor; `runActive` captures the snapshot before notifying listeners; `pause`/`remove` wait on latches *outside* `DownloadManager.lock`.
- `Download` methods are `synchronized`; mutable fields are guarded by the record monitor. `DownloadSnapshot` is immutable, with `List.copyOf`/`Map.copyOf` copies.
- Each task owns its threads and part files. `DownloadTask` flags are `volatile`; task thread sets are `ConcurrentHashMap.newKeySet()`.
- `pause`/`remove` wait for worker threads via `CountDownLatch` with a 60 s safety bound. Workers check flags before/after blocking reads, around limiter waits and between stream chunks; pause/cancel interrupts blocked reads and limiter waits for responsiveness.
- `SpeedLimiter` uses a private lock with `timedWait` slices (≤200 ms) so rate changes and interrupts are noticed promptly. It allows one second of burst tokens up to the rate (capped at 1 MiB initial tokens), then refills continuously.
- Progress writes happen only on worker threads; the orchestrator samples aggregate speed/checkpoints. `Download.updateSegmentProgress` recomputes the sum from segments, so aggregate progress cannot drift.

## HTTP policy

- `HttpClient` is built with a 20 s connect timeout, HTTP/2-capable default, and `followRedirects(NEVER)`. Redirects are implemented manually in `HttpSupport.send` (max 10 hops).
- On a cross-origin redirect (scheme/host/effective port differs), `Cookie`, `Authorization` and `Proxy-Authorization` are dropped. Other headers are preserved.
- `Accept-Encoding: identity` is forced; `User-Agent: JDM/1.0.0 (Java Download Manager)` and `Accept: */*` are defaults.
- Header names must be HTTP tokens; values are stripped of CR/LF and trimmed, empty values dropped, >8 KiB truncated, at most 64 headers. Restricted/hop-by-hop headers, including engine-controlled `Range` and `If-Range`, are removed (see [API.md](API.md)).
- Probe and worker requests use a 30 s request timeout for connection/headers. An interrupted thread (pause/cancel) aborts blocked operations. There is no separate mid-body idle timeout; a stalled server that never sends data can keep a read blocked until interrupt or socket failure. Pause/cancel interrupts the worker threads; the 60 s latch bound prevents a wedged worker from blocking removal forever (the task wrapper will not re-notify for a removed record).
- URL schemes are restricted to `http`/`https` with a non-empty host. API-provided URLs pass `HttpSupport.validateHttpUrl` before reaching the engine.

## Local API server

- `ApiServer` creates a `com.sun.net.httpserver.HttpServer` bound to `127.0.0.1` on the configured port, with 64 backlog and a virtual-thread-per-task executor.
- Routing is a small explicit dispatcher on `/api/v1`. Request bodies are capped at 128 KiB and parsed with Jackson (`FAIL_ON_UNKNOWN_PROPERTIES=false`).
- Errors are JSON `{"error":"…"}` with 400/401/404/405/409/413/500. 404/405 responses include sane `Allow` headers on known routes.
- CORS/security headers are applied to every response; `OPTIONS` returns 204 before auth so extension pages can preflight. All actual endpoints require the token. See [API.md](API.md) for the full contract.
- `ApiServer.updateToken(String)` swaps the token on the **existing listening socket** (volatile `tokenBytes`), so token-only rotation never tries to bind the same port twice and invalidates the old token immediately.
- The desktop app owns the server lifecycle. For a token-only change on the already-listening port, Settings calls `updateToken` in place. For a port move while the API is enabled, it creates the new server **first** on the new port (so a bind failure leaves the old server and settings intact), applies/saves config, then closes the old server. Disabling closes the old server after saving. If the API settings are unchanged, saving other settings (folder, theme, etc.) never touches or rebinds the API, so an initially busy port does not block unrelated settings. If the initial port is busy, the UI shows an amber **Browser bridge offline** indicator and Settings explains the error; downloads and the UI keep working without the API.
- `--headless` uses the same config/engine/server and waits on a latch; a JVM shutdown hook closes the server and shuts down the engine.

## Desktop UI

- **Toolkit:** Java 21 Swing with FlatLaf 3.8. `MainFrame.setupLookAndFeel` installs `FlatLightLaf`/`FlatDarkLaf`, global arcs, table spacing, scrollbars and menu bar colours. `UiTheme` derives all custom colours from `FlatLaf.isLafDark()` so light/dark are consistent.
- **MainFrame layout:** header, toolbar, filter chips + search, rounded card (table or empty state), details pane, status bar. The card is a `RoundedPanel` that paints a rounded surface and clips children.
- **Table:** `DownloadTableModel` feeds custom renderers: file badge + name + contextual subline, right-aligned size/speed/ETA, custom-painted progress bars (queued unknown-size rows show an empty bar, active unknown-size rows show indeterminate activity), status pills, header renderer. Row height 58 px, no grid lines, full-row selection.
- **Refresh model:** a 500 ms `javax.swing.Timer` calls `manager.list()`, sorts newest first, applies the active chip + search filter, updates chip counts, restores selection by download ID (or selects a newly added download), and refreshes details/status/action enablement. All UI mutations happen on the EDT.
- **Dialogs:** `AddDownloadDialog` validates one or more HTTP(S) URLs, folder, optional SHA-256 (single URL only), supports clipboard prefill and directory chooser. `SettingsDialog` has General and Browser integration tabs; pairing code preview updates live with port/token changes; token regeneration and copy buttons; an `Applier` callback returns an error string so bind/save failures keep the dialog open with an inline message. Regenerating the token alone rotates the live server in place; it never asks the user to change ports.
- **Theme switching:** `FlatLaf.setup(...)` + `applyGlobalUiDefaults()` update existing windows, then `MainFrame.rebuildUi()` recreates the content pane and menu bar under the new palette while preserving the search text, active filter and selected download ID. Dialogs recreate their own colours when reopened.
- **Tray and notifications:** if `SystemTray` is supported, a tray icon with Open / Pause all / Resume all / Exit is installed. `DownloadListener` events trigger tray messages when notifications are enabled. Window close minimizes to tray if configured and a tray exists. Desktop-opening failures and unavailable tray/desktop integration degrade gracefully.
- **Clipboard monitor:** when enabled, a 1.4 s timer reads the clipboard safely, accepts only a single HTTP(S) URL, deduplicates against the clipboard and current/known URLs, adds it with default settings and selects it. Exceptions are logged, never shown as modal errors.
- **Accessibility/quality:** tooltips on actions, keyboard shortcuts (`Ctrl+N`, `Ctrl+F`, `Ctrl+,`, `F5`, `Space`, `Delete`, `Enter`), mnemonics on menus, focusable table with action bindings, clear error dialogs, and no blocking network I/O on the EDT (pause waits for interrupt-driven workers only).

## Firefox extension

- **Files:** `manifest.json` (MV3, background scripts `core.js` + `background.js`, action popup, options page, permissions/host permissions, `strict_min_version 142.0`), `core.js` (pure logic + API helpers exposed as `globalThis.JdmCore` and CommonJS), `background.js` (event page), `popup.*`, `options.*`, `theme.css`, `icons/`.
- **Background responsibilities:**
  - `downloads.onCreated` → auto-capture handshake (inspect state → pause → forward cookies/payload → POST → cancel/erase, or resume on failure). If JDM accepted but `cancel()` rejects, the handler never resumes the browser copy; it leaves it paused and notifies (`jdm-handoff-cancel`). See [EXTENSION.md](EXTENSION.md#how-the-handoff-works).
  - Link context menu → manual handoff with notification.
  - Toolbar badge (`ON`/`OFF`/`!`/empty) refreshed from ping results on boot, install, storage change, handoff completion, popup message and a 1-minute alarm.
  - Failure notifications use a single notification ID so repeated failures update rather than stack.
  - `storage.onChanged` keeps cached settings in sync; `runtime.onMessage` answers `jdm-refresh-badge`.
  - All listeners are registered synchronously at top level; `boot()` ensures settings defaults, context menu and alarm exist on every event-page wake.
  - **Firefox pause behaviour:** Firefox reports a paused download as `state: "interrupted"` (resumable). The handler therefore inspects state *before* pausing and does not reject an `interrupted` state it caused itself. Without this, paused downloads would be left stranded — caught by the real-browser E2E test.
- **Cookies and host permissions:** `host_permissions` covers `http://*/*` and `https://*/*` because Firefox's `cookies.getAll()` requires host permission for the cookie's host; with only loopback access, authenticated downloads on remote hosts silently lost their cookies. Cookies are queried only for the handed-off URL (plus popup quick-send), with the matching cookie store, and forwarded only to local JDM. The extension's own network calls still target only `127.0.0.1`; it injects no content scripts.
- **Background tests:** `extension/test/background.test.js` loads `background.js` in a Node `vm` with a fake `browser.*` API and mocked `fetch`. It asserts pause→POST→cancel/erase with no resume on success, resume + failure notification when JDM is unreachable or rejects, **no resume when cancel fails after acceptance**, skip paths for disabled/unpaired/non-HTTP items, and context-menu handoff including cookie store selection.
- **Pure core (`core.js`):** settings normalisation, pairing-code parsing/encoding, URL validation, basename/extension helpers, payload construction, timeout-aware `fetch` against `http://127.0.0.1:<port>/api/v1`, ping/create/list helpers and error formatting. No DOM or WebExtension APIs are referenced, so Node tests exercise it directly.
- **Popup:** status pill/line, automatic-capture switch, URL quick-send form (cookies attached), inline feedback, Options button, prefill from direct-file active tab URL.
- **Options:** pairing textarea, manual port/token, clear pairing, live connection banner and Test button, auto-saved behaviour switches, failure count, inline notices, light/dark `prefers-color-scheme` styling, responsive two-column layout.
- **Privacy:** `host_permissions` includes HTTP(S) sites solely for per-URL cookie access; the manifest declares no data collection and the extension contacts only `127.0.0.1`. Permissions and the broader Firefox permission prompt are explained in [EXTENSION.md](EXTENSION.md#permissions-explained).

## Security model

**Assets:** API token, cookies/headers for downloads, local files (write access via `directory`/filename), and the browser download stream.

**Trust boundaries:**

1. **Untrusted network input:** URLs, redirects, headers, Content-Disposition names, Content-Range/Length, ETags, response bodies. Treated defensively: URL scheme/host validation, header sanitisation/restrictions (including `Range`/`If-Range`), safe-filename sanitising (`FileNames.sanitize` removes traversal characters, control characters, Windows-reserved names, hidden/dot names, length caps), UUID-based temp paths, strict range/content-length validation, strong-validator `If-Range` + 206 ETag checks, unknown-length body length checks, length totals, optional/actual checksum verification, and no-clobber publication (hard link / non-replacing move) that never overwrites an existing file.
2. **Local untrusted processes:** other local users/processes can reach loopback ports. Protection is the 192-bit token (constant-time comparison, in-place rotation), owner-only `~/.jdm` directory (`0700`), config and database/WAL/SHM files (`0600`) created owner-only, unique owner-only config temp files, and no sensitive data in unauthenticated responses. The token is never included in API output or logs; it is intentionally visible in the local Settings dialog so you can copy the pairing code. Documentation screenshots use a synthetic test token.
3. **Malicious web pages:** a page can send requests to `127.0.0.1` (CORS `*` allows reading responses only for preflight-allowed requests without token, which fail with 401). It cannot know the token, cannot set `X-JDM-Token` without preflight, and even then gets 401. CORS `*` is not combined with cookies.
4. **Token leak impact:** with the token, a local caller can enqueue URLs (writing files to directories the JDM user can write, with sanitised names), read download metadata, and delete records/files via `deleteFile=true`. It cannot read arbitrary files, execute code or open folders (no open-folder endpoint). Regenerating the token revokes access immediately on the existing socket. This blast radius is documented and accepted for a loopback automation API.
5. **Pairing code:** contains the port and token; treated as a secret. It is parsed by the extension without network calls; the extension only stores it in `browser.storage.local`.

**Not defended against:** a compromised local account/browser profile, malicious JVM agents, someone with read access to your user's home directory, or upstream servers serving malicious content that you choose to open. No antivirus scanning is performed.

## Configuration and platform notes

- `~/.jdm` can be relocated with `--home <dir>` or `-Djdm.home=<dir>`; tests always use temporary directories. The home and `parts` directories are created owner-only (`0700`); SQLite DB/WAL/SHM files and part files/directories are set owner-only (`0600`/`0700`). `config.json` is written atomically via a **unique** same-directory temp file (`config.json.tmp-<uuid>`) created with `rw-------` from the start and moved with `ATOMIC_MOVE` when available. CLI `--add`/`--list` use `AppConfig.loadReadOnly`, so they never rewrite or create the config file.
- Config normalisation clamps connections 1–16, concurrency 1–10, port 1–65535 (invalid → 7380), speed ≥ 0, retries 0–10, segment threshold ≥ 1024 bytes, retry base ≥ 10 ms, checkpoint ≥ 250 ms, and regenerates invalid/missing tokens. Corrupt JSON is backed up as `config.json.corrupt-<timestamp>.bak` and defaults are created.
- The application requires Java 21 (virtual threads for the API server, records, pattern matching/switch expressions, `HttpClient`). SQLite JDBC bundles native SQLite binaries for common platforms.
- Maven Shade builds a single shaded JAR with `Main-Class: dev.jdm.Jdm`, merged `META-INF/services` (JDBC driver), dependency signatures stripped, `Multi-Release: true`. Maven wrapper 3.4.0 downloads Maven 3.9.16.

## Testing strategy

| Layer | Tests |
| --- | --- |
| Utilities/config/model | `FileNamesTest`, `ContentDispositionTest`, `HashingAndFormatsTest`, `PairingCodeTest`, `AppConfigTest`, `SpeedLimiterTest` |
| Persistence | `DownloadRepositoryTest` (round-trip snapshots, headers, segments, upsert, ordering, delete, corrupt rows) |
| HTTP probe/support | `HttpProbeTest` against `TestHttpServer` (ranges, no ranges, redirects + final filename, Content-Disposition hostile names, HEAD fallback, empty/chunked, error classification, cross-origin cookie stripping, header sanitisation, Content-Range parsing) |
| Engine | `DownloadManagerTest` (24 integration tests; see README for the list) using real HTTP requests to the embedded server, real SQLite files and real timers/retries |
| API | `ApiServerTest` (token auth and in-place rotation, CORS preflight, create/list/get/delete, header forwarding, pause/resume/retry state conflicts, validation and routing) |
| Extension logic | `extension/test/core.test.js` + `extension/test/background.test.js` (20 Node tests: Java-compatible pairing fixture, mocked fetch, jsdom-free `vm` background tests for accept/cancel/erase, fallback resume, cancel-failure no-resume, skip paths and context-menu handoff) |
| Extension packaging | `web-ext lint` (0 errors/0 warnings) and dynamic `npm run build:extension` |
| Live artifact | `scripts/smoke_e2e.py` — real fat JAR in `--headless` mode against a Python range server: auth, 4-connection download, SHA-256, pause/resume, list/delete |
| Real browser | `scripts/extension_e2e.js` — headless Firefox + Selenium + geckodriver against the built zip and real JDM `--headless`: pairing, popup handoff, automatic capture on `http://localhost` with HttpOnly cookie forwarding, exact 4 range requests + `If-Range`, browser copy cancelled, offline fallback, manual restore |
| UI | `scripts/generate-screenshots.sh` renders production components offscreen for visual review; screenshots are committed under `docs/assets/screenshots` |

The HTTP test double (`TestHttpServer`) supports ranges, ETag/If-Range-change responses, automatic entity flips after a chosen request count (for probe→worker races), a chunked-replacement swap endpoint, malformed-206/HEAD-fallback endpoint, lying range support, injectable 503 failures (first N or after N), throttling, cookie/header observation, chunked responses, HEAD-only/405 endpoints and request concurrency tracking. Engine tests use short retry base delays (10–50 ms), 250 ms checkpoints and bounded waits (`awaitIdle`, polling with timeouts) for deterministic, reasonably fast runs (full Maven suite ≈ 25 s on the development machine; 71 tests total).

## Trade-offs and limitations

- **Segmented HTTP only:** no BitTorrent, FTP, Metalink, HLS/DASH or video-site extraction; only HTTP(S) with `Range`.
- **No proxy/auth UI:** JVM system properties (`-Dhttps.proxyHost=…`) can be passed via `JAVA_TOOL_OPTIONS`/launcher, and extra request headers (including `Authorization`) can be supplied via the API, but there is no first-class proxy or login UI.
- **No download scheduler:** queue and concurrency are managed, but time-of-day scheduling is not implemented.
- **Pause latency:** pause/interrupt relies on worker interruptibility and a 60 s safety latch; a server that stalls mid-body without sending data can delay pause of that worker until interrupt is observed. Cancelling/removing still completes the cleanup once workers exit.
- **Peak disk usage:** parts + merge temp temporarily require about twice the final file size in the destination filesystem/parts filesystem.
- **Merge is sequential:** SHA-256 is computed during merge for correctness and simplicity rather than per segment in parallel; CPU cost is one pass over the file.
- **Unsigned extension:** store-quality automatic updates and persistent installs require Mozilla signing; the release ships an unsigned zip that is loaded temporarily.
- **Broad extension host permission:** Firefox requires HTTP(S) host access for `cookies.getAll()` on arbitrary download hosts. The permission is documented and limited in code to per-URL cookie lookups; it cannot be narrowed per download origin without optional-permission UX.
- **POST-generated downloads:** the WebExtension downloads API does not expose POST bodies. A download started by a form POST is handed to JDM as a GET URL; if the server rejects GET the browser copy resumes, but if it returns different 2xx content JDM downloads that content.
- **Validators:** if a server supplies neither a strong ETag nor Last-Modified (and does not echo a differing strong ETag), a same-size entity change between probe and transfer cannot be detected without an expected SHA-256.
- **Publication fallback:** no-clobber publication uses atomic hard links where available; filesystems without hard links fall back to a JVM-serialized non-replacing move, which is not atomic against a concurrent non-JDM writer.
- **Single instance:** there is no cross-process lock on `~/.jdm`; two desktop/headless instances pointed at the same home would conflict over SQLite and the API port. Use different `--home` + port pairs for parallel instances.
