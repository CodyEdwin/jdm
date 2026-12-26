# JDM Firefox Extension Guide

The JDM Firefox extension connects Firefox 142+ to the JDM desktop app. It is a Manifest V3 WebExtension with one job: get browser downloads into JDM without ever losing a download when JDM is not available.

- **Archive:** `dist/jdm-firefox-1.0.0.zip` (built by `npm run build:extension`, also attached to GitHub releases)
- **Source:** [`extension/`](../extension)
- **Add-on ID:** `jdm@codyedwin.dev`
- **Minimum Firefox:** 142

## Installation

The release archive is **not signed** by Mozilla. Standard Firefox release builds refuse unsigned add-ons, so you have three options:

| Option | Browser | Mozilla account | Survives Firefox restart |
| --- | --- | --- | --- |
| **A. Sideload with the helper script** | Firefox Developer Edition, Nightly or ESR | Not needed | Yes — permanent |
| **B. AMO unlisted signing** | Any Firefox (standard release included) | Needed (AMO API keys) | Yes — permanent |
| **C. Temporary add-on** (`about:debugging`) | Any Firefox | Not needed | No — removed on exit |

### A. Permanent installation with Firefox Developer Edition, Nightly or ESR

Mozilla allows unsigned add-ons to be installed permanently only in Developer Edition, Nightly and ESR, after setting `xpinstall.signatures.required` to `false`. The helper script does this safely for one profile:

1. Close Firefox using the target profile.
2. Build or download the extension archive (`npm run build:extension` → `dist/jdm-firefox-1.0.0.zip`, or use the release asset). If you need Firefox Developer Edition, install it from <https://www.mozilla.org/firefox/developer/> (or use your ESR/Nightly build).
3. Find the profile folder: in Firefox open `about:support` → **Profile Folder** → **Open Folder** (on Linux usually `~/.config/mozilla/firefox/<random>.default-release`).
4. Run:

```bash
./scripts/install-firefox-permanent.sh \
  --profile "$HOME/.config/mozilla/firefox/<random>.default-release" \
  --xpi dist/jdm-firefox-1.0.0.zip \
  --firefox-bin /path/to/firefox-developer-edition/firefox
```

What the script does:

- Verifies the archive's manifest ID (`jdm@codyedwin.dev`) and reads/reports its manifest version.
- Requires `--firefox-bin` for unsigned archives and refuses a standard release Firefox binary (override only with `--force-unsupported`, which will not make release Firefox load it). `--firefox-bin` stays optional for `--signed` and `--uninstall`.
- Refuses to touch a profile currently in use, handling Firefox's real Linux `lock` symlink format (`<ip>:+<pid>`, as well as bare PIDs and `<host>:<pid>`). A lock whose owner PID cannot be parsed fails closed; a stale lock for a non-running PID is ignored with a note. It also refuses a symlinked `user.js` or malformed/duplicated JDM marker blocks before modifying anything.
- Backs up `user.js`, `prefs.js`, `extensions.json` and any existing JDM XPI to `~/.local/share/jdm/backups/firefox-<timestamp>/` (directory `0700`, files `0600` because backups contain profile metadata).
- Copies the archive to `<profile>/extensions/jdm@codyedwin.dev.xpi`.
- Adds a marked block to `<profile>/user.js`:

```js
// BEGIN JDM PERMANENT EXTENSION
user_pref("xpinstall.signatures.required", false);
user_pref("xpinstall.whitelist.required", false);
user_pref("extensions.autoDisableScopes", 0);
// END JDM PERMANENT EXTENSION
```

5. Start Firefox Developer Edition / ESR / Nightly with that profile. The extension is installed with `location: app-profile` and stays installed across every restart. No “managed by your organization” policy banner is involved.
6. Open the extension Options and pair it with JDM (see [Pairing with JDM](#pairing-with-jdm)). Pairing is stored in the profile and also survives restarts.

Repeat for each profile you use. To update, close Firefox and run the same command with the new archive (it is idempotent and does not duplicate prefs). To remove:

```bash
./scripts/install-firefox-permanent.sh --profile "<profile-dir>" --uninstall
```

This deletes the JDM XPI and only the marked prefs block; your other `user.js` preferences are preserved. `--dry-run` previews all changes.

> **Profile upgrades:** Developer Edition 163+ is newer than Firefox 162 release. Opening an existing 162 profile with Developer Edition upgrades it once and release 162 will no longer open that profile. Back up the profile folder first if you may want to roll back. **On this machine JDM's setup uses `/opt/firefox-developer-edition` with a `/usr/local/bin/firefox-jdm` launcher (also wired to `firefox` and the desktop entry) and a full pre-upgrade backup under `~/.local/share/jdm/backups/`.** The backup directory contains `firefox-profile-and-config.tar.gz`, `firefox.desktop.orig` and `ROLLBACK.txt`. To roll back: close Firefox, remove the upgraded profile folder, extract the tarball into `~/.config/mozilla/firefox/`, restore `/usr/share/applications/firefox.desktop` from the backup, remove `~/.local/share/applications/firefox.desktop` and `/usr/local/bin/firefox-jdm` plus the `/usr/local/bin/firefox` symlink, then start Firefox 162 again.

### B. Permanent installation on standard Firefox via AMO signing

If you want to stay on standard Firefox release, sign the archive as an **unlisted** add-on (it stays out of public search):

1. Create API credentials at <https://addons.mozilla.org/developers/addon/api/key/>.
2. Sign with [`web-ext`](https://extensionworkshop.com/documentation/develop/web-ext-command-reference/#web-ext-sign):

```bash
npx web-ext sign --source-dir extension --artifacts-dir web-ext-artifacts --channel=unlisted \
  --api-key "$AMO_JWT_ISSUER" --api-secret "$AMO_JWT_SECRET"
```

3. Install the resulting signed `.xpi` from `web-ext-artifacts/` through `about:addons` → gear icon → **Install Add-on From File…**, or sideload it with the helper without touching security prefs:

```bash
./scripts/install-firefox-permanent.sh --profile "<profile-dir>" --xpi web-ext-artifacts/<signed-file>.xpi --signed
```

For managed fleets, Mozilla's Enterprise `ExtensionSettings` policy (`installation_mode: force_installed` with an `install_url`) can preinstall the **signed** XPI. Note: on standard release Firefox 162 a forced local unsigned XPI was rejected even with `xpinstall.signatures.required=false`; sign first.

### C. Temporary add-on (quick test / development)

1. Start JDM and make sure the status bar shows **Browser bridge online · 127.0.0.1:7380** (or another port if you changed it).
2. Open `about:debugging#/runtime/this-firefox` in Firefox.
3. Click **Load Temporary Add-on…**.
4. Select one of:
   - `dist/jdm-firefox-1.0.0.zip` (release archive)
   - `extension/manifest.json` from a source checkout
   - `~/.local/share/jdm/extension/manifest.json` after running `scripts/install-linux.sh`
5. The JDM icon appears in the toolbar. Temporary add-ons are removed when Firefox exits — use option A or B for a permanent install.

## Pairing with JDM

Pairing transfers the local API port and the per-install token from JDM to the extension as one copy/paste code.

1. In JDM open **Settings → Browser integration** (or click the browser bridge text in the status bar).
2. Click **Copy pairing code**. The code looks like `JDM1.eyJ2IjoxLCJwb3J0Ijo…`.
3. In Firefox open the extension's **Options** page (toolbar popup → **Options**, or `about:addons` → JDM → Preferences).
4. Paste the code into **Pairing code** and click **Pair & save**.
5. The status pill turns green (**Connected**) and the page shows the JDM API URL. The toolbar badge changes to **ON**.

What the pairing code contains: `JDM1.` followed by base64url-encoded JSON `{"v":1,"port":7380,"token":"…"}`. It is parsed locally by the extension; nothing is sent anywhere. Treat it like a password because it contains the API token.

### Manual connection settings

Expand **Manual connection settings** on the Options page to edit the port and API token directly. Both fields are validated (port 1–65535; token 16–128 URL-safe characters). This is useful for automation or if you copy the token from `~/.jdm/config.json`.

### Changing or revoking access

- In JDM **Settings → Browser integration**, click **Regenerate token** and save. Every existing pairing stops working until you paste a new pairing code into the extension.
- In the extension Options, click **Clear pairing** to remove the stored token.
- Disabling **Enable browser integration** in JDM stops the API server; the extension falls back to Firefox downloads until it is re-enabled.

## Using the extension

### Automatic capture

When a download starts in Firefox (link click, Save link as, direct file URL, etc.):

1. The extension's background event page receives `downloads.onCreated`.
2. If the extension is paired, automatic capture is on, and the URL is `http://` or `https://`, it pauses the Firefox download and reads the download item.
3. It gathers matching cookies for the URL (including HttpOnly cookies) from the same cookie store, the referrer (only when it is an HTTP(S) URL) and the browser's user agent.
4. It sends `POST /api/v1/downloads` to JDM with the URL, suggested filename and headers.
5. If JDM returns `201 Created`, the extension cancels and erases the Firefox download. JDM downloads the file with its own parallel/resumable engine.
6. If JDM is unreachable, times out or rejects the request, the extension resumes the paused Firefox download. Your download continues exactly as it would without the extension.
7. If JDM accepted the request but Firefox then refuses to cancel the browser item, the extension **never resumes** it (that would guarantee a duplicate). It leaves the item paused, shows a notification with ID `jdm-handoff-cancel` explaining how to remove the paused Firefox copy, and refreshes the badge.

Firefox reports a paused download as `interrupted` (with `canResume`), so the extension checks the state *before* pausing and only treats pre-existing completed/interrupted downloads as not capturable. The pause-first order closes the race where a small file finishes before the handoff request returns.

Status bar messages and notifications:

- **Success (automatic):** no notification is shown; JDM handles completion notifications itself.
- **Failure (automatic):** if **Failure notifications** is enabled, one notification with the ID `jdm-handoff-failure` is shown/updated explaining that Firefox kept the download. Repeated failures replace the previous notification rather than stacking.

### Context menu

Right-click any link on a page and choose **Download with JDM**. The extension:

- forwards the link URL, cookies for that URL, the page URL as referrer and your user agent to JDM;
- shows a notification (“Sent to JDM” or the error) and refreshes the toolbar badge.

If the extension is not paired yet, choosing the menu item opens the Options page instead. The context menu item is present even when automatic capture is turned off.

### Toolbar popup

Click the JDM toolbar icon to open the popup:

- **Status pill and line:** Checking… / Connected / Offline / Not paired, with the API address or an explanation.
- **Automatic capture switch:** turns automatic capture on or off. The setting is saved immediately. The switch is disabled until the extension is paired.
- **Send a file URL to JDM:** paste or type any HTTP(S) URL and press **Send**. The popup attaches cookies for that URL and posts it to JDM; success shows “Added to JDM: filename”.
- **Options:** opens the full settings page in a tab.

When the active tab is already a direct file URL (its path ends in a file extension such as `.zip` or `.pdf`), the popup pre-fills the input with that URL. Ordinary web pages are not pre-filled.

### Toolbar badge

| Badge | Colour | Meaning |
| --- | --- | --- |
| `ON` | Green | Paired, JDM reachable, automatic capture enabled. |
| `OFF` | Grey | Paired and JDM reachable, but automatic capture is switched off. Manual context-menu and popup handoff still work. |
| `!` | Red | Paired, but JDM is not answering on the configured port. Firefox will keep downloads until JDM is back. |
| *(empty)* | — | Not paired yet. Click the toolbar icon and follow the setup banner. |

The badge is refreshed when the extension starts or installs, when settings change, after handoff attempts, when the popup sends a refresh message, and once a minute via the `jdm-health` alarm.

### Options page

- **Connection banner:** current status, API address, and a **Test connection** button.
- **Pair with JDM:** pairing-code box, **Pair & save**, **Clear pairing**, and collapsible manual settings.
- **Behaviour:** Automatic capture and Failure notifications switches (saved automatically with inline confirmation).
- **How it works / Quick checklist:** short explanations of the handshake and requirements.

## Permissions explained

| Permission | Why it is needed |
| --- | --- |
| `downloads` | Observe new browser downloads (`onCreated`), pause/resume/cancel/erase them during handoff, and inspect their state/filename. |
| `cookies` | Forward cookies for the download URL so authenticated downloads (behind logins) work when JDM fetches them. Cookies are read only for the URL being handed off and the matching cookie store. |
| `storage` | Store settings (port, token, automatic capture, notifications) locally via `browser.storage.local`. |
| `contextMenus` | Add the **Download with JDM** link menu item. |
| `notifications` | Tell you when JDM could not be reached and Firefox kept a download, and confirm manual handoffs. |
| `alarms` | Refresh the toolbar badge periodically so `ON`/`!` reflects whether JDM is running. |
| `tabs` | Read the active tab URL in the popup so direct file URLs can be pre-filled. |
| Host permissions `http://*/*`, `https://*/*` | Firefox's `cookies.getAll()` requires host permission for the cookie's host. Without HTTP(S) host access, cookies could only be read for loopback URLs and authenticated remote downloads would silently lose their cookies. Access is used only for `cookies.getAll({url})` on the exact URL being handed off (plus the popup's quick-send URL). The extension does **not** inject content scripts, modify pages or read browsing history, and all of its own network requests go to `http://127.0.0.1:<port>`. |

> **Permission prompt:** because of the host permissions, Firefox may describe the add-on as able to “Access your data for all websites”. This is the standard warning for extensions that read cookies for arbitrary download hosts. If you prefer not to grant it, do not install the extension, or patch `host_permissions` down to loopback and accept that remote downloads will not get cookies (JDM will fall back to Firefox when the server rejects the unauthenticated request).

The manifest declares `browser_specific_settings.gecko.data_collection_permissions.required = ["none"]`: the extension collects and transmits no data anywhere except to your own JDM instance on `127.0.0.1`.

## How the handoff works

```text
Firefox downloads.onCreated(item)
        │
        ├─ autoCapture off / not paired / non-http(s) URL ─────────────▶ return (Firefox keeps it)
        │
        ├─ search(item.id) ── state !== "in_progress" ──────────────────▶ return (already finished/interrupted)
        │
        ├─ pause(item.id)  (failure here is tolerated)
        │
        ├─ cookies.getAll({url, storeId}) + buildHandoffPayload()
        │
        ├─ POST http://127.0.0.1:<port>/api/v1/downloads  (X-JDM-Token)
        │       │
        │       ├─ network error / timeout / non-2xx ──▶ resume(item.id) if paused; notify; badge refresh
        │       │
        │       └─ 201 { id, fileName, ... }
        │                 │
        │                 ├─ cancel(item.id); erase({ id })
        │                 ├─ cancel failed ──▶ keep it paused, notify "jdm-handoff-cancel" (never resume)
        │                 └─ refresh badge
        ▼
JDM probes the URL, stores the download, and runs the normal segmented engine.
```

The mocked background tests in `extension/test/background.test.js` pin this ordering: accepted handoffs cancel/erase and never call `resume()`, unreachable/rejected handoffs resume Firefox, and a rejected `cancel()` after acceptance does not resume the browser copy.

On JDM's side, cookies and `Referer` are kept in the stored request headers. Redirects are followed manually: `Cookie`, `Authorization` and `Proxy-Authorization` are dropped when a redirect goes to a different scheme/host/port, and `Accept-Encoding` is forced to `identity` so ranges map 1:1 to stored bytes. See [ARCHITECTURE.md](ARCHITECTURE.md) for details.

## Testing the extension

### Unit tests (always available)

```bash
npm ci
npm run test:extension      # node --test extension/test/*.test.js
npm run lint:extension      # web-ext lint (expects 0 errors, 0 warnings)
npm run build:extension     # dist/jdm-firefox-1.0.0.zip
```

The 20 Node tests cover pairing-code parsing (including a fixture generated by the Java encoder, proving cross-language compatibility), settings normalisation, URL/file filtering, payload construction, API request shape and error helpers (`extension/test/core.test.js`), plus background handoff behaviour against a mocked `browser.*` API: pause → POST → cancel/erase, offline/rejection fallback resume, cancel-failure no-resume, disabled/unpaired/non-HTTP skips, and context-menu cookie forwarding (`extension/test/background.test.js`).

### Real-browser end-to-end test (optional)

`scripts/extension_e2e.js` drives a real headless Firefox with Selenium:

```bash
npm ci
./mvnw -B -DskipTests package
npm run build:extension
# Firefox 142+ and geckodriver must be installed:
#   export FIREFOX_BIN=/usr/bin/firefox
#   export PATH="/path/to/geckodriver:$PATH"
npm run test:extension-e2e
```

The script starts its own range-capable media server and JDM `--headless` instance with an isolated data directory, launches headless Firefox with a temporary download folder, installs the built zip via `installAddon(..., true)`, and then checks:

1. The temporarily installed add-on reports ID `jdm@codyedwin.dev` and the Options page pairs successfully with a live JDM instance.
2. The popup shows **Connected** and hands a pasted URL to JDM; the file completes with the expected SHA-256.
3. Clicking a download link on a test page served from `http://localhost:<port>` (deliberately not the literal loopback address `127.0.0.1`) is auto-captured. The page sets an HttpOnly `jdm_session` cookie; the test asserts every JDM request for the file (probe + 4 segments) carried that cookie, `connectionCount` is exactly 4, exactly 4 ranged requests were made and each carried `If-Range`, the file completed with the expected SHA-256, and no copy remains in Firefox's download folder.
4. After changing the extension's manual port to an unused port (JDM unreachable), a browser download falls back to Firefox and is saved intact in Firefox's download folder; JDM never receives it.
5. Restoring the correct port reconnects without re-pairing.

On Linux, `MOZ_REMOTE_ALLOW_SYSTEM_ACCESS=1` is required for Selenium's chrome context (the script sets it automatically). Screenshots of the popup and Options page are written to `target/extension-e2e/`. The script is part of CI in the `extension-e2e` job.

## Troubleshooting

| Symptom | Fix |
| --- | --- |
| Popup says **Not paired** | Paste a pairing code from JDM **Settings → Browser integration** into the extension Options page and save. |
| Popup says **Offline** | Start the JDM desktop app. Confirm the port in JDM Settings matches the extension's manual port. If you changed JDM's port, paste a fresh pairing code. |
| Badge shows `!` while JDM is open | Another process may be using JDM's port (JDM reports “Browser bridge offline”); choose a free port in JDM Settings and re-pair. |
| Download starts in Firefox instead of JDM | Check that **Automatic capture** is on (popup switch or Options). Confirm the extension is paired and the toolbar badge says `ON`. Non-HTTP(S) links (`blob:`, `data:`, `file:`) are intentionally left to Firefox. |
| Downloaded file has the wrong name | JDM uses the browser's suggested filename when provided, otherwise `Content-Disposition` or the URL path. Remove the download and re-add it with an explicit `filename` through the API, or rename the completed file on disk. |
| Duplicate file appears in both JDM and Firefox | A very small file may finish before the pause takes effect, or Firefox may fail to cancel after JDM accepted (in which case the extension leaves the browser item paused and shows a “JDM has the download” notification instead of resuming it). Remove the paused/completed Firefox copy and keep JDM's. |
| Extension disappears after restarting Firefox | Temporary add-ons are not persistent. Load the zip again or sign the extension. |
| “Load Temporary Add-on” rejects the zip | Make sure you built it with `npm run build:extension` (or use `extension/manifest.json` directly) and that Firefox is 142 or newer. |

## Privacy

- No analytics, telemetry, ads or remote servers.
- Settings, including the API token, stay in `browser.storage.local` inside your Firefox profile.
- The extension's own network traffic is limited to `http://127.0.0.1:<configured port>`.
- Broad HTTP(S) host permission exists solely so Firefox's cookies API can return cookies for the handed-off download URL. Cookies are read only for that URL (and the quick-send URL you paste in the popup), only forwarded to your local JDM instance, and JDM strips them on cross-origin redirects.
- Uninstalling the extension removes its storage; revoke the old token in JDM by regenerating it (takes effect immediately on the existing API socket).

## Known limitations

- **POST-generated downloads:** Firefox's `downloads` API exposes only the URL, not a request body. If a site starts a download via a form POST, the extension hands the URL to JDM, which fetches it with GET. If the server rejects GET, Firefox's paused copy is resumed (safe fallback); if the server returns different content with a 2xx response, JDM accepts and downloads that response. Auto-capture is best suited to ordinary GET/download links.
- **Non-HTTP(S) URLs:** `blob:`, `data:`, `file:` and browser-internal downloads are left entirely to Firefox.
- **Small-file race:** a very small file can finish in the milliseconds before `pause()` takes effect; in that case there may briefly be two copies and the browser copy is not removable.
- **Unsigned archive:** permanent installation on standard Firefox release requires Mozilla signing (option B). Without signing, use Developer Edition, Nightly or ESR (option A); `about:debugging` temporary add-ons disappear when Firefox exits.
