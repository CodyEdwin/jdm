#!/usr/bin/env bash
# Builds verified release artifacts into dist/:
#   dist/jdm-<version>.jar
#   dist/jdm-firefox-<version>.zip
#   dist/SHA256SUMS
#
# The version is read from pom.xml and checked against package.json and extension/manifest.json.
# Requires Java 21+, Node.js 20+ and npm. Runs the full Java + extension test suites first
# unless SKIP_TESTS=1 is set.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"

VERSION="$(grep -m1 '<version>' pom.xml | sed -E 's/.*<version>([^<]+)<\/version>.*/\1/')"
PACKAGE_VERSION="$(node -p "require('./package.json').version")"
MANIFEST_VERSION="$(node -p "require('./extension/manifest.json').version")"
if [ -z "$VERSION" ] || [ "$VERSION" != "$PACKAGE_VERSION" ] || [ "$VERSION" != "$MANIFEST_VERSION" ]; then
  echo "Version mismatch: pom.xml=$VERSION package.json=$PACKAGE_VERSION extension/manifest.json=$MANIFEST_VERSION" >&2
  exit 1
fi
EXTENSION_ZIP="jdm-firefox-$VERSION.zip"
JAR_NAME="jdm-$VERSION.jar"

if [ "${SKIP_TESTS:-0}" != "1" ]; then
  ./mvnw -B verify
  if [ ! -d node_modules ]; then
    npm ci --no-audit --no-fund
  fi
  npm run test:extension
  npm run lint:extension
fi

if [ ! -d node_modules ]; then
  npm ci --no-audit --no-fund
fi
npm run build:extension

mkdir -p dist
if [ ! -f "target/$JAR_NAME" ]; then
  echo "Expected JAR target/$JAR_NAME was not produced." >&2
  exit 1
fi
if [ ! -f "dist/$EXTENSION_ZIP" ]; then
  echo "Expected extension archive dist/$EXTENSION_ZIP was not produced." >&2
  exit 1
fi
cp "target/$JAR_NAME" "dist/$JAR_NAME"
(
  cd dist
  sha256sum "$JAR_NAME" "$EXTENSION_ZIP" > SHA256SUMS
)

echo
echo "Release artifacts ($VERSION) are ready in dist/:"
ls -lh dist
echo
cat dist/SHA256SUMS
