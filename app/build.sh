#!/usr/bin/env bash
# Build OpenFiido.app.
#
#   ./build.sh            protocol JSON + release build + app bundle + ad-hoc codesign
#   ./build.sh protocol   only regenerate Sources/FiidoKit/Resources/fiido.json from ../protocol/fiido.yaml
#   ./build.sh smoke      build, then launch the app on the simulator (OPENFIIDO_SIM=1) for a few
#                         seconds and check it is still running (hardened runtime launch check;
#                         the simulator never touches Bluetooth)
#
# The protocol step uses the scanner's uv environment (pyyaml), so YAML parsing is the same
# as fiidoscan's. If uv or the scanner env is missing, the committed fiido.json is used as is.
set -euo pipefail

APP_DIR="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(cd "$APP_DIR/.." && pwd)"
YAML="$ROOT/protocol/fiido.yaml"
JSON="$APP_DIR/Sources/FiidoKit/Resources/fiido.json"
OUT="$APP_DIR/build"
BUNDLE="$OUT/OpenFiido.app"

protocol() {
    if command -v uv >/dev/null 2>&1 && [ -f "$ROOT/scanner/pyproject.toml" ]; then
        echo "==> protocol: $YAML -> $JSON"
        tmp="$(mktemp)"
        (cd "$ROOT/scanner" && uv run --quiet --frozen --project "$ROOT/scanner" python -I "$APP_DIR/Support/yaml2json.py" "$YAML" "$tmp")
        if ! cmp -s "$tmp" "$JSON"; then mv "$tmp" "$JSON"; echo "    updated"; else rm "$tmp"; echo "    unchanged"; fi
    else
        echo "==> protocol: uv or scanner/ not found, using the existing $JSON" >&2
    fi
}

protocol
[ "${1:-}" = "protocol" ] && exit 0

echo "==> swift build -c release"
cd "$APP_DIR"
# OPENFIIDO_RESTRICTED=1 includes the restricted (not road-legal) commands. See README.md.
FLAGS=()
if [ "${OPENFIIDO_RESTRICTED:-}" = "1" ]; then echo "    restricted build"; FLAGS=(-Xswiftc -DOPENFIIDO_RESTRICTED); fi
swift build -c release --product OpenFiido ${FLAGS[@]+"${FLAGS[@]}"}
BIN="$(swift build -c release --show-bin-path ${FLAGS[@]+"${FLAGS[@]}"})"

echo "==> assembling $BUNDLE"
rm -rf "$BUNDLE"
mkdir -p "$BUNDLE/Contents/MacOS" "$BUNDLE/Contents/Resources"
cp "$BIN/OpenFiido" "$BUNDLE/Contents/MacOS/OpenFiido"
cp "$APP_DIR/Support/Info.plist" "$BUNDLE/Contents/Info.plist"
printf 'APPL????' > "$BUNDLE/Contents/PkgInfo"
# FiidoKit looks for its resource bundle next to the executable's bundle, in Contents/Resources,
# and falls back to a plain fiido.json in Contents/Resources.
for b in "$BIN"/*.bundle "$BIN"/*.resources; do
    [ -e "$b" ] && cp -R "$b" "$BUNDLE/Contents/Resources/"
done
cp "$JSON" "$BUNDLE/Contents/Resources/fiido.json"

echo "==> codesign (ad hoc, hardened runtime, no sandbox)"
codesign --force --sign - --options runtime --entitlements "$APP_DIR/Support/OpenFiido.entitlements" "$BUNDLE"
codesign --verify --strict "$BUNDLE"
echo "==> done: $BUNDLE"

if [ "${1:-}" = "smoke" ]; then
    echo "==> smoke: launching on the simulator for 5 s"
    OPENFIIDO_SIM=1 "$BUNDLE/Contents/MacOS/OpenFiido" >/dev/null 2>&1 &
    pid=$!
    sleep 5
    if kill -0 "$pid" 2>/dev/null; then
        kill "$pid"; wait "$pid" 2>/dev/null || true
        echo "    ok: still running after 5 s"
    else
        code=0; wait "$pid" || code=$?
        echo "    FAILED: exited with $code" >&2
        exit 1
    fi
fi
