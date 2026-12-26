#!/usr/bin/env bash
# Build the source distribution against a local, installed NeoForge server.
set -euo pipefail

mode=alpha
if [[ ${1:-} == --runtime ]]; then
    mode=runtime
    shift
fi
if [[ $# != 2 || ( $1 == --* && ( $1 != --inspect || $mode != alpha ) ) ]]; then
    echo "Usage: ./build.sh NEOFORGE_SERVER_DIR CALCITE_LINUX_X64_DIR
       ./build.sh --runtime NEOFORGE_SERVER_DIR CALCITE_LINUX_X64_DIR
       ./build.sh --inspect NEOFORGE_SERVER_DIR" >&2
    exit 2
fi
if [[ $1 == --inspect ]]; then
    mode=inspect
    shift
fi
reference=$(realpath "$1")
root=$(cd -- "$(dirname -- "$0")" && pwd)
calx=${CALX:-"$HOME/.calx/bin/calx"}
export CALX="$calx"
version=26.4.1.5-beta
loader="libraries/net/neoforged/neoforge/$version"
commit=91e74f26bc5f43f284a43c1287693d3583b562ca
archive_sha=6aa487fdb54325bd38cccab95e1a37fa8b2e3b820426347b074cdb9e5814f4c1

[[ -f "$reference/$loader/unix_args.txt" ]] || { echo "Install NeoForge $version first" >&2; exit 1; }
[[ -d "$reference/mods" ]] || { echo "Missing mods directory in $reference" >&2; exit 1; }
grep -Eq '^eula=true[[:space:]]*$' "$reference/eula.txt" || {
    echo "Complete EULA setup in your NeoForge server first" >&2
    exit 1
}
if [[ $mode != inspect ]]; then
    runtime=$(realpath "$2")
    [[ -x "$calx" ]] || { echo "Set CALX to the Calx compiler path" >&2; exit 1; }
    [[ -s "$runtime/libwasmtime.so" ]] || { echo "Missing libwasmtime.so in $runtime" >&2; exit 1; }
    [[ ! -e "$root/dist" ]] || { echo "Move the existing dist directory before rebuilding" >&2; exit 1; }
fi

work=$(mktemp -d "$root/.build-XXXXXXXX")
trap 'rm -rf -- "$work"' EXIT
cd "$work"
mkdir -p reference/mods classes
cp "$reference/eula.txt" reference/
cp -R --reflink=auto "$reference/libraries" reference/

if [[ $mode != alpha ]]; then
    find "$reference/mods/" -maxdepth 1 -iname '*.jar' -xtype f -exec cp -t reference/mods/ -- {} +
    [[ ! -e reference/mods/calxforge-export.jar ]] || { echo "Reserved JAR name: calxforge-export.jar" >&2; exit 1; }
else
    # Only the verified reference pack has gameplay plugins.
    while read -r digest filename; do
        cp "$reference/mods/$filename" reference/mods/
    done < "$root/mods.sha256"
    (
        cd reference/mods
        sha256sum --check "$root/mods.sha256"
    )
fi
printf 'server-ip=127.0.0.1\nserver-port=0\nuse-native-transport=false\n' >reference/server.properties
patched="reference/libraries/net/neoforged/minecraft-server-patched/$version/minecraft-server-patched-$version.jar"
universal="reference/$loader/neoforge-$version-universal.jar"
# The installer bundles a stripped Gson that can shadow the server's copy.
classpath=$(find reference/libraries -name '*.jar' ! -name '*-fatjar.jar' -printf '%p:')
javac -proc:none --release 25 -cp "$patched:$universal:$classpath" -d classes "$root"/tools/dumper/src/com/calcite/dumper/*.java
jar --create --file reference/mods/calxforge-export.jar -C classes . -C "$root/tools/dumper/res" .
(
    cd reference
    timeout --kill-after=20 240 java -Xmx2G "-Dcalxforge.$mode=true" "@$loader/unix_args.txt" nogui </dev/null >&2
)
if [[ $mode == inspect ]]; then
    cat neoforge-data/mods.json
    exit 0
fi

mkdir -p calcite-src dist/plugins
cp -R "$root/plugins" "$root/tools" .
cp "$runtime/libwasmtime.so" dist/
opts=()
if [[ $mode == runtime ]]; then
    opts+=(--runtime)
fi
python3 tools/gen_plugins_data.py "$universal" "${opts[@]}"
python3 tools/build_neoforge_data.py "${opts[@]}"

curl --fail --location --retry 3 --silent --show-error \
    "https://codeload.github.com/ellipog/calcite/tar.gz/$commit" -o calcite.tar.gz
printf '%s  calcite.tar.gz\n' "$archive_sha" | sha256sum --check
tar -xzf calcite.tar.gz -C calcite-src --strip-components=1
(
    cd calcite-src
    patch --batch -p1 < "$root/calcite.patch"
    if [[ $mode == runtime ]]; then
        cp "$root/tools/runtime.calx" src/server/
        patch --batch -p1 < "$root/runtime.patch"
    fi
    "$calx" build --release --cpu x86-64-v2 src/calcite.calx -o "$work/dist/calcite"
)
if [[ $mode == runtime ]]; then
    while read -r plugin; do
        tools/build_plugin.sh "$plugin"
    done < runtime-plugins.txt
    mkdir dist/neoforge
    mv reference/{libraries,mods,config,eula.txt} dist/neoforge/
    printf 'server-ip=127.0.0.1\nserver-port=0\nuse-native-transport=false\npause-when-empty-seconds=-1\nview-distance=2\nsimulation-distance=2\n' >dist/neoforge/server.properties
    cp tools/run.py dist/
    python3 dist/run.py --seal
else
    for plugin in gravestone constructionstick securitycraft mezz_config jei; do
        tools/build_plugin.sh "$plugin"
    done
fi
cp calcite-src/{LICENSE,NOTICE,THIRD_PARTY.txt} dist/
cp "$root/LICENSE" dist/CALXFORGE-LICENSE
# Keep the patched server on the same revision as its plugins.
printf 'auto-update=off\nheartbeat=false\nprofile-upload=false\n' >dist/calcite.properties
mv neoforge-data dist/
mv -T dist "$root/dist"
echo "Built CalxForge in $root/dist"
