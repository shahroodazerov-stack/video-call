#!/bin/bash
set -euo pipefail
node --check worker/index.js
mkdir -p dist/server dist/drizzle
cp worker/index.js dist/server/index.js
cp -R drizzle/. dist/drizzle/
