#!/usr/bin/env bash
# Build the source distribution against a local, installed NeoForge server.
set -euo pipefail

mode=alpha
case ${1:-} in
    --native|--runtime|--inspect|--integrated) mode=${1#--}; shift ;;
esac
expected=2
if [[ $mode == inspect || $mode == integrated ]]; then
    expected=1
fi
if [[ $# != "$expected" || ${1:-} == --* ]]; then
    echo "Usage: ./build.sh NEOFORGE_SERVER_DIR CALCITE_LINUX_X64_DIR
       ./build.sh --native NEOFORGE_SERVER_DIR CALCITE_LINUX_X64_DIR
       ./build.sh --runtime NEOFORGE_SERVER_DIR CALCITE_LINUX_X64_DIR
       ./build.sh --integrated NEOFORGE_SERVER_DIR
       ./build.sh --inspect NEOFORGE_SERVER_DIR" >&2
    exit 2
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
    [[ -x "$calx" ]] || { echo "Set CALX to the Calx compiler path" >&2; exit 1; }
    [[ ! -e "$root/dist" ]] || { echo "Move the existing dist directory before rebuilding" >&2; exit 1; }
    if [[ $mode != integrated ]]; then
        runtime=$(realpath "$2")
        [[ -s "$runtime/libwasmtime.so" ]] || { echo "Missing libwasmtime.so in $runtime" >&2; exit 1; }
    fi
fi

work=$(mktemp -d "$root/.build-XXXXXXXX")
trap 'rm -rf -- "$work"' EXIT
cd "$work"
fetch_calcite() {
    mkdir -p calcite-src
    curl --fail --location --retry 3 --silent --show-error \
        "https://codeload.github.com/ellipog/calcite/tar.gz/$commit" -o calcite.tar.gz
    printf '%s  calcite.tar.gz\n' "$archive_sha" | sha256sum --check
    tar -xzf calcite.tar.gz -C calcite-src --strip-components=1
}

publish() {
    cp calcite-src/{LICENSE,NOTICE,THIRD_PARTY.txt} dist/
    cp "$root/LICENSE" dist/CALXFORGE-LICENSE
    mv -T dist "$root/dist"
    echo "Built CalxForge in $root/dist"
}

mkdir -p reference/mods classes
cp "$reference/eula.txt" reference/
cp -R --reflink=auto "$reference/libraries" reference/
if [[ $mode == native || $mode == integrated ]]; then
    for folder in config defaultconfigs kubejs scripts; do
        if [[ -d "$reference/$folder" ]]; then cp -R --reflink=auto "$reference/$folder" reference/; fi
    done
fi

if [[ $mode != alpha ]]; then
    find "$reference/mods/" -maxdepth 1 -iname '*.jar' -xtype f -exec cp -t reference/mods/ -- {} +
    reserved=calxforge-export.jar
    if [[ $mode == integrated ]]; then reserved=calxforge-integrated.jar; fi
    [[ ! -e reference/mods/$reserved ]] || { echo "Reserved JAR name: $reserved" >&2; exit 1; }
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
patched="reference/libraries/net/neoforged/minecraft-server-patched/$version/minecraft-server-patched-$version.jar"
universal="reference/$loader/neoforge-$version-universal.jar"
# The installer bundles a stripped Gson that can shadow the server's copy.
classpath=$(find reference/libraries -name '*.jar' ! -name '*-fatjar.jar' -printf '%p:')
if [[ $mode == integrated ]]; then
    src="$root/tools/integrated"
    javac -proc:none --release 25 -cp "$patched:$universal:$classpath" -d classes \
        "$src"/src/com/calcite/integrated/{,mixin/}*.java
    jar --create --no-manifest --file reference/mods/calxforge-integrated.jar -C classes . -C "$src/res" .
    mv reference dist
    cp "$src/run.sh" dist/
    printf 'server-ip=127.0.0.1\nonline-mode=true\nuse-native-transport=false\n' >dist/server.properties
    fetch_calcite
    (
        cd calcite-src
        for module in engine regions terrain spatial scheduler; do
            cp "$src/$module.calx" src/
            "$calx" build --cdylib --release --cpu x86-64-v2 "src/$module.calx" -o "$work/libcalcite_$module.so"
            mv "$work/libcalcite_$module.so" "$work/dist/"
        done
    )
    publish
    exit 0
fi
printf 'server-ip=127.0.0.1\nserver-port=0\nuse-native-transport=false\n' >reference/server.properties
javac -proc:none --release 25 -cp "$patched:$universal:$classpath" -d classes "$root"/tools/dumper/src/com/calcite/dumper/*.java
jar --create --file reference/mods/calxforge-export.jar -C classes . -C "$root/tools/dumper/res" .
export_mode=$mode
export_flags=()
if [[ $mode == native ]]; then
    export_mode=runtime
    export_flags+=(-Dcalxforge.worldgen=true -Dcalxforge.native=true)
fi
(
    cd reference
    timeout --kill-after=20 240 java -Xmx2G "-Dcalxforge.$export_mode=true" "${export_flags[@]}" "@$loader/unix_args.txt" nogui </dev/null >&2
)
if [[ $mode == inspect ]]; then
    cat neoforge-data/mods.json
    exit 0
fi

mkdir -p dist/plugins
cp -R "$root/plugins" "$root/tools" .
cp "$runtime/libwasmtime.so" dist/
opts=()
if [[ $export_mode == runtime ]]; then
    opts+=(--runtime)
fi
python3 tools/gen_plugins_data.py "$universal" "${opts[@]}"
python3 tools/build_neoforge_data.py "${opts[@]}"

fetch_calcite
(
    cd calcite-src
    patch --batch -p1 < "$root/calcite.patch"
    if [[ $export_mode == runtime ]]; then
        cp "$root/tools/runtime.calx" src/server/
        patch --batch -p1 < "$root/runtime.patch"
        if [[ $mode == native ]]; then
            cp "$root/tools/machines.calx" src/server/
            cp "$root/tools/feature_callbacks.calx" src/worldgen/
            patch --batch -p1 < "$root/native.patch"
        fi
    fi
    "$calx" build --release --cpu x86-64-v2 src/calcite.calx -o "$work/dist/calcite"
)
if [[ $export_mode == runtime ]]; then
    while read -r plugin; do
        tools/build_plugin.sh "$plugin"
    done < runtime-plugins.txt
    mkdir dist/neoforge
    if [[ $mode == native ]]; then
        jar --create --file reference/mods/calxforge-export.jar -C classes . -C "$root/tools/dumper/worker-res" .
        for folder in defaultconfigs kubejs scripts; do
            if [[ -d reference/$folder ]]; then mv "reference/$folder" dist/neoforge/; fi
        done
        cp reference/eula.txt dist/
        printf 'server-ip=127.0.0.1\nonline-mode=true\nwhite-list=true\n' >dist/server.properties
    fi
    mv reference/{libraries,mods,config,eula.txt} dist/neoforge/
    printf 'server-ip=127.0.0.1\nserver-port=0\nuse-native-transport=false\npause-when-empty-seconds=-1\nview-distance=2\nsimulation-distance=2\n' >dist/neoforge/server.properties
    cp tools/run.py dist/
    python3 dist/run.py --seal "$mode"
else
    for plugin in gravestone constructionstick securitycraft mezz_config jei; do
        tools/build_plugin.sh "$plugin"
    done
fi
# Keep the patched server on the same revision as its plugins.
printf 'auto-update=off\nheartbeat=false\nprofile-upload=false\n' >dist/calcite.properties
mv neoforge-data dist/
publish
