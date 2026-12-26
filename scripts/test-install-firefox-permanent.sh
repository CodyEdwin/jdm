#!/usr/bin/env bash
# Offline self-test for scripts/install-firefox-permanent.sh.
# Uses a temporary profile and fake Firefox version binaries; never touches a real profile.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"
INSTALLER="$ROOT/scripts/install-firefox-permanent.sh"

XPI="$(ls dist/jdm-firefox-*.zip 2>/dev/null | head -n 1 || true)"
if [ -z "$XPI" ]; then
  echo "test: no dist/jdm-firefox-*.zip found. Run 'npm run build:extension' first." >&2
  exit 2
fi

TMP="$(mktemp -d "${TMPDIR:-/tmp}/jdm-firefox-install-test-XXXXXX")"
trap 'rm -rf "$TMP"' EXIT

PROFILE="$TMP/profile"
mkdir -p "$PROFILE"
printf 'user_pref("browser.startup.homepage", "about:home");\n' > "$PROFILE/user.js"

# Fake Firefox binaries for version-based support detection.
cat > "$TMP/firefox-dev" <<'EOF'
#!/bin/sh
echo "Mozilla Firefox 163.0b7"
EOF
cat > "$TMP/firefox-release" <<'EOF'
#!/bin/sh
echo "Mozilla Firefox 162.0.2"
EOF
chmod +x "$TMP/firefox-dev" "$TMP/firefox-release"

fail() { echo "FAIL: $*" >&2; exit 1; }

# 1. Install into a Developer Edition-style profile.
JDM_BACKUP_DIR="$TMP/backup1" "$INSTALLER" --profile "$PROFILE" --xpi "$XPI" --firefox-bin "$TMP/firefox-dev" > "$TMP/install1.log"
[ -f "$PROFILE/extensions/jdm@codyedwin.dev.xpi" ] || fail "XPI was not installed"
cmp -s "$XPI" "$PROFILE/extensions/jdm@codyedwin.dev.xpi" || fail "installed XPI differs from source archive"
[ -f "$TMP/backup1/user.js" ] || fail "user.js backup missing"
grep -q 'browser.startup.homepage' "$TMP/backup1/user.js" || fail "backup does not contain original user.js"
grep -q 'browser.startup.homepage' "$PROFILE/user.js" || fail "existing user.js content was lost"
[ "$(grep -c 'BEGIN JDM PERMANENT EXTENSION' "$TMP/backup1/user.js" || true)" = "0" ] || fail "backup unexpectedly contains JDM block"
grep -q 'xpinstall.signatures.required", false' "$PROFILE/user.js" || fail "signature pref missing"
echo "  PASS install copies XPI, backs up touched files and appends prefs"

# 2. Running the installer twice must not duplicate the prefs block.
JDM_BACKUP_DIR="$TMP/backup2" "$INSTALLER" --profile "$PROFILE" --xpi "$XPI" --firefox-bin "$TMP/firefox-dev" > /dev/null
[ "$(grep -c 'BEGIN JDM PERMANENT EXTENSION' "$PROFILE/user.js")" = "1" ] || fail "prefs block was duplicated"
[ "$(grep -c 'browser.startup.homepage' "$PROFILE/user.js")" = "1" ] || fail "existing prefs content was duplicated"
echo "  PASS reinstall is idempotent"

# 3. A standard release Firefox version must be refused for an unsigned XPI.
BEFORE="$(sha256sum "$PROFILE/user.js" | cut -d' ' -f1)"
set +e
OUT="$("$INSTALLER" --profile "$PROFILE" --xpi "$XPI" --firefox-bin "$TMP/firefox-release" 2>&1)"
CODE=$?
set -e
[ "$CODE" != "0" ] || fail "release Firefox should be rejected for an unsigned XPI"
printf '%s' "$OUT" | grep -q 'refuses unsigned add-ons' || fail "release rejection message missing"
[ "$(sha256sum "$PROFILE/user.js" | cut -d' ' -f1)" = "$BEFORE" ] || fail "profile changed by a rejected install"
echo "  PASS standard release Firefox is rejected for unsigned XPI"

# 4. --signed allows release Firefox without touching signature preferences.
PROFILE_SIGNED="$TMP/profile-signed"
mkdir -p "$PROFILE_SIGNED"
JDM_BACKUP_DIR="$TMP/backup-signed" "$INSTALLER" --profile "$PROFILE_SIGNED" --xpi "$XPI" --firefox-bin "$TMP/firefox-release" --signed > /dev/null
[ -f "$PROFILE_SIGNED/extensions/jdm@codyedwin.dev.xpi" ] || fail "signed XPI not installed"
[ ! -f "$PROFILE_SIGNED/user.js" ] || fail "--signed must not create or modify prefs"
echo "  PASS --signed installs on release Firefox without changing signature prefs"

# 5. Dry run must not create files.
PROFILE_DRY="$TMP/profile-dry"
mkdir -p "$PROFILE_DRY"
"$INSTALLER" --profile "$PROFILE_DRY" --xpi "$XPI" --firefox-bin "$TMP/firefox-dev" --dry-run > /dev/null
[ ! -e "$PROFILE_DRY/extensions/jdm@codyedwin.dev.xpi" ] || fail "dry run created an XPI"
[ ! -e "$PROFILE_DRY/user.js" ] || fail "dry run created user.js"
echo "  PASS dry run leaves the profile untouched"

# 6. Uninstall removes the XPI and only the script-managed prefs block.
JDM_BACKUP_DIR="$TMP/backup3" "$INSTALLER" --profile "$PROFILE" --uninstall > /dev/null
[ ! -e "$PROFILE/extensions/jdm@codyedwin.dev.xpi" ] || fail "uninstall left the XPI behind"
grep -q 'browser.startup.homepage' "$PROFILE/user.js" || fail "uninstall removed user prefs"
! grep -q 'BEGIN JDM PERMANENT EXTENSION' "$PROFILE/user.js" || fail "uninstall left the JDM prefs block"
! grep -q 'xpinstall.signatures.required' "$PROFILE/user.js" || fail "uninstall left the signature pref"
echo "  PASS uninstall removes the extension and managed prefs while keeping user prefs"

# 7. A profile lock held by a live process must be refused.
PROFILE_LOCKED="$TMP/profile-locked"
mkdir -p "$PROFILE_LOCKED"
ln -s "$$" "$PROFILE_LOCKED/lock"
set +e
OUT="$("$INSTALLER" --profile "$PROFILE_LOCKED" --xpi "$XPI" --firefox-bin "$TMP/firefox-dev" 2>&1)"
CODE=$?
set -e
[ "$CODE" != "0" ] || fail "installer should refuse a profile in use"
printf '%s' "$OUT" | grep -q 'currently in use' || fail "in-use refusal message missing"
[ ! -e "$PROFILE_LOCKED/extensions/jdm@codyedwin.dev.xpi" ] || fail "locked profile was modified"
echo "  PASS profile in use by Firefox is refused"

echo "Permanent Firefox installer tests passed (7 checks)."
