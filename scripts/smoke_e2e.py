#!/usr/bin/env python3
"""
End-to-end smoke test for the JDM fat JAR.

Starts a local byte-range HTTP server and the real JDM engine in --headless mode,
then drives the public REST API to verify token authentication, segmented downloads,
pause/resume, checksum verification, listing, and deletion. Uses only the Python
standard library so it can run in CI and on a fresh developer machine.

Usage: python3 scripts/smoke_e2e.py [--jar target/jdm-1.0.0.jar]
"""
from __future__ import annotations

import argparse
import hashlib
import json
import os
import re
import shutil
import socket
import subprocess
import sys
import tempfile
import threading
import time
import urllib.error
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import parse_qs, urlparse

TOKEN = "e2e-smoke-token-0123456789abcdef"
RANGE_RE = re.compile(r"bytes=(\d*)-(\d*)")


def make_blob(size: int, seed: int) -> bytes:
    """Deterministic, position-dependent blob so ordering/offset bugs always change the digest."""
    block = bytearray(hashlib.sha256(f"jdm-smoke-{seed}".encode()).digest() * 2048)  # 65536 bytes
    for i in range(0, len(block), 257):
        block[i] = (seed + i // 257) % 256
    out = bytearray()
    counter = 0
    while len(out) < size:
        chunk = bytearray(block)
        chunk[0] = (chunk[0] + counter) % 256
        out.extend(chunk)
        counter += 1
    return bytes(out[:size])


def sha256_bytes(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def sha256_file(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def free_port() -> int:
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as s:
        s.bind(("127.0.0.1", 0))
        return s.getsockname()[1]


class MediaState:
    def __init__(self, files: dict[str, bytes]):
        self.files = files
        self.etags = {name: f'"smoke-{len(data)}-{sha256_bytes(data)[:12]}"' for name, data in files.items()}
        self.requests: list[dict] = []
        self.lock = threading.Lock()

    def record(self, entry: dict) -> None:
        with self.lock:
            self.requests.append(entry)

    def range_requests_for(self, name: str) -> list[dict]:
        with self.lock:
            return [r for r in self.requests if r["file"] == name and r.get("range") and r["range"] != "bytes=0-0"]


class MediaHandler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    state: MediaState

    def log_message(self, fmt, *args):  # keep smoke output clean
        pass

    def do_HEAD(self):
        self._serve(head_only=True)

    def do_GET(self):
        self._serve(head_only=False)

    def _serve(self, head_only: bool):
        parsed = urlparse(self.path)
        params = parse_qs(parsed.query)
        name = os.path.basename(parsed.path)
        if name == "health":
            self._send(200, b"ok", head_only)
            return
        data = self.state.files.get(name)
        if data is None:
            self._send(404, b"not found", head_only)
            return
        size = len(data)
        etag = self.state.etags[name]
        rate = int(params.get("rate", ["0"])[0])
        start, end = 0, size - 1
        status = 200
        rng = self.headers.get("Range")
        if rng:
            match = RANGE_RE.fullmatch(rng.strip())
            if match:
                s, e = match.group(1), match.group(2)
                if s == "" and e:
                    start, end = max(0, size - int(e)), size - 1
                else:
                    start = int(s or 0)
                    end = min(int(e), size - 1) if e else size - 1
                if start >= size or end < start:
                    self.send_response(416)
                    self.send_header("Content-Range", f"bytes */{size}")
                    self.send_header("Content-Length", "0")
                    self.end_headers()
                    return
                status = 206
        length = end - start + 1
        self.state.record({"file": name, "range": rng, "status": status, "ifRange": self.headers.get("If-Range")})
        self.send_response(status)
        self.send_header("Content-Type", "application/octet-stream")
        self.send_header("Accept-Ranges", "bytes")
        self.send_header("ETag", etag)
        self.send_header("Content-Length", str(length))
        if status == 206:
            self.send_header("Content-Range", f"bytes {start}-{end}/{size}")
        self.end_headers()
        if head_only:
            return
        try:
            view = memoryview(data)[start : end + 1]
            chunk = 32768
            offset = 0
            while offset < length:
                piece = view[offset : offset + chunk]
                self.wfile.write(piece)
                self.wfile.flush()
                offset += len(piece)
                if rate > 0 and offset < length:
                    time.sleep(len(piece) / rate)
        except (BrokenPipeError, ConnectionResetError):
            pass

    def _send(self, code: int, body: bytes, head_only: bool):
        self.send_response(code)
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        if not head_only:
            self.wfile.write(body)


class SmokeFailure(RuntimeError):
    pass


class Smoke:
    def __init__(self, jar: Path, timeout: float):
        self.jar = jar
        self.timeout = timeout
        self.tmp = Path(tempfile.mkdtemp(prefix="jdm-smoke-"))
        self.home = self.tmp / "home"
        self.downloads = self.tmp / "downloads"
        self.log_path = self.tmp / "jdm.log"
        self.api_port = free_port()
        self.token = TOKEN
        self.proc: subprocess.Popen | None = None
        self.server: ThreadingHTTPServer | None = None
        self.state: MediaState | None = None
        self.media_base = ""
        self.api_base = f"http://127.0.0.1:{self.api_port}/api/v1"
        self.steps: list[str] = []

    # ------------------------------------------------------------------ setup/teardown

    def start(self) -> None:
        large = make_blob(3_200_000, 1)
        resume = make_blob(2_400_000, 2)
        self.blobs = {"large.bin": large, "resume.bin": resume}
        self.sha = {name: sha256_bytes(data) for name, data in self.blobs.items()}
        self.state = MediaState(self.blobs)
        handler = type("BoundMediaHandler", (MediaHandler,), {"state": self.state})
        ThreadingHTTPServer.allow_reuse_address = True
        self.server = ThreadingHTTPServer(("127.0.0.1", 0), handler)
        self.server.daemon_threads = True
        self.media_base = f"http://127.0.0.1:{self.server.server_address[1]}"
        threading.Thread(target=self.server.serve_forever, name="smoke-media", daemon=True).start()

        self.home.mkdir(parents=True)
        self.downloads.mkdir(parents=True)
        config = {
            "downloadDirectory": str(self.downloads),
            "connectionsPerDownload": 4,
            "maxConcurrentDownloads": 2,
            "speedLimitKbps": 0,
            "apiPort": self.api_port,
            "apiToken": self.token,
            "apiEnabled": True,
            "autoResume": True,
            "clipboardMonitor": False,
            "minimizeToTray": False,
            "notifications": False,
            "theme": "light",
            "maxRetries": 2,
            "retryBaseDelayMillis": 50,
        }
        (self.home / "config.json").write_text(json.dumps(config, indent=2), encoding="utf-8")
        os.chmod(self.home / "config.json", 0o600)

        java = shutil.which("java") or "java"
        if os.environ.get("JAVA_HOME"):
            candidate = Path(os.environ["JAVA_HOME"]) / "bin" / "java"
            if candidate.exists():
                java = str(candidate)
        log = self.log_path.open("w", encoding="utf-8")
        self.proc = subprocess.Popen(
            [java, "-jar", str(self.jar), "--home", str(self.home), "--headless"],
            stdout=log,
            stderr=subprocess.STDOUT,
            stdin=subprocess.DEVNULL,
        )
        deadline = time.monotonic() + self.timeout
        last_error = ""
        while time.monotonic() < deadline:
            if self.proc.poll() is not None:
                raise SmokeFailure(f"JDM exited early with code {self.proc.returncode}")
            try:
                status, body, _ = self.api("GET", "/ping")
                if status == 200 and body.get("app") == "JDM":
                    self.step(f"JDM {body.get('version')} headless API online on 127.0.0.1:{self.api_port}")
                    return
            except Exception as exc:  # noqa: BLE001 - startup polling
                last_error = str(exc)
            time.sleep(0.1)
        raise SmokeFailure(f"JDM did not become ready in time ({last_error})")

    def cleanup(self) -> None:
        if self.proc is not None and self.proc.poll() is None:
            self.proc.terminate()
            try:
                self.proc.wait(timeout=15)
            except subprocess.TimeoutExpired:
                self.proc.kill()
                self.proc.wait(timeout=5)
        if self.server is not None:
            self.server.shutdown()
            self.server.server_close()
        shutil.rmtree(self.tmp, ignore_errors=True)

    def dump_log(self) -> None:
        try:
            text = self.log_path.read_text(encoding="utf-8", errors="replace").strip()
            if text:
                print("--- JDM log ---", file=sys.stderr)
                print(text[-4000:], file=sys.stderr)
                print("---------------", file=sys.stderr)
        except OSError:
            pass

    # ------------------------------------------------------------------ helpers

    def step(self, message: str) -> None:
        self.steps.append(message)
        print(f"  PASS  {message}")

    def api(self, method: str, path: str, body: dict | None = None, token: str | None = TOKEN,
            timeout: float = 10.0) -> tuple[int, dict | list | None, dict]:
        data = json.dumps(body).encode("utf-8") if body is not None else None
        headers = {"Accept": "application/json"}
        if token is not None:
            headers["X-JDM-Token"] = token
        if data is not None:
            headers["Content-Type"] = "application/json"
        request = urllib.request.Request(self.api_base + path, data=data, method=method, headers=headers)
        try:
            with urllib.request.urlopen(request, timeout=timeout) as response:
                raw = response.read()
                return response.status, json.loads(raw) if raw else None, dict(response.headers)
        except urllib.error.HTTPError as error:
            raw = error.read()
            try:
                parsed = json.loads(raw) if raw else None
            except json.JSONDecodeError:
                parsed = None
            return error.code, parsed, dict(error.headers)

    def expect(self, condition: bool, message: str) -> None:
        if not condition:
            raise SmokeFailure(message)

    def wait_download(self, download_id: str, predicate, timeout: float, label: str) -> dict:
        deadline = time.monotonic() + timeout
        last = None
        while time.monotonic() < deadline:
            status, body, _ = self.api("GET", f"/downloads/{download_id}")
            self.expect(status == 200 and isinstance(body, dict), f"GET download {download_id} returned {status}")
            last = body
            if predicate(body):
                return body
            time.sleep(0.05)
        raise SmokeFailure(f"Timed out waiting for {label}; last state: {json.dumps(last)}")

    def wait_finished(self, download_id: str, timeout: float) -> dict:
        state = self.wait_download(
            download_id, lambda d: d.get("status") in ("COMPLETED", "FAILED"), timeout, f"{download_id} to finish"
        )
        self.expect(state["status"] == "COMPLETED", f"Download failed: {state.get('error')}")
        return state

    # ------------------------------------------------------------------ checks

    def run(self) -> None:
        # 1. Token authentication
        status, body, _ = self.api("GET", "/ping", token=None)
        self.expect(status == 401, f"unauthenticated ping returned {status}, expected 401")
        status, _, _ = self.api("GET", "/downloads", token="wrong-token")
        self.expect(status == 401, f"wrong token returned {status}, expected 401")
        status, body, _ = self.api("GET", "/ping", token=None)  # noqa: F841
        status, body, _ = self.api("GET", "/ping", token=self.token)
        self.expect(status == 200 and body.get("ok") is True and body.get("app") == "JDM",
                    f"authenticated ping failed: {status} {body}")
        self.step("missing and wrong API tokens are rejected with 401; valid token reaches /ping")

        # 2. Segmented download + expected SHA-256 verification
        large_sha = self.sha["large.bin"]
        status, created, headers = self.api(
            "POST", "/downloads",
            {"url": f"{self.media_base}/files/large.bin", "sha256": large_sha, "filename": "large.bin"},
        )
        self.expect(status == 201, f"create large.bin returned {status}: {created}")
        self.expect(headers.get("Location") == f"/api/v1/downloads/{created['id']}",
                    f"unexpected Location header: {headers.get('Location')}")
        large_id = created["id"]
        large = self.wait_finished(large_id, self.timeout)
        self.expect(large["checksumSha256"] == large_sha, "API checksum does not match expected SHA-256")
        self.expect(large["size"] == len(self.blobs["large.bin"]), "reported size is wrong")
        self.expect(large["connectionCount"] >= 2, f"expected a segmented download, got {large['connectionCount']} connection(s)")
        large_file = Path(large["filePath"])
        self.expect(large_file.is_file(), f"downloaded file missing: {large_file}")
        self.expect(sha256_file(large_file) == large_sha, "downloaded file bytes do not match the source SHA-256")
        large_ranges = self.state.range_requests_for("large.bin")
        self.expect(len(large_ranges) >= large["connectionCount"], f"only {len(large_ranges)} ranged requests were made")
        self.expect(large["segments"] == [], "completed download should not keep temporary segments")
        self.expect(not (self.home / "parts" / large_id).exists(), "temporary parts should be cleaned up")
        self.step(
            f"segmented download completed: {large['connectionCount']} range connections, "
            f"{len(large_ranges)} range requests, SHA-256 {large_sha[:16]}… verified"
        )

        # 3. Pause + resume a throttled download
        resume_sha = self.sha["resume.bin"]
        status, created, _ = self.api(
            "POST", "/downloads",
            {
                "url": f"{self.media_base}/files/resume.bin?rate=180000",
                "sha256": resume_sha,
                "headers": {"Referer": "https://example.com/smoke-test"},
            },
        )
        self.expect(status == 201, f"create resume.bin returned {status}: {created}")
        resume_id = created["id"]
        self.wait_download(
            resume_id,
            lambda d: d.get("status") == "DOWNLOADING" and d.get("downloaded", 0) >= 50_000
            and d.get("downloaded", 0) < d.get("size", 0),
            10.0,
            "resume.bin to make partial progress",
        )
        status, paused, _ = self.api("POST", f"/downloads/{resume_id}/pause")
        self.expect(status == 200 and paused.get("status") == "PAUSED", f"pause failed: {status} {paused}")
        paused_bytes = paused["downloaded"]
        self.expect(0 < paused_bytes < paused["size"], f"pause should keep partial progress, got {paused_bytes}")
        self.expect(paused["segments"] and len(paused["segments"]) == 4, "pause should persist segment state")
        status, conflict, _ = self.api("POST", f"/downloads/{resume_id}/pause")
        self.expect(status == 409, f"pausing a paused download returned {status}, expected 409")
        time.sleep(0.35)
        status, still_paused, _ = self.api("GET", f"/downloads/{resume_id}")
        self.expect(still_paused["status"] == "PAUSED" and still_paused["downloaded"] == paused_bytes,
                    "paused download kept transferring while paused")
        status, resumed, _ = self.api("POST", f"/downloads/{resume_id}/resume")
        self.expect(status == 200 and resumed["status"] in ("QUEUED", "DOWNLOADING"), f"resume failed: {status} {resumed}")
        finished = self.wait_finished(resume_id, self.timeout)
        self.expect(finished["checksumSha256"] == resume_sha, "resumed download checksum mismatch")
        resume_file = Path(finished["filePath"])
        self.expect(resume_file.is_file() and sha256_file(resume_file) == resume_sha,
                    "resumed file bytes do not match source SHA-256")
        self.step(
            f"pause kept {paused_bytes} bytes across 4 segments; resume completed with matching SHA-256 "
            f"{resume_sha[:16]}…"
        )

        # 4. Listing + deletion semantics
        status, listing, _ = self.api("GET", "/downloads")
        self.expect(status == 200 and isinstance(listing, list) and len(listing) == 2,
                    f"expected 2 downloads in the list, got {len(listing) if isinstance(listing, list) else listing}")
        status, _, _ = self.api("DELETE", f"/downloads/{resume_id}")  # no deleteFile -> file stays
        self.expect(status == 204, f"DELETE returned {status}")
        self.expect(resume_file.exists(), "DELETE without deleteFile=true removed the output file")
        status, _, _ = self.api("DELETE", f"/downloads/{large_id}?deleteFile=true")
        self.expect(status == 204, f"DELETE?deleteFile=true returned {status}")
        self.expect(not large_file.exists(), "DELETE?deleteFile=true did not remove the output file")
        status, _, _ = self.api("GET", f"/downloads/{large_id}")
        self.expect(status == 404, f"deleted download still returned {status}")
        status, after, _ = self.api("GET", "/downloads")
        self.expect(isinstance(after, list) and len(after) == 0, "both removed downloads should be gone from the list")
        self.step("list/get/delete work; deleteFile=true removes the output file while default delete retains it")

        print()
        print(f"E2E smoke passed: {len(self.steps)} checks.")


def main() -> int:
    parser = argparse.ArgumentParser(description="JDM end-to-end smoke test")
    parser.add_argument("--jar", default="target/jdm-1.0.0.jar", help="path to the JDM fat JAR")
    parser.add_argument("--timeout", type=float, default=60.0, help="overall per-download timeout in seconds")
    args = parser.parse_args()

    root = Path(__file__).resolve().parent.parent
    jar = Path(args.jar)
    if not jar.is_absolute():
        jar = (Path.cwd() / jar).resolve()
    if not jar.is_file():
        print(f"smoke: JAR not found: {jar}. Run ./mvnw -DskipTests package first.", file=sys.stderr)
        return 2

    smoke = Smoke(jar, args.timeout)
    try:
        print(f"JDM E2E smoke — {jar.name}")
        smoke.start()
        smoke.run()
        return 0
    except SmokeFailure as failure:
        print(f"\nE2E SMOKE FAILED: {failure}", file=sys.stderr)
        smoke.dump_log()
        return 1
    except Exception as exc:  # noqa: BLE001 - report unexpected failures cleanly
        print(f"\nE2E SMOKE ERROR: {type(exc).__name__}: {exc}", file=sys.stderr)
        smoke.dump_log()
        return 1
    finally:
        smoke.cleanup()


if __name__ == "__main__":
    sys.exit(main())
