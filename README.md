# CalxForge

**Run NeoForge mods on Calcite.**

![Status](https://img.shields.io/badge/status-experimental-orange)
![Minecraft](https://img.shields.io/badge/Minecraft-26.4.1-62B47A)
![Language](https://img.shields.io/badge/language-Calx-blue)
![License](https://img.shields.io/badge/license-MIT-green)

CalxForge is an experimental compatibility layer for [Calcite](https://github.com/ellipog/calcite), a native Minecraft server written in [Calx](https://calxlang.com).

**Our goal is to let you drop existing NeoForge mods into `mods/` and play.** We want every improvement to support more mods without requiring a new port for each one.

## What works today

The first alpha runs a fixed set of five mods on Minecraft Java 26.4.1. Players use the regular NeoForge client with the original mods. The server runs native Calx plugins. We tested this setup with real graphical clients and deployed it on a multiplayer survival server.

The build extracts the registries, channels, configuration and recipes from a local NeoForge installation. Handwritten plugins implement the gameplay. Adding another JAR currently requires development work.

| Mod | Tested version | Verified behavior |
| --- | --- | --- |
| [SecurityCraft](https://modrinth.com/mod/security-craft) | 1.10.2.1-beta1 | Ownership, break protection, keypad doors, PIN validation and chest contents after restart |
| [Construction Sticks](https://modrinth.com/mod/construction-sticks) | 6.0.0 | Multi-block placement, directions, diagonals, inventory cost, durability, basic cores and undo |
| [GraveStone](https://modrinth.com/mod/gravestone-mod) | 1.0.43+26.4.1 | Inventory recovery after death and restart, including armor and offhand |
| [Just Enough Items](https://modrinth.com/mod/jei) | 32.5.0.18 | Recipe sync, operator item grants and Move Items in 2×2 and 3×3 crafting grids |
| [MezzConfig](https://modrinth.com/mod/mezzconfig) | 0.7.6 standalone | Persistent server identity and JEI configuration sync |

**Known limits.** SecurityCraft support is partial. Protected furnaces and dispensers provide storage only. Team permissions, several custom recipes and some ingredient predicates are incomplete. A player in creative mode still needs ownership or operator privileges to remove protected blocks. Start with a separate world or a backup.

## Build the alpha

Tested on Linux x86-64-v2 with JDK 25, Python 3, Bash, GNU coreutils, GNU findutils, curl, tar, patch, Clang and [Calx nightly 202612250711](https://github.com/ellipog/calx/releases/tag/v0.1.0-nightly.202612250711). Put JDK 25 on `PATH`. The build uses `~/.calx/bin/calx` by default. Set `CALX` to an absolute compiler path to override it.

1. Install a dedicated server using the [NeoForge 26.4.1.5-beta installer](https://maven.neoforged.net/releases/net/neoforged/neoforge/26.4.1.5-beta/neoforge-26.4.1.5-beta-installer.jar). Complete the server's [Minecraft EULA](https://aka.ms/MinecraftEULA) setup. Place the five JARs above in its `mods/` directory. The build verifies the [filenames and SHA-256 checksums](mods.sha256).
2. Extract the [Calcite Linux x64 archive](https://calcitemc.com/download/archive/calcite-linux-x64.tar.gz). The build uses its `libwasmtime.so` and compiles the patched server from [pinned Calcite source](https://github.com/ellipog/calcite/tree/91e74f26bc5f43f284a43c1287693d3583b562ca).
3. From the repository root, pass the NeoForge server directory and the directory containing `libwasmtime.so`.

```sh
./build.sh /path/to/neoforge-server /path/to/calcite
```

The build starts a temporary NeoForge server on loopback with a fresh world and the five pinned mods. The exporter stops that server after reading its registries. Compilation then produces a standalone `dist/` directory with the patched Calcite server, five native plugins and matching network data. Move an existing `dist/` aside before rebuilding.

## Inspect a NeoForge pack

With JDK 25 and the NeoForge server from step 1, you can inspect a different set of mods before building. Use trusted JARs only. This command runs the JARs from the top level of `mods/` in a temporary NeoForge server with a fresh world and default configuration.

```sh
./build.sh --inspect /path/to/neoforge-server
```

NeoForge checks dependencies at startup. The command sends logs to stderr and prints JSON to stdout on success. Each loaded mod ID maps to its version, the chain of JAR filenames from outermost to innermost, and its declared dependencies. For example, `mezz_config` comes from a nested JAR in the standalone distribution. A missing required dependency fails inspection.

The report describes what NeoForge loaded. Gameplay on Calcite still requires a compatible plugin. The regular build writes the same report for its five pinned mods and the platform to `dist/neoforge-data/mods.json`.

## Play locally

Use a fresh build for the first run. If you agree to the Minecraft EULA, run the following commands from the repository root.

```sh
cd dist
printf 'eula=true\n' > eula.txt
printf 'server-ip=127.0.0.1\nonline-mode=true\n' > server.properties
./calcite
```

Wait for all five plugins to load. Connect to `localhost:25565` using Minecraft Java 26.4.1 with NeoForge 26.4.1.5-beta and the five original JARs. The exporter runs only during the build. Automatic server updates are disabled to keep the patch and plugins on matching versions.

## How it works

```mermaid
flowchart TD
    J["Five original mod JARs"] --> N["Temporary NeoForge server"]
    N --> E["Registry and recipe exporter"]
    E --> D["Generated data packs and network data"]
    D --> S["Patched Calcite server"]
    P["Native Calx gameplay plugins"] --> S
    S <--> C["Regular NeoForge clients"]
```

The [network patch](calcite.patch) negotiates NeoForge channels and translates registry IDs by name. The [build tools](tools/) generate the data used on both sides of that mapping. The [Calx plugins](plugins/) handle events, menus, permissions and persistence.

## Roadmap

- [x] Connect NeoForge clients using Minecraft protocol 779
- [x] Synchronize custom registries, blocks, items and recipes for the reference pack
- [x] Verify gameplay and persistence across server restarts
- [x] Inspect installed server mods and check dependencies with NeoForge
- [ ] Generate a playable pack for a new mod from its data and registries
- [ ] Generalize data component codecs and network payload handling
- [ ] Execute Java mod behavior through a shared compatibility runtime
- [ ] Implement the NeoForge API surface and investigate Mixin support

Our milestone for automatic compatibility is a previously untested mod passing a gameplay and restart check without any mod-specific code changes.

## License

CalxForge is an independent project released under the [MIT License](LICENSE). The Calcite patch contains code from Aaen Studios under MIT. Minecraft, NeoForge, Wasmtime and each mod retain their own licenses. The public source archive excludes third-party JARs, generated game data and world saves.
