#!/usr/bin/env bash
# Builds verified release artifacts into dist/:
#   dist/jdm-1.0.0.jar
#   dist/jdm-firefox-1.0.0.zip
#   dist/SHA256SUMS
#
# Requires Java 21+, Node.js 20+ and npm. Runs the full Java + extension test suites first
# unless SKIP_TESTS=1 is set.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"
VERSION="1.0.0"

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
cp "target/jdm-$VERSION.jar" "dist/jdm-$VERSION.jar"
(
  cd dist
  sha256sum "jdm-$VERSION.jar" "jdm-firefox-$VERSION.zip" > SHA256SUMS
)

echo
echo "Release artifacts are ready in dist/:"
ls -lh dist
echo
cat dist/SHA256SUMS
