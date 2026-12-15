#!/usr/bin/env bash
set -euo pipefail

# Package the GitHub Copilot Chat extension into the toolchain_copilot
# on-demand asset pack module for Play Asset Delivery and sideloaded ZIP
# distribution.
#
# Source: server/vscode-reh/extensions/copilot, fetched and verified as part of
# the pinned Code - OSS server tarball by scripts/fetch-vscode-oss.sh.
# scripts/package-assets.sh excludes extensions/copilot from the base APK so
# devices that do not use Copilot avoid its unpacked footprint, while
# scripts/build-glibc-shim.sh still scans the source directory when present so
# any glibc native addon shipped by an extension version has its symbols covered.
#
# Layout on device:
#   filesDir/usr/libexec/copilot/                  (installed by ToolchainManager)
#   filesDir/server/vscode-reh/extensions/copilot  -> ../../../usr/libexec/copilot
#                                                  (maintained by ToolchainDerivedFiles)
#
# Compatible with bash 3.2+ (macOS default).

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT_DIR="$(dirname "$SCRIPT_DIR")"
SRC_DIR="${COPILOT_SRC_DIR:-$ROOT_DIR/server/vscode-reh/extensions/copilot}"
PACK_ASSETS="$ROOT_DIR/android/toolchain_copilot/src/main/assets"
BASE_USR="${BASE_USR:-$ROOT_DIR/android/app/src/main/assets/usr}"
INSTALL_ROOT="usr/libexec/copilot"
TARGET_DIR="$PACK_ASSETS/$INSTALL_ROOT"

echo "=== Preparing GitHub Copilot Chat Toolchain ==="
echo ""

if [ ! -d "$SRC_DIR" ] || [ ! -f "$SRC_DIR/package.json" ]; then
    echo "  ERROR: Copilot source tree not found at $SRC_DIR" >&2
    echo "  Run ./scripts/fetch-vscode-oss.sh first." >&2
    exit 1
fi

# --- Step 1: verify the source Copilot tree before copying ---
echo "Verifying source Copilot extension tree..."
python3 "$SCRIPT_DIR/verify-server-tree.py" --copilot-only "$SRC_DIR"

COPILOT_VERSION="$(python3 -I -c '
import json, sys
data = json.load(open(sys.argv[1], encoding="utf-8"))
version = data.get("version", "")
if not isinstance(version, str) or not version.strip():
    sys.exit("missing version in package.json")
print(version.strip())
' "$SRC_DIR/package.json")"
SERVER_VERSION="$(tr -d '[:space:]' < "$ROOT_DIR/VSCODE_VERSION")"
if [ -z "$SERVER_VERSION" ]; then
    echo "  ERROR: VSCODE_VERSION is empty at $ROOT_DIR/VSCODE_VERSION" >&2
    exit 1
fi
COPILOT_MAJOR_MINOR="$(python3 -I -c '
import sys
parts = sys.argv[1].split(".")
if len(parts) < 2 or not parts[0].isdigit() or not parts[1].isdigit():
    sys.exit("unexpected Copilot version format: " + sys.argv[1])
print(f"{parts[0]}.{parts[1]}")
' "$COPILOT_VERSION")"
COPILOT_DISPLAY_NAME="GitHub Copilot Chat $COPILOT_MAJOR_MINOR"
echo "  Copilot Chat version: $COPILOT_VERSION (displayName: $COPILOT_DISPLAY_NAME, server: $SERVER_VERSION)"

# --- Step 2: place the extension tree into the asset pack ---
echo ""
echo "Placing Copilot Chat extension in the asset pack..."
rm -rf "$PACK_ASSETS/usr"
mkdir -p "$(dirname "$TARGET_DIR")"
cp -R "$SRC_DIR" "$TARGET_DIR"

# --- Step 3: write toolchain_copilot.json ---
echo ""
echo "Writing toolchain_copilot.json..."
python3 -I - "$PACK_ASSETS" "$COPILOT_VERSION" "$COPILOT_DISPLAY_NAME" "$SERVER_VERSION" "$INSTALL_ROOT" "$ROOT_DIR/android/app/src/main/kotlin/com/vscodroid/setup/ToolchainRegistry.kt" <<'PYEOF'
import json, os, re, sys

pack, version, display_name, server_version, root, registry_path = sys.argv[1:7]
usr = os.path.join(pack, "usr")

problems = []
for dirpath, _dirs, names in os.walk(usr):
    for n in names:
        rel = os.path.relpath(os.path.join(dirpath, n), pack).replace(os.sep, "/")
        if rel == root or rel.startswith(root + "/"):
            continue
        problems.append("nothing in the manifest would remove " + rel)
if problems:
    for p in problems[:20]:
        print("  ERROR: " + p, file=sys.stderr)
    sys.exit(1)

if os.path.isfile(registry_path):
    reg_src = open(registry_path, encoding="utf-8").read()
    m = re.search(
        r'packName\s*=\s*"toolchain_copilot".*?displayName\s*=\s*"([^"]+)"',
        reg_src,
        flags=re.S,
    )
    if not m or m.group(1) != display_name:
        actual = m.group(1) if m else "<missing>"
        print(
            f"  ERROR: ToolchainRegistry.kt displayName for toolchain_copilot is {actual!r}, "
            f"expected {display_name!r} to match Copilot Chat {version}",
            file=sys.stderr,
        )
        sys.exit(1)

manifest = {
    "name": "copilot",
    "displayName": display_name,
    "version": version,
    "serverVersion": server_version,
    "installRoot": root,
    "cleanInstallRoot": True,
    "binaries": [],
    "env": {},
    "ownedPaths": [],
}
with open(os.path.join(pack, "toolchain_copilot.json"), "w", encoding="utf-8") as f:
    json.dump(manifest, f, indent=4)
    f.write("\n")
print(
    "  toolchain_copilot.json written (displayName %s, version %s, serverVersion %s, installRoot %s)"
    % (display_name, version, server_version, root)
)
PYEOF

# --- Step 4: verify the packaged Copilot tree, ELFs, glibc shim, overlap, shells, and symlinks ---
echo ""
echo "=== Verifying packaged Copilot tree ==="
python3 "$SCRIPT_DIR/verify-server-tree.py" --copilot-only "$TARGET_DIR"

echo ""
echo "=== Verifying Copilot ELF alignment and interpreters ==="
# From Code - OSS 1.150.0, extensions/copilot ships pure JavaScript and
# WebAssembly with no ELF binaries. Check with verify-android-elf.py and
# gen-glibc-forwarders.py whenever any ELF is present, and confirm none exist
# otherwise so an unexpected foreign binary can never slip through silently.
elf_count="$(python3 -I - "$PACK_ASSETS" <<'PYEOF'
import pathlib, sys
count = 0
for p in pathlib.Path(sys.argv[1]).rglob("*"):
    if p.is_file() and not p.is_symlink():
        if p.open("rb").read(4) == b"\x7fELF":
            count += 1
print(count)
PYEOF
)"
if [ "$elf_count" -gt 0 ]; then
    python3 "$SCRIPT_DIR/verify-android-elf.py" --tree "$PACK_ASSETS"
    echo ""
    echo "=== Verifying Copilot glibc symbols against base usr/lib ==="
    if [ -d "$BASE_USR/lib" ]; then
        python3 "$SCRIPT_DIR/gen-glibc-forwarders.py" \
            --scan "$TARGET_DIR" \
            --verify-against "$BASE_USR/lib"
    else
        echo "  skipped: $BASE_USR/lib is absent, so glibc shim symbols could not be compared"
    fi
else
    echo "  ok     0 ELF binaries in Copilot pack (pure JS/WASM)"
fi

echo ""
echo "=== Verifying nothing here is also in the base APK ==="
overlap=0
if [ -d "$BASE_USR" ]; then
    while IFS= read -r rel; do
        if [ -e "$BASE_USR/${rel#usr/}" ]; then
            echo "  ERROR: $rel is also shipped by the base APK" >&2
            overlap=$((overlap + 1))
        fi
    done < <(cd "$PACK_ASSETS" && find usr -type f)
    if [ "$overlap" -gt 0 ]; then
        exit 1
    fi
    echo "  none"
else
    echo "  skipped: $BASE_USR is absent, so the base tree could not be compared"
fi

echo ""
echo "=== Verifying no file in the pack names a shell it cannot reach ==="
python3 "$SCRIPT_DIR/patch-default-shell.py" --check "$PACK_ASSETS"

echo ""
echo "=== Verifying the pack carries no symbolic link ==="
link_count=$(find "$PACK_ASSETS" -type l | wc -l | tr -d ' ')
if [ "$link_count" -ne 0 ]; then
    echo "  ERROR: $link_count symbolic link(s) in the pack:" >&2
    find "$PACK_ASSETS" -type l | sed "s|^$PACK_ASSETS/|     |" >&2
    exit 1
fi
echo "  none"

# --- Step 5: Size summary ---
echo ""
echo "=== Copilot Toolchain Size Summary ==="
echo "  Asset pack: $(du -sh "$PACK_ASSETS" | cut -f1) total"
echo "  files: $(find "$PACK_ASSETS/usr" -type f | wc -l | tr -d ' ')"
echo "  du -sk usr/: $(du -sk "$PACK_ASSETS/usr" | cut -f1) KiB"

echo ""
echo "=== Copilot pack preparation complete ==="
echo "Next: ./scripts/package-toolchains.sh copilot"
