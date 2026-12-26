# Contributing to JDM

Thanks for taking the time to improve JDM. Bug reports, fixes, tests, documentation and thoughtful feature proposals are all welcome.

## Ground rules

- Be respectful and constructive. Harassment or personal attacks are not tolerated.
- Open an issue before starting large features or refactors so the design can be agreed first.
- Security reports go through [SECURITY.md](SECURITY.md), never public issues.
- By contributing, you agree that your contributions are licensed under the [MIT License](LICENSE).

## Development setup

You need:

- **Java 21+** (Temurin recommended). The Maven wrapper handles Maven itself.
- **Node.js 20+ and npm** for extension work and linting.
- **Firefox 142+** and **geckodriver** only if you want to run the real-browser end-to-end test.
- **Python 3.9+** only for `scripts/smoke_e2e.py`.

```bash
git clone https://github.com/CodyEdwin/jdm.git
cd jdm
./mvnw -B verify                 # Java tests + fat JAR
npm ci
npm run test:extension           # extension logic tests
npm run lint:extension           # web-ext lint
npm run build:extension          # dist/jdm-firefox-<version>.zip
bash scripts/test-install-firefox-permanent.sh   # permanent-install helper self-test
```

Optional end-to-end checks:

```bash
python3 scripts/smoke_e2e.py                 # real fat JAR, headless API, pause/resume/checksum
npm run build:extension
npm run test:extension-e2e                   # real headless Firefox + geckodriver
```

## Where things live

| Area | Location |
| --- | --- |
| Engine, API, model | `src/main/java/dev/jdm/{engine,api,core,repo,util}` |
| Swing UI | `src/main/java/dev/jdm/ui` |
| Java tests + HTTP test double | `src/test/java/dev/jdm` (see `engine/DownloadManagerTest`, `testsupport/TestHttpServer`) |
| Extension | `extension/` (`core.js` pure logic, `background.js`, popup/options pages) |
| Extension tests | `extension/test/core.test.js` |
| Browser E2E | `scripts/extension_e2e.js` |
| Packaging/install | `scripts/build-release.sh`, `scripts/install-linux.sh` |
| Docs | `README.md`, `docs/`, `CHANGELOG.md` |

Architecture and invariants are described in [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md). Read the engine and security sections before changing download, resume, locking or header behaviour.

## Coding guidelines

### Java

- Java 21, 4-space indentation, ~120 column soft limit, UTF-8, LF line endings (see `.editorconfig`).
- Follow the existing style: small focused classes, clear names, immutable `DownloadSnapshot` at boundaries, checked exceptions only where they carry meaning.
- Keep UI work on the Swing EDT. Engine/network work must never block the EDT; UI polls `DownloadManager.list()` and uses latches only inside engine operations.
- Respect the lock order (`DownloadManager.lock` → `Download` monitor / repository) and never wait on task latches while holding the manager lock.
- User-facing error messages should say what happened and, where useful, what to do next. Do not log tokens, cookies or other secrets.
- Add or update JUnit tests for every behaviour change. Engine changes should be exercised against `TestHttpServer` with real HTTP requests, real SQLite files in `@TempDir` and deterministic waits (`awaitIdle`, bounded polling) rather than long sleeps.

### Firefox extension

- Manifest V3 with separate `core.js` for pure logic; keep DOM/WebExtension APIs out of it so Node tests stay simple.
- No inline scripts or inline event handlers (extension CSP); all resource URLs are relative and local.
- Use `browser.*` promise APIs, register event listeners synchronously at top level, and tolerate event-page suspension.
- Automatic handoff must remain pause-first and must always resume the browser download on any failure path. Think through Firefox's `interrupted` state for paused downloads.
- Keep pairing codes and tokens out of logs, DOM placeholders and error messages.
- Update `extension/test/core.test.js` and `extension/test/background.test.js` (mocked `browser.*`/fetch) for logic and handoff changes, and `scripts/extension_e2e.js` plus docs for browser-visible behaviour.
- Never resume a browser download after JDM has accepted it, and always resume it when JDM is unreachable or rejects the request. Test both paths.

### Docs

- Update README and relevant `docs/*.md` in the same pull request as behaviour or UI changes.
- Add user-visible changes to `CHANGELOG.md` under the next version heading (`Unreleased` while in development).
- Screenshots are generated from real components; regenerate with `./scripts/generate-screenshots.sh` after visual changes and keep them compressed.

## Tests and quality gates

Before opening a pull request, run:

```bash
./mvnw -B verify
npm run test:extension
npm run lint:extension
npm run build:extension
bash scripts/test-install-firefox-permanent.sh
python3 scripts/smoke_e2e.py
```

When touching the extension's background script, popup or options page, also run `npm run test:extension-e2e` on a machine with Firefox 142+ and geckodriver. CI runs all of the above (including the Firefox E2E job).

A pull request should:

- stay focused on one problem;
- include tests that fail before the change and pass after it;
- keep `web-ext lint` at 0 errors and 0 warnings;
- update docs/changelog;
- describe how it was verified and note any platform-specific testing gaps.

## Releasing (maintainers)

1. Update versions (`pom.xml`, `package.json`, `extension/manifest.json`, docs screenshots/footer constants if version strings change), `CHANGELOG.md` and `docs/`.
2. Run `./scripts/build-release.sh` and the extension E2E test from a clean checkout; verify `dist/SHA256SUMS`.
3. Commit the release and tag `vX.Y.Z`.
4. Push the tag. The `release.yml` workflow re-runs verification, builds the artifacts and creates the GitHub Release with `jdm-X.Y.Z.jar`, `jdm-firefox-X.Y.Z.zip` and `SHA256SUMS`.
5. Verify the release assets and checksums from the published release.
