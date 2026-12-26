#!/usr/bin/env bash
# Regenerates the README screenshots from the real Swing components (rendered offscreen).
# Requires a graphical session (X11/Wayland) and a compiled project; network access is not used.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"

OUT="${1:-docs/assets/screenshots}"
mkdir -p "$OUT" target/screenshot-classes

if [ ! -d target/classes/dev/jdm ]; then
  echo "Compiling project first…"
  ./mvnw -q -B -DskipTests compile
fi

./mvnw -q -B dependency:build-classpath -Dmdep.outputFile=target/runtime-classpath.txt -DincludeScope=runtime
CP="target/classes:$(cat target/runtime-classpath.txt)"

javac -cp "$CP" -d target/screenshot-classes scripts/screenshots/dev/jdm/ui/ScreenshotGenerator.java
java -Djava.awt.headless=false -cp "target/screenshot-classes:$CP" dev.jdm.ui.ScreenshotGenerator "$OUT"
