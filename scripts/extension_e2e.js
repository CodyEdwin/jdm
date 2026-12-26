"use strict";

/*
 * Real-browser end-to-end test for the JDM Firefox extension.
 *
 * Requires: Firefox 142+, geckodriver on PATH, Node.js 20+, `npm install` (selenium-webdriver),
 * a built extension zip (npm run build:extension) and the JDM fat JAR (./mvnw -DskipTests package).
 *
 * Exercises:
 *   1. temporary add-on install in headless Firefox
 *   2. pairing through the real Options page with a live JDM headless API
 *   3. toolbar popup manual URL handoff + completed checksum
 *   4. automatic capture of a Firefox download on a non-loopback-literal hostname
 *      (http://localhost:<port>): HttpOnly cookie forwarded to JDM, browser copy cancelled,
 *      JDM receives exactly 4 segmented range requests, completed file matches SHA-256
 *   5. fallback: with JDM unreachable, Firefox resumes and keeps the download
 *   6. manual port settings restore the connection
 *
 * Usage: node scripts/extension_e2e.js [output-dir]
 * Env overrides: JDM_JAR, EXT_ZIP, FIREFOX_BIN, GECKODRIVER.
 */

const crypto = require("node:crypto");
const fs = require("node:fs");
const http = require("node:http");
const net = require("node:net");
const os = require("node:os");
const path = require("node:path");
const { spawn } = require("node:child_process");
const { Builder, By, until } = require("selenium-webdriver");
const firefox = require("selenium-webdriver/firefox");

const REPO = path.resolve(__dirname, "..");
const MANIFEST = JSON.parse(fs.readFileSync(path.join(REPO, "extension", "manifest.json"), "utf8"));
const VERSION = MANIFEST.version;
const JAR = process.env.JDM_JAR ? path.resolve(process.env.JDM_JAR) : path.join(REPO, "target", `jdm-${VERSION}.jar`);
const EXT_ZIP = process.env.EXT_ZIP
  ? path.resolve(process.env.EXT_ZIP)
  : path.join(REPO, "dist", `jdm-firefox-${VERSION}.zip`);
const OUT = process.argv[2] || path.join(REPO, "target", "extension-e2e");
const FIREFOX_BIN = process.env.FIREFOX_BIN || "/usr/bin/firefox";
const TOKEN = "ext-e2e-token-0123456789abcdef";
// Firefox 138+ hides chrome-context WebDriver APIs unless this is set; it lets the test read the
// temporary add-on's UUID so it can open the extension's own options and popup pages.
process.env.MOZ_REMOTE_ALLOW_SYSTEM_ACCESS ||= "1";

const sleep = (ms) => new Promise((resolve) => setTimeout(resolve, ms));
const sha256 = (data) => crypto.createHash("sha256").update(data).digest("hex");

function makeBlob(size, seed) {
  const block = Buffer.alloc(65536);
  const digest = crypto.createHash("sha256").update(`jdm-ext-e2e-${seed}`).digest();
  for (let i = 0; i < block.length; i++) {
    block[i] = digest[i % digest.length] ^ ((i * 31 + seed * 17) & 0xff);
  }
  for (let i = 0; i < block.length; i += 251) {
    block[i] = (seed * 23 + i / 251) & 0xff;
  }
  const out = Buffer.alloc(size);
  for (let offset = 0, counter = 0; offset < size; offset += block.length, counter++) {
    block[0] = (block[0] + 1) & 0xff;
    block.copy(out, offset, 0, Math.min(block.length, size - offset));
  }
  return out;
}

function freePort() {
  return new Promise((resolve, reject) => {
    const server = net.createServer();
    server.once("error", reject);
    server.listen(0, "127.0.0.1", () => {
      const { port } = server.address();
      server.close(() => resolve(port));
    });
  });
}

async function waitFor(description, timeoutMs, fn) {
  const deadline = Date.now() + timeoutMs;
  let last;
  while (Date.now() < deadline) {
    try {
      const value = await fn();
      if (value) return value;
    } catch (error) {
      last = error;
    }
    await sleep(80);
  }
  throw new Error(`Timed out waiting for ${description}${last ? ` (${last.message})` : ""}`);
}

function startMediaServer(files) {
  const requests = [];
  const etags = new Map();
  const server = http.createServer((req, res) => {
    const url = new URL(req.url, "http://127.0.0.1");
    const name = path.basename(url.pathname);
    if (url.pathname.startsWith("/trigger/")) {
      const file = name;
      const query = url.search || "";
      res.writeHead(200, {
        "Content-Type": "text/html; charset=utf-8",
        // An HttpOnly cookie for the non-loopback-literal hostname "localhost". The extension must
        // forward it to JDM; JavaScript in the page cannot read it.
        "Set-Cookie": "jdm_session=auto-secret; Path=/; HttpOnly; SameSite=Lax",
      });
      res.end(`<!doctype html><html><head><title>JDM test trigger</title></head><body>
        <h1>JDM trigger page</h1>
        <a id="download-link" href="/files/${encodeURIComponent(file)}${query}" download="${file}">Download ${file}</a>
      </body></html>`);
      return;
    }
    const data = files[name];
    if (!data) {
      res.writeHead(404, { "Content-Type": "text/plain" });
      res.end("not found");
      return;
    }
    const etag = etags.get(name) || `"ext-${data.length}-${sha256(data).slice(0, 12)}"`;
    etags.set(name, etag);
    const rate = Number(url.searchParams.get("rate") || 0);
    let start = 0;
    let end = data.length - 1;
    let status = 200;
    const range = req.headers.range;
    if (range) {
      const match = /^bytes=(\d*)-(\d*)$/.exec(range.trim());
      if (match) {
        if (match[1] === "" && match[2] !== "") {
          start = Math.max(0, data.length - Number(match[2]));
          end = data.length - 1;
        } else {
          start = Number(match[1] || 0);
          end = match[2] ? Math.min(Number(match[2]), data.length - 1) : data.length - 1;
        }
        if (start >= data.length || end < start) {
          res.writeHead(416, { "Content-Range": `bytes */${data.length}`, "Content-Length": "0" });
          res.end();
          return;
        }
        status = 206;
      }
    }
    requests.push({
      file: name,
      range: range || null,
      status,
      ifRange: req.headers["if-range"] || null,
      cookie: req.headers.cookie || null,
      userAgent: req.headers["user-agent"] || null,
    });
    const headers = {
      "Content-Type": "application/octet-stream",
      "Content-Disposition": `attachment; filename="${name}"`,
      "Accept-Ranges": "bytes",
      ETag: etag,
      "Content-Length": String(end - start + 1),
    };
    if (status === 206) headers["Content-Range"] = `bytes ${start}-${end}/${data.length}`;
    res.writeHead(status, headers);
    if (req.method === "HEAD") {
      res.end();
      return;
    }
    (async () => {
      try {
        let pos = start;
        const chunkSize = 32768;
        while (pos <= end && !res.destroyed) {
          const chunk = data.subarray(pos, Math.min(pos + chunkSize, end + 1));
          const ok = res.write(chunk);
          pos += chunk.length;
          if (rate > 0 && pos <= end) await sleep((chunk.length / rate) * 1000);
          if (!ok) await new Promise((resolve) => res.once("drain", resolve));
        }
      } catch (error) {
        // client canceled (pause/cancel) — fine
      } finally {
        if (!res.destroyed) res.end();
      }
    })();
  });
  return new Promise((resolve, reject) => {
    server.once("error", reject);
    // Listen on all interfaces (dual-stack) so both http://localhost and IPv4/IPv6 loopback work.
    server.listen(0, () => {
      const { port } = server.address();
      resolve({
        server,
        port,
        // Deliberately NOT 127.0.0.1: cookies.getAll must work for an ordinary hostname too.
        base: `http://localhost:${port}`,
        requests,
        close: () =>
          new Promise((done) => {
            server.closeAllConnections?.();
            server.close(() => done());
          }),
      });
    });
  });
}

async function main() {
  for (const [label, file] of [["JDM JAR", JAR], ["extension zip", EXT_ZIP], ["Firefox binary", FIREFOX_BIN]]) {
    if (!fs.existsSync(file)) {
      throw new Error(
        `${label} not found at ${file}. Build it first (./mvnw -DskipTests package and npm run build:extension) ` +
          "or set JDM_JAR / EXT_ZIP / FIREFOX_BIN.",
      );
    }
  }
  fs.mkdirSync(OUT, { recursive: true });
  const tmp = fs.mkdtempSync(path.join(os.tmpdir(), "jdm-ext-e2e-"));
  const home = path.join(tmp, "home");
  const jdmDownloads = path.join(tmp, "jdm-downloads");
  const firefoxDownloads = path.join(tmp, "firefox-downloads");
  fs.mkdirSync(home, { recursive: true });
  fs.mkdirSync(jdmDownloads, { recursive: true });
  fs.mkdirSync(firefoxDownloads, { recursive: true });

  const blobs = {
    "manual.bin": makeBlob(700_000, 1),
    "auto-capture.bin": makeBlob(2_800_000, 2),
    "fallback.bin": makeBlob(420_000, 3),
  };
  const hashes = Object.fromEntries(Object.entries(blobs).map(([name, data]) => [name, sha256(data)]));
  const media = await startMediaServer(blobs);
  const apiPort = await freePort();
  const closedPort = await freePort();
  const apiBase = `http://127.0.0.1:${apiPort}/api/v1`;
  const config = {
    downloadDirectory: jdmDownloads,
    connectionsPerDownload: 4,
    maxConcurrentDownloads: 2,
    speedLimitKbps: 0,
    apiPort,
    apiToken: TOKEN,
    apiEnabled: true,
    autoResume: true,
    clipboardMonitor: false,
    minimizeToTray: false,
    notifications: false,
    theme: "light",
    maxRetries: 2,
    retryBaseDelayMillis: 50,
  };
  fs.writeFileSync(path.join(home, "config.json"), JSON.stringify(config, null, 2));
  const jdmLogFd = fs.openSync(path.join(tmp, "jdm.log"), "w");
  const java = process.env.JAVA_HOME ? path.join(process.env.JAVA_HOME, "bin", "java") : "java";
  const jdm = spawn(java, ["-jar", JAR, "--home", home, "--headless"], {
    stdio: ["ignore", jdmLogFd, jdmLogFd],
  });

  async function api(method, route, body) {
    const response = await fetch(apiBase + route, {
      method,
      headers: {
        "X-JDM-Token": TOKEN,
        ...(body ? { "Content-Type": "application/json" } : {}),
      },
      body: body ? JSON.stringify(body) : undefined,
    });
    const text = await response.text();
    let data = null;
    try {
      data = text ? JSON.parse(text) : null;
    } catch (error) {
      data = null;
    }
    return { status: response.status, data };
  }

  async function waitJdmComplete(name, timeoutMs) {
    return waitFor(`JDM download ${name} to complete`, timeoutMs, async () => {
      const { status, data } = await api("GET", "/downloads");
      if (status !== 200 || !Array.isArray(data)) return false;
      const item = data.find((d) => d.fileName === name);
      if (!item) return false;
      if (item.status === "FAILED") throw new Error(`JDM download failed: ${item.error}`);
      return item.status === "COMPLETED" ? item : false;
    });
  }

  const passed = [];
  const pass = (message) => {
    passed.push(message);
    console.log(`  PASS  ${message}`);
  };
  let driver;
  try {
    await waitFor("JDM headless API", 20000, async () => {
      const ping = await api("GET", "/ping");
      return ping.status === 200 && ping.data.app === "JDM";
    });
    console.log(`JDM headless on 127.0.0.1:${apiPort}; media on ${media.base}`);

    const options = new firefox.Options()
      .addArguments("-headless")
      .setBinary(FIREFOX_BIN)
      .windowSize({ width: 1100, height: 1200 });
    options.setPreference("browser.download.folderList", 2);
    options.setPreference("browser.download.dir", firefoxDownloads);
    options.setPreference("browser.download.useDownloadDir", true);
    options.setPreference("browser.download.alwaysOpenPanel", false);
    options.setPreference("browser.download.manager.showWhenStarting", false);
    options.setPreference("browser.download.always_ask_before_handling_new_types", false);
    options.setPreference("browser.helperApps.neverAsk.saveToDisk", "application/octet-stream,application/zip,application/pdf");
    options.setPreference("devtools.console.stdout.content", false);

    driver = await new Builder().forBrowser("firefox").setFirefoxOptions(options).build();
    const addonId = await driver.installAddon(EXT_ZIP, true);
    if (addonId !== "jdm@codyedwin.dev") throw new Error(`unexpected addon id: ${addonId}`);
    await driver.setContext(firefox.Context.CHROME);
    const uuid = await driver.executeScript(
      "return WebExtensionPolicy.getByID('jdm@codyedwin.dev').mozExtensionHostname;",
    );
    await driver.setContext(firefox.Context.CONTENT);
    const extBase = `moz-extension://${uuid}`;
    pass(`temporary extension installed in real Firefox (addon id ${addonId}, uuid ${uuid})`);

    // ---------------------------------------------------------------- 1. Options + pairing
    await driver.get(`${extBase}/options.html`);
    const statusPill = await driver.findElement(By.id("statusPill"));
    await driver.wait(until.elementTextContains(statusPill, "Not paired"), 10000);
    const pairingCode = "JDM1." + Buffer.from(JSON.stringify({ v: 1, port: apiPort, token: TOKEN })).toString("base64url");
    await driver.findElement(By.id("pairingCode")).sendKeys(pairingCode);
    await driver.findElement(By.id("pairButton")).click();
    await driver.wait(until.elementTextContains(statusPill, "Connected"), 10000);
    const pairFeedback = await driver.findElement(By.id("pairFeedback"));
    await driver.wait(until.elementTextContains(pairFeedback, "Paired successfully"), 5000);
    await driver.sleep(200);
    fs.writeFileSync(path.join(OUT, "extension-options.png"), await driver.takeScreenshot(), "base64");
    pass("options page accepted a JDM pairing code and reported Connected to the live JDM API");

    // ---------------------------------------------------------------- 2. Popup manual send
    await driver.manage().window().setRect({ width: 360, height: 560, x: 0, y: 0 });
    await driver.get(`${extBase}/popup.html`);
    const popupPill = await driver.findElement(By.id("statusPill"));
    await driver.wait(until.elementTextContains(popupPill, "Connected"), 10000);
    await driver.findElement(By.id("urlInput")).sendKeys(`${media.base}/files/manual.bin`);
    await driver.findElement(By.id("sendButton")).click();
    const feedback = await driver.findElement(By.id("feedback"));
    await driver.wait(until.elementTextContains(feedback, "Added to JDM: manual.bin"), 10000);
    const manual = await waitJdmComplete("manual.bin", 15000);
    const manualHash = sha256(fs.readFileSync(path.join(jdmDownloads, "manual.bin")));
    if (manualHash !== hashes["manual.bin"]) throw new Error("manual.bin hash mismatch");
    await driver.sleep(200);
    fs.writeFileSync(path.join(OUT, "extension-popup.png"), await driver.takeScreenshot(), "base64");
    pass("toolbar popup showed Connected and handed a pasted URL to JDM; file completed with matching SHA-256");

    // ---------------------------------------------------------------- 3. Automatic capture
    await driver.manage().window().setRect({ width: 1100, height: 900, x: 0, y: 0 });
    await driver.get(`${media.base}/trigger/auto-capture.bin?rate=320000`);
    await driver.findElement(By.id("download-link")).click();
    const captured = await waitJdmComplete("auto-capture.bin", 20000);
    if (captured.connectionCount !== 4) {
      throw new Error(`expected a 4-connection segmented capture, got ${captured.connectionCount}`);
    }
    const autoHash = sha256(fs.readFileSync(path.join(jdmDownloads, "auto-capture.bin")));
    if (autoHash !== hashes["auto-capture.bin"]) throw new Error("auto-capture.bin hash mismatch");
    await driver.sleep(700);
    const firefoxAfterCapture = fs.readdirSync(firefoxDownloads);
    if (firefoxAfterCapture.some((name) => name.startsWith("auto-capture"))) {
      throw new Error(`Firefox kept a copy of the captured file: ${firefoxAfterCapture.join(", ")}`);
    }
    // Every auto-capture.bin request recorded by the server belongs to JDM: the browser copy is
    // paused before transferring and then cancelled. (JDM sends the browser's forwarded User-Agent,
    // so the User-Agent header cannot be used to tell them apart.)
    const autoRequests = media.requests.filter((r) => r.file === "auto-capture.bin");
    const autoRanges = autoRequests.filter((r) => r.range && r.range !== "bytes=0-0");
    if (autoRanges.length !== 4) {
      throw new Error(`expected exactly 4 JDM ranged requests, got ${autoRanges.length}`);
    }
    if (autoRequests.length < 5) {
      throw new Error(`expected probe + 4 range requests from JDM, got ${autoRequests.length}`);
    }
    for (const request of autoRequests) {
      if (!request.cookie || !request.cookie.includes("jdm_session=auto-secret")) {
        throw new Error(
          `JDM request did not receive the forwarded HttpOnly cookie (host localhost): cookie=${request.cookie}`,
        );
      }
    }
    if (!autoRanges.every((r) => r.ifRange === '"ext-' + blobs["auto-capture.bin"].length + "-" + hashes["auto-capture.bin"].slice(0, 12) + '"')) {
      throw new Error("JDM ranged requests did not carry If-Range for every initial segment request");
    }
    pass(
      "Firefox download on localhost was auto-captured into JDM (4 connections, exactly 4 ranged requests " +
        "with If-Range), HttpOnly cookie forwarded to JDM, browser copy cancelled, SHA-256 verified",
    );

    // ---------------------------------------------------------------- 4. Fallback when JDM is unreachable
    await driver.get(`${extBase}/options.html`);
    await driver.wait(until.elementTextContains(await driver.findElement(By.id("statusPill")), "Connected"), 10000);
    await driver.findElement(By.css("details.manual summary")).click();
    const portInput = await driver.findElement(By.id("portInput"));
    await portInput.clear();
    await portInput.sendKeys(String(closedPort));
    await driver.findElement(By.id("manualSaveButton")).click();
    await driver.wait(until.elementTextContains(await driver.findElement(By.id("statusPill")), "Offline"), 10000);
    const manualFeedback = await driver.findElement(By.id("manualFeedback"));
    await driver.wait(until.elementTextContains(manualFeedback, "not responding"), 5000);

    await driver.get(`${media.base}/trigger/fallback.bin`);
    await driver.findElement(By.id("download-link")).click();
    const fallbackPath = path.join(firefoxDownloads, "fallback.bin");
    await waitFor("Firefox to keep the fallback download", 20000, async () => {
      if (!fs.existsSync(fallbackPath)) return false;
      return fs.statSync(fallbackPath).size === blobs["fallback.bin"].length;
    });
    await driver.sleep(400);
    const fallbackHash = sha256(fs.readFileSync(fallbackPath));
    if (fallbackHash !== hashes["fallback.bin"]) throw new Error("fallback.bin hash mismatch");
    const jdmList = (await api("GET", "/downloads")).data;
    if (jdmList.some((d) => d.url.includes("fallback.bin"))) throw new Error("JDM should not have received fallback.bin");
    pass("with JDM unreachable, the extension resumed the browser download and Firefox saved fallback.bin intact");

    // ---------------------------------------------------------------- 5. Restore pairing via manual settings
    await driver.get(`${extBase}/options.html`);
    await driver.wait(until.elementTextContains(await driver.findElement(By.id("statusPill")), "Offline"), 10000);
    await driver.findElement(By.css("details.manual summary")).click();
    const goodPort = await driver.findElement(By.id("portInput"));
    await goodPort.clear();
    await goodPort.sendKeys(String(apiPort));
    await driver.findElement(By.id("manualSaveButton")).click();
    await driver.wait(until.elementTextContains(await driver.findElement(By.id("statusPill")), "Connected"), 10000);
    const restored = await driver.findElement(By.id("manualFeedback"));
    await driver.wait(until.elementTextContains(restored, "Saved. JDM is listening"), 5000);
    pass("manual port settings restored the connection without re-pairing");

    console.log(`\nExtension E2E passed: ${passed.length} checks. Screenshots: ${OUT}`);
  } catch (error) {
    console.error("\nEXTENSION E2E FAILED:", error.message || error);
    try {
      console.error("Firefox downloads dir:", fs.readdirSync(firefoxDownloads));
      const list = await api("GET", "/downloads");
      console.error("JDM downloads:", JSON.stringify((list.data || []).map((d) => ({ name: d.fileName, status: d.status, error: d.error, downloaded: d.downloaded, url: d.url }))));
      if (driver) {
        try {
          console.error("Driver logs:", JSON.stringify(await driver.manage().logs().get("browser")).slice(0, 2000));
        } catch (logError) {
          console.error("Driver logs unavailable:", logError.message);
        }
      }
    } catch (diagError) {
      console.error("Diagnostics failed:", diagError.message);
    }
    try {
      const log = fs.readFileSync(path.join(tmp, "jdm.log"), "utf8");
      if (log.trim()) console.error("--- JDM log ---\n" + log.trim().slice(-3000));
    } catch (ignored) {
      // ignore
    }
    process.exitCode = 1;
  } finally {
    if (driver) {
      try {
        await driver.quit();
      } catch (ignored) {
        // ignore
      }
    }
    jdm.kill("SIGTERM");
    await media.close();
    await sleep(300);
    fs.rmSync(tmp, { recursive: true, force: true });
  }
}

main().catch((error) => {
  console.error(error);
  process.exit(1);
});
