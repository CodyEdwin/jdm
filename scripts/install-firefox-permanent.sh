#!/usr/bin/env bash
# Permanently installs the JDM Firefox extension into a Firefox profile.
#
# Two supported cases:
#   1. Unsigned local archive (default) into Firefox Developer Edition, Nightly or ESR.
#      These builds honour xpinstall.signatures.required=false, which this script sets in
#      <profile>/user.js alongside the sideloaded extensions/jdm@codyedwin.dev.xpi.
#      Standard release Firefox refuses unsigned add-ons and is rejected by the --firefox-bin check.
#   2. A Mozilla-signed XPI (from AMO unlisted signing) with --signed. No security prefs are changed,
#      so this also works on standard release Firefox.
#
# Usage:
#   scripts/install-firefox-permanent.sh --profile <profile-dir> [options]
#   scripts/install-firefox-permanent.sh --profile <profile-dir> --uninstall
#
# Options:
#   --profile <dir>         Firefox profile directory (find it at about:support → Profile Folder).
#   --xpi <file>            Extension archive. Default: dist/jdm-firefox-<version>.zip from manifest.
#   --firefox-bin <path>    Firefox binary used to check unsigned-addon support (recommended).
#   --signed                The XPI is Mozilla-signed; do not disable signature checks.
#   --force-unsupported     Proceed on a standard Firefox release even though unsigned add-ons are blocked.
#   --backup-dir <dir>      Where to store backups of touched files (default under ~/.local/share/jdm/backups).
#   --uninstall             Remove the XPI and script-managed prefs block from the profile.
#   --dry-run               Print actions without changing files.
#   -h, --help
#
# Close Firefox before running this script on a profile it is using.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
ADDON_ID="jdm@codyedwin.dev"
BLOCK_BEGIN="// BEGIN JDM PERMANENT EXTENSION"
BLOCK_END="// END JDM PERMANENT EXTENSION"
VERSION="$(grep -m1 '<version>' "$ROOT/pom.xml" 2>/dev/null | sed -E 's/.*<version>([^<]+)<\/version>.*/\1/' || true)"
DEFAULT_XPI="$ROOT/dist/jdm-firefox-${VERSION}.zip"
if [ ! -f "$DEFAULT_XPI" ]; then
  DEFAULT_XPI="$(ls "$ROOT"/dist/jdm-firefox-*.zip 2>/dev/null | head -n 1 || true)"
fi

PROFILE=""
XPI="${JDM_EXTENSION_XPI:-$DEFAULT_XPI}"
FIREFOX_BIN=""
SIGNED=0
FORCE_UNSUPPORTED=0
UNINSTALL=0
DRY_RUN=0
BACKUP_DIR="${JDM_BACKUP_DIR:-$HOME/.local/share/jdm/backups/firefox-$(date +%Y%m%d-%H%M%S)}"

usage() {
  sed -n '2,29p' "$0" | sed -E 's/^# ?//'
}

while [ $# -gt 0 ]; do
  case "$1" in
    --profile) PROFILE="${2:-}"; shift 2 ;;
    --profile=*) PROFILE="${1#*=}"; shift ;;
    --xpi) XPI="${2:-}"; shift 2 ;;
    --xpi=*) XPI="${1#*=}"; shift ;;
    --firefox-bin) FIREFOX_BIN="${2:-}"; shift 2 ;;
    --firefox-bin=*) FIREFOX_BIN="${1#*=}"; shift ;;
    --backup-dir) BACKUP_DIR="${2:-}"; shift 2 ;;
    --backup-dir=*) BACKUP_DIR="${1#*=}"; shift ;;
    --signed) SIGNED=1; shift ;;
    --force-unsupported) FORCE_UNSUPPORTED=1; shift ;;
    --uninstall) UNINSTALL=1; shift ;;
    --dry-run) DRY_RUN=1; shift ;;
    -h|--help) usage; exit 0 ;;
    *) echo "Unknown option: $1" >&2; usage >&2; exit 2 ;;
  esac
done

if [ -z "$PROFILE" ]; then
  echo "error: --profile <profile-dir> is required." >&2
  echo "Find it in Firefox under about:support → Profile Folder." >&2
  exit 2
fi
if [ ! -d "$PROFILE" ]; then
  echo "error: profile directory does not exist: $PROFILE" >&2
  exit 2
fi
PROFILE="$(cd "$PROFILE" && pwd)"
USER_JS="$PROFILE/user.js"
EXT_DIR="$PROFILE/extensions"
TARGET_XPI="$EXT_DIR/$ADDON_ID.xpi"

run() {
  if [ "$DRY_RUN" = "1" ]; then
    printf '  [dry-run]'
    printf ' %q' "$@"
    printf '\n'
  else
    "$@"
  fi
}

# Refuse to modify a profile that is currently in use (Firefox keeps a lock symlink with the PID).
if [ "$DRY_RUN" != "1" ] && [ -L "$PROFILE/lock" ]; then
  LOCK_TARGET="$(readlink "$PROFILE/lock" 2>/dev/null || true)"
  if [ -n "$LOCK_TARGET" ] && kill -0 "$LOCK_TARGET" 2>/dev/null; then
    echo "error: this profile is currently in use by Firefox (PID $LOCK_TARGET). Close Firefox and run again." >&2
    exit 1
  fi
fi

backup_touched_files() {
  if [ "$DRY_RUN" = "1" ]; then
    echo "  [dry-run] would back up user.js, prefs.js, extensions.json and any existing JDM XPI to $BACKUP_DIR"
    return
  fi
  mkdir -p "$BACKUP_DIR"
  for name in user.js prefs.js extensions.json; do
    if [ -f "$PROFILE/$name" ]; then
      cp -p "$PROFILE/$name" "$BACKUP_DIR/$name"
    fi
  done
  if [ -f "$TARGET_XPI" ]; then
    cp -p "$TARGET_XPI" "$BACKUP_DIR/$ADDON_ID.xpi"
  fi
  echo "  Backup of touched files: $BACKUP_DIR"
}

strip_prefs_block() {
  [ -f "$USER_JS" ] || return 0
  awk -v b="$BLOCK_BEGIN" -v e="$BLOCK_END" '
    $0 == b { skip = 1; next }
    $0 == e { skip = 0; next }
    !skip { print }
  ' "$USER_JS" > "$USER_JS.jdm-tmp"
  mv "$USER_JS.jdm-tmp" "$USER_JS"
}

write_prefs_block() {
  strip_prefs_block
  {
    if [ -s "$USER_JS" ]; then echo; fi
    echo "$BLOCK_BEGIN"
    echo 'user_pref("xpinstall.signatures.required", false);'
    echo 'user_pref("xpinstall.whitelist.required", false);'
    echo 'user_pref("extensions.autoDisableScopes", 0);'
    echo "$BLOCK_END"
  } >> "$USER_JS"
}

check_firefox_bin() {
  [ -n "$FIREFOX_BIN" ] || return 0
  if [ ! -x "$FIREFOX_BIN" ]; then
    echo "error: --firefox-bin is not executable: $FIREFOX_BIN" >&2
    exit 2
  fi
  VERSION_LINE="$("$FIREFOX_BIN" --version 2>/dev/null | head -n 1 || true)"
  echo "  Firefox binary: $FIREFOX_BIN ($VERSION_LINE)"
  if printf '%s' "$VERSION_LINE" | grep -Eiq '(esr|[0-9]+(\.[0-9]+)*[ab][0-9]+)'; then
    echo "  Unsigned add-on support: Developer Edition / ESR / Nightly style build detected."
  else
    if [ "$SIGNED" = "1" ]; then
      echo "  Standard release build detected; --signed XPI can be installed."
    elif [ "$FORCE_UNSUPPORTED" = "1" ]; then
      echo "  warning: standard release Firefox ignores xpinstall.signatures.required=false; continuing because --force-unsupported was given." >&2
    else
      echo "error: $VERSION_LINE looks like a standard Firefox release, which refuses unsigned add-ons even with this script." >&2
      echo "       Use Firefox Developer Edition, Nightly or ESR, or sign the XPI with AMO and rerun with --signed." >&2
      echo "       (Use --force-unsupported to write the files anyway.)" >&2
      exit 1
    fi
  fi
}

if [ "$UNINSTALL" = "1" ]; then
  echo "Removing JDM extension from profile: $PROFILE"
  backup_touched_files
  if [ -f "$TARGET_XPI" ]; then
    run rm -f "$TARGET_XPI"
    echo "  Removed $TARGET_XPI"
  else
    echo "  No JDM XPI was present in $EXT_DIR"
  fi
  if [ -f "$USER_JS" ] && grep -qF "$BLOCK_BEGIN" "$USER_JS"; then
    if [ "$DRY_RUN" = "1" ]; then
      echo "  [dry-run] would remove the JDM signature prefs block from $USER_JS"
    else
      strip_prefs_block
      if [ ! -s "$USER_JS" ]; then rm -f "$USER_JS"; fi
    fi
    echo "  Removed JDM prefs block from $USER_JS"
  fi
  echo "Done. Restart Firefox; the JDM extension should no longer be installed."
  exit 0
fi

if [ -z "$XPI" ] || [ ! -f "$XPI" ]; then
  echo "error: extension archive not found. Build it with 'npm run build:extension' (creates dist/jdm-firefox-<version>.zip)" >&2
  echo "       or pass --xpi <file>." >&2
  exit 2
fi
XPI="$(cd "$(dirname "$XPI")" && pwd)/$(basename "$XPI")"
if ! command -v unzip >/dev/null 2>&1 || ! command -v python3 >/dev/null 2>&1; then
  echo "error: unzip and python3 are required to verify the archive manifest." >&2
  exit 2
fi
MANIFEST_ID="$(unzip -p "$XPI" manifest.json | python3 -c 'import json,sys; print(json.load(sys.stdin).get("browser_specific_settings",{}).get("gecko",{}).get("id",""))')"
MANIFEST_VERSION="$(unzip -p "$XPI" manifest.json | python3 -c 'import json,sys; print(json.load(sys.stdin).get("version",""))')"
if [ "$MANIFEST_ID" != "$ADDON_ID" ]; then
  echo "error: archive manifest id is '$MANIFEST_ID', expected '$ADDON_ID'." >&2
  exit 1
fi

echo "Installing JDM Firefox extension $MANIFEST_VERSION"
echo "  Archive: $XPI"
echo "  Profile: $PROFILE"
check_firefox_bin
backup_touched_files
run mkdir -p "$EXT_DIR"
run cp -f "$XPI" "$TARGET_XPI"
echo "  Installed $TARGET_XPI"
if [ "$SIGNED" = "1" ]; then
  echo "  Signed XPI mode: leaving signature preferences untouched."
else
  if [ "$DRY_RUN" = "1" ]; then
    echo "  [dry-run] would add xpinstall.signatures.required=false prefs block to $USER_JS"
  else
    write_prefs_block
  fi
  echo "  Enabled unsigned add-on prefs in $USER_JS (Developer Edition / ESR / Nightly required)."
fi
echo
echo "Next steps:"
echo "  1. Start Firefox (Developer Edition / ESR / Nightly) with this profile."
echo "  2. Open the JDM extension options and paste the pairing code from JDM Settings → Browser integration."
echo "  3. The extension is now installed permanently and survives Firefox restarts."
echo "To undo: $0 --profile \"$PROFILE\" --uninstall"
