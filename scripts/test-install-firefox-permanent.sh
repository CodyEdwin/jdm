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
[ "$(stat -c %a "$TMP/backup1")" = "700" ] || fail "backup directory is not owner-only (0700)"
[ "$(stat -c %a "$TMP/backup1/user.js")" = "600" ] || fail "backed-up user.js is not owner-only (0600)"
grep -q 'browser.startup.homepage' "$TMP/backup1/user.js" || fail "backup does not contain original user.js"
grep -q 'browser.startup.homepage' "$PROFILE/user.js" || fail "existing user.js content was lost"
[ "$(grep -c 'BEGIN JDM PERMANENT EXTENSION' "$TMP/backup1/user.js" || true)" = "0" ] || fail "backup unexpectedly contains JDM block"
grep -q 'xpinstall.signatures.required", false' "$PROFILE/user.js" || fail "signature pref missing"
echo "  PASS install copies XPI, backs up touched files (owner-only) and appends prefs"

# 2. Running the installer twice must not duplicate the prefs block or grow blank lines.
BLANKS_FIRST="$(grep -c '^$' "$PROFILE/user.js" || true)"
JDM_BACKUP_DIR="$TMP/backup2" "$INSTALLER" --profile "$PROFILE" --xpi "$XPI" --firefox-bin "$TMP/firefox-dev" > /dev/null
[ "$(grep -c 'BEGIN JDM PERMANENT EXTENSION' "$PROFILE/user.js")" = "1" ] || fail "prefs block was duplicated"
[ "$(grep -c 'browser.startup.homepage' "$PROFILE/user.js")" = "1" ] || fail "existing prefs content was duplicated"
[ "$(grep -c '^$' "$PROFILE/user.js" || true)" = "$BLANKS_FIRST" ] || fail "reinstall changed the number of blank lines"
echo "  PASS reinstall is idempotent (no duplicate prefs or blank-line growth)"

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

# 7. A profile lock held by a live process must be refused, including Firefox's real
#    "<ip>:+<pid>" lock format, and an unverifiable lock must fail closed.
PROFILE_LOCKED="$TMP/profile-locked"
mkdir -p "$PROFILE_LOCKED"
ln -s "192.168.1.167:+$$" "$PROFILE_LOCKED/lock"
set +e
OUT="$("$INSTALLER" --profile "$PROFILE_LOCKED" --xpi "$XPI" --firefox-bin "$TMP/firefox-dev" 2>&1)"
CODE=$?
set -e
[ "$CODE" != "0" ] || fail "installer should refuse a profile in use"
printf '%s' "$OUT" | grep -q 'currently in use' || fail "in-use refusal message missing"
[ ! -e "$PROFILE_LOCKED/extensions/jdm@codyedwin.dev.xpi" ] || fail "locked profile was modified"

PROFILE_BADLOCK="$TMP/profile-bad-lock"
mkdir -p "$PROFILE_BADLOCK"
ln -s "not-a-pid" "$PROFILE_BADLOCK/lock"
set +e
OUT="$("$INSTALLER" --profile "$PROFILE_BADLOCK" --xpi "$XPI" --firefox-bin "$TMP/firefox-dev" 2>&1)"
CODE=$?
set -e
[ "$CODE" != "0" ] || fail "installer should refuse a lock with an unverifiable owner"
printf '%s' "$OUT" | grep -q 'cannot be verified' || fail "unverifiable-lock refusal message missing"
[ ! -e "$PROFILE_BADLOCK/extensions/jdm@codyedwin.dev.xpi" ] || fail "unverifiable-lock profile was modified"

# A stale real-format lock for a dead PID must not block installation.
PROFILE_STALE="$TMP/profile-stale-lock"
mkdir -p "$PROFILE_STALE"
ln -s "192.168.1.167:+99999999" "$PROFILE_STALE/lock"
JDM_BACKUP_DIR="$TMP/backup-stale" "$INSTALLER" --profile "$PROFILE_STALE" --xpi "$XPI" --firefox-bin "$TMP/firefox-dev" > "$TMP/stale.log" 2>&1
[ -f "$PROFILE_STALE/extensions/jdm@codyedwin.dev.xpi" ] || fail "stale lock blocked installation"
grep -q 'stale profile lock' "$TMP/stale.log" || fail "stale lock note missing"
echo "  PASS live IP:+PID lock and unverifiable lock refused; stale lock ignored"

# 8. Malformed or symlinked user.js files are refused before any profile change.
PROFILE_BADPREFS="$TMP/profile-bad-prefs"
mkdir -p "$PROFILE_BADPREFS"
printf '// BEGIN JDM PERMANENT EXTENSION\nuser_pref("keep.me", true);\n' > "$PROFILE_BADPREFS/user.js"
cp "$PROFILE_BADPREFS/user.js" "$TMP/bad-prefs.orig"
set +e
OUT="$("$INSTALLER" --profile "$PROFILE_BADPREFS" --xpi "$XPI" --firefox-bin "$TMP/firefox-dev" 2>&1)"
CODE=$?
set -e
[ "$CODE" != "0" ] || fail "installer should refuse an unterminated JDM prefs block"
printf '%s' "$OUT" | grep -q 'malformed' || fail "malformed-block message missing"
cmp -s "$PROFILE_BADPREFS/user.js" "$TMP/bad-prefs.orig" || fail "malformed user.js was modified"
[ ! -e "$PROFILE_BADPREFS/extensions/jdm@codyedwin.dev.xpi" ] || fail "XPI copied despite malformed user.js"

PROFILE_SYMLINK="$TMP/profile-symlink-prefs"
mkdir -p "$PROFILE_SYMLINK"
printf 'user_pref("keep.me", true);\n' > "$TMP/linked-user.js"
ln -s "$TMP/linked-user.js" "$PROFILE_SYMLINK/user.js"
set +e
OUT="$("$INSTALLER" --profile "$PROFILE_SYMLINK" --xpi "$XPI" --firefox-bin "$TMP/firefox-dev" 2>&1)"
CODE=$?
set -e
[ "$CODE" != "0" ] || fail "installer should refuse a symlinked user.js"
printf '%s' "$OUT" | grep -q 'symlink' || fail "symlink refusal message missing"
[ -L "$PROFILE_SYMLINK/user.js" ] || fail "symlinked user.js was replaced"
grep -q 'keep.me' "$TMP/linked-user.js" || fail "symlink target was modified"
[ ! -e "$PROFILE_SYMLINK/extensions/jdm@codyedwin.dev.xpi" ] || fail "XPI copied despite symlinked user.js"

PROFILE_DIRPREFS="$TMP/profile-dir-prefs"
mkdir -p "$PROFILE_DIRPREFS/user.js"
set +e
OUT="$("$INSTALLER" --profile "$PROFILE_DIRPREFS" --xpi "$XPI" --firefox-bin "$TMP/firefox-dev" 2>&1)"
CODE=$?
set -e
[ "$CODE" != "0" ] || fail "installer should refuse a directory named user.js"
printf '%s' "$OUT" | grep -q 'not a regular file' || fail "non-regular user.js message missing"
[ -d "$PROFILE_DIRPREFS/user.js" ] || fail "non-regular user.js was removed"
[ ! -e "$PROFILE_DIRPREFS/extensions/jdm@codyedwin.dev.xpi" ] || fail "XPI copied despite non-regular user.js"
echo "  PASS malformed, symlinked and non-regular user.js are refused without changing the profile"

# 9. Unsigned installs require --firefox-bin; signed installs do not.
PROFILE_NOBIN="$TMP/profile-no-bin"
mkdir -p "$PROFILE_NOBIN"
set +e
OUT="$("$INSTALLER" --profile "$PROFILE_NOBIN" --xpi "$XPI" 2>&1)"
CODE=$?
set -e
[ "$CODE" != "0" ] || fail "unsigned install without --firefox-bin should be refused"
printf '%s' "$OUT" | grep -q 'firefox-bin is required' || fail "missing-firefox-bin message missing"
[ ! -e "$PROFILE_NOBIN/extensions/jdm@codyedwin.dev.xpi" ] || fail "profile changed without --firefox-bin"
JDM_BACKUP_DIR="$TMP/backup-signed-nobin" "$INSTALLER" --profile "$PROFILE_NOBIN" --xpi "$XPI" --signed > /dev/null
[ -f "$PROFILE_NOBIN/extensions/jdm@codyedwin.dev.xpi" ] || fail "--signed should not require --firefox-bin"
echo "  PASS unsigned installs require --firefox-bin; --signed does not"

# 10. Missing or flag-like option values are rejected cleanly.
set +e
OUT="$("$INSTALLER" --profile 2>&1)"; CODE=$?
set -e
[ "$CODE" = "2" ] || fail "--profile at end should exit 2"
printf '%s' "$OUT" | grep -q 'requires a value' || fail "missing-value message missing"
printf '%s' "$OUT" | grep -q 'shift' && fail "raw shell shift error leaked"
set +e
OUT="$("$INSTALLER" --profile --uninstall 2>&1)"; CODE=$?
set -e
[ "$CODE" = "2" ] || fail "--profile --uninstall should exit 2"
printf '%s' "$OUT" | grep -q 'requires a value' || fail "flag-as-value message missing"
echo "  PASS missing and flag-like option values are rejected cleanly"

# 11. Help output is documentation only (no shell directives).
for helper in "$INSTALLER" "$ROOT/scripts/install-linux.sh"; do
  HELP_OUT="$("$helper" --help)"
  printf '%s' "$HELP_OUT" | grep -q 'set -euo pipefail' && fail "$helper --help leaks shell directive"
  printf '%s' "$HELP_OUT" | grep -q 'Permanently installs\|Installs or uninstalls' || fail "$helper --help missing header"
done
echo "  PASS help output contains documentation only"

echo "Permanent Firefox installer tests passed (11 checks)."
