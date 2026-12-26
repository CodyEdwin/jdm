"use strict";

const core = globalThis.JdmCore;
const elements = {
  statusPill: document.getElementById("statusPill"),
  statusDetail: document.getElementById("statusDetail"),
  setupBanner: document.getElementById("setupBanner"),
  openSetupButton: document.getElementById("openSetupButton"),
  autoCaptureToggle: document.getElementById("autoCaptureToggle"),
  sendForm: document.getElementById("sendForm"),
  urlInput: document.getElementById("urlInput"),
  sendButton: document.getElementById("sendButton"),
  feedback: document.getElementById("feedback"),
  optionsButton: document.getElementById("optionsButton"),
  versionLabel: document.getElementById("versionLabel"),
};

let settings = core.normalizeSettings(null);
let connected = false;
let sending = false;

function setStatus(kind, label, detail) {
  elements.statusPill.className = `pill pill-${kind}`;
  elements.statusPill.textContent = label;
  elements.statusDetail.textContent = detail;
}

function showFeedback(kind, message) {
  elements.feedback.className = `notice notice-${kind} feedback`;
  elements.feedback.textContent = message;
}

function hideFeedback() {
  elements.feedback.className = "notice feedback hidden";
  elements.feedback.textContent = "";
}

function updateControls() {
  const configured = core.isConfigured(settings);
  elements.setupBanner.classList.toggle("hidden", configured);
  elements.autoCaptureToggle.checked = settings.autoCapture;
  elements.autoCaptureToggle.disabled = !configured;
  elements.sendButton.disabled = sending || !configured || !connected;
  elements.urlInput.disabled = !configured;
}

function applySettings(raw) {
  settings = core.normalizeSettings(raw);
  updateControls();
}

function refreshBadgeInBackground() {
  try {
    browser.runtime.sendMessage({ type: "jdm-refresh-badge" }).catch(() => {});
  } catch (error) {
    // The background page may be restarting; the next popup open refreshes it again.
  }
}

async function checkStatus() {
  if (!core.isConfigured(settings)) {
    connected = false;
    setStatus("neutral", "Not paired", "Copy a pairing code from JDM Settings → Browser integration.");
    updateControls();
    return false;
  }
  setStatus("neutral", "Checking…", `Looking for JDM on 127.0.0.1:${settings.port}…`);
  elements.sendButton.disabled = true;
  try {
    connected = await core.ping(settings, 2000);
  } catch (error) {
    connected = false;
  }
  if (connected) {
    setStatus("ok", "Connected", `JDM is listening on 127.0.0.1:${settings.port}.`);
  } else {
    setStatus("err", "Offline", `No response from 127.0.0.1:${settings.port}. Start the JDM desktop app.`);
  }
  updateControls();
  refreshBadgeInBackground();
  return connected;
}

async function prefillFromActiveTab() {
  try {
    const tabs = await browser.tabs.query({ active: true, currentWindow: true });
    const tab = Array.isArray(tabs) ? tabs[0] : null;
    const url = tab && typeof tab.url === "string" ? tab.url : "";
    if (!core.isHandoffUrl(url) || elements.urlInput.value !== "") {
      return;
    }
    const parsed = new URL(url);
    // Only prefill direct file URLs; ordinary web pages stay in the input as a suggestion-free field.
    if (/\.[a-z0-9]{2,8}$/i.test(parsed.pathname)) {
      elements.urlInput.value = url;
    }
  } catch (error) {
    // Reading the active tab is best-effort only.
  }
}

async function toggleAutoCapture() {
  const previous = settings.autoCapture;
  const updated = { ...settings, autoCapture: elements.autoCaptureToggle.checked };
  applySettings(updated);
  try {
    await browser.storage.local.set({ settings });
    hideFeedback();
    refreshBadgeInBackground();
  } catch (error) {
    applySettings({ ...settings, autoCapture: previous });
    showFeedback("error", "Could not save that preference. Try again.");
  }
}

async function sendUrl(event) {
  event.preventDefault();
  if (sending) {
    return;
  }
  hideFeedback();
  const url = elements.urlInput.value.trim();
  if (!core.isHandoffUrl(url)) {
    showFeedback("error", "Enter a valid http:// or https:// URL first.");
    elements.urlInput.focus();
    return;
  }
  if (!core.isConfigured(settings)) {
    showFeedback("error", "Pair the extension with JDM first.");
    return;
  }
  sending = true;
  elements.sendButton.disabled = true;
  elements.sendButton.textContent = "Sending…";
  try {
    let cookies = [];
    try {
      cookies = await browser.cookies.getAll({ url });
    } catch (error) {
      cookies = [];
    }
    const payload = core.buildHandoffPayload(
      { url, finalUrl: url, filename: "" },
      cookies,
      navigator.userAgent,
    );
    const result = await core.createDownload(settings, payload);
    if (result.ok && result.data && result.data.id) {
      const name = result.data.fileName || core.baseName(result.data.filePath || "") || url;
      showFeedback("success", `Added to JDM: ${name}`);
      elements.urlInput.value = "";
      connected = true;
      setStatus("ok", "Connected", `JDM is listening on 127.0.0.1:${settings.port}.`);
    } else {
      showFeedback("error", core.apiErrorMessage(result));
    }
  } catch (error) {
    connected = false;
    setStatus("err", "Offline", `No response from 127.0.0.1:${settings.port}. Start the JDM desktop app.`);
    showFeedback("error", core.networkErrorMessage(settings, error));
  } finally {
    sending = false;
    elements.sendButton.textContent = "Send";
    updateControls();
    refreshBadgeInBackground();
  }
}

function openOptions() {
  browser.runtime.openOptionsPage();
  window.close();
}

async function initialize() {
  elements.versionLabel.textContent = `JDM extension v${core.VERSION}`;
  elements.openSetupButton.addEventListener("click", openOptions);
  elements.optionsButton.addEventListener("click", openOptions);
  elements.autoCaptureToggle.addEventListener("change", toggleAutoCapture);
  elements.sendForm.addEventListener("submit", sendUrl);

  try {
    const stored = await browser.storage.local.get("settings");
    applySettings(stored.settings);
  } catch (error) {
    applySettings(null);
  }
  await prefillFromActiveTab();
  await checkStatus();

  browser.storage.onChanged.addListener((changes, areaName) => {
    if (areaName === "local" && changes.settings) {
      applySettings(changes.settings.newValue);
      checkStatus().catch(() => {});
    }
  });
}

initialize().catch((error) => {
  console.error("JDM popup failed to initialise", error);
  setStatus("err", "Error", "The JDM popup could not start. Reopen it or check the extension console.");
});
