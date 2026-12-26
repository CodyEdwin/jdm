# JDM Local REST API

JDM runs a small JSON API on the loopback interface for the Firefox extension, the built-in CLI and your own scripts.

- **Base URL:** `http://127.0.0.1:<port>/api/v1` (default port `7380`)
- **Binding:** `127.0.0.1` only — never `0.0.0.0`, never a LAN address
- **Authentication:** every endpoint except `OPTIONS` preflight requires the token from `~/.jdm/config.json` (`apiToken`) or JDM **Settings → Browser integration**
- **Content type:** `application/json; charset=utf-8` for responses and for request bodies
- **Request body limit:** 128 KiB

## Authentication

Send the token in either header:

```http
X-JDM-Token: <apiToken>
```

or

```http
Authorization: Bearer <apiToken>
```

`X-JDM-Token` takes precedence when both are present. Tokens are 32-character URL-safe random strings (192 bits of entropy); comparison is constant-time on the server. Missing or invalid tokens receive `401 Unauthorized`:

```json
{ "error": "Unauthorized: missing or invalid JDM API token" }
```

The API has no user accounts, sessions or cookies. Tokens never appear in responses or logs. Regenerate the token in JDM Settings: the running server rotates its token **in place on the same socket** (no unbind/rebind), so the old token is rejected immediately and port-only conflicts cannot block revocation. Changing the port or enabling/disabling the API still rebinds or stops the listener.

## Endpoints

| Method | Path | Purpose | Success |
| --- | --- | --- | --- |
| `GET` | `/ping` | Health + identity check | `200` `{ok, app, name, version, port}` |
| `GET` | `/downloads` | List all downloads (oldest first) | `200` `[Download, …]` |
| `POST` | `/downloads` | Queue a download | `201` `Download` + `Location` |
| `GET` | `/downloads/{id}` | Fetch one download | `200` `Download` |
| `POST` | `/downloads/{id}/pause` | Pause a queued/downloading download | `200` `Download` (`PAUSED`) |
| `POST` | `/downloads/{id}/resume` | Resume a paused download | `200` `Download` (`QUEUED`/`DOWNLOADING`) |
| `POST` | `/downloads/{id}/retry` | Retry a failed download from scratch | `200` `Download` (`QUEUED`/`DOWNLOADING`) |
| `DELETE` | `/downloads/{id}[?deleteFile=true]` | Cancel/remove a download | `204` no body |
| `OPTIONS` | any `/api/v1/...` | CORS preflight (no token required) | `204` |

Wrong methods on a known route return `405` with an `Allow` header. Unknown routes return `404`.

### `GET /ping`

```bash
curl -s -H "X-JDM-Token: $TOKEN" http://127.0.0.1:7380/api/v1/ping
```

```json
{
  "ok": true,
  "app": "JDM",
  "name": "Java Download Manager",
  "version": "1.0.0",
  "port": 7380
}
```

Requires the token, so it doubles as a “is this JDM and is my token correct?” check. The extension's connection test and toolbar badge use it.

### `POST /downloads`

Request fields (unknown fields are ignored):

| Field | Type | Required | Notes |
| --- | --- | --- | --- |
| `url` | string | yes | Absolute `http://` or `https://` URL. Other schemes, missing hosts and malformed URLs return `400`. |
| `filename` | string | no | Suggested name. Only the final path component is kept and sanitised. When provided it takes precedence over names discovered during probing. |
| `directory` | string | no | Absolute or relative target folder. Defaults to the configured download folder. An existing non-directory path is rejected. Stored as an absolute, normalised path. |
| `headers` | object | no | Extra request headers, e.g. `{"Cookie": "...", "Referer": "..."}`. Values are sanitised; restricted headers (Host, Content-Length, Connection, Upgrade, Expect, Transfer-Encoding, TE, Keep-Alive, Proxy-Connection, Accept-Encoding, HTTP2-Settings, `Sec-WebSocket-*`, and the engine-controlled `Range` / `If-Range`) are dropped. `Accept-Encoding: identity` is always enforced. Up to 64 headers, 8 KiB per value. |
| `sha256` | string | no | Expected SHA-256 as 64 hex characters (case-insensitive). Also accepted under the alias `expectedSha256`. If the completed file does not match, the download fails, parts are discarded and no output file is left. |

```bash
curl -s -D - -H "X-JDM-Token: $TOKEN" -H 'Content-Type: application/json' \
  -d '{
        "url": "https://example.com/files/report.pdf",
        "filename": "annual-report.pdf",
        "sha256": "9d4e1c2b7a6f8091a2b3c4d5e6f708192a3b4c5d6e7f8091a2b3c4d5e6f70819"
      }' \
  http://127.0.0.1:7380/api/v1/downloads
```

Response: `201 Created`, `Location: /api/v1/downloads/<id>`, body is the new `Download` (usually `QUEUED` or already `DOWNLOADING`). The download runs asynchronously; poll `GET /downloads/{id}` or `GET /downloads` for progress.

Errors: `400` invalid JSON / missing or invalid fields, `413` body over 128 KiB, `500` persistence failure.

### `GET /downloads` and `GET /downloads/{id}`

`GET /downloads` returns a JSON array ordered by creation time (oldest first; ties in insertion order).

```bash
curl -s -H "X-JDM-Token: $TOKEN" http://127.0.0.1:7380/api/v1/downloads
curl -s -H "X-JDM-Token: $TOKEN" http://127.0.0.1:7380/api/v1/downloads/<id>
```

A missing ID returns `404 {"error":"Download not found"}`.

### `POST /downloads/{id}/pause|resume|retry`

No request body is needed. All three return the updated `Download`.

| Action | Allowed from | Result | Otherwise |
| --- | --- | --- | --- |
| `pause` | `QUEUED`, `DOWNLOADING` | `200`, `status: PAUSED`; workers stop and exact progress is checkpointed | `409` |
| `resume` | `PAUSED` | `200`, `status: QUEUED` (then `DOWNLOADING` when a slot is free) | `409` |
| `retry` | `FAILED` | `200`, `status: QUEUED`; progress is reset and the URL is probed again | `409` |

`404` if the ID does not exist. Pause waits briefly for workers to stop so the returned snapshot reflects `PAUSED` with accurate segment progress. Paused downloads hold their files under `~/.jdm/parts/<id>/` until resumed or removed.

### `DELETE /downloads/{id}`

| Query | Effect |
| --- | --- |
| *(none)* / `deleteFile=false` | Cancels (if active) and removes the download record, checkpoints and temporary parts. A completed output file stays on disk. |
| `deleteFile=true` (also accepts `1` / `yes`) | Same, and also deletes the completed output file from disk. |

Response: `204 No Content`. Removing an active download interrupts its workers and waits for them to exit before deleting data. `404` if the ID is unknown. If deleting the output file fails (permissions, already removed), the record is still removed and a warning is logged.

### CORS and preflight

Every response carries `Access-Control-Allow-Origin: *`, `Cache-Control: no-store` and `X-Content-Type-Options: nosniff`. `OPTIONS` requests receive `204` with:

```http
Access-Control-Allow-Methods: GET, POST, DELETE, OPTIONS
Access-Control-Allow-Headers: X-JDM-Token, Authorization, Content-Type
Access-Control-Max-Age: 600
```

The wildcard origin is safe for this API because it does not use ambient browser credentials: every non-preflight request must present the secret token explicitly, and the server only binds to loopback.

## Download object

Download objects are snapshots serialised from Java records. Example of an active segmented download:

```json
{
  "id": "5ea4a3b4-9623-4ba6-b7c6-9936c6dd43b9",
  "url": "https://example.com/files/ubuntu.iso",
  "fileName": "ubuntu.iso",
  "fileNameHint": null,
  "directory": "/home/you/Downloads",
  "filePath": "/home/you/Downloads/ubuntu.iso",
  "size": 100663296,
  "downloaded": 9732096,
  "status": "DOWNLOADING",
  "error": null,
  "createdAt": 1798234567890,
  "completedAt": 0,
  "etag": "\"etag-v1\"",
  "lastModified": null,
  "supportsRanges": true,
  "headers": {},
  "checksumSha256": null,
  "expectedSha256": null,
  "connectionCount": 4,
  "speedBps": 1625000,
  "segments": [
    { "index": 0, "start": 0, "end": 25165823, "downloaded": 9300000 },
    { "index": 1, "start": 25165824, "end": 50331647, "downloaded": 8100000 },
    { "index": 2, "start": 50331648, "end": 75497471, "downloaded": 5900000 },
    { "index": 3, "start": 75497472, "end": 100663295, "downloaded": 4569184 }
  ]
}
```

| Field | Type | Meaning |
| --- | --- | --- |
| `id` | string (UUID) | Stable identifier used in all endpoints. |
| `url` | string | Original request URL. |
| `fileName` | string | Sanitised display/final filename (may gain ` (1)` on collision at completion). |
| `fileNameHint` | string \| null | Explicit filename hint supplied at creation, if any. |
| `directory` | string | Absolute normalised target folder. |
| `filePath` | string \| null | Final output path. Usually set when probing finishes; `null` before that or for failed probes. |
| `size` | integer | Total bytes, or `-1` when not yet known (never probed, failed probe, or chunked response). |
| `downloaded` | integer | Bytes persisted so far (sum of segments). |
| `status` | string | `QUEUED`, `DOWNLOADING`, `PAUSED`, `COMPLETED` or `FAILED`. |
| `error` | string \| null | Human-readable failure reason for `FAILED`. |
| `createdAt` / `completedAt` | integer | Epoch milliseconds. `completedAt` is `0` until completed. |
| `etag` / `lastModified` | string \| null | Validators from the probe/response, used for `If-Range`. |
| `supportsRanges` | boolean | Whether probing found usable byte-range support. |
| `headers` | object | Sanitised extra request headers stored at creation. |
| `checksumSha256` | string \| null | Actual SHA-256 of the finished file (lower-case hex). |
| `expectedSha256` | string \| null | Requested expected digest, if any. |
| `connectionCount` | integer | Segments planned for the current/last attempt (0 before planning, 1 for single-stream). |
| `speedBps` | integer | Smoothed aggregate bytes/second while `DOWNLOADING`, otherwise 0. |
| `segments` | array | Active/paused segment checkpoints; empty once completed. Each entry: `index`, `start`, `end` (`-1` for unknown length), `downloaded`. |

Notes:

- When a download completes, segments are cleared, `downloaded` equals `size`, `checksumSha256` is populated and `completedAt` is set.
- When an unknown-length chunked response completes, `size` becomes the actual byte count.
- A download that is retried resets its segments, size, validators, checksum and `filePath`, then probes again.
- `progress` and `eta` are computed by clients (for example `downloaded / size`, remaining bytes divided by `speedBps`); they are not extra JSON fields.

## Status model

```text
            enqueue/resume/retry             slot free
   (new) ───────────────────────▶ QUEUED ──────────────▶ DOWNLOADING
                                     ▲                      │   │
                                     │                pause │   │ finish OK
                                     │                      ▼   ▼
                                     │                    PAUSED COMPLETED
                                     │                      │
                                     └──── resume ──────────┘
   DOWNLOADING / QUEUED ──(error after retries, checksum mismatch, 4xx)──▶ FAILED ──retry──▶ QUEUED
   any state ──DELETE──▶ removed (active workers are cancelled first)
```

- `DELETE` is the only way to leave `COMPLETED`; there is no separate `CANCELLED` state.
- On application restart with auto-resume on, `DOWNLOADING` rows found in SQLite return to `QUEUED`; with auto-resume off, unfinished `QUEUED`/`DOWNLOADING` rows become `PAUSED`.

## Pairing code format

The Firefox extension consumes a compact pairing code generated by JDM:

```text
JDM1.<base64url(JSON {"v":1,"port":7380,"token":"<apiToken>"})>
```

- `JDM1.` is the version prefix; `v` must be `1`.
- Base64url uses no padding (`-` and `_` instead of `+` and `/`).
- Port must be an integer 1–65535; token must match `[A-Za-z0-9_-]{16,128}`.

Example payload: `{"v":1,"port":7391,"token":"ui-smoke-token-0123456789abcdef"}` encodes to:

```text
JDM1.eyJ2IjoxLCJwb3J0Ijo3MzkxLCJ0b2tlbiI6InVpLXNtb2tlLXRva2VuLTAxMjM0NTY3ODlhYmNkZWYifQ
```

Java's `dev.jdm.util.PairingCode` and the extension's `JdmCore.parsePairingCode` implement this format; the Node test suite asserts against the Java-produced fixture above.

## CLI

`jdm --add <url>` and `jdm --list` use this API with the port/token from the running instance's `config.json`:

```console
$ java -jar target/jdm-1.0.0.jar --add "https://example.com/files/report.pdf"
Queued 5ea4a3b4-9623-4ba6-b7c6-9936c6dd43b9  QUEUED  report.pdf

$ java -jar target/jdm-1.0.0.jar --list
ID                                    STATUS       SIZE        NAME
5ea4a3b4-9623-4ba6-b7c6-9936c6dd43b9  COMPLETED    3.2 MB      report.pdf
```

`jdm --headless` starts the engine and this API without any desktop window and prints the bound URL. It is used by `scripts/smoke_e2e.py` and is suitable for small server/automation setups. Stop it with `SIGINT`/`SIGTERM`; active downloads are checkpointed during shutdown.

## Limits and design notes

- API port and token live in `~/.jdm/config.json` (override the data directory with `--home`). Invalid values are clamped/regenerated on load.
- Only one JDM instance can bind a given port. If the port is taken, the desktop app shows **Browser bridge offline**; choose another port in Settings and re-pair the extension.
- `open-folder` is intentionally not exposed over HTTP. Opening local files/folders is available only from the local desktop UI, reducing what a leaked token could do.
- HTTP (not HTTPS) is used because the socket is loopback-only and the token authenticates every request. Do not expose the port through a proxy or port-forward.
- Token-only changes rotate credentials immediately on the existing socket. Port or enabled-state changes are handled by the desktop app (the new listener is created before the old one is closed for a port move; if the new port is busy, the old server and settings stay untouched). Saving unrelated settings never tries to rebind a failed API listener. The extension's failure fallback covers any brief downtime.
- `headers` can carry authentication/session values; they are stored in `~/.jdm/jdm.db`, which is created with owner-only permissions (`0600`) on POSIX systems. Treat the data directory as sensitive.
