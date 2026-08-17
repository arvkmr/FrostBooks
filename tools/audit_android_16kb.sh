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

# LiteRT 2.1.6's DispatchDelegate searches a real filesystem directory. A
# stored/uncompressed dispatch entry can execute directly from the APK but is
# not extracted into applicationInfo.nativeLibraryDir, causing an abort during
# AOT codec loading. Production therefore requires compressed dispatch entries.
python3 - "$ARTIFACT" <<'PY'
import pathlib
import sys
import zipfile

artifact = pathlib.Path(sys.argv[1])
with zipfile.ZipFile(artifact) as archive:
    dispatch_entries = [
        item for item in archive.infolist()
        if item.filename.endswith(
            (
                "/libLiteRtDispatch_Qualcomm.so",
                "/libLiteRtDispatch_MediaTek.so",
            )
        )
    ]
    for item in dispatch_entries:
        if item.compress_type == zipfile.ZIP_STORED:
            raise SystemExit(
                f"{item.filename} is uncompressed and will not be extracted; "
                "LiteRT DispatchDelegate requires useLegacyPackaging=true"
            )
if dispatch_entries:
    print("LiteRT dispatch extraction packaging OK")
PY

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
