"use strict";

const core = globalThis.JdmCore;
const elements = {
  statusPill: document.getElementById("statusPill"),
  statusTitle: document.getElementById("statusTitle"),
  statusDetail: document.getElementById("statusDetail"),
  testButton: document.getElementById("testButton"),
  pairingCode: document.getElementById("pairingCode"),
  pairButton: document.getElementById("pairButton"),
  clearButton: document.getElementById("clearButton"),
  pairFeedback: document.getElementById("pairFeedback"),
  portInput: document.getElementById("portInput"),
  tokenInput: document.getElementById("tokenInput"),
  manualSaveButton: document.getElementById("manualSaveButton"),
  manualFeedback: document.getElementById("manualFeedback"),
  autoCaptureToggle: document.getElementById("autoCaptureToggle"),
  notifyToggle: document.getElementById("notifyToggle"),
  prefsFeedback: document.getElementById("prefsFeedback"),
  versionLabel: document.getElementById("versionLabel"),
};

let settings = core.normalizeSettings(null);
let connected = false;
let statusRequestId = 0;
let prefsTimer = null;

function showNotice(element, kind, message) {
  element.className = `notice notice-${kind} feedback`;
  element.textContent = message;
}

function hideNotice(element) {
  element.className = "notice feedback hidden";
  element.textContent = "";
}

function setStatus(kind, pillLabel, title, detail) {
  elements.statusPill.className = `pill pill-${kind} status-pill`;
  elements.statusPill.textContent = pillLabel;
  elements.statusTitle.textContent = title;
  elements.statusDetail.textContent = detail;
}

function syncFormFromSettings() {
  elements.portInput.value = String(settings.port);
  elements.tokenInput.value = settings.token;
  elements.autoCaptureToggle.checked = settings.autoCapture;
  elements.notifyToggle.checked = settings.showNotifications;
}

function applyStoredSettings(raw) {
  settings = core.normalizeSettings(raw);
  syncFormFromSettings();
}

async function saveSettings(nextSettings, noticeElement, noticeKind, noticeText) {
  const normalized = core.normalizeSettings(nextSettings);
  await browser.storage.local.set({ settings: normalized });
  applyStoredSettings(normalized);
  if (noticeElement) {
    showNotice(noticeElement, noticeKind, noticeText);
  }
  try {
    await browser.runtime.sendMessage({ type: "jdm-refresh-badge" });
  } catch (error) {
    // The background page updates itself through storage.onChanged as well.
  }
}

async function refreshStatus(showChecking) {
  const requestId = ++statusRequestId;
  if (showChecking) {
    setStatus("neutral", "Checking…", "Looking for JDM…", `Checking whether JDM is listening on 127.0.0.1:${settings.port}.`);
  }
  if (!core.isConfigured(settings)) {
    connected = false;
    setStatus(
      "neutral",
      "Not paired",
      "Pair with JDM to get started",
      "Paste the pairing code from JDM Settings → Browser integration below.",
    );
    return false;
  }
  let ok = false;
  try {
    ok = await core.ping(settings, 2500);
  } catch (error) {
    ok = false;
  }
  if (requestId !== statusRequestId) {
    return connected;
  }
  connected = ok;
  if (ok) {
    setStatus(
      "ok",
      "Connected",
      "Connected to JDM",
      `JDM is listening on http://127.0.0.1:${settings.port} and accepted your token.`,
    );
  } else {
    setStatus(
      "err",
      "Offline",
      "JDM is not responding",
      `Could not reach JDM on 127.0.0.1:${settings.port}. Open the JDM desktop app, then test the connection again. Firefox keeps downloads while JDM is offline.`,
    );
  }
  return ok;
}

async function pairWithCode() {
  hideNotice(elements.pairFeedback);
  let parsed;
  try {
    parsed = core.parsePairingCode(elements.pairingCode.value);
  } catch (error) {
    showNotice(elements.pairFeedback, "error", error.message || "That pairing code is not valid.");
    elements.pairingCode.focus();
    return;
  }
  const updated = { ...settings, port: parsed.port, token: parsed.token };
  try {
    await saveSettings(updated, null, null, null);
  } catch (error) {
    showNotice(elements.pairFeedback, "error", "Could not save the pairing code in extension storage.");
    return;
  }
  elements.pairingCode.value = "";
  const ok = await refreshStatus(false);
  if (ok) {
    showNotice(
      elements.pairFeedback,
      "success",
      `Paired successfully. JDM is listening on 127.0.0.1:${settings.port}.`,
    );
  } else {
    showNotice(
      elements.pairFeedback,
      "warn",
      `Pairing saved for 127.0.0.1:${settings.port}, but JDM is not responding yet. Start the JDM desktop app, then test the connection.`,
    );
  }
}

async function clearPairing() {
  hideNotice(elements.pairFeedback);
  const updated = { ...settings, token: "" };
  try {
    await saveSettings(updated, null, null, null);
  } catch (error) {
    showNotice(elements.pairFeedback, "error", "Could not update extension storage.");
    return;
  }
  await refreshStatus(false);
  showNotice(elements.pairFeedback, "info", "Pairing removed. Firefox downloads will stay in Firefox until you pair again.");
}

async function saveManual() {
  hideNotice(elements.manualFeedback);
  const port = Number(elements.portInput.value);
  if (!Number.isInteger(port) || port < 1 || port > 65535) {
    showNotice(elements.manualFeedback, "error", "Port must be a whole number between 1 and 65535.");
    elements.portInput.focus();
    return;
  }
  const token = elements.tokenInput.value.trim();
  if (!/^[A-Za-z0-9_-]{16,128}$/.test(token)) {
    showNotice(elements.manualFeedback, "error", "The API token must be 16–128 letters, digits, dashes or underscores.");
    elements.tokenInput.focus();
    return;
  }
  try {
    await saveSettings({ ...settings, port, token }, null, null, null);
  } catch (error) {
    showNotice(elements.manualFeedback, "error", "Could not save the manual connection settings.");
    return;
  }
  const ok = await refreshStatus(false);
  showNotice(
    elements.manualFeedback,
    ok ? "success" : "warn",
    ok
      ? `Saved. JDM is listening on 127.0.0.1:${settings.port}.`
      : `Saved, but JDM is not responding on 127.0.0.1:${settings.port}. Start the desktop app and test again.`,
  );
}

async function savePreference(field, value) {
  hideNotice(elements.prefsFeedback);
  try {
    await saveSettings({ ...settings, [field]: value }, null, null, null);
  } catch (error) {
    syncFormFromSettings();
    showNotice(elements.prefsFeedback, "error", "Could not save that preference. Try again.");
    return;
  }
  showNotice(elements.prefsFeedback, "success", "Preferences saved.");
  window.clearTimeout(prefsTimer);
  prefsTimer = window.setTimeout(() => hideNotice(elements.prefsFeedback), 2600);
}

async function initialize() {
  elements.versionLabel.textContent = `JDM Firefox extension v${core.VERSION}`;
  elements.pairButton.addEventListener("click", pairWithCode);
  elements.clearButton.addEventListener("click", clearPairing);
  elements.manualSaveButton.addEventListener("click", saveManual);
  elements.testButton.addEventListener("click", () => refreshStatus(true));
  elements.autoCaptureToggle.addEventListener("change", () =>
    savePreference("autoCapture", elements.autoCaptureToggle.checked),
  );
  elements.notifyToggle.addEventListener("change", () =>
    savePreference("showNotifications", elements.notifyToggle.checked),
  );

  try {
    const stored = await browser.storage.local.get("settings");
    applyStoredSettings(stored.settings);
  } catch (error) {
    applyStoredSettings(null);
  }
  await refreshStatus(true);

  browser.storage.onChanged.addListener((changes, areaName) => {
    if (areaName === "local" && changes.settings) {
      applyStoredSettings(changes.settings.newValue);
      refreshStatus(false).catch(() => {});
    }
  });
}

initialize().catch((error) => {
  console.error("JDM options failed to initialise", error);
  setStatus("err", "Error", "The options page could not start", "Reload this page or reinstall the extension.");
});
