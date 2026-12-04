#!/usr/bin/env bash
set -euo pipefail

DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
cd "$DIR"

if [[ ! -x "$DIR/srt-bridge" ]]; then
  echo "Building srt-bridge..."
  go build -o "$DIR/srt-bridge" .
fi

exec "$DIR/srt-bridge" "$@"
