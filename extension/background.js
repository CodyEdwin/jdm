/*
 * JDM Firefox extension background event page.
 *
 * Auto-capture flow for each browser download:
 *   1. Pause the browser download immediately (prevents it finishing during handoff).
 *   2. POST the URL, suggested filename, cookies, referrer and user agent to JDM.
 *   3. If JDM accepted it, cancel + erase the browser download.
 *   4. If JDM is unavailable or rejects it, resume the browser download so Firefox keeps it.
 */
"use strict";

const core = globalThis.JdmCore;
const MENU_ID = "jdm-download-link";
const ALARM_NAME = "jdm-health";
const FAILURE_NOTIFICATION_ID = "jdm-handoff-failure";

let cachedSettings = core.normalizeSettings(null);
const inFlight = new Set();

async function loadSettings() {
  const stored = await browser.storage.local.get("settings");
  cachedSettings = core.normalizeSettings(stored.settings);
  return cachedSettings;
}

async function saveSettings(settings) {
  cachedSettings = core.normalizeSettings(settings);
  await browser.storage.local.set({ settings: cachedSettings });
  return cachedSettings;
}

async function setBadge(text, color, title) {
  try {
    await browser.action.setBadgeText({ text });
    await browser.action.setBadgeBackgroundColor({ color });
    await browser.action.setTitle({ title });
  } catch (error) {
    console.warn("JDM: could not update the toolbar badge", error);
  }
}

async function refreshBadge(settingsOverride) {
  let settings;
  try {
    settings = settingsOverride || (await loadSettings());
  } catch (error) {
    return false;
  }
  if (!core.isConfigured(settings)) {
    await setBadge("", "#64748b", "JDM — setup required. Click to pair with the desktop app.");
    return false;
  }
  let connected = false;
  try {
    connected = await core.ping(settings, 2000);
  } catch (error) {
    connected = false;
  }
  if (!connected) {
    await setBadge(
      "!",
      "#dc2626",
      `JDM — cannot reach 127.0.0.1:${settings.port}. Firefox will keep downloads until JDM is available.`,
    );
    return false;
  }
  if (!settings.autoCapture) {
    await setBadge("OFF", "#64748b", "JDM — connected. Automatic capture is turned off.");
    return true;
  }
  await setBadge(
    "ON",
    "#16a34a",
    `JDM — connected on 127.0.0.1:${settings.port}. Firefox downloads are captured automatically.`,
  );
  return true;
}

async function ensureMenus() {
  try {
    await browser.contextMenus.update(MENU_ID, {});
  } catch (error) {
    try {
      await browser.contextMenus.removeAll();
      await browser.contextMenus.create({
        id: MENU_ID,
        title: "Download with JDM",
        contexts: ["link"],
      });
    } catch (createError) {
      console.warn("JDM: could not create the context menu", createError);
    }
  }
}

async function ensureAlarm() {
  try {
    const existing = await browser.alarms.get(ALARM_NAME);
    if (!existing) {
      await browser.alarms.create(ALARM_NAME, { delayInMinutes: 1, periodInMinutes: 1 });
    }
  } catch (error) {
    console.warn("JDM: could not schedule the health check", error);
  }
}

async function notify(id, title, message, force) {
  const settings = cachedSettings || core.normalizeSettings(null);
  if (!force && !settings.showNotifications) {
    return;
  }
  try {
    await browser.notifications.create(id, {
      type: "basic",
      iconUrl: browser.runtime.getURL("icons/icon-96.png"),
      title,
      message,
    });
  } catch (error) {
    console.warn("JDM: could not show a notification", error);
  }
}

async function cookiesFor(url, storeId) {
  if (!core.isHandoffUrl(url)) {
    return [];
  }
  const query = { url };
  if (storeId) {
    query.storeId = storeId;
  }
  try {
    return await browser.cookies.getAll(query);
  } catch (error) {
    console.warn("JDM: could not read cookies for the handoff", error);
    return [];
  }
}

async function resumeQuietly(downloadId, paused) {
  if (!paused) {
    return;
  }
  try {
    await browser.downloads.resume(downloadId);
  } catch (error) {
    // The download may already have completed or been cancelled elsewhere.
  }
}

async function handleCreated(item) {
  if (!item || typeof item.id !== "number" || inFlight.has(item.id)) {
    return;
  }
  inFlight.add(item.id);
  try {
    const settings = await loadSettings();
    if (!settings.autoCapture || !core.isConfigured(settings)) {
      return;
    }
    if (!core.isHandoffUrl(item.finalUrl || item.url)) {
      return;
    }

    // Look at the download before touching it. If it already finished or was interrupted by
    // something else, leave Firefox's copy alone.
    let current = item;
    try {
      const initial = await browser.downloads.search({ id: item.id });
      if (Array.isArray(initial) && initial.length > 0) {
        current = initial[0];
      }
    } catch (error) {
      // Fall back to the onCreated item if search is temporarily unavailable.
    }
    if (current.state && current.state !== "in_progress") {
      return;
    }

    // Pause before talking to JDM so a small file cannot finish while we hand it off. Note that
    // Firefox reports a paused download as "interrupted" (with canResume=true), so after a
    // successful pause the state is no longer "in_progress" by design.
    let paused = false;
    try {
      await browser.downloads.pause(item.id);
      paused = true;
    } catch (error) {
      // Some downloads cannot be paused (or completed in the meantime); check the state below.
    }

    try {
      const found = await browser.downloads.search({ id: item.id });
      if (Array.isArray(found) && found.length > 0) {
        current = found[0];
      }
    } catch (error) {
      // Keep the previous item snapshot if search is temporarily unavailable.
    }
    if (!paused && current.state && current.state !== "in_progress") {
      // It finished (or was interrupted elsewhere) before we could pause it: leave it to Firefox.
      return;
    }

    const effectiveUrl = current.finalUrl || current.url || item.url;
    if (!core.isHandoffUrl(effectiveUrl)) {
      await resumeQuietly(item.id, paused);
      return;
    }

    const cookies = await cookiesFor(effectiveUrl, current.cookieStoreId || item.cookieStoreId);
    const payload = core.buildHandoffPayload(
      {
        url: item.url,
        finalUrl: effectiveUrl,
        filename: current.filename || item.filename,
        referrer: current.referrer || item.referrer,
      },
      cookies,
      navigator.userAgent,
    );

    let result;
    try {
      result = await core.createDownload(settings, payload);
    } catch (error) {
      await resumeQuietly(item.id, paused);
      await refreshBadge(settings);
      await notify(
        FAILURE_NOTIFICATION_ID,
        "JDM is not reachable — Firefox kept the download",
        core.networkErrorMessage(settings, error),
        false,
      );
      return;
    }

    if (!result.ok || !result.data || !result.data.id) {
      await resumeQuietly(item.id, paused);
      await notify(
        FAILURE_NOTIFICATION_ID,
        "JDM did not accept the download — Firefox kept it",
        core.apiErrorMessage(result),
        false,
      );
      return;
    }

    // JDM accepted the download. Remove the paused browser copy so it is not downloaded twice.
    let cancelled = false;
    try {
      await browser.downloads.cancel(item.id);
      cancelled = true;
    } catch (error) {
      // It may have completed in the tiny window before pausing took effect, or failed for another
      // reason. Either way JDM already owns the download: never resume the browser copy here.
    }
    if (cancelled) {
      try {
        await browser.downloads.erase({ id: item.id });
      } catch (error) {
        // The item may already have been erased by the browser.
      }
    } else {
      await notify(
        "jdm-handoff-cancel",
        "JDM has the download — remove the paused Firefox copy",
        "JDM accepted this download, but Firefox could not remove its browser copy. Cancel or remove the paused item in Firefox's downloads so you do not keep two copies.",
        true,
      );
    }
    await refreshBadge(settings);
  } catch (error) {
    console.error("JDM: automatic handoff failed", error);
  } finally {
    inFlight.delete(item.id);
  }
}

async function handoffLink(info, tab) {
  const settings = await loadSettings();
  if (!core.isHandoffUrl(info.linkUrl)) {
    await notify("jdm-manual", "JDM", "This link cannot be downloaded by JDM.", true);
    return;
  }
  if (!core.isConfigured(settings)) {
    await browser.runtime.openOptionsPage();
    return;
  }
  const cookies = await cookiesFor(info.linkUrl, tab && tab.cookieStoreId);
  const payload = core.buildHandoffPayload(
    { url: info.linkUrl, finalUrl: info.linkUrl, referrer: info.pageUrl, filename: "" },
    cookies,
    navigator.userAgent,
  );
  try {
    const result = await core.createDownload(settings, payload);
    if (result.ok && result.data && result.data.id) {
      const name = result.data.fileName || core.baseName(result.data.filePath || "") || info.linkUrl;
      await notify("jdm-manual", "Sent to JDM", `${name} was added to JDM.`, true);
      await refreshBadge(settings);
    } else {
      await notify("jdm-manual", "JDM did not accept the link", core.apiErrorMessage(result), true);
      await refreshBadge(settings);
    }
  } catch (error) {
    await refreshBadge(settings);
    await notify("jdm-manual", "JDM is not reachable", core.networkErrorMessage(settings, error), true);
  }
}

// ------------------------------------------------------------------ event listeners

browser.downloads.onCreated.addListener((item) => {
  handleCreated(item).catch((error) => console.error("JDM: auto-capture failed", error));
});

browser.contextMenus.onClicked.addListener((info, tab) => {
  if (info.menuItemId !== MENU_ID || typeof info.linkUrl !== "string") {
    return;
  }
  handoffLink(info, tab).catch((error) => console.error("JDM: link handoff failed", error));
});

browser.storage.onChanged.addListener((changes, areaName) => {
  if (areaName === "local" && changes.settings) {
    cachedSettings = core.normalizeSettings(changes.settings.newValue);
    refreshBadge(cachedSettings).catch(() => {});
  }
});

browser.alarms.onAlarm.addListener((alarm) => {
  if (alarm && alarm.name === ALARM_NAME) {
    refreshBadge().catch(() => {});
  }
});

browser.runtime.onMessage.addListener((message) => {
  if (message && message.type === "jdm-refresh-badge") {
    return refreshBadge().then((connected) => ({ connected, settings: cachedSettings }));
  }
  return undefined;
});

browser.runtime.onInstalled.addListener(() => {
  boot().catch((error) => console.warn("JDM: install initialisation failed", error));
});

browser.runtime.onStartup.addListener(() => {
  boot().catch((error) => console.warn("JDM: startup initialisation failed", error));
});

async function boot() {
  const settings = await loadSettings();
  const stored = await browser.storage.local.get("settings");
  if (!stored.settings) {
    await saveSettings(settings);
  }
  await ensureMenus();
  await ensureAlarm();
  await refreshBadge(settings);
}

// Event pages are torn down when idle, so make sure menus/badge exist on every wake.
boot().catch((error) => console.warn("JDM: background boot failed", error));
