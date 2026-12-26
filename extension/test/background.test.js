"use strict";

/*
 * Runtime tests for background.js using a mocked browser.* API and mocked fetch.
 * These cover the handoff ordering rules that are hard to force in a real browser:
 *  - accepted handoff cancels + erases the browser download and never resumes it
 *  - JDM unreachable resumes the paused Firefox download (offline fallback)
 *  - cancel failure after JDM acceptance must NOT resume the browser copy
 *  - disabled auto-capture / non-http URLs are left alone
 *  - context-menu link handoff forwards cookies, referrer and user agent
 */

const test = require("node:test");
const assert = require("node:assert/strict");
const fs = require("node:fs");
const path = require("node:path");
const vm = require("node:vm");

const core = require(path.join(__dirname, "..", "core.js"));
const backgroundSource = fs.readFileSync(path.join(__dirname, "..", "background.js"), "utf8");

const TOKEN = "background-test-token-0123456789";
const CONFIGURED = {
  port: 7391,
  token: TOKEN,
  autoCapture: true,
  showNotifications: true,
};

function clone(value) {
  return value === undefined ? undefined : JSON.parse(JSON.stringify(value));
}

function jsonResponse(status, data) {
  return {
    ok: status >= 200 && status < 300,
    status,
    text: async () => (data === undefined ? "" : JSON.stringify(data)),
  };
}

const flush = () => new Promise((resolve) => setImmediate(resolve));

async function waitFor(description, predicate, timeoutMs = 2000) {
  const deadline = Date.now() + timeoutMs;
  while (Date.now() < deadline) {
    if (predicate()) {
      return;
    }
    await new Promise((resolve) => setTimeout(resolve, 5));
  }
  throw new Error(`Timed out waiting for ${description}`);
}

/**
 * Loads background.js in a vm context with a fake browser API. `fetchImpl(url, init)` is installed
 * as globalThis.fetch for the duration of the test and restored by the returned cleanup().
 */
function loadBackground(options = {}) {
  const stored = { settings: clone(options.settings || CONFIGURED) };
  const listeners = {
    created: [],
    menuClicked: [],
    storageChanged: [],
    alarm: [],
    message: [],
    installed: [],
    startup: [],
  };
  const calls = {
    pause: [],
    resume: [],
    cancel: [],
    erase: [],
    search: [],
    cookieQueries: [],
    notifications: [],
    fetches: [],
    badgeText: [],
    openOptions: 0,
    menusCreated: [],
  };
  const fakeItem = {
    id: 42,
    url: "https://files.example.com/downloads/report.pdf",
    finalUrl: "https://files.example.com/downloads/report.pdf",
    filename: "/home/user/Downloads/report.pdf",
    referrer: "https://files.example.com/page",
    cookieStoreId: "firefox-default",
    state: "in_progress",
  };
  let currentItem = { ...fakeItem };
  const cookies = options.cookies || [
    { name: "session", value: "abc123", httpOnly: true },
    { name: "theme", value: "dark" },
  ];

  const browser = {
    storage: {
      local: {
        get: async (key) => {
          if (typeof key === "string") {
            return key === "settings" && stored.settings !== undefined ? { settings: clone(stored.settings) } : {};
          }
          return clone(stored);
        },
        set: async (values) => {
          const changes = {};
          for (const [key, value] of Object.entries(values)) {
            changes[key] = { oldValue: clone(stored[key]), newValue: clone(value) };
            stored[key] = clone(value);
          }
          for (const listener of listeners.storageChanged) {
            listener(changes, "local");
          }
        },
      },
      onChanged: { addListener: (fn) => listeners.storageChanged.push(fn) },
    },
    downloads: {
      onCreated: { addListener: (fn) => listeners.created.push(fn) },
      pause: async (id) => {
        calls.pause.push(id);
        if (options.pause) {
          return options.pause(id);
        }
        currentItem = { ...currentItem, state: "interrupted", canResume: true };
      },
      resume: async (id) => {
        calls.resume.push(id);
        if (options.resume) {
          return options.resume(id);
        }
        currentItem = { ...currentItem, state: "in_progress" };
      },
      cancel: async (id) => {
        calls.cancel.push(id);
        if (options.cancel) {
          return options.cancel(id);
        }
        currentItem = { ...currentItem, state: "interrupted" };
      },
      erase: async (query) => {
        calls.erase.push(query);
        return [query.id];
      },
      search: async (query) => {
        calls.search.push(query);
        if (options.search) {
          return options.search(query, currentItem);
        }
        return [{ ...currentItem }];
      },
    },
    cookies: {
      getAll: async (query) => {
        calls.cookieQueries.push(query);
        if (options.cookiesAll) {
          return options.cookiesAll(query);
        }
        return clone(cookies);
      },
    },
    notifications: {
      create: async (id, notificationOptions) => {
        calls.notifications.push({ id, ...notificationOptions });
        return id;
      },
    },
    action: {
      setBadgeText: async (value) => {
        calls.badgeText.push(value.text);
      },
      setBadgeBackgroundColor: async () => {},
      setTitle: async () => {},
    },
    contextMenus: {
      update: async () => {
        throw new Error("menu does not exist yet");
      },
      removeAll: async () => {},
      create: (menu) => {
        calls.menusCreated.push(menu);
        return menu.id;
      },
      onClicked: { addListener: (fn) => listeners.menuClicked.push(fn) },
    },
    alarms: {
      get: async () => ({ name: "jdm-health" }),
      create: async () => {},
      onAlarm: { addListener: (fn) => listeners.alarm.push(fn) },
    },
    runtime: {
      onMessage: { addListener: (fn) => listeners.message.push(fn) },
      onInstalled: { addListener: (fn) => listeners.installed.push(fn) },
      onStartup: { addListener: (fn) => listeners.startup.push(fn) },
      openOptionsPage: async () => {
        calls.openOptions++;
      },
      getURL: (resource) => `moz-extension://test/${resource}`,
    },
  };

  const originalFetch = globalThis.fetch;
  const defaultFetch = async (url, init) => {
    calls.fetches.push({ url, init });
    if (url.endsWith("/ping")) {
      return jsonResponse(200, { ok: true, app: "JDM", version: "1.0.0" });
    }
    if (url.endsWith("/downloads") && init.method === "POST") {
      return jsonResponse(201, { id: "new-download-id", fileName: "report.pdf", status: "QUEUED" });
    }
    return jsonResponse(404, { error: "unexpected request" });
  };
  globalThis.fetch = options.fetch || defaultFetch;

  const sandbox = {
    browser,
    JdmCore: core,
    console: { warn() {}, error() {}, log() {} },
    navigator: { userAgent: "Mozilla/5.0 (Test) Firefox/162.0" },
    setTimeout,
    clearTimeout,
    URL,
    URLSearchParams,
  };
  vm.createContext(sandbox);
  vm.runInContext(backgroundSource, sandbox, { filename: "background.js" });

  return {
    calls,
    listeners,
    fakeItem,
    stored,
    cleanup() {
      globalThis.fetch = originalFetch;
    },
  };
}

async function captureItem(env, item) {
  assert.equal(env.listeners.created.length, 1, "background must register exactly one onCreated listener");
  env.listeners.created[0](item);
}

test("accepted handoff cancels and erases the Firefox download, forwarding cookies and metadata", async () => {
  const env = loadBackground();
  try {
    await flush();
    await captureItem(env, env.fakeItem);
    await waitFor("cancel + erase", () => env.calls.cancel.length > 0 && env.calls.erase.length > 0);
    await flush();

    assert.deepEqual(env.calls.pause, [42], "the browser download is paused before talking to JDM");
    assert.deepEqual(env.calls.cancel, [42]);
    // Objects created inside the vm context have that realm's prototypes; clone before deepEqual.
    assert.deepEqual(clone(env.calls.erase), [{ id: 42 }]);
    assert.deepEqual(env.calls.resume, [], "an accepted download must never be resumed in Firefox");
    assert.deepEqual(env.calls.notifications, [], "successful automatic captures do not notify");
    assert.deepEqual(clone(env.calls.cookieQueries[0]), {
      url: "https://files.example.com/downloads/report.pdf",
      storeId: "firefox-default",
    });

    const post = env.calls.fetches.find((call) => call.init.method === "POST");
    assert.ok(post, "a POST /downloads request must be sent");
    assert.equal(post.url, "http://127.0.0.1:7391/api/v1/downloads");
    assert.equal(post.init.headers["X-JDM-Token"], TOKEN);
    const payload = JSON.parse(post.init.body);
    assert.deepEqual(payload, {
      url: "https://files.example.com/downloads/report.pdf",
      filename: "report.pdf",
      headers: {
        Cookie: "session=abc123; theme=dark",
        Referer: "https://files.example.com/page",
        "User-Agent": "Mozilla/5.0 (Test) Firefox/162.0",
      },
    });
  } finally {
    env.cleanup();
  }
});

test("unreachable JDM resumes the paused Firefox download and notifies once", async () => {
  const env = loadBackground({
    fetch: async () => {
      throw new TypeError("connection refused");
    },
  });
  try {
    await flush();
    await captureItem(env, env.fakeItem);
    await waitFor("resume fallback", () => env.calls.resume.length > 0 && env.calls.notifications.length > 0);
    await flush();

    assert.deepEqual(env.calls.pause, [42]);
    assert.deepEqual(env.calls.resume, [42], "Firefox must keep the download when JDM is unreachable");
    assert.deepEqual(env.calls.cancel, []);
    assert.deepEqual(env.calls.erase, []);
    assert.equal(env.calls.notifications.length, 1);
    assert.equal(env.calls.notifications[0].id, "jdm-handoff-failure");
    assert.match(env.calls.notifications[0].title, /not reachable/i);
    assert.match(env.calls.notifications[0].message, /127\.0\.0\.1:7391/);
  } finally {
    env.cleanup();
  }
});

test("cancel failure after JDM acceptance never resumes the browser copy", async () => {
  const env = loadBackground({
    cancel: async () => {
      throw new Error("cannot cancel download");
    },
  });
  try {
    await flush();
    await captureItem(env, env.fakeItem);
    await waitFor("cancel-failure notification", () => env.calls.notifications.length > 0);
    await flush();

    const post = env.calls.fetches.find((call) => call.init.method === "POST");
    assert.ok(post, "JDM accepted the download");
    assert.deepEqual(env.calls.pause, [42]);
    assert.deepEqual(env.calls.cancel, [42]);
    assert.deepEqual(env.calls.resume, [], "resuming after acceptance would guarantee a duplicate download");
    assert.deepEqual(env.calls.erase, []);
    assert.equal(env.calls.notifications.length, 1);
    assert.equal(env.calls.notifications[0].id, "jdm-handoff-cancel");
    assert.match(env.calls.notifications[0].message, /could not remove its browser copy/i);
  } finally {
    env.cleanup();
  }
});

test("JDM rejection (HTTP error) resumes the paused Firefox download", async () => {
  const env = loadBackground({
    fetch: async (url, init) => {
      env.calls.fetches.push({ url, init });
      if (init.method === "POST") {
        return jsonResponse(400, { error: "Only http:// and https:// URLs are supported" });
      }
      return jsonResponse(200, { ok: true, app: "JDM", version: "1.0.0" });
    },
  });
  try {
    await flush();
    await captureItem(env, { ...env.fakeItem, id: 7, url: "https://files.example.com/odd.bin" });
    await waitFor("resume after rejection", () => env.calls.resume.length > 0);
    await flush();

    assert.deepEqual(env.calls.resume, [7]);
    assert.deepEqual(env.calls.cancel, []);
    assert.equal(env.calls.notifications[0].id, "jdm-handoff-failure");
    assert.match(env.calls.notifications[0].message, /supported/i);
  } finally {
    env.cleanup();
  }
});

test("auto-capture off, unpaired, or non-http URLs are left entirely to Firefox", async () => {
  for (const [label, settings, item] of [
    ["autoCapture=false", { ...CONFIGURED, autoCapture: false }, { id: 1, url: "https://example.com/a.zip" }],
    ["unpaired", { ...CONFIGURED, token: "" }, { id: 2, url: "https://example.com/a.zip" }],
    ["blob URL", CONFIGURED, { id: 3, url: "blob:https://example.com/1234" }],
  ]) {
    const env = loadBackground({ settings });
    try {
      await flush();
      const before = env.calls.fetches.length;
      await captureItem(env, { ...env.fakeItem, ...item, finalUrl: item.url });
      await new Promise((resolve) => setTimeout(resolve, 20));
      assert.deepEqual(env.calls.pause, [], `${label}: must not pause`);
      assert.deepEqual(env.calls.cancel, [], `${label}: must not cancel`);
      assert.deepEqual(env.calls.resume, [], `${label}: must not resume`);
      const posts = env.calls.fetches.slice(before).filter((call) => call.init.method === "POST");
      assert.deepEqual(posts, [], `${label}: must not POST to JDM`);
    } finally {
      env.cleanup();
    }
  }
});

test("context-menu link handoff forwards cookies and notifies", async () => {
  const env = loadBackground();
  try {
    await flush();
    assert.equal(env.listeners.menuClicked.length, 1);
    env.listeners.menuClicked[0](
      {
        menuItemId: "jdm-download-link",
        linkUrl: "https://cdn.example.com/files/archive.zip",
        pageUrl: "https://example.com/articles/1",
      },
      { cookieStoreId: "firefox-container-2" },
    );
    await waitFor("manual notification", () => env.calls.notifications.length > 0);
    await flush();

    assert.deepEqual(clone(env.calls.cookieQueries[0]), {
      url: "https://cdn.example.com/files/archive.zip",
      storeId: "firefox-container-2",
    });
    const post = env.calls.fetches.find((call) => call.init.method === "POST");
    const payload = JSON.parse(post.init.body);
    assert.equal(payload.url, "https://cdn.example.com/files/archive.zip");
    assert.equal(payload.headers.Cookie, "session=abc123; theme=dark");
    assert.equal(payload.headers.Referer, "https://example.com/articles/1");
    assert.equal(env.calls.notifications[0].id, "jdm-manual");
    assert.equal(env.calls.notifications[0].title, "Sent to JDM");
  } finally {
    env.cleanup();
  }
});
