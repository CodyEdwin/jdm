# Security Policy

## Supported versions

| Version | Supported |
| --- | --- |
| 1.0.x | Yes |
| < 1.0.0 | No |

## Reporting a vulnerability

Please **do not open a public issue** for security problems.

Use GitHub's private vulnerability reporting on the repository:

1. Go to <https://github.com/CodyEdwin/jdm/security/advisories/new>.
2. Describe the issue, affected version/component (desktop app, local API, Firefox extension), reproduction steps and impact.

If private advisories are unavailable, open a minimal public issue asking for a private contact channel without including exploit details. Please include a proof of concept or a failing test when possible. You can expect an acknowledgement and a fix or mitigation plan in the next release; this is a volunteer project, so no fixed response deadline is guaranteed. Please allow time for a fix before public disclosure.

## Scope

In scope:

- The JDM desktop app, download engine, SQLite persistence and local HTTP API (`dev.jdm.*`).
- The Firefox extension in `extension/`.
- Packaging scripts and build configuration in this repository.
- Security properties described in [README.md](README.md#security), [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md#security-model) and [docs/API.md](docs/API.md).

Out of scope:

- Vulnerabilities in third-party dependencies without a plausible impact on JDM (report them upstream; Dependabot alerts are enabled for this repository).
- Attacks that require an already-compromised local user account, browser profile, JVM or filesystem.
- Unsigned extension installation warnings, or Mozilla's temporary-add-on policy.
- Denial of service by someone who already possesses the API token or can write to `~/.jdm`.
- Servers sending malicious file content; JDM does not scan downloads for malware.

## Security model summary

- **Loopback only:** the API binds to `127.0.0.1`. Do not expose it through a reverse proxy, tunnel or port forwarding.
- **Token auth:** a 192-bit random token is required on every API call except CORS preflight. It is compared in constant time, never returned by the API and never logged. Rotating it in **Settings → Browser integration** updates the running server in place; the old token stops working immediately, without needing a port change.
- **Config and data permissions:** `~/.jdm` and its `parts` directory are created owner-only (`0700`), and config, SQLite DB/WAL/SHM and part files are owner-only (`0600`/`0700`) on POSIX filesystems. `config.json` saves use a unique temp file created `rw-------` from the start. On Windows, protect your user profile directory accordingly.
- **Pairing code = secret:** the `JDM1.…` code contains the token. Do not share screenshots or logs containing a real pairing code.
- **Header/redirect hygiene:** request headers supplied through the API are sanitised; restricted/hop-by-hop headers, including engine-controlled `Range` and `If-Range`, are stripped; `Accept-Encoding` is forced to `identity`; `Cookie`, `Authorization` and `Proxy-Authorization` are dropped on cross-origin redirects; redirects are capped at 10 hops. Range requests use a strong ETag or Last-Modified for `If-Range`; 206 responses with a different strong ETag are rejected.
- **Untrusted filenames and integrity:** server and browser filenames are sanitised (separators, control characters, Windows-reserved names, hidden/dot names, length limits) and writes always target the configured/resolved directory. Completed files are published without replacement (atomic hard link / serialized non-replacing move); collision handling never overwrites an existing file. Unknown-length replacement bodies and checksum mismatches are rejected.
- **Blast radius of a leaked token:** a local caller with the token can enqueue URLs (writing files under the JDM user's permissions with sanitised names), read download metadata, and delete records or completed files. It cannot read arbitrary files, execute programs or open local folders through the API.
- **Firefox extension:** the extension's own network requests go only to `127.0.0.1`, with no analytics, telemetry or remote calls. It holds HTTP(S) `host_permissions` because Firefox requires host access for `cookies.getAll()` on the download's host; cookies are read only for the exact URL being handed off (plus a URL pasted into the popup), kept in `storage.local` only for the token/port, and forwarded only to local JDM. The extension injects no content scripts into pages.

## Hardening checklist for users

- Keep JDM and your browser updated.
- Use the default loopback binding; never port-forward the API.
- Regenerate the API token if you accidentally share a pairing code or `config.json`; the old token is invalidated immediately.
- If you do not want the extension to have broad HTTP(S) host access (needed for authenticated download cookies), do not install it or remove those host permissions and accept that authenticated downloads fall back to Firefox.
- Use the file-deletion confirmation consciously: `DELETE …?deleteFile=true` removes the completed output file.
- Treat downloaded files from untrusted sources with the same caution as any browser download.
