#!/usr/bin/env bash
# Rebuilds the Lilyco game kernel for the ABIs this app packages.
#
#   tools/build-kernel.sh [path/to/lilyco-game]   default: ../lilyco-game-portable
#
# The kernel lives in its own repository because the desktop player uses the
# same file. CI cannot reach across repositories, so the built libraries are
# committed under app/src/main/jniLibs — run this after changing the kernel and
# commit the result. ABI 3 is what Kernel.java expects; bump both together.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
SOURCE="${1:-$ROOT/../lilyco-game-portable}"

[ -f "$SOURCE/src/kernel.rs" ] || { echo "no kernel source at $SOURCE" >&2; exit 1; }
: "${ANDROID_HOME:?set ANDROID_HOME to your Android SDK}"
ANDROID_NDK_HOME="${ANDROID_NDK_HOME:-$(ls -d "$ANDROID_HOME"/ndk/* | sort -V | tail -1)}"
export ANDROID_NDK_HOME

command -v cargo-ndk > /dev/null || { echo "install cargo-ndk: cargo install cargo-ndk" >&2; exit 1; }

for pair in arm64-v8a:aarch64-linux-android x86_64:x86_64-linux-android; do
  abi="${pair%%:*}"
  triple="${pair##*:}"
  echo "== kernel for $abi"
  (cd "$SOURCE" && cargo ndk -t "$abi" --platform 24 build --locked --release --lib --no-default-features)
  mkdir -p "$ROOT/app/src/main/jniLibs/$abi"
  cp "$SOURCE/target/$triple/release/liblilyco_game.so" "$ROOT/app/src/main/jniLibs/$abi/"
done

ls -l "$ROOT"/app/src/main/jniLibs/*/liblilyco_game.so
