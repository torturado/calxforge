#!/usr/bin/env bash
# Build the source distribution against a local, installed NeoForge server.
set -euo pipefail

if [[ $# != 2 ]]; then
    echo "Usage: ./build.sh NEOFORGE_SERVER_DIR CALCITE_LINUX_X64_DIR" >&2
    exit 2
fi
reference=$(realpath "$1")
runtime=$(realpath "$2")
root=$(cd -- "$(dirname -- "$0")" && pwd)
calx=${CALX:-"$HOME/.calx/bin/calx"}
export CALX="$calx"
version=26.4.1.5-beta
loader="libraries/net/neoforged/neoforge/$version"
commit=91e74f26bc5f43f284a43c1287693d3583b562ca
archive_sha=6aa487fdb54325bd38cccab95e1a37fa8b2e3b820426347b074cdb9e5814f4c1

[[ -x "$calx" ]] || { echo "Set CALX to the Calx compiler path" >&2; exit 1; }
[[ -f "$reference/$loader/unix_args.txt" ]] || { echo "Install NeoForge $version first" >&2; exit 1; }
[[ -s "$runtime/libwasmtime.so" ]] || { echo "Missing libwasmtime.so in $runtime" >&2; exit 1; }
grep -Eq '^eula=true[[:space:]]*$' "$reference/eula.txt" || {
    echo "Complete EULA setup in your NeoForge server first" >&2
    exit 1
}
[[ ! -e "$root/dist" ]] || { echo "Move the existing dist directory before rebuilding" >&2; exit 1; }

work=$(mktemp -d "$root/.build-XXXXXXXX")
trap 'rm -rf -- "$work"' EXIT
cd "$work"
mkdir -p reference/mods calcite-src dist/plugins classes
cp -R "$root/plugins" "$root/tools" .
cp "$runtime/libwasmtime.so" dist/
cp "$reference/eula.txt" reference/
cp -R --reflink=auto "$reference/libraries" reference/

# Copy only the pinned mod set. Run NeoForge in an isolated world on loopback.
while read -r digest filename; do
    cp "$reference/mods/$filename" reference/mods/
done < "$root/mods.sha256"
(
    cd reference/mods
    sha256sum --check "$root/mods.sha256"
)
printf 'server-ip=127.0.0.1\nserver-port=0\nuse-native-transport=false\n' >reference/server.properties
patched="reference/libraries/net/neoforged/minecraft-server-patched/$version/minecraft-server-patched-$version.jar"
universal="reference/$loader/neoforge-$version-universal.jar"
classpath=$(find reference/libraries -name '*.jar' -printf '%p:')
javac -proc:none --release 25 -cp "$patched:$universal:$classpath" -d classes tools/dumper/src/com/calcite/dumper/*.java
jar --create --file reference/mods/calxforge-export.jar -C classes . -C tools/dumper/res .
(
    cd reference
    timeout --kill-after=20 240 java -Xmx2G "@$loader/unix_args.txt" nogui </dev/null
)
python3 tools/gen_plugins_data.py "$universal"
python3 tools/build_neoforge_data.py

curl --fail --location --retry 3 --silent --show-error \
    "https://codeload.github.com/ellipog/calcite/tar.gz/$commit" -o calcite.tar.gz
printf '%s  calcite.tar.gz\n' "$archive_sha" | sha256sum --check
tar -xzf calcite.tar.gz -C calcite-src --strip-components=1
(
    cd calcite-src
    patch --batch -p1 < "$root/calcite.patch"
    "$calx" build --release --cpu x86-64-v2 src/calcite.calx -o "$work/dist/calcite"
)
for plugin in gravestone constructionstick securitycraft mezz_config jei; do
    tools/build_plugin.sh "$plugin"
done
cp calcite-src/{LICENSE,NOTICE,THIRD_PARTY.txt} dist/
cp "$root/LICENSE" dist/CALXFORGE-LICENSE
# Keep the patched server on the same revision as its plugins.
printf 'auto-update=off\nheartbeat=false\nprofile-upload=false\n' >dist/calcite.properties
mv neoforge-data dist/
mv -T dist "$root/dist"
echo "Built CalxForge in $root/dist"
