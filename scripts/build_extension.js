#!/usr/bin/env node
"use strict";

/*
 * Builds the Firefox extension archive into dist/, deriving the artifact filename from
 * extension/manifest.json so a version bump does not require editing package.json scripts.
 */
const fs = require("node:fs");
const path = require("node:path");
const { spawnSync } = require("node:child_process");

const root = path.resolve(__dirname, "..");
const manifest = JSON.parse(fs.readFileSync(path.join(root, "extension", "manifest.json"), "utf8"));
const version = manifest.version;
if (!version || !/^\d+\.\d+\.\d+([-.][0-9A-Za-z.-]+)?$/.test(version)) {
  console.error(`build_extension: extension/manifest.json has an invalid version: ${version}`);
  process.exit(1);
}
const filename = `jdm-firefox-${version}.zip`;
const webExt = path.join(root, "node_modules", ".bin", process.platform === "win32" ? "web-ext.cmd" : "web-ext");
if (!fs.existsSync(webExt)) {
  console.error("build_extension: web-ext is not installed. Run `npm ci` first.");
  process.exit(1);
}
const result = spawnSync(
  webExt,
  [
    "build",
    "--source-dir",
    "extension",
    "--ignore-files",
    "test/**",
    "test",
    "--artifacts-dir",
    "dist",
    "--filename",
    filename,
    "--overwrite-dest",
  ],
  { cwd: root, stdio: "inherit" },
);
if (result.error) {
  console.error(`build_extension: could not run web-ext: ${result.error.message}`);
  process.exit(1);
}
process.exit(result.status === null ? 1 : result.status);
