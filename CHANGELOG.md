# Changelog

All notable changes to JDM are documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/) and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [Unreleased]

### Added

- **Permanent Firefox extension installer** (`scripts/install-firefox-permanent.sh`): sideloads the unsigned XPI into a Firefox Developer Edition, Nightly or ESR profile with `xpinstall.signatures.required=false`, backing up touched profile files owner-only (`0700`/`0600`) to `~/.local/share/jdm/backups/`; supports signed XPIs on standard Firefox (`--signed`), `--dry-run`, `--uninstall`, release-binary rejection for unsigned archives (requiring `--firefox-bin` for unsigned installs), archive manifest verification, live-profile lock detection for Firefox's real `<ip>:+<pid>` format (failing closed on unverifiable locks, ignoring stale ones), safe pref block rewriting (refusing symlinked or non-regular `user.js` and malformed markers, without blank-line growth), and clean validation of option arguments.
- **Installer self-test** (`scripts/test-install-firefox-permanent.sh`): eleven checks covering install, owner-only backups, idempotent reinstall, release rejection, signed mode, dry-run, uninstall, real-format live/unverifiable/stale lock handling, malformed and symlinked `user.js` refusal, required `--firefox-bin`, option value validation and help output.
- **Desktop shortcut**: `scripts/install-linux.sh` now also creates an executable `JDM.desktop` shortcut on the user's desktop (`--no-desktop-icon` to skip) and removes it on `--uninstall`.

### Changed

- README and `docs/EXTENSION.md` now document permanent Firefox installation routes (Developer Edition/Nightly/ESR sideloading without a Mozilla account, or AMO unlisted signing for standard Firefox) alongside the temporary `about:debugging` workflow, including the Enterprise `ExtensionSettings` policy caveat for unsigned XPIs (they are rejected on standard release Firefox).

## [1.0.0] — 2026-12-25

The first public release of JDM — Java Download Manager.

### Added

- **Desktop application (Java 21 + Swing + FlatLaf)**
  - Main window with toolbar, live-count filter chips, search, progress table, details pane and status bar.
  - Custom cell renderers: file-type badges, adaptive progress bars, speed/ETA columns, coloured status pills and error tooltips.
  - Light and dark themes with instant switching; rounded cards, custom vector icons and app icons for every size.
  - Add downloads dialog supporting multiple URLs, folder picker, clipboard pre-fill and optional expected SHA-256 (single URL).
  - Settings dialog with General and Browser integration tabs: download folder, parallel connections, concurrency, global speed limit, auto-resume, clipboard monitor, tray behaviour, notifications, theme, API port/token, token regeneration and pairing code copy.
  - System tray icon with Open / Pause all / Resume all / Exit, completion/failure notifications and minimize-to-tray.
  - Optional clipboard URL monitoring, right-click menu, keyboard shortcuts, open file/folder, copy URL/SHA-256 and remove-with-file deletion.
- **Download engine**
  - One-byte range GET probing with HEAD fallback; `Content-Disposition` (`filename*` included), final-URL redirect filename resolution and size/Accept-Ranges detection.
  - Multi-segment downloads with configurable connections (1–16), 64 KiB minimum segment size and automatic single-stream fallback for non-range servers.
  - Per-segment part files and `Range` resume. Every ranged request (including initial segments and retries) carries `If-Range` using a strong ETag or Last-Modified (weak ETags are never sent in `If-Range`), 206 responses whose ETag differs under weak comparison (including weak-only ETags) are discarded, and entity changes restart cleanly. Also detects servers that falsely advertise range support and chunked replacement bodies whose length differs from the probed size.
  - Pause/resume/cancel/retry, creation-order queue with concurrent-download limit, and pause/resume all.
  - Automatic retries with exponential backoff for probes and segments; retry count resets after forward progress; permanent 4xx errors fail fast.
  - Global token-bucket bandwidth limiter changeable at runtime.
  - SQLite persistence (WAL) of downloads and segment checkpoints; startup recovery honouring auto-resume; user-paused downloads stay paused.
  - Streaming SHA-256 of every completed file, optional expected-checksum verification with safe discard on mismatch, sequential merge and no-clobber publication via atomic hard link (serialized non-replacing move fallback), so an existing file is never overwritten.
  - Path-traversal-safe filename sanitising, Windows reserved-name handling, Unicode normalisation, truncation preserving extensions, collision-free naming and target reservations across active downloads so concurrent same-name completions cannot clobber each other.
  - Manual redirect handling (up to 10 hops) that strips `Cookie`/`Authorization`/`Proxy-Authorization` on cross-origin redirects, forces `Accept-Encoding: identity` and restricts untrusted headers.
- **Loopback REST API**
  - Token-protected JSON API bound to `127.0.0.1`: ping, list, create, get, pause, resume, retry, delete (`deleteFile=true` optional), CORS preflight, validation and consistent JSON errors.
  - Loopback-only Java `HttpServer` using virtual threads; 128 KiB request body cap.
  - API token can be rotated in place on the running server (same port), revoking the previous token immediately; unrelated settings saves never fail because the API is offline.
- **Firefox extension (Manifest V3, Firefox 142+)**
  - Automatic capture of Firefox downloads: pause browser item, forward URL/filename/cookies (including HttpOnly, for ordinary hostnames as well as loopback)/referrer/user agent to JDM, cancel and erase the browser copy on success, or resume it when JDM is unavailable or rejects the request. If cancel fails after JDM accepted, the browser copy is left paused and a notification explains how to remove it — it is never resumed.
  - HTTP(S) host permissions for per-URL `cookies.getAll()` access (required by Firefox for authenticated remote downloads), documented with its privacy implications.
  - “Download with JDM” context menu for links with cookie/referrer forwarding and notifications.
  - Toolbar popup with connection status, automatic-capture switch, quick-send URL form and direct-file pre-fill from the active tab.
  - Options page with pairing-code setup, manual port/token settings, connection test, live status banner and auto-saved preferences in a responsive light/dark layout.
  - Toolbar badge (`ON`, `OFF`, `!`, empty), health alarm, failure notifications and a pairing code (`JDM1.…`) shared with the Java desktop app.
  - Extension icons generated from the same source as the app icon.
- **CLI and automation**
  - `--headless` engine + API mode, `--add <url>`, `--list`, `--home <dir>`, `--version`, `--help`.
  - Python end-to-end smoke test (`scripts/smoke_e2e.py`) driving the real fat JAR through token auth, a 4-connection download with SHA-256 verification, pause/resume and deletion semantics.
  - Real-browser Selenium end-to-end test (`scripts/extension_e2e.js`) covering pairing, popup handoff, automatic capture on `http://localhost` with HttpOnly cookie forwarding, exact 4 range requests carrying `If-Range`, browser-copy cancellation, offline fallback and manual port restore.
  - Background handoff tests in Node (`extension/test/background.test.js`) with a mocked `browser.*` API and fetch covering accepted cancel/erase, offline/rejection resume, cancel-failure no-resume, skip paths and context-menu handoff.
- **Packaging and delivery**
  - Maven wrapper and shaded runnable JAR build.
  - `scripts/build-release.sh` producing the JAR, extension zip and `SHA256SUMS`, deriving names from `pom.xml`/`extension/manifest.json`/`package.json` and refusing mismatched versions; the release workflow also validates the tag against all three.
  - Linux per-user installer/uninstaller (`scripts/install-linux.sh`) with launcher, desktop entry, icons and extension packaging.
  - Offscreen screenshot generator (`scripts/generate-screenshots.sh`) for deterministic UI documentation.
  - GitHub Actions CI (Java verify + smoke, extension tests/lint/build, extension Selenium E2E), tag-driven release workflow, Dependabot configuration and issue templates.
- **Documentation**
  - README, Firefox extension guide, REST API reference, architecture and internals, security policy, contributing guide and this changelog.

### Security

- API token is a 192-bit random value, compared in constant time, never logged, rotatable in place, and stored in `config.json` with owner-only permissions where supported.
- `~/.jdm` and `parts` directories are created `0700`; config, database/WAL/SHM and part files are owner-only. Config saves write a unique temp file created `rw-------` from the start. Read-only CLI commands never rewrite config.
- API binds to `127.0.0.1` only; no remote endpoints, telemetry or third-party services.
- Cross-origin redirects cannot leak cookies or authorization headers; request headers through the API are sanitised, including engine-controlled `Range` and `If-Range`.
- Filenames from servers and browsers are untrusted input and are sanitised before use; temp files are keyed by server-generated UUIDs; completed files are published without ever replacing an existing file.
- Automatic capture forwards cookies only for the handed-off URL; the extension makes no network requests except to the local JDM API.
- No `open-folder`/file-execution endpoint is exposed over HTTP.

### Known limitations

- HTTP(S) segmented downloads only (no BitTorrent, HLS/DASH, FTP or video-site extraction).
- No built-in scheduler or proxy/login UI.
- Pause waits on worker interruptibility, bounded by a 60 second safety latch; a server that stalls mid-body without sending data can delay pausing that worker until interrupt takes effect.
- Temporary disk usage peaks at roughly twice the final file size during merge.
- Firefox extension is unsigned and must be loaded temporarily unless you sign it for your own use. It requests HTTP(S) host permissions for cookie access, which Firefox presents as “Access your data for all websites”.
- Downloads started by a form POST are handed to JDM as their URL only (the WebExtension downloads API exposes no request body); JDM fetches with GET, and a different 2xx response cannot be detected as a mismatch.
- If a server supplies no usable validator (no strong ETag, no Last-Modified, and no differing strong ETag on 206), a same-size entity change after probing can only be caught by supplying an expected SHA-256.
- No-clobber publication uses hard links where supported; filesystems without hard links fall back to a JVM-serialized non-replacing move.
- Tested on Linux with OpenJDK 21 and Firefox 162; macOS and Windows are supported by the Java/Swing/SQLite stack but were not exercised in the release verification environment.

[1.0.0]: https://github.com/CodyEdwin/jdm/releases/tag/v1.0.0
