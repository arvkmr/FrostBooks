#!/usr/bin/env bash
set -euo pipefail

if [ "$#" -ne 1 ] || [ ! -f "$1" ]; then
    echo "usage: $0 /path/to/frostbooks.apk-or-aab" >&2
    exit 2
fi

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
ARTIFACT="$(cd "$(dirname "$1")" && pwd)/$(basename "$1")"
SDK_ROOT="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-$HOME/Library/Android/sdk}}"
ZIPALIGN="$(find "$SDK_ROOT/build-tools" -mindepth 2 -maxdepth 2 \
    -type f -name zipalign | sort -V | tail -1)"
if [ ! -x "$ZIPALIGN" ]; then
    echo "zipalign not found under $SDK_ROOT/build-tools" >&2
    exit 1
fi

"$ZIPALIGN" -P 16 -c 4 "$ARTIFACT"

WORK_DIR="$(mktemp -d)"
trap 'rm -rf "$WORK_DIR"' EXIT
unzip -q "$ARTIFACT" 'lib/arm64-v8a/*.so' 'base/lib/arm64-v8a/*.so' \
    -d "$WORK_DIR" 2>/dev/null || true
LIBRARIES=()
while IFS= read -r -d '' LIBRARY; do
    LIBRARIES+=("$LIBRARY")
done < <(find "$WORK_DIR" -type f -path '*/lib/arm64-v8a/*.so' -print0)
if [ "${#LIBRARIES[@]}" -eq 0 ]; then
    echo "no packaged ARM64 libraries found in $ARTIFACT" >&2
    exit 1
fi
python3 "$ROOT/tools/verify_android_elf_alignment.py" "${LIBRARIES[@]}"
echo "16 KiB ZIP and ELF audit passed: $ARTIFACT"
