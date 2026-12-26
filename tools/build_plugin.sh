#!/usr/bin/env bash
set -euo pipefail
ROOT="$(cd -- "$(dirname -- "$0")/.." && pwd)"
NAME="$1"
if [[ -f "$ROOT/runtime-plugins.txt" ]]; then
    [[ "$NAME" =~ ^[a-z][a-z0-9_-]{0,63}$ ]] && grep -Fxq -- "$NAME" "$ROOT/runtime-plugins.txt" || {
        echo "Unknown runtime plugin: $NAME" >&2
        exit 1
    }
    PDIR="$ROOT/runtime-plugins/$NAME"
else
    case "$NAME" in
        gravestone|constructionstick|securitycraft|mezz_config|jei) ;;
        *) echo "Unknown plugin: $NAME" >&2; exit 1 ;;
    esac
    PDIR="$ROOT/plugins/$NAME"
fi
mkdir -p "$ROOT/dist/plugins"
WORK=$(mktemp -d "$ROOT/dist/.build-$NAME.XXXXXXXX")
trap 'rm -rf -- "$WORK"' EXIT
STAGE="$WORK/$NAME"
mkdir -p "$STAGE/native"
"$CALX" build --plugin --plugin-interrupt --release --cpu x86-64-v2 \
    "$PDIR/plugin.calx" -o "$STAGE/native/linux-x64.so"
rm -f "$STAGE/native/"*.h
cp "$PDIR/plugin.toml" "$STAGE/plugin.toml"
if [[ -d "$PDIR/data" ]]; then
    cp "$ROOT/plugins/common/pack.mcmeta" "$STAGE/pack.mcmeta"
    cp -r "$PDIR/data" "$STAGE/data"
fi
"$ROOT/dist/calcite" --pack-plugin "$STAGE"
mv -f "$WORK/$NAME.calcite" "$ROOT/dist/plugins/$NAME.calcite"
echo "Built $ROOT/dist/plugins/$NAME.calcite"
