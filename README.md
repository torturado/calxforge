# CalxForge

**Run NeoForge mods on Calcite.**

![Status](https://img.shields.io/badge/status-experimental-orange)
![Minecraft](https://img.shields.io/badge/Minecraft-26.4.1-62B47A)
![Language](https://img.shields.io/badge/language-Calx-blue)
![License](https://img.shields.io/badge/license-MIT-green)

CalxForge is an experimental compatibility layer for [Calcite](https://github.com/ellipog/calcite), a native Minecraft server written in [Calx](https://calxlang.com).

The experimental **Java runtime** runs original mod JARs through NeoForge. Calcite accepts the client connection, runs the game world and saves player data. The separate **native alpha** runs a fixed reference pack using handwritten Calx plugins.

## Run a NeoForge pack

Use Linux x86-64-v2, JDK 25 on `PATH`, Python 3.11+, Bash, GNU coreutils, GNU findutils, curl, tar, patch, Clang and [Calx nightly 202612250711](https://github.com/ellipog/calx/releases/tag/v0.1.0-nightly.202612250711). The build uses `~/.calx/bin/calx` by default. Set `CALX` to an absolute compiler path to override it.

1. Install a dedicated server using the [NeoForge 26.4.1.5-beta installer](https://maven.neoforged.net/releases/net/neoforged/neoforge/26.4.1.5-beta/neoforge-26.4.1.5-beta-installer.jar). Complete its [Minecraft EULA](https://aka.ms/MinecraftEULA) setup. Place trusted server-compatible JARs and their dependencies at the top level of `mods/`.
2. Extract the [Calcite Linux x64 archive](https://calcitemc.com/download/archive/calcite-linux-x64.tar.gz). The build uses its `libwasmtime.so` and compiles the patched server from [pinned Calcite source](https://github.com/ellipog/calcite/tree/91e74f26bc5f43f284a43c1287693d3583b562ca).
3. Move any existing `dist/` aside. Build from the repository root. Both inspection and compilation execute the JARs with a fresh world and default configuration.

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

### Verified gameplay

These checks used a regular graphical NeoForge client on loopback in offline mode. The same runtime build loaded all the mods below with their original JARs. A second protocol client tested operator permissions.

| Mod | Version | Observed behavior |
| --- | --- | --- |
| Welcome Message with Collective | 3.0 and 9.8 | The mod sent its greeting when the player joined Calcite |
| Server Utility Commands | 1.1.2 | Saved a home, moved away, restarted both servers and returned to the saved coordinates with `/home` |
| XP Tome | 2.5.2 | Stored 100 XP with sneak + use, restarted both servers and retrieved all 100 XP from the same book |
| Random Item | 1.1 | The second player could run `/getRandomItem 2 1` only while an operator. Calcite received both items in that player's inventory |

### Runtime coverage

The build generates plugins from a shared template for namespaces with supported blocks, block entities, items, primitive data components or recipes. It reads resolved item and block tags and compatible vanilla-format recipes from the running NeoForge server. The [network patch](calcite.patch) negotiates channels, sends synced configs and maps registry IDs by name.

The [Calcite hooks](runtime.patch) forward login, logout, chat, mod commands and in-air use of mod items over a private Unix socket. [NeoForge](tools/dumper/src/com/calcite/dumper/ModRuntime.java) runs the original handlers on its server thread with a session-scoped player. Calcite applies the returned messages, chat changes, same-dimension teleports, inventory changes, nearby item drops, cooldowns and experience.

The JVM has its own level. World changes, entity simulation, block interactions, machine ticks, menus, custom play packets and delayed effects are outside the bridge's current coverage. Mods that depend on those features can load with incomplete gameplay. Mixins run inside the JVM and cannot patch Calcite's native code. Custom ingredient predicates and arbitrary component codecs also require further support.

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

Use the prerequisites above and place the five reference JARs in the NeoForge server's `mods/` directory. The build verifies the [filenames and SHA-256 checksums](mods.sha256).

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
