#!/usr/bin/env bash
set -euo pipefail
cd -- "$(dirname -- "$0")"
for file in mods/calxforge-integrated.jar libcalcite_{engine,regions,terrain,spatial,scheduler}.so; do
    [[ -s "$file" ]] || { echo "Missing Calcite component: $file" >&2; exit 1; }
done
args=()
if [[ -f user_jvm_args.txt ]]; then args+=(@user_jvm_args.txt); fi
exec java --enable-native-access=ALL-UNNAMED "${args[@]}" \
    @libraries/net/neoforged/neoforge/26.4.1.5-beta/unix_args.txt nogui "$@"
