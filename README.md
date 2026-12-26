# CalxForge

**Run NeoForge mods on Calcite.**

![Status](https://img.shields.io/badge/status-experimental-orange)
![Minecraft](https://img.shields.io/badge/Minecraft-26.4.1-62B47A)
![Language](https://img.shields.io/badge/language-Calx-blue)
![License](https://img.shields.io/badge/license-MIT-green)

CalxForge is an experimental compatibility layer for [Calcite](https://github.com/ellipog/calcite), a native Minecraft server written in [Calx](https://calxlang.com).

CalxForge has two ways to run original NeoForge JARs. **Integrated mode** runs one world with a native Calcite tick loop and an in-process NeoForge simulation. Use this mode for block interactions, machines, entities, menus, custom packets and world generation. **Bridge mode** runs the standalone Calcite world and forwards selected actions to a separate JVM. The older **native alpha** uses handwritten plugins for a fixed pack.

## Run a NeoForge pack

Use Linux x86-64-v2, JDK 25 on `PATH`, Bash, GNU coreutils, GNU findutils, curl, tar, Clang and [Calx nightly 202612250711](https://github.com/ellipog/calx/releases/tag/v0.1.0-nightly.202612250711). The build uses `~/.calx/bin/calx` by default. Set `CALX` to an absolute compiler path to override it.

1. Install a dedicated server using the [NeoForge 26.4.1.5-beta installer](https://maven.neoforged.net/releases/net/neoforged/neoforge/26.4.1.5-beta/neoforge-26.4.1.5-beta-installer.jar). Complete its [Minecraft EULA](https://aka.ms/MinecraftEULA) setup. Place trusted server-compatible JARs and their dependencies at the top level of `mods/`.
2. Move any existing `dist/` aside. Build from the repository root and launch the new server.

```sh
./build.sh --integrated /path/to/neoforge-server
cd dist
./run.sh
```

The default server has an empty allowlist. Run `whitelist add YourPlayerName` in the server console for each player. Connect to `localhost:25565` with Minecraft Java 26.4.1, NeoForge 26.4.1.5-beta and the pack's client mods. CalxForge is server-only. The launcher reads optional JVM flags from `dist/user_jvm_args.txt`. Use `stop` in the console to save and shut down.

This creates a fresh online-mode server bound to loopback. The build copies the installation's libraries, EULA, original mod JARs, `config/`, `defaultconfigs/`, `kubejs/` and `scripts/`. Install any other pack-specific server resources in `dist/`. The server uses NeoForge's world layout. Keep the world, configuration and mod-owned files together when backing up. Use a copy when trying an existing world.

### Integrated execution

The build verifies [Calcite source](https://github.com/ellipog/calcite/tree/91e74f26bc5f43f284a43c1287693d3583b562ca) and compiles five shared libraries. A server-side adapter in `mods/calxforge-integrated.jar` connects them through Java 25's Foreign Function & Memory API. JDK 25 can warn about native access for modules loaded by FML.

- NeoForge loads the original JARs, applies their mixins and initializes the dedicated server. [Calcite's loop](tools/integrated/scheduler.calx) takes over scheduling on the server thread. It advances deadlines, handles overload and calls the transformed packet and game tick methods. The JVM pumps tasks between ticks and owns startup, crash handling and shutdown.
- The game and mods share the same players, inventories, chunks, block entities and registries. Original Java handlers run the recipes, capabilities, events, menu actions, payload codecs and world features. Matching clients use NeoForge's normal handshake and registry sync.
- Calcite handles the freeze and step gate, direct-buffer packet compression, local region storage, bulk Perlin noise and empty-space checks for repeated entity searches. Java retains custom storage codecs, smaller or custom noise buffers, and all entity predicates. A section snapshot expires on membership, visibility or bounding-box changes.
- Mixins can change the Java methods Calcite calls. The native libraries contain machine code outside Mixin's bytecode targets. Mods replacing the outer `runServer` loop or injecting inside a method body replaced by a native operation can conflict. The standalone Calcite plugin API and native world layout belong to the separate modes below.

### Integrated verification

Tests used regular graphical NeoForge clients over offline loopback with the original JARs. We also loaded a copy of the integrated world in stock NeoForge, saved a new modded block and reopened it in integrated mode.

| Pack or mod | Observed behavior |
| --- | --- |
| [Uton Optimization 1.0.0 Beta-2](https://modrinth.com/modpack/uton/version/cMT7HuE3) | All 11 server and 20 client JARs matched the pack hashes. The client joined, Alternate Current changed wire power from 15 to 0 and back, and C2ME saved the chunks through Calcite. Power was 15 after restart. |
| Uton plus Mekanism, Additions and Generators 10.8.0.89, XP Tome 2.5.2 and Server Utility Commands 1.1.2 | All 16 server JARs matched the inputs byte for byte. The client placed a Basic Bin in survival and broke it in creative. A baby creeper persisted across restart. |
| Automation and menus | A hopper fed two iron ores to an energized enrichment chamber. The player took four iron dust through the original menu. Its redstone button sent a custom payload and the new mode persisted. A separate heat generator accumulated energy. |
| World generation | Seed `12345` matched four NeoForge ore locations. The client saw and broke generated osmium at `27 32 7`. In a separate instrumented run, 40,102,738 native Perlin samples matched Java bit for bit. |
| Player state | After restarting, `/home` returned the player to the coordinates saved by `/sethome`. The inventory retained the dust and a filled tome. Using the book restored all 100 XP. |

Sodium reported an unsupported terrain shader from the NeoForge resource pack in both Uton client configurations. The tested blocks, entities and menus rendered. These checks cover the listed versions and interactions.

### Tick throughput

On an i5-13500 with JDK 25.0.5.1, a 2 GiB heap and CPUs 0,2,4,6,8,10, the five [reference mods](mods.sha256) ran in fresh flat worlds with four forced chunks and no players. A prior stock JFR profile attributed 52.8% of server-thread CPU samples to entity searches from hoppers. This motivated the conservative section index.

The workload used 512 hoppers, 512 reinforced hoppers and 64 armor stands one block above them. Each process warmed up for 12,000 ticks and ran five 12,000-tick sprints. We ran stock then integrated and repeated in reverse order. Medians across the ten measured sprints per server follow.

| Server | Sprint TPS | Elapsed per sprint | Process CPU per sprint |
| --- | ---: | ---: | ---: |
| NeoForge 26.4.1.5-beta | 4,124 | 3.064 s | 3.145 s |
| Integrated | 5,507.5 | 2.320 s | 2.405 s |

The integrated server processed 33.5% more ticks per second on this workload. Moving the stands up 32 blocks reduced the gap to 8.1% (6,175 vs 6,677.5 TPS across six sprints per server). Sprint TPS measures uncapped throughput. Normal play targets 20 TPS.

## Standalone Calcite with a Java bridge

Use the server installation from step 1 with Python 3.11+ and patch. Extract the [Calcite Linux x64 archive](https://calcitemc.com/download/archive/calcite-linux-x64.tar.gz) for its `libwasmtime.so`. Move any existing `dist/` aside. Bridge and alpha builds run the JARs with a fresh world and default configuration during compilation.

```sh
./build.sh --runtime /path/to/neoforge-server /path/to/calcite
```

For a fresh local server, if you agree to the Minecraft EULA, run

```sh
cd dist
printf 'eula=true\n' > eula.txt
printf 'server-ip=127.0.0.1\nonline-mode=true\n' > server.properties
python3 run.py
```

Connect to `localhost:25565` with Minecraft Java 26.4.1, NeoForge 26.4.1.5-beta and the matching client mods. Clients need no CalxForge installation. Use `stop` in the Calcite console to save and shut down both processes.

The launcher verifies the copied JARs against `pack.json`. Rebuild after changing the pack. Keep both `dist/world/` and `dist/neoforge/` when backing up a default installation. Mods may store their own data in the NeoForge working directory, including its private world and `config/`.

### Verified bridge gameplay

These checks used a regular graphical NeoForge client on loopback in offline mode. The same runtime build loaded all the mods below with their original JARs. A second protocol client tested operator permissions.

| Mod | Version | Observed behavior |
| --- | --- | --- |
| Welcome Message with Collective | 3.0 and 9.8 | The mod sent its greeting when the player joined Calcite |
| Server Utility Commands | 1.1.2 | Saved a home, moved away, restarted both servers and returned to the saved coordinates with `/home` |
| XP Tome | 2.5.2 | Stored 100 XP with sneak + use, restarted both servers and retrieved all 100 XP from the same book |
| Random Item | 1.1 | The second player could run `/getRandomItem 2 1` only while an operator. Calcite received both items in that player's inventory |

### Bridge coverage

The build generates plugins from a shared template for namespaces with supported blocks, block entities, items, primitive data components or recipes. It reads resolved item and block tags and compatible vanilla-format recipes from the running NeoForge server. The [network patch](calcite.patch) negotiates channels, sends synced configs and maps registry IDs by name.

The [Calcite hooks](runtime.patch) forward login, logout, chat, mod commands and in-air use of mod items over a private Unix socket. [NeoForge](tools/dumper/src/com/calcite/dumper/ModRuntime.java) runs the original handlers on its server thread with a session-scoped player. Calcite applies the returned messages, chat changes, same-dimension teleports, inventory changes, nearby item drops, cooldowns and experience.

In bridge mode, the JVM has its own level. World changes, entity simulation, block interactions, machine ticks, menus, custom play packets and delayed effects are outside the bridge's current coverage. Mods that depend on those features can load with incomplete gameplay. Mixins run inside the JVM and cannot patch Calcite's native code. Custom ingredient predicates and arbitrary component codecs also require further support.

## Native alpha

The original alpha supports a fixed set of five mods. We tested this setup with real graphical clients and deployed it on a multiplayer survival server. The following gameplay checks apply to its native plugins.

| Mod | Tested version | Verified behavior |
| --- | --- | --- |
| [SecurityCraft](https://modrinth.com/mod/security-craft) | 1.10.2.1-beta1 | Ownership, break protection, keypad doors, PIN validation and chest contents after restart |
| [Construction Sticks](https://modrinth.com/mod/construction-sticks) | 6.0.0 | Multi-block placement, directions, diagonals, inventory cost, durability, basic cores and undo |
| [GraveStone](https://modrinth.com/mod/gravestone-mod) | 1.0.43+26.4.1 | Inventory recovery after death and restart, including armor and offhand |
| [Just Enough Items](https://modrinth.com/mod/jei) | 32.5.0.18 | Recipe sync, operator item grants and Move Items in 2×2 and 3×3 crafting grids |
| [MezzConfig](https://modrinth.com/mod/mezzconfig) | 0.7.6 standalone | Persistent server identity and JEI configuration sync |

**Known limits.** SecurityCraft support is partial. Protected furnaces and dispensers provide storage only. Team permissions, several custom recipes and some ingredient predicates are incomplete. A player in creative mode still needs ownership or operator privileges to remove protected blocks. Start with a separate world or a backup.

### Build the alpha

Use the bridge prerequisites above and place the five reference JARs in the NeoForge server's `mods/` directory. The build verifies the [filenames and SHA-256 checksums](mods.sha256).

```sh
./build.sh /path/to/neoforge-server /path/to/calcite
```

This builds a standalone `dist/` with five native plugins. Use the same local setup for `eula.txt` and `server.properties`, then launch `./calcite` directly from `dist/`. The JVM runs only during the build.

## Inspect a NeoForge pack

With JDK 25 and the NeoForge server from step 1, you can inspect a different set of mods before building. Use trusted JARs only. This command runs the JARs from the top level of `mods/` in a temporary NeoForge server with a fresh world and default configuration.

```sh
./build.sh --inspect /path/to/neoforge-server
```

NeoForge checks dependencies at startup. The command sends logs to stderr and prints JSON to stdout on success. Each loaded mod ID maps to its version, the chain of JAR filenames from outermost to innermost, and its declared dependencies. For example, `mezz_config` comes from a nested JAR in the standalone distribution. A missing required dependency fails inspection.

Both builds write this report to `dist/neoforge-data/mods.json`. Inspection verifies loading and dependencies. Test gameplay separately.

## Roadmap

- [x] Connect NeoForge clients using Minecraft protocol 779
- [x] Synchronize custom registries, blocks, items and recipes for the reference pack
- [x] Verify gameplay and persistence across server restarts
- [x] Inspect installed server mods and check dependencies with NeoForge
- [x] Generate a playable pack for a new mod from its data and registries
- [ ] Generalize data component codecs and network payload handling
- [x] Execute Java mod behavior through a shared compatibility runtime
- [ ] Synchronize world interactions and extend NeoForge event coverage

## License

CalxForge is an independent project released under the [MIT License](LICENSE). The Calcite patch contains code from Aaen Studios under MIT. Minecraft, NeoForge, Wasmtime and each mod retain their own licenses. The public source archive excludes third-party JARs, generated game data and world saves.
