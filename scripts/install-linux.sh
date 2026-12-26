#!/usr/bin/env bash
# Installs or uninstalls JDM for the current user (no root required).
#
#   ./scripts/install-linux.sh                       install into ~/.local (override with PREFIX=...)
#   ./scripts/install-linux.sh --no-desktop-icon     install without a desktop shortcut
#   ./scripts/install-linux.sh --uninstall
#
# Also creates a clickable JDM.desktop shortcut on the user's desktop (when a Desktop folder exists),
# in addition to the application-menu entry. Expects target/jdm-1.0.0.jar or dist/jdm-1.0.0.jar
# (run scripts/build-release.sh first).
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
VERSION="$(grep -m1 '<version>' "$ROOT/pom.xml" | sed -E 's/.*<version>([^<]+)<\/version>.*/\1/')"
if [ -z "$VERSION" ]; then
  echo "Could not determine the JDM version from pom.xml." >&2
  exit 1
fi
PREFIX="${PREFIX:-$HOME/.local}"
APPDIR="$PREFIX/share/jdm"
BINDIR="$PREFIX/bin"
APPSDIR="$PREFIX/share/applications"
ICONDIR="$PREFIX/share/icons/hicolor"
DESKTOP_FILE="$APPSDIR/jdm.desktop"

MODE="install"
CREATE_DESKTOP_ICON=1
for arg in "$@"; do
  case "$arg" in
    --uninstall) MODE="uninstall" ;;
    --no-desktop-icon) CREATE_DESKTOP_ICON=0 ;;
    -h|--help)
      awk 'NR > 1 { if ($0 ~ /^#/) { sub(/^# ?/, ""); print } else { exit } }' "$0"
      exit 0
      ;;
    *)
      echo "Unknown option: $arg" >&2
      exit 2
      ;;
  esac
done

# Resolve the user's desktop folder (XDG_DESKTOP_DIR or ~/Desktop).
DESKTOP_DIR="${XDG_DESKTOP_DIR:-}"
if [ -z "$DESKTOP_DIR" ] && command -v xdg-user-dir >/dev/null 2>&1; then
  DESKTOP_DIR="$(xdg-user-dir DESKTOP 2>/dev/null || true)"
fi
if [ -z "$DESKTOP_DIR" ] || [ "$DESKTOP_DIR" = "$HOME" ]; then
  DESKTOP_DIR="$HOME/Desktop"
fi
DESKTOP_SHORTCUT="$DESKTOP_DIR/JDM.desktop"

if [ "$MODE" = "uninstall" ]; then
  rm -rf "$APPDIR"
  rm -f "$BINDIR/jdm" "$DESKTOP_FILE" "$DESKTOP_SHORTCUT"
  for size in 16 32 48 64 128 256; do
    rm -f "$ICONDIR/${size}x${size}/apps/jdm.png"
  done
  if command -v update-desktop-database >/dev/null 2>&1; then
    update-desktop-database "$APPSDIR" >/dev/null 2>&1 || true
  fi
  echo "JDM was removed from $PREFIX. Your downloads and ~/.jdm data were left untouched."
  exit 0
fi

JAR="${JDM_JAR:-$ROOT/target/jdm-$VERSION.jar}"
if [ ! -f "$JAR" ]; then
  JAR="$ROOT/dist/jdm-$VERSION.jar"
fi
if [ ! -f "$JAR" ]; then
  echo "JDM jar not found. Build it first with: ./scripts/build-release.sh" >&2
  exit 1
fi

if ! command -v java >/dev/null 2>&1; then
  echo "Java 21+ was not found on PATH. Install a Java 21 runtime and run this script again." >&2
  exit 1
fi

JAVA_BIN="$(command -v java)"
mkdir -p "$APPDIR/icons" "$BINDIR" "$APPSDIR"
install -m 0644 "$JAR" "$APPDIR/jdm.jar"

for size in 16 32 48 64 128 256; do
  src="$ROOT/src/main/resources/dev/jdm/icons/jdm-$size.png"
  if [ -f "$src" ]; then
    install -Dm644 "$src" "$ICONDIR/${size}x${size}/apps/jdm.png"
    cp "$src" "$APPDIR/icons/jdm-$size.png"
  fi
done

cat > "$BINDIR/jdm" <<EOF
#!/usr/bin/env sh
exec "$JAVA_BIN" -jar "$APPDIR/jdm.jar" "\$@"
EOF
chmod 0755 "$BINDIR/jdm"

# Package the Firefox extension: prefer the web-ext artifact, otherwise zip the sources directly.
EXT_ZIP="$APPDIR/jdm-firefox-$VERSION.zip"
if [ -f "$ROOT/dist/jdm-firefox-$VERSION.zip" ]; then
  install -m 0644 "$ROOT/dist/jdm-firefox-$VERSION.zip" "$EXT_ZIP"
else
  rm -f "$EXT_ZIP"
  if command -v zip >/dev/null 2>&1; then
    (cd "$ROOT/extension" && zip -qr "$EXT_ZIP" . -x 'test/*' 'test')
  else
    echo "Note: dist/jdm-firefox-$VERSION.zip was not found and 'zip' is unavailable; skipping extension packaging." >&2
    EXT_ZIP=""
  fi
fi

# Also keep an unpacked copy so about:debugging can load manifest.json directly.
UNPACKED="$APPDIR/extension"
rm -rf "$UNPACKED"
mkdir -p "$UNPACKED"
cp -R "$ROOT/extension/manifest.json" "$ROOT/extension/core.js" "$ROOT/extension/background.js" \
  "$ROOT/extension/popup.html" "$ROOT/extension/popup.css" "$ROOT/extension/popup.js" \
  "$ROOT/extension/options.html" "$ROOT/extension/options.css" "$ROOT/extension/options.js" \
  "$ROOT/extension/theme.css" "$ROOT/extension/icons" "$UNPACKED/"

cat > "$DESKTOP_FILE" <<EOF
[Desktop Entry]
Type=Application
Version=1.0
Name=JDM — Java Download Manager
Comment=Fast, resumable download manager with Firefox integration
Exec=$BINDIR/jdm %U
Icon=$ICONDIR/256x256/apps/jdm.png
Terminal=false
Categories=Network;
StartupNotify=true
EOF
chmod 0644 "$DESKTOP_FILE"

DESKTOP_ICON_PATH=""
if [ "$CREATE_DESKTOP_ICON" = "1" ] && [ -d "$DESKTOP_DIR" ]; then
  cat > "$DESKTOP_SHORTCUT" <<EOF
[Desktop Entry]
Type=Application
Version=1.0
Name=JDM
Comment=Java Download Manager — fast, resumable downloads with Firefox integration
Exec=$BINDIR/jdm
Icon=$ICONDIR/256x256/apps/jdm.png
Terminal=false
Categories=Network;
StartupNotify=true
EOF
  chmod 0755 "$DESKTOP_SHORTCUT"
  # Mark the launcher trusted for desktops that support the GIO metadata flag (e.g. GNOME);
  # XFCE/Thunar also accept the executable bit set above.
  if command -v gio >/dev/null 2>&1; then
    gio set "$DESKTOP_SHORTCUT" metadata::trusted true >/dev/null 2>&1 || true
  fi
  DESKTOP_ICON_PATH="$DESKTOP_SHORTCUT"
fi

if command -v update-desktop-database >/dev/null 2>&1; then
  update-desktop-database "$APPSDIR" >/dev/null 2>&1 || true
fi
if command -v gtk-update-icon-cache >/dev/null 2>&1; then
  gtk-update-icon-cache -q -t "$ICONDIR" >/dev/null 2>&1 || true
fi

echo "JDM $VERSION installed:"
echo "  Launcher:          $BINDIR/jdm"
echo "  Application:       $APPDIR/jdm.jar"
echo "  Application menu:  $DESKTOP_FILE"
if [ -n "$DESKTOP_ICON_PATH" ]; then
  echo "  Desktop shortcut:  $DESKTOP_ICON_PATH"
fi
if [ -n "$EXT_ZIP" ]; then
  echo "  Firefox extension: $EXT_ZIP"
fi
echo "  Unpacked extension: $UNPACKED/manifest.json"
echo
echo "Start JDM from the JDM desktop icon, your application menu, or by running: $BINDIR/jdm"
echo "For a Firefox extension that survives restarts, use Firefox Developer Edition/ESR with:"
echo "  $ROOT/scripts/install-firefox-permanent.sh --profile <profile-dir> --xpi \"$EXT_ZIP\""
echo "(about:debugging temporary loading is only for quick tests)."
if [[ ":$PATH:" != *":$BINDIR:"* ]]; then
  echo
  echo "Note: $BINDIR is not on your PATH. Add it to use the 'jdm' command directly."
fi
