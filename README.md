<p align="center">
  <img src="docs/assets/icon-256.png" width="112" height="112" alt="JDM icon" />
</p>

<h1 align="center">JDM — Java Download Manager</h1>

<p align="center">
  A fast, local-first, full-featured desktop download manager written in Java 21 — with a Firefox extension that automatically hands browser downloads to it.
</p>

<p align="center">
  <a href="https://github.com/CodyEdwin/jdm/actions/workflows/ci.yml"><img alt="CI" src="https://github.com/CodyEdwin/jdm/actions/workflows/ci.yml/badge.svg" /></a>
  <a href="LICENSE"><img alt="MIT License" src="https://img.shields.io/badge/license-MIT-blue.svg" /></a>
  <img alt="Java 21" src="https://img.shields.io/badge/Java-21-orange.svg" />
  <img alt="Firefox 142+" src="https://img.shields.io/badge/Firefox-142%2B-ff7139.svg" />
  <img alt="Version 1.0.0" src="https://img.shields.io/badge/version-1.0.0-blue.svg" />
</p>

![JDM desktop application in the light theme](docs/assets/screenshots/main-light.png)

## Why JDM?

Browsers are good at fetching web pages, not at managing large or unreliable downloads. JDM sits on your desktop, splits large files across parallel HTTP range requests, keeps its queue and progress in SQLite, and resumes cleanly even after a pause, a crash or a restart. The included Firefox extension makes it feel native: start a download in Firefox and JDM takes over automatically, while Firefox keeps the download untouched whenever JDM is unavailable.

Everything runs on your machine. The browser bridge listens only on `127.0.0.1` and every request is protected by a per-install token.

## Features

| Area | What you get |
| --- | --- |
| **Fast downloads** | Multi-segment HTTP range downloads (up to 16 connections per file), automatic single-stream fallback when a server does not support ranges, honest handling of servers that advertise ranges they ignore. |
| **Resume anything** | Pause, resume, cancel, retry and restart-safe checkpoints. Every ranged request carries `If-Range` using a strong ETag or Last-Modified, and 206 ETags are checked, so an entity change after probing restarts safely instead of mixing bytes from two versions. |
| **Queue control** | Configurable concurrent download limit, creation-order queue, pause/resume all, per-download retry, automatic retries with exponential backoff for transient errors. |
| **Bandwidth control** | Optional global speed limit (KB/s) shared by every download worker, changeable at runtime. |
| **Integrity** | SHA-256 computed for every completed file; optional expected SHA-256 in the Add dialog and API. A mismatch fails the download and never leaves a bad file behind. Unknown-length replacement bodies are read to EOF and rejected if their length differs. |
| **Safe file handling** | Content-Disposition filename parsing (including RFC 5987 `filename*`), path-traversal-safe sanitising, Windows reserved-name handling, target reservations across queued downloads, automatic `name (1).ext` collision avoidance, and no-clobber publication via atomic hard link (never overwrites an existing file). |
| **Firefox extension** | Automatic capture of browser downloads with cookies (including HttpOnly), referrer and user agent forwarded for authenticated downloads; context-menu “Download with JDM”, toolbar popup quick-send, pairing-code setup, options page, notifications and failure fallback that resumes the Firefox download. |
| **Local REST API** | Token-protected JSON API on `127.0.0.1` for the extension, scripts and the built-in CLI. See [docs/API.md](docs/API.md). |
| **Polished desktop UI** | FlatLaf light/dark themes, filter chips with live counts, instant search, custom progress and status rendering, file-type badges, details pane, tray icon and notifications, clipboard URL monitor, keyboard shortcuts. |
| **Cross-platform engine** | Java 21 + Swing runs on Linux, macOS and Windows. No native libraries beyond SQLite JDBC's bundled drivers. |
| **Headless mode** | `--headless` runs the engine and local API without a window — handy for servers, automation and CI smoke tests. |

## Screenshots

| Light theme | Dark theme |
| --- | --- |
| ![Main window, light](docs/assets/screenshots/main-light.png) | ![Main window, dark](docs/assets/screenshots/main-dark.png) |

| Browser integration settings | Add downloads |
| --- | --- |
| ![JDM Settings — Browser integration](docs/assets/screenshots/settings-integration-light.png) | ![Add downloads dialog](docs/assets/screenshots/add-download-light.png) |

| Firefox extension options | Toolbar popup |
| --- | --- |
| ![Extension options page](docs/assets/screenshots/extension-options.png) | ![Extension popup](docs/assets/screenshots/extension-popup.png) |

More images — the empty state, general settings and dark dialogs — live in [`docs/assets/screenshots`](docs/assets/screenshots). All screenshots are generated from the real production components; see [Regenerating screenshots](#regenerating-screenshots).

## Requirements

- **Java 21 or newer** to run JDM (the Maven wrapper downloads Maven automatically for builds).
- **Firefox 142 or newer** for the extension (required for the `data_collection_permissions` manifest key and current MV3 event-page behaviour).
- **Node.js 20+ and npm** only for extension tests, linting, packaging and the optional browser end-to-end test.
- **Python 3.9+** only for the end-to-end API smoke test (`scripts/smoke_e2e.py`, standard library only).

## Quick start

### 1. Build and run from source

```bash
./mvnw -B verify                 # compile, run all tests, build the fat JAR
java -jar target/jdm-1.0.0.jar   # launch the desktop app
```

On first launch JDM creates `~/.jdm/config.json`, `~/.jdm/jdm.db`, and saves downloads to `~/Downloads` by default. The browser bridge starts on `127.0.0.1:7380` with a freshly generated random token.

### 2. Build a complete release locally (optional)

```bash
./scripts/build-release.sh
```

This runs the Java and extension test suites, lints and packages the extension, and writes:

- `dist/jdm-1.0.0.jar` — runnable fat JAR
- `dist/jdm-firefox-1.0.0.zip` — Firefox extension archive
- `dist/SHA256SUMS` — checksums for both artifacts

### 3. Install for your user on Linux (optional)

```bash
./scripts/install-linux.sh
```

The installer copies the application to `~/.local/share/jdm`, adds a `jdm` launcher to `~/.local/bin`, installs icons and an application-menu entry, creates a clickable **JDM** shortcut on your desktop (`~/Desktop/JDM.desktop`, skip with `--no-desktop-icon`), and places the Firefox extension (archive and unpacked copy) under `~/.local/share/jdm`. Use `PREFIX=/some/prefix ./scripts/install-linux.sh` for another prefix and `./scripts/install-linux.sh --uninstall` to remove the app, menu entry and desktop shortcut. Your downloads, `~/.jdm` data and `~/.local/share/jdm/backups` are left untouched by uninstall.

## Connect the Firefox extension

The extension is shipped unsigned as `jdm-firefox-1.0.0.zip` (Firefox 142+). Standard Firefox release builds refuse unsigned add-ons, so choose one of these installation routes:

### A. Permanent, no Mozilla account — Firefox Developer Edition, Nightly or ESR

Mozilla permits unsigned add-ons permanently in Firefox Developer Edition, Nightly and ESR. Install Developer Edition (or use your ESR/Nightly build), close Firefox, then run the helper script against your profile:

```bash
./scripts/install-firefox-permanent.sh \
  --profile "$HOME/.config/mozilla/firefox/<random>.default-release" \
  --xpi dist/jdm-firefox-1.0.0.zip \
  --firefox-bin /path/to/firefox-developer-edition/firefox
```

Find `<profile>` at `about:support` → **Profile Folder**. For unsigned archives the script requires `--firefox-bin` and refuses standard Firefox release binaries; it also refuses a profile that is in use (including Firefox's `IP:+PID` lock format), unverifiable locks, symlinked `user.js` and malformed/duplicated prefs blocks before changing anything. The script backs up the files it touches with owner-only permissions, copies the XPI to `<profile>/extensions/jdm@codyedwin.dev.xpi`, and sets the required `user.js` preferences (`xpinstall.signatures.required=false`, whitelist off, sideload auto-disable off). Restart that Firefox: the extension is installed permanently (`location: app-profile`) and survives every restart. Undo with `--uninstall`; preview with `--dry-run`.

> **On the current machine:** JDM's setup uses `/opt/firefox-developer-edition` (163.0b7) through `/usr/local/bin/firefox-jdm` (also wired as `firefox` and the desktop/menu launcher) with the existing profile, which was backed up first under `~/.local/share/jdm/backups/`. The extension is installed permanently there.

### B. Permanent on standard Firefox — sign as an unlisted AMO add-on

If you need to stay on standard Firefox release, sign the extension with a Mozilla Add-ons account (see [docs/EXTENSION.md](docs/EXTENSION.md#b-permanent-installation-on-standard-firefox-via-amo-signing)):

```bash
npx web-ext sign --source-dir extension --artifacts-dir web-ext-artifacts --channel=unlisted \
  --api-key "$AMO_JWT_ISSUER" --api-secret "$AMO_JWT_SECRET"
```

Then install the signed `.xpi` via `about:addons` → **Install Add-on From File…**, or sideload it with `./scripts/install-firefox-permanent.sh --profile <dir> --xpi <signed.xpi> --signed`.

### C. Temporary test load — `about:debugging`

1. Start the JDM desktop app.
2. In JDM open **Settings → Browser integration** and click **Copy pairing code** (or copy the `JDM1.…` text directly).
3. In Firefox open `about:debugging#/runtime/this-firefox`, click **Load Temporary Add-on…**, and choose `dist/jdm-firefox-1.0.0.zip` or `extension/manifest.json`. Temporary add-ons are removed when Firefox exits.

### Pair and use

Whatever route you chose, open the JDM extension's **Options** page, paste the pairing code, and click **Pair & save**. The status pill turns green and shows **Connected**. Then download something in Firefox: JDM takes over automatically and the Firefox copy disappears. If JDM is not reachable, Firefox resumes and keeps the download.

Automatic capture is on by default. You can also right-click any link and choose **Download with JDM**, or use the toolbar popup to send a URL manually. A full walkthrough, badge states, permissions, installation details and troubleshooting are in [docs/EXTENSION.md](docs/EXTENSION.md).

## Using JDM

| Action | How |
| --- | --- |
| Add downloads | **Add URL** (`Ctrl+N`). Paste one URL per line, pick a folder, optionally provide an expected SHA-256 for a single URL. If the clipboard holds exactly one HTTP(S) URL it is pre-filled. |
| Filter and search | Click a filter chip (All, Downloading, Queued, Paused, Completed, Failed) and/or type in the search box (`Ctrl+F`). Counts update live. |
| Pause / resume | Select a row and press `Space` or the Pause/Resume button. Works for queued and active downloads; paused downloads keep their segment files. |
| Retry | Failed downloads show the error in the row; select and press **Retry** to restart from scratch. |
| Remove | `Delete` or **Remove**. For completed downloads you can also tick “Also delete the downloaded file from disk”. Active downloads are cancelled and temporary parts removed. |
| Open | Double-click a completed row or use **Open file** / **Open folder**. |
| Inspect | The details pane shows source URL, save path, segment/connection count, completion time and SHA-256. Right-click for copy URL / copy SHA-256. |
| Settings | `Ctrl+,` opens Settings. See below. |
| Tray | When the system tray is available, closing the window minimizes JDM to the tray and downloads keep running. Use the tray menu to reopen, pause/resume all, or exit. |
| Theme | **View → Light theme / Dark theme** switches instantly and is saved. |

### Settings reference

| Setting | Default | Notes |
| --- | --- | --- |
| Download folder | `~/Downloads` | Used for new downloads unless changed in the Add dialog. |
| Connections per download | `4` | 1–16 parallel range requests for range-capable files ≥ 256 KiB. |
| Maximum concurrent downloads | `3` | 1–10 downloads active at once; the rest wait in creation order. |
| Global speed limit | `0` (unlimited) | In KB/s, shared by every worker. |
| Auto-resume on startup | on | Unfinished downloads interrupted by exit or crash return to the queue. User-paused downloads stay paused. |
| Monitor clipboard | off | When on, copying a single HTTP(S) URL adds it to JDM once. |
| Minimize to tray on close | on | Only when a system tray is available. |
| Desktop notifications | on | Completion/failure notifications via the tray icon. |
| Appearance | Light | Light or Dark, applied immediately. |
| Browser integration | on | Loopback API; port, token, pairing code, regenerate token (rotates in place on the existing socket and revokes the old token immediately), enable/disable in the **Browser integration** tab. Saving unrelated settings still works if the API could not start. |

JDM stores configuration and state under `~/.jdm/` (override with `--home <dir>` or the `jdm.home` system property):

- `config.json` — settings and API token (owner-only permissions where supported; saves use a unique temp file created `0600` and renamed into place)
- `jdm.db` (+ `-wal`/`-shm`) — SQLite database with downloads, segment checkpoints and stored request headers (`0600`)
- `parts/<download-id>/seg-N.part` — temporary segment files while a download is active/paused (owner-only directories/files)

The data directory and parts directory are created with mode `0700` on POSIX filesystems.

## Command line

The same launcher also exposes a small CLI and a headless mode:

```text
jdm                    Launch the desktop application
jdm --headless         Run only the local API and download engine (no window)
jdm --add <url>        Queue a download in the running JDM instance
jdm --list             List downloads in the running JDM instance
jdm --home <dir>       Use a different JDM data directory (default: ~/.jdm)
jdm --version | --help
```

Examples:

```bash
java -jar target/jdm-1.0.0.jar --add "https://example.com/files/ubuntu.iso"
java -jar target/jdm-1.0.0.jar --list
java -jar target/jdm-1.0.0.jar --home /srv/jdm --headless
```

`--add` and `--list` read the port and token from the running instance's `config.json` and talk to its local API. `--headless` prints the API URL and data directory, then runs until it receives `SIGINT`/`SIGTERM`, shutting down cleanly (active downloads are checkpointed).

## Local REST API

The API is served on `http://127.0.0.1:<port>/api/v1` (default port `7380`). Every request needs the token from `config.json` (visible in **Settings → Browser integration**) in either header:

```http
X-JDM-Token: <token>
Authorization: Bearer <token>
```

```bash
TOKEN=$(python3 -c 'import json,os;print(json.load(open(os.path.expanduser("~/.jdm/config.json")))["apiToken"])')

curl -H "X-JDM-Token: $TOKEN" http://127.0.0.1:7380/api/v1/ping

curl -H "X-JDM-Token: $TOKEN" -H 'Content-Type: application/json' \
  -d '{"url":"https://example.com/file.zip","sha256":"<optional 64-hex sha256>"}' \
  http://127.0.0.1:7380/api/v1/downloads

curl -H "X-JDM-Token: $TOKEN" -X POST http://127.0.0.1:7380/api/v1/downloads/<id>/pause
curl -H "X-JDM-Token: $TOKEN" -X POST http://127.0.0.1:7380/api/v1/downloads/<id>/resume
curl -H "X-JDM-Token: $TOKEN" -X DELETE 'http://127.0.0.1:7380/api/v1/downloads/<id>?deleteFile=true'
```

Endpoints: `GET /ping`, `GET /downloads`, `POST /downloads`, `GET /downloads/{id}`, `POST /downloads/{id}/pause|resume|retry`, `DELETE /downloads/{id}[?deleteFile=true]`. Full request/response schemas, status codes, error format and security notes are in [docs/API.md](docs/API.md).

## How it works

```text
Firefox extension ──(127.0.0.1 + token)──▶ ApiServer ─┐
                                                       ▼
CLI / scripts ──────(127.0.0.1 + token)──▶ DownloadManager ──▶ queue + workers
                                                       │              │
                                            SQLite repository     HttpProbe + segmented HTTP ranges
                                                       │              │
                                                       └──────▶ parts → merge → SHA-256 → no-clobber publish
                                                                      │
                                                              FlatLaf Swing UI (polls snapshots)
```

- **Probe:** a one-byte `Range: bytes=0-0` GET (with HEAD fallback) discovers size, range support, filename, ETag and final URL.
- **Plan:** files ≥ 256 KiB on range-capable servers are split into up to `connectionsPerDownload` segments (minimum 64 KiB each); everything else uses one stream. Unknown-length chunked responses are supported as single streams.
- **Download:** each segment has its own part file and worker. Every ranged request sends `If-Range` with a strong ETag or Last-Modified (weak ETags are never used there), workers throttle through a shared token-bucket limiter, and transient failures retry with exponential backoff.
- **Checkpoint:** state, segments and aggregate progress are written to SQLite while downloading and on every state change; crash residue is truncated back to the last checkpoint before resuming.
- **Restart rules:** servers that ignore ranges trigger a single-stream restart; a failed `If-Range` check, mismatched 206 ETag, changed size or unknown-length replacement triggers a fresh probe and restart (at most 3 times), so mixed-version files are not produced when the server supplies a usable validator. If a server provides no strong ETag or Last-Modified at all, supply an expected SHA-256 to cover that edge.
- **Finish:** parts are verified for expected lengths, concatenated while computing SHA-256, checked against the optional expected digest, then published under a collision-free name without ever replacing an existing file (atomic hard link, or a serialized non-replacing move where hard links are unavailable). Mismatching data is discarded.

More detail — state machine, database schema, locking, redirect/header policy and extension handshake — is in [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md).

## Building, testing and development

| Command | What it does |
| --- | --- |
| `./mvnw -B verify` | Compiles and runs all Java unit/integration tests, then builds the shaded runnable JAR (`target/jdm-1.0.0.jar`). |
| `python3 scripts/smoke_e2e.py` | Starts a local range server and the real fat JAR in `--headless` mode, then verifies token auth, a 4-connection download with matching SHA-256, pause/resume across segments, listing and deletion. |
| `npm ci` | Installs Node tooling for extension development (`web-ext`, `selenium-webdriver`). |
| `npm run test:extension` | Runs the 20 Node tests (`node --test extension/test/*.test.js`): extension pure logic plus background handoff tests against a mocked `browser.*` API (fallback, cancel failure, context-menu handoff). |
| `npm run lint:extension` | Runs `web-ext lint` (0 errors, 0 warnings expected). |
| `npm run build:extension` | Packages `dist/jdm-firefox-1.0.0.zip` (tests excluded). |
| `npm run test:extension-e2e` | Optional real-Firefox end-to-end test (headless Firefox + geckodriver): installs the zip temporarily, pairs via the Options page, sends a URL from the popup, verifies automatic capture on `http://localhost` (HttpOnly cookie forwarded, exactly 4 range requests with `If-Range`, browser copy cancelled), the offline fallback and manual settings. Requires Firefox 142+ and `geckodriver` on `PATH`. |
| `bash scripts/test-install-firefox-permanent.sh` | Offline self-test for the permanent Firefox installer using a temporary profile and fake Firefox binaries (11 checks; requires `dist/jdm-firefox-*.zip`). |
| `./scripts/generate-screenshots.sh` | Re-renders all README screenshots offscreen from the real Swing components. Requires a graphical session. |
| `./scripts/build-release.sh` | Runs the full verification, packages the extension and writes `dist/` artifacts with `SHA256SUMS`. |
| `./scripts/install-firefox-permanent.sh --help` | Permanently sideloads the extension into a Developer Edition/Nightly/ESR profile (or a signed XPI into any profile), with backups and `--uninstall`. |

**Java test coverage** (JUnit 5, embedded range-capable HTTP server; 71 tests): segmented completion and byte/SHA checks, no-range single streams, lying range servers, pause/resume across manager restart, ETag changes while paused and between probe and segment requests (strong and weak-only), strong-validator `If-Range` on every ranged request, weak ETag exclusion from `If-Range`, weak-comparison 206 ETag checks, chunked replacement body length validation, concurrent same-name downloads, probe and worker retries/exhaustion, explicit retry after server recovery, expected-checksum mismatch, queue concurrency limit, global speed limiter, queued pause, active cancellation cleanup, auto-resume enabled/disabled, Content-Disposition collisions and name hints, empty and chunked files, malformed 206 HEAD fallback, permanent HTTP errors, in-place API token rotation, config read-only/temp-file/directory permissions, pairing/filename/hash/speed-limiter units, SQLite repository, and API auth/CRUD/validation tests.

**Extension E2E**: the optional Selenium test runs against real headless Firefox (including Firefox Developer Edition 163) and a live JDM `--headless` instance. It verifies installation, pairing, popup handoff, automatic capture on the non-loopback-literal hostname `localhost` (HttpOnly cookie forwarded, exactly 4 range requests with `If-Range`, browser copy cancelled, SHA-256 verified), offline fallback to Firefox, and manual port restore. See [docs/EXTENSION.md](docs/EXTENSION.md#testing-the-extension).

**Permanent-install self-test**: `bash scripts/test-install-firefox-permanent.sh` exercises the permanent installer in a temporary profile — install, idempotent reinstall, release-Firefox rejection for unsigned archives, `--signed` mode, dry-run, uninstall and in-use profile refusal.

### Project layout

```text
src/main/java/dev/jdm/
  Jdm.java                 entry point, CLI client, headless mode
  api/ApiServer.java       loopback token-protected JSON API
  core/                    model, config, download record, speed limiter, paths
  engine/                  HttpProbe, HttpSupport, DownloadManager, DownloadTask
  repo/DownloadRepository  SQLite persistence
  ui/                      MainFrame, dialogs, theme, icons, clipboard, table
  util/                    filenames, Content-Disposition, hashing, pairing, JSON
src/test/java/dev/jdm/     JUnit 5 tests + TestHttpServer fixture
extension/                 Firefox MV3 WebExtension (core.js, background.js, popup, options, tests)
docs/                      EXTENSION.md, API.md, ARCHITECTURE.md, screenshots
scripts/                   smoke_e2e.py, extension_e2e.js, build-release.sh, install-linux.sh,
                           install-firefox-permanent.sh, test-install-firefox-permanent.sh, screenshots
.github/workflows/         CI and tag-driven release workflows
```

## Security

- The API binds to `127.0.0.1` only, requires a 192-bit random token, never logs it, compares it in constant time, and can rotate it in place without rebinding the port. Config and database files under `~/.jdm` are created with owner-only permissions. CORS preflight is supported for extension pages, but cross-origin requests still need the token.
- Request headers supplied through the API/extension are sanitised; `Host`, `Content-Length`, `Range`, `If-Range`, hop-by-hop and similar restricted headers are dropped, `Accept-Encoding` is forced to `identity`, and `Cookie`/`Authorization`/`Proxy-Authorization` are removed when a redirect crosses origins. Redirects are followed manually with a 10-hop limit.
- Downloaded filenames and Content-Disposition values are treated as untrusted and sanitised before any path is built; temporary part filenames are derived from server-generated UUIDs, not user input. Final publication never replaces an existing file.
- The Firefox extension makes network requests only to `127.0.0.1`, with no analytics, telemetry or remote calls. It requests `downloads`, `cookies`, `storage`, `contextMenus`, `notifications`, `alarms` and `tabs`, plus HTTP(S) host permissions. The broad host permission is what Firefox requires for `cookies.getAll()` to read cookies for the exact download URL being handed off; the extension does not inject scripts into pages, read browsing history, or read cookies for any other URL.
- Treat the pairing code like a password: it contains the API token.

Please report vulnerabilities privately as described in [SECURITY.md](SECURITY.md).

## Documentation

- [Firefox extension guide](docs/EXTENSION.md)
- [REST API reference](docs/API.md)
- [Architecture and internals](docs/ARCHITECTURE.md)
- [Changelog](CHANGELOG.md)
- [Contributing](CONTRIBUTING.md)
- [Security policy](SECURITY.md)
- [MIT License](LICENSE)

## Regenerating screenshots

```bash
./scripts/generate-screenshots.sh            # desktop UI screenshots → docs/assets/screenshots
npm run build:extension
./mvnw -DskipTests package
npm run test:extension-e2e                   # also captures real Firefox extension screenshots in target/extension-e2e
```

The desktop screenshots use seeded in-memory records and real Swing components rendered offscreen, so they are deterministic and do not need network access.

## License

JDM is released under the [MIT License](LICENSE).
