# CalxForge

**Run NeoForge mods on Calcite.**

![Status](https://img.shields.io/badge/status-experimental-orange)
![Minecraft](https://img.shields.io/badge/Minecraft-26.4.1-62B47A)
![Language](https://img.shields.io/badge/language-Calx-blue)
![License](https://img.shields.io/badge/license-MIT-green)

CalxForge is an experimental compatibility layer for [Calcite](https://github.com/ellipog/calcite), a native Minecraft server written in [Calx](https://calxlang.com).

**Native mode** runs the game in Calcite and executes selected NeoForge callbacks in a Java worker. **Integrated mode** uses Calcite's scheduler with NeoForge's in-process simulation for packs that need the full Java world. **Bridge mode** retains the earlier separate Java server. The older **native alpha** uses handwritten plugins for a fixed pack.

## Run a NeoForge pack

Use Linux x86-64-v2, JDK 25 on `PATH`, Bash, GNU coreutils, GNU findutils, curl, tar, Clang and [Calx nightly 202612250711](https://github.com/ellipog/calx/releases/tag/v0.1.0-nightly.202612250711). The build uses `~/.calx/bin/calx` by default. Set `CALX` to an absolute compiler path to override it.

1. Install a dedicated server using the [NeoForge 26.4.1.5-beta installer](https://maven.neoforged.net/releases/net/neoforged/neoforge/26.4.1.5-beta/neoforge-26.4.1.5-beta-installer.jar). Complete its [Minecraft EULA](https://aka.ms/MinecraftEULA) setup. Place trusted server-compatible JARs and their dependencies at the top level of `mods/`.
2. Move any existing `dist/` aside. Build from the repository root using one of the modes below. Each build creates a new distribution.

### Native execution

Install Python 3.11+ and patch. Extract the [Calcite Linux x64 archive](https://calcitemc.com/download/archive/calcite-linux-x64.tar.gz) for its `libwasmtime.so`.

```sh
./build.sh --native /path/to/neoforge-server /path/to/calcite
cd dist
python3 run.py
```

The new server listens on loopback with online authentication and an empty allowlist. Run `whitelist add YourPlayerName` in the console. Connect to `localhost:25565` with Minecraft Java 26.4.1, NeoForge 26.4.1.5-beta and the pack's client mods. Type `stop` to save and shut down.

The build starts a temporary NeoForge server to export registries, tags, recipes and network data. It copies the original JARs, libraries, EULA, configuration and scripts. Rebuild when changing the pack. The launcher checks the JAR hashes in `pack.json` before startup.

- Calcite owns the game clock, terrain, chunk loading and storage, entity simulation, physics, redstone, network connections and player state. It serves the NeoForge handshake, including frozen registry IDs, synced tags and extended recipe book settings.
- The [Java adapter](tools/dumper/src/com/calcite/dumper/WorkerServerMixin.java) initializes NeoForge and the dimension contexts required by mods. It skips dedicated server listeners, spawn preparation and the game loop, rejects chunk tickets and waits for callbacks. At shutdown it reports the tick and loaded chunk counts. Back up `world/` and `neoforge/` together. Mods can store data in `neoforge/worker-data/`.
- The [event bridge](runtime.patch) runs original login, logout, command, chat and item handlers. Calcite sends a player snapshot and applies validated results. [Block interactions](native.patch) involving modded items or blocks also run NeoForge's right-click and first-use hooks. A partial veto stops the entire click.
- For a mod tool used on a plain vanilla block, Calcite supplies a 9×9×9 view centered on the hit. The [worker](tools/dumper/src/com/calcite/dumper/InteractionRegion.java) runs the item's original `useOn` and stages up to 64 simple vanilla cubes in air. Calcite checks the full batch for build permissions, obstructions and world bounds before applying block and inventory changes. A registered Calcite block-place listener prevents these batches.
- A mod item can also create one persistent custom entity inside that view. The worker runs the original join event and `onAddedToLevel` callback. Calcite validates the saved type, UUID, position, loaded chunk and permissions, then registers the entity and sends it to nearby clients. The worker derives local difficulty from Calcite's difficulty, clock, chunk inhabited times and the moon brightness at the center of the view. A batch that combines a spawn with block changes or includes passengers is rejected.
- For summonable `PathfinderMob` types with ground navigation, the exporter checks for inherited `Entity.move` and `LivingEntity.travel`. Calcite runs its native movement and collision code for these mobs when unmounted, including saved gravity attributes and the standard `FloatGoal` when present. `NoAI` disables this motion. Navigation decisions, mod-specific goals and damage processing for these entities remain outside this path.
- Calcite schedules server and level events and batches [mod block entity tickers](tools/machines.calx) by dimension. The worker exposes the scheduled machines to one another, including sided capabilities, adjacent states, vertical clearance and redstone power. A native hopper can offer one item or pull one from the machine above into an empty slot. Calcite validates the reply and saves machine and client data with the chunk.
- The worker keeps block entities alive between ticks. Calcite sends a revision with current inputs, neighbors and power. The first occurrence of each neighboring block state defines a palette entry with its full properties. Later positions in that batch reference the entry by index. Each batch runs the level's Pre and Post events around the mod tickers, including empty batches for ticking levels without machines. Server events bracket the active levels.
- If a level batch loses its request or receives a missing or incomplete reply, Calcite holds the tick and retries the same bytes with backoff. The worker keeps the last batch and its reply until a different request arrives. An identical retry receives the original bytes without running another tick or moving items twice. The delivery budget is the initial timeout (250 ms or 2 s for machines, 2.5 s for empty batches) plus 2.5 s. Loss of the worker or an outage beyond that budget can leave a pending revision unavailable and prevent a clean save.
- The worker returns full save data on first load, a block state change or a hopper transfer. At a journal checkpoint it calls the mod's save method. When the data equals the last checkpoint acknowledged by Calcite, the worker confirms the revision and Calcite keeps its saved copy. An explicit snapshot or menu save requires a full tag at the next checkpoint. Other ticks can update the client independently. Reads, menus, saves, unload and shutdown request outstanding data in pages of up to 1 MiB. Calcite defers saves and unloads when a live revision is unavailable. A missing reference can be rebuilt from a current checkpoint.
- [Play packets and menus](tools/dumper/src/com/calcite/dumper/MenuRuntime.java) use the mod's original handlers and packet codecs. At login the worker dispatches NeoForge's datapack sync event and sends the requested recipes. Calcite forwards negotiated channels for each session. Open menus receive a fresh snapshot of the target block after a range check.
- The build exports entity type properties and reads registered feature placements after biome modifiers. Calcite generates compatible placements in vanilla biomes. Check the build's `[worldgen]` messages for unsupported codecs.

**Coverage limits.** Standalone play payloads get a read-only 9×9×9 view centered on the player. Both interaction views exclude hidden blocks, unloaded terrain and block entities. An unsupported block read or write discards the reply and resynchronizes the inventory. Other block clicks see the target or a machine region. The machine region projects scheduled mod block entities, their six neighbors and the eight blocks above each machine. Missing positions in that view read as air. Vanilla inventories remain native. General world writes, direct access to adjacent vanilla inventories, custom mob AI and arbitrary spawning need further support. The adapter handles a subset of component and recipe codecs. Play replies are synchronous and scoped to the current player. Custom biomes and anonymous features are outside the exporter. JVM mixins affect Java code only.

### Native verification

With JEI, Mezz Config, SecurityCraft, GraveStone and Construction Sticks installed, the graphical client displayed SecurityCraft's 90-page manual. Its 22,322-byte payload matched stock NeoForge. JEI denied item delivery in survival and added 64 oak logs to hotbar slot nine in creative. A concurrent protocol client without negotiated JEI channels received no items. Another client's out-of-menu terrain request was rejected and its next JEI action succeeded.

The graphical client previewed three blocks on a stone wall with a wooden Construction Stick. A survival click placed all three, consumed three of 16 stones and added three damage to the tool. Stock NeoForge and Calcite also agreed with one stone, no stone and creative mode. On Calcite an armor stand or a chest in the way rejected the entire batch. Removing the obstruction allowed the next click. Blocks, tool damage and the remaining 13 stones survived a save and restart.

We tested the extended Uton pack below over offline loopback with an unmodified graphical Minecraft Java 26.4.1 client running NeoForge and 25 client JARs. The server used 16 original pack JARs plus the adapter. A hopper supplied 20 iron ores to an enrichment chamber. The player took 40 iron dust through the original menu. After restart the inventory, seven XP and 80,000 energy remained. The menu's redstone control switched to high via a custom payload. The machine waited 500 ticks for power, then processed two more ores into four dust. The worker reported zero server ticks and zero loaded chunks at shutdown.

The client also rendered a summoned baby creeper from Mekanism Additions. The exporter read 11 custom entity types from the pack. Calcite accepted summons for the ten summonable types and rejected the remaining type.

With the game frozen, a protocol client used a Mekanism Additions baby creeper egg on stone in survival. Stock NeoForge and Calcite each sent entity type 166 at (4.5, −59, 4.5) and reduced the stack from three to two. The spawn reason, health, fuse and explosion radius matched. On Calcite, a chest occupying the spawn position caused a rejection. Peaceful difficulty also left all three eggs intact. Switching back to normal allowed the next click. After a save and restart the client received the same UUID and two eggs. In creative, a baby skeleton egg on grass kept its count of three on both servers. Two clients on Calcite received the same new entity UUID before the next game tick.

We compared nine invulnerable entities on a flat world at ticks 4, 12 and 23. Gravity, a wall, a chunk boundary, `NoAI`, `NoGravity`, a gravity attribute of 0.04, water and an empty boat were covered. Position, velocity, fall distance and ground contact agreed exactly in 25 of the 27 observations. The baby creeper rose in water on both servers. Its vertical position differed by 0.063 blocks at tick 12 and 0.018 at tick 23. The baby skeleton sank on both servers. All nine UUIDs and positions survived a native save and restart.

For summonable miscellaneous entities, the export server inspects a detached instance to identify subclasses of `AbstractBoat` with physics enabled. Calcite uses its own boat movement for empty, unmounted boats. We compared two SecurityCraft boat types against stock NeoForge on a flat world. At ticks 4 and 24, position, velocity, fall distance and ground contact matched in four cases covering free fall across a chunk boundary, a wall, water and `NoGravity`. All four UUIDs and tags survived a restart. Steering, custom vehicle logic and passenger behavior are outside this check.

In a normal world we placed a wind generator at (4, 240, 4), a universal cable at (5, 240, 4) and an enrichment chamber with one iron ore at (6, 240, 4). A hopper beneath the chamber fed a chest. All three machines started empty of energy. After 400 ticks, both Calcite and stock NeoForge had two iron dust in the chest, an empty hopper and 3, 0 and 197 FE in the generator, cable and chamber respectively. We removed the force-load ticket, saved, restarted Calcite and checked the same values before resuming the game clock. Another 100 ticks took the chamber to 497 FE. Removing the cable stopped the transfer for the next 100 ticks.

We also interrupted the worker connection during processing, with the journal interval temporarily extended to 1,200 ticks to keep changes pending. The server rejected a flush and deferred unloading. Once reconnected, it retrieved three snapshots. After saving, reloading the chunk and restarting, the chamber retained one ore, 96 progress and 3 FE. With the original menu open, switching to high held progress at 96 for 20 ticks while energy rose to 63 FE. Switching to low and locking the hopper let us collect two dust from the output slot after another restart.

With the default five-tick journal, we truncated a checkpoint reply, dropped its first replay and lost six consecutive replies to an ordinary tick. We then discarded a separate snapshot after serialization. The next checkpoint sent the full chamber data. After unloading and reloading the chunk and restarting the server, the chamber still held one ore, 100 progress and 7 FE. We dropped two consecutive replies to the first batch containing the output. All three batches recovered with byte-identical replies. The chest contained two iron dust after 400 ticks and still contained two after another 100 ticks.

With no machines loaded, we dropped a request, dropped a reply and truncated another reply. A diagnostic adapter recorded all 120 server and level events in order over 20 ticks with the Overworld and Nether active. With only the Nether active, it recorded all 80 events. The machine counters stayed at zero in both runs.

With [Skniro's Nether and End Ores](https://modrinth.com/mod/skniros-nether-end-ores/version/bdvnPSJi) added, a normal world with seed `12345` generated 2,520 mod blocks in the Nether and 756 in the End. Counts use the saved block palettes and indices of the 16 full chunks from (0, 0) through (3, 3) in each dimension.

For custom Overworld ore features derived from `AbstractOreFeature`, Calcite submits a batch of placements to the original mod. The worker reads sections, biome and height data from Calcite on demand. Calcite applies the returned block changes during generation. Unsupported placements retain their seed index. The extended pack exported ten ore callbacks and skipped salt.

We compared the same 16 Overworld chunks with `forceload add 0 0 63 63` followed by `save-all flush`. Matches require the same block ID at the same position. Before the callbacks, the native world contained zero Mekanism ore in this area.

| Run | Mekanism ores | Matches | Osmium | Osmium matches |
| --- | ---: | ---: | ---: | ---: |
| NeoForge reference | 3,459 | — | 667 | — |
| First native run | 3,437 | 3,396 | 663 | 662 |
| Chunk (0, 0) first, with restarts | 3,442 | 3,382 | 661 | 659 |
| Direct queue, fresh world | 3,429 | 3,375 | 663 | 661 |

### Reproduce the native benchmarks

Use Linux, Python 3.11+ with psutil 7 and JDK 25. Install [Uton Optimization 1.0.0 Beta-2](https://modrinth.com/modpack/uton/version/cMT7HuE3) with its server-compatible files and configuration overrides. For the extended pack, add [Mekanism](https://modrinth.com/mod/mekanism/version/AAe7Bgtb), [Generators](https://modrinth.com/mod/mekanism-generators/version/3XZHhjsx), [Additions](https://modrinth.com/mod/mekanism-additions/version/wfkhrQTO), [XP Tome](https://modrinth.com/mod/xp-tome/version/KhmZFL6K) and [Server Utility Commands](https://modrinth.com/mod/server-utility-commands/version/MymvzhiM). Build each distribution separately with `--native`.

Run from the repository root, substituting paths to each installation and its matching build. The CPU list selects six physical cores on the measurement host. Adjust it for other CPUs.

```sh
taskset -c 0,2,4,6,8,10 python3 tools/benchmark.py --dist /path/to/uton/dist \
  --neoforge /path/to/uton/server --players 32 --groups 8 --runs 2 --sprints 3 --ticks 2000 > uton.json
taskset -c 0,2,4,6,8,10 python3 tools/benchmark.py --dist /path/to/extended/dist \
  --neoforge /path/to/extended/server --players 32 --groups 8 --runs 2 --sprints 3 --ticks 2000 \
  --use-item xpbook:xp_tome \
  --machine 'mekanism:enrichment_chamber{energy_container:{stored:100000L},component_config:{items:{config:[I;1,1,1,1,1,1]}}}' \
  --feeder 'minecraft:hopper{Items:[{Slot:0b,id:"minecraft:iron_ore",count:9}]}' \
  --meter energy_container.stored --per-tick -5 \
  --expect-machine 'mekanism:enrichment_chamber[active=false]{energy_container:{stored:91000L},items:[{container:1b,stored:{type:{id:"mekanism:dust_iron"},amount:18L}}]}' > extended.json
```

The [runner](tools/benchmark.py) checks mod hashes, starts fresh offline loopback servers in alternating order and waits for every [protocol client](tools/bench_clients.py) to enter play, acknowledge a teleport and receive chunks. Clients turn at 20 Hz and swing once a second. With the XP storage item they alternate sneaking and ordinary use every two seconds. The runner checks that all players hold the item in their main hand and that the first player's experience moves between 0 and 100.

The clients read packets in batches and yield to the input timer every 128 packets. Each process reports its input ticks and elapsed seconds under `client_inputs`. A phase fails if a process deviates from 20 Hz by more than 5% plus two ticks for sampling boundaries. Results predating this check can include a lower input rate during sprints.

Each flat world uses seed 12345, view and simulation distances of six, four forced chunks, 1,024 hoppers and 64 falling armor stands. Player groups spawn 256 blocks apart. The runner checks the stands land and redstone power changes from 15 to 0. Each process warms up for one sprint. JSON includes each measured sprint, a six-second real-time interval and the last 100 ticks' percentiles. Faster sprints receive fewer wall-clock input packets.

The JSON separates client activity through readiness (`login_activity`) from setup and warm-up (`setup_activity`). The `clients` field covers the entire session. Each timed phase includes client packet deltas sampled immediately outside the resource measurements. Movements, swings and item uses count packets sent. Chunks and forgets count packets received. A resend is a chunk received while its coordinates are still held.

After warm-up, `initial_views` groups clients by the chunk containing their last teleport destination. Within each group, `count:digest:outside` identifies the view and the value counts clients with that view. The runner uses Minecraft's tracking rule for view distance six, including two neighboring chunks on each axis. It waits for the expected number of clients at each destination with all 213 in-range chunks and checks again at both ends of each phase. The digest is the first 16 hexadecimal digits of SHA-256 over the sorted relative coordinate pairs inside the view encoded by Python's `json.dumps`. The final field counts coordinates outside that view still present in the packet history after processing forget packets. An endpoint that differs from this baseline appears in the phase as `views_start` or `views_end`.

The extended run adds a hopper and an enrichment chamber. The runner checks for an empty feeder, 18 iron dust and 91,000 remaining energy after each batch. During real-time play it checks for 116–124 game ticks in six seconds and an energy decrease of five units per tick within two ticks' tolerance. It finishes the live batch outside the timed interval. A native run requires the worker to report zero server ticks and zero loaded chunks at shutdown.

CPU seconds sum user and system time across the server process tree, including the native launcher, Calcite supervisor and JVM. Memory samples average each interval's endpoints. PSS apportions shared pages, RSS counts shared pages in each process and swap is reported separately. Clients run separately. Both JVMs use `-Xms64M -Xmx2G -XX:+UseSerialGC`.

For a longer control run using the JVM's default collector on both servers, use the same extended pack and supply 24 ores. The expected output is 48 dust and 76,000 remaining energy.

```sh
CALXFORGE_GC=default taskset -c 0,2,4,6,8,10 python3 tools/benchmark.py --dist /path/to/extended/dist \
  --neoforge /path/to/extended/server --players 32 --groups 8 --runs 2 --sprints 3 --ticks 5000 \
  --use-item xpbook:xp_tome \
  --machine 'mekanism:enrichment_chamber{energy_container:{stored:100000L},component_config:{items:{config:[I;1,1,1,1,1,1]}}}' \
  --feeder 'minecraft:hopper{Items:[{Slot:0b,id:"minecraft:iron_ore",count:24}]}' \
  --meter energy_container.stored --per-tick -5 \
  --expect-machine 'mekanism:enrichment_chamber[active=false]{energy_container:{stored:76000L},items:[{container:1b,stored:{type:{id:"mekanism:dust_iron"},amount:48L}}]}' > control.json
```

### Flat-world measurements at `ae13c3d`

These are median results per sprint on Linux x86-64, a Core i5-13500 and JDK 25.0.5.1. The 32 loopback protocol clients ran in eight groups. We ran the extended 2,000-tick command three times for six pairs of fresh processes, alternating order within each invocation. The base and longer control commands ran once each for two pairs each. Each pair contributed three measured sprints per server.

| Pack and collector | Ticks | Server | CPU seconds | PSS (MiB) | MSPT | Elapsed (s) |
| --- | ---: | --- | ---: | ---: | ---: | ---: |
| Uton, Serial | 2,000 | NeoForge | 5.330 | 1,212.6 | 1.570 | 3.20 |
| Uton, Serial | 2,000 | Calcite | 2.720 | 763.3 | 0.695 | 1.49 |
| Extended, Serial | 2,000 | NeoForge | 5.655 | 1,322.8 | 1.715 | 3.50 |
| Extended, Serial | 2,000 | Calcite | 4.370 | 919.4 | 1.205 | 2.50 |
| Extended, JVM default | 5,000 | NeoForge | 15.205 | 1,441.8 | 1.695 | 8.53 |
| Extended, JVM default | 5,000 | Calcite | 9.575 | 1,364.7 | 1.165 | 5.98 |

Across the 18 extended Serial GC sprints per server, Calcite reduced median CPU time by 22.7%, PSS by 30.5% and MSPT by 29.7%. All six pairs showed reductions on all three measures. Every six-second sample advanced 121 ticks. Every extended sample consumed 605 energy. The median of the six live P95 readings was 9.8 ms on NeoForge and 8.7 ms on Calcite. One pair had a higher native P95 and one tied.

The longer control reduced median PSS by 5.3% with one pair using more memory on Calcite. An earlier run during compilation reached 104 ms native P95. The control repeated its collector and workload after compilation with live progress checks and recorded 6.4 and 7.7 ms native P95. The cause of the earlier spike remains undetermined. These measurements cover the flat-world workload above on a shared host.

### Connected machines in a normal world

Use the extended pack. Save this workload as `stress.json`. Each chain starts with five ores and no energy. The wind generator, universal cable and enrichment chamber use the original mod tickers. A standard hopper extracts the output into a chest.

```json
{
  "chains": 12,
  "setup": [
    "setblock ~ ~ ~ mekanismgenerators:wind_generator[facing=east]",
    "setblock ~1 ~ ~ mekanism:basic_universal_cable",
    "setblock ~2 ~ ~ mekanism:enrichment_chamber[facing=north]{component_config:{energy:{config:[I;1,1,1,1,1,1]},items:{eject:0b,config:[I;4,4,4,4,4,4]}},items:[{container:0b,stored:{type:{id:\"minecraft:iron_ore\"},amount:5L}}]}",
    "setblock ~2 ~-1 ~ minecraft:hopper[facing=down]",
    "setblock ~2 ~-2 ~ minecraft:chest"
  ],
  "output": "~2 ~-2 ~",
  "expect": "minecraft:chest{Items:[{Slot:0b,id:\"mekanism:dust_iron\",count:10}]}",
  "meter": {
    "position": "~2 ~ ~",
    "path": "progress",
    "per_tick": 0.6
  }
}
```

Use `lscpu -e=CPU,CORE,SOCKET` to select separate physical cores. The commands below use six cores for each server and four others for the four client processes on an i5-13500. The runner verifies the clients' affinity after login. Omitting `--client-cpus` shares the server CPU set with the clients.

```sh
CALXFORGE_GC=default taskset -c 0,2,4,6,8,10 python3 tools/benchmark.py \
  --dist /path/to/extended/dist --neoforge /path/to/extended/server \
  --players 32 --client-processes 4 --client-cpus 12,13,14,15 --groups 1 \
  --ticks 1800 --runs 2 --sprints 2 --factory stress.json > factory-default.json
CALXFORGE_GC=serial taskset -c 0,2,4,6,8,10 python3 tools/benchmark.py \
  --dist /path/to/extended/dist --neoforge /path/to/extended/server \
  --players 32 --client-processes 4 --client-cpus 12,13,14,15 --groups 1 \
  --ticks 1800 --runs 2 --sprints 2 --factory stress.json > factory-serial.json
```

All players join one group in a new normal world with seed 12345. Each sprint starts from empty chests and requires 120 iron dust across 12 chains. The runner requests a different 4×4 area outside player view, checks that all 16 target chunks start unloaded and waits for them to load. Neighboring chunks generated by the engines can differ. The timer includes the final wait for the requested chunks. MSPT uses the server's own sprint report. Game time includes one transition tick when leaving the frozen state.

The native `tick query` counters are cumulative. The runner reports differences across each interval.

- `tick_ns` covers the server tick. Within that time, `world_ns` covers the world phase, including `machines_ns` for machine batches and `levels_ns` for empty level batches. `saves_ns` times on-demand snapshots wherever they occur and can overlap those intervals.
- Within `machines_ns`, `machine_elapsed_ns` spans the socket call. It includes `machine_java_ns` for Java batch handling, which includes `machine_codecs_ns` for reading and writing frames. The difference between socket and Java time includes scheduling and dispatch. `machine_native_ns` measures native frame coding outside the socket call. `machine_nbt_bytes` counts both directions, including neighbor states. Divide by `machine_callbacks` for per-machine tick costs.
- Frame preparation includes separating the client tag from the owned block entity data (`copy_ns`), checking revisions and saved data (`match_ns`) and collecting neighboring states (`neighbors_ns`). The first counter starts after the block entity read. Older builds also copied the returned fields inside this interval. `neighbor_codec_ns` is part of native frame coding.
- `feature_ns` sums completed generation batches across concurrent threads. It includes reads of 4×4×4 cubes (`cube_ns`), biomes (`biome_ns`) and 16×16 heightmaps (`height_ns`). Each batch requests a map once per chunk and height type. These totals can exceed elapsed time.

The runner reports client CPU separately. It estimates `other_busy_cores` by subtracting server and client CPU seconds from Linux user, nice, system and interrupt time and dividing by elapsed seconds. Sampling and timer resolution can push this residual below zero. Earlier measurements omitted nice and interrupt time and included memory sampling in process CPU intervals. The server CPU figures use process counters directly.

The CPU and PSS breakdown covers the JVM, Calcite game process, Calcite supervisor and remaining processes including the launcher. Each sample uses the same endpoints as the totals. When Linux exposes per-thread `schedstat`, the runner records execution time (`main_run_ns`) and time runnable in the CPU queue (`main_runqueue_ns`) for the game thread. Native runs also report the JVM's server thread under `worker_*` and group Calcite's tick workers, chunk workers, world generation, lighting, anti-xray, codecs, chunk and entity I/O and save threads by name. Each group covers threads present at the start of the sample. Groups with missing end readings are omitted. Run queue time excludes blocking on sockets, locks and timers.

`unassigned_calcite_cpu_s` is the game process CPU minus the reported native thread times. It includes short-lived workers and sampling differences. Each PSS reading averages the two endpoints and can miss peaks.

After two seconds at normal speed the runner reads every chamber's progress at both ends of a six-second window. Each chamber should advance 0.6 units per tick, with one unit of rounding and two ticks of timing tolerance. The runner verifies the contents of all chests again after a final sprint outside this interval.

### Factory measurements with separate client cores

We ran each command twice on the same i5-13500 and JDK 25.0.5.1 using the implementation in `ff261f5`. Each invocation started NeoForge, Calcite, Calcite, then NeoForge in fresh directories. The second invocation added per-process memory and scheduler counters. The table shows medians across eight timed sprints per server and collector. Live P95 is the median of four 100-tick readings.

| JVM collector | Server | CPU (s) | PSS (MiB) | MSPT | Elapsed (s) | Live P95 (ms) |
| --- | --- | ---: | ---: | ---: | ---: | ---: |
| Default | NeoForge | 18.460 | 1457.1 | 3.745 | 7.45 | 35.70 |
| Default | Calcite | 12.875 | 1516.8 | 3.890 | 7.43 | 20.65 |
| Serial | NeoForge | 19.355 | 1327.4 | 4.790 | 9.62 | 40.10 |
| Serial | Calcite | 12.875 | 1185.7 | 3.475 | 6.69 | 19.10 |

All 32 timed sprints produced 120 dust and loaded the 16 requested chunks. Each of the 16 live samples advanced 121 ticks in six seconds and every chamber gained 72 or 73 progress units. Each native sprint made 1,800 machine calls for 64,800 mod ticker invocations.

With Serial GC, median server CPU fell 33.5%, PSS fell 10.7% and MSPT fell 27.5%. All four pairs improved on CPU and PSS, and three improved on MSPT. With the JVM's default collector, CPU fell 30.3%, PSS rose 4.1% and MSPT rose 3.9%. Three of eight native live P99 readings exceeded 50 ms.

The host was busy with other work using an estimated 9.6–13.6 logical CPUs. With default GC, the first invocation measured 13.0% higher PSS and 28.8% higher MSPT on Calcite. The repeat measured 12.2% lower PSS and 23.6% lower MSPT. The stock JVM averaged 1,476.0 and 1,849.7 MiB across the two repeat starts. Its main thread spent an average of 3.84 and 5.58 seconds per sprint waiting for CPU, versus 3.17 and 2.00 seconds on Calcite. These results depend on host scheduling.

Across the four repeat sprints with default GC, the worker JVM averaged 1,028.5 MiB. The game process, supervisor and launcher together added 435.6 MiB. With Serial GC those values were 736.7 and 443.3 MiB. The initial runs measured only total PSS.

In an earlier full-snapshot run with the default collector and shared client cores, Calcite used 17.565 CPU seconds and 1,646.0 MiB PSS at 4.205 MSPT. NeoForge used 13.260 seconds and 1,444.6 MiB at 2.065 MSPT. That pilot checked sprint output only. With the direct queue and live checkpoints, NBT per machine tick fell from 843.8 to 99.5 bytes. The socket call took 21.35 µs per machine tick including Java execution. The 9.97 µs outside Java include copying, dispatch and scheduling. The variation in MSPT between starts exceeds the cost of this interval.

### Factory with eight player groups and XP Tome

We repeated the normal-world factory workload with four players per group, spaced 256 blocks apart. Clients alternated sneaking and normal item use. The runner verified 0 and 100 XP on the first player in each trial. An earlier setup at `755ac18` only placed a floor under the first group. NeoForge repeatedly resent blocks beneath the other groups. The runner now builds a platform under every group and fails on standing-in-air warnings after setup.

```sh
CALXFORGE_GC=serial taskset -c 0,2,4,6,8,10 python3 tools/benchmark.py \
  --dist /path/to/extended/dist --neoforge /path/to/extended/server \
  --players 32 --client-processes 4 --client-cpus 12,13,14,15 --groups 8 \
  --use-item xpbook:xp_tome --ticks 1800 --runs 2 --sprints 2 --factory stress.json --flush-control > spread.json
```

Repeat with `CALXFORGE_GC=default` for the JVM's default collector. The optional `--flush-control` flag adds a second six-second window with the same players and machines. Between windows the runner freezes the game, measures `save-all flush` through the server's acknowledgement, then resumes play. Each live reading brackets the chamber meters and tick counters with two game-time queries and retries if the tick changed. Use a meter that advances continuously for both windows and the initial two seconds of play. A recipe that resets its meter during this interval can fail the progress check.

The following medians use the server at `bfc3e67` with the corrected runner, four timed sprints and two samples of each live window per server and collector. Compilation and local gameplay checks ran on other cores during parts of these trials.

| GC | Server | Sprint CPU (s) | PSS (MiB) | MSPT | Elapsed (s) | Live CPU (s) | Flush CPU (s) | Next live CPU (s) | Live P95 (ms) | Next P95 (ms) |
| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| Serial | NeoForge | 21.825 | 2163.6 | 4.665 | 9.116 | 4.110 | 1.015 | 5.100 | 24.60 | 26.60 |
| Serial | Calcite | 22.895 | 1474.5 | 5.310 | 9.843 | 6.670 | 0.585 | 5.965 | 25.80 | 24.50 |
| Default | NeoForge | 22.675 | 1887.6 | 4.520 | 8.911 | 4.310 | 1.080 | 5.445 | 28.95 | 26.55 |
| Default | Calcite | 22.160 | 1770.4 | 5.130 | 9.504 | 7.450 | 0.615 | 6.040 | 25.30 | 23.80 |

All 16 sprints produced 120 dust and loaded 16 requested chunks. Each of the 16 live windows advanced 121 ticks. Every chamber gained 72 or 73 progress units. Calcite used less PSS with both collectors and more CPU during live play. Its sprint MSPT rose with both collectors. With Serial GC the combined runtime of the two native saver thread groups fell from 1.98 to 1.38 seconds between the live windows, while NeoForge CPU rose from 4.11 to 5.10 seconds. Changes in recipe progress and concurrent activity also affect this comparison.

After compilation and gameplay checks finished, we repeated the same Serial GC command on the build with item spawning. Median sprint CPU fell from 22.440 to 19.885 seconds and PSS from 2,204.2 to 1,471.7 MiB. Sprint MSPT rose from 4.110 to 4.260. The first live window took 4.050 CPU seconds on NeoForge and 7.475 on Calcite. The flush took 1.230 and 0.610 CPU seconds respectively. The second window took 4.905 and 6.285. All eight sprints produced 120 dust and loaded 16 requested chunks.

The Serial GC run with per-interval client counters used two fresh pairs. After warm-up every client held the expected 213 coordinates in its group at each measured endpoint. Stock sent 13,033 and 12,610 chunk packets through warm-up. Calcite sent 9,668 and 10,583. During the measured phases both delivered zero additional player chunks and zero forget packets. The 16 requested generation targets were outside player view. Each sprint produced 120 dust and clients sent 128 item uses. Each live window advanced 121 ticks with 96 item uses, except for one stock window with 112 uses. Input counts follow wall time.

| Server | Sprint CPU (s) | PSS (MiB) | MSPT | Elapsed (s) | Live CPU (s) | Flush CPU (s) | Next live CPU (s) | Live P95 (ms) | Next P95 (ms) |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| NeoForge | 19.700 | 2,081.5 | 3.905 | 7.749 | 3.800 | 1.240 | 5.140 | 28.80 | 29.80 |
| Calcite | 19.920 | 1,505.5 | 4.215 | 7.842 | 7.530 | 0.595 | 6.175 | 25.80 | 21.95 |

Median PSS fell 27.7% across the four sprints per server, while CPU rose 1.1% and MSPT rose 7.9%. Startup traffic and earlier chunk residency can affect memory during later phases. The eight-group trials consistently used more native CPU during live play.

### Mixed pack with 21 server JARs

Start with the extended Uton server. Add the five original JARs listed in [mods.sha256](mods.sha256) for Construction Sticks, SecurityCraft, GraveStone, JEI and MezzConfig. Rebuild with `--native`. The factory exercises the Mekanism chain and XP Tome. All 21 JARs load in both servers. The individual gameplay checks above cover the other interactions.

Use the same `stress.json` and CPU assignments as the extended run. The server and four client processes run on separate cores. Set the paths to the mixed NeoForge installation and its matching build.

```sh
CALXFORGE_GC=serial taskset -c 0,2,4,6,8,10 python3 tools/benchmark.py \
  --dist /path/to/mixed/dist --neoforge /path/to/mixed/server \
  --players 32 --client-processes 4 --client-cpus 12,13,14,15 --groups 8 \
  --use-item xpbook:xp_tome --ticks 1800 --runs 2 --sprints 2 --factory stress.json --flush-control > spread21.json
```

Use `CALXFORGE_GC=default` for the default collector or `--groups 1` to place all players together. For a separate recovery control, add `--rescue-interval-ticks 20` to the eight-group Serial GC command. This writes the interval to the temporary Calcite server's configuration. At 20 TPS the time between recovery batches rises from 250 ms to one second, increasing the window of changes at risk after a crash.

To measure background work during ordinary play, replace `--flush-control` with `--steady-control`. This leaves the players and machines running for 30 more seconds at 20 TPS before repeating the six-second window. Both controls require `--factory`.

The `post_sprint` interval starts after the last timed sprint and its chunk wait. It includes activity and output checks, ticket removal, clearing and resetting the factory, both live windows and the time between them. Use this interval to compare total CPU after the sprint. Adding either live window would count its CPU twice. The `between` sample checks client inputs, game time and native machine callbacks during the middle 30 seconds. Chamber meters can reset as recipes complete during this longer interval.

### Mixed pack with a neighbor palette and checkpoint confirmations

Use the mixed factory command with `--steady-control` for both collectors. For the flat world, use the extended 2,000-tick command with the mixed pack paths and add `--client-processes 4 --client-cpus 12,13,14,15`. Each series ran on an i5-13500 with JDK 25, 21 original server JARs, 32 clients in eight groups and the five-tick journal. We used two pairs of fresh processes in opposite orders. Medians cover six flat or four factory sprints per server and two samples of each live window. CPU and proportional memory include the JVM and supervisor.

| Load and GC | Server | Sprint CPU (s) | Sprint PSS (MiB) | Sprint MSPT | Elapsed (s) | First live CPU (s) | Post-sprint CPU (s) |
| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: |
| Flat, Serial | NeoForge | 6.455 | 1360.7 | 1.665 | 3.391 | 2.190 | — |
| Flat, Serial | Calcite | 4.575 | 1004.9 | 1.020 | 2.155 | 1.305 | — |
| Factory, Serial | NeoForge | 22.255 | 2143.7 | 4.260 | 8.538 | 4.250 | 40.280 |
| Factory, Serial | Calcite | 18.325 | 1513.1 | 4.080 | 7.603 | 6.075 | 30.495 |
| Factory, default | NeoForge | 21.075 | 1990.2 | 3.760 | 7.608 | 4.175 | 39.210 |
| Factory, default | Calcite | 18.795 | 1878.6 | 4.275 | 7.955 | 6.230 | 30.680 |

Every factory sprint produced 120 dust and loaded 16 requested chunks. Each native sprint made 64,800 mod ticker calls. Compared with `7ced18c`, requests fell from 3,608,304 to 2,249,304 bytes per sprint. With the default collector median replies fell from 4,635,612 to about 2,964,970 bytes. Native sprint MSPT changed from 4.280 to 4.275 with the default collector and from 4.145 to 4.080 with Serial GC.

The table below covers the later six-second factory window after 30 more seconds at 20 TPS and the sole flat-world window. Percentiles use the last 100 ticks of each window. Clients stayed in their original groups throughout.

| Load and GC | Server | CPU (s) | PSS (MiB) | P50 (ms) | P95 (ms) | P99 (ms) |
| --- | --- | ---: | ---: | ---: | ---: | ---: |
| Flat, Serial | NeoForge | 2.190 | 1372.2 | 7.35 | 10.55 | 57.90 |
| Flat, Serial | Calcite | 1.305 | 1006.3 | 5.00 | 10.00 | 25.05 |
| Factory, Serial | NeoForge | 5.315 | 2179.9 | 15.65 | 26.90 | 39.80 |
| Factory, Serial | Calcite | 3.400 | 1507.0 | 13.15 | 18.75 | 28.15 |
| Factory, default | NeoForge | 5.170 | 2052.0 | 13.95 | 27.25 | 31.20 |
| Factory, default | Calcite | 3.340 | 1870.4 | 12.70 | 16.75 | 25.40 |

For the factory with Serial GC, CPU relative to stock NeoForge changed by +42.9% in the first six seconds of live play, −36.0% in the later six seconds and −24.3% over the entire post-sprint interval. The corresponding changes with the default collector were +49.2%, −35.4% and −21.8%.

Sprint inputs follow wall time. In the Serial GC factory runs the median counts were 5,512 turns and 144 item uses on NeoForge and 4,924 turns and 128 uses on Calcite. In a separate control each player sent 120 rotations, six punches and three item uses. Both servers reported the expected yaw and XP for all 32 players after each round. Each factory produced 120 dust.

Factory sprint MSPT rose 13.7% with the default collector and fell 4.2% with Serial GC relative to NeoForge. An earlier paired series before adding retries for empty levels measured a 3.0% increase with Serial GC. The factory's later live window showed lower CPU, PSS and median tick time in both series with both collectors.

Host load, JVM memory use and ambient entities varied between starts. In separate diagnostic runs we compared dropped item ages by UUID across two sprints. The sum of observed age increments was 8.0% lower in Calcite in the first pair and 13.8% higher in the reverse pair. The totals include the end ages of new items. Merges and short-lived items can hide work.

### Mixed pack after the terrain and machine changes

Calcite now avoids restarting idle terrain work when only save pressure or join priority changes. It also takes ownership of the machine data returned by the world when separating the client tag. Two isolated comparisons against `aed1331` measured a drop in median chunk worker CPU from 1.353 to 0.692 seconds per factory sprint and a drop in `copy_ns` from 80.12 to 6.47 ms. The latter was smaller than the variation in total sprint time.

The combined build used 32 protocol clients in eight groups and the five-tick journal. For flat terrain, run the extended 2,000-tick command with the mixed pack paths and add `--client-processes 4 --client-cpus 12,13,14,15`. For the factory, use the mixed command above with `--steady-control` in place of `--flush-control`. Each series used two paired starts in opposite orders on the same i5-13500. Sprint medians cover six flat or four factory sprints per server. Live medians cover two starts. The last column uses the final 100 ticks of the later factory window or the sole flat window.

| Load | Server | Sprint CPU (s) | Sprint PSS (MiB) | Sprint MSPT | First live CPU (s) | Full post-sprint CPU (s) | Live P95 (ms) |
| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: |
| Flat, Serial | NeoForge | 6.785 | 1411.9 | 1.700 | 2.295 | — | 11.35 |
| Flat, Serial | Calcite | 4.520 | 1007.4 | 1.005 | 1.460 | — | 14.35 |
| Factory, Serial | NeoForge | 21.055 | 2068.9 | 4.170 | 4.015 | 39.195 | 30.70 |
| Factory, Serial | Calcite | 18.190 | 1499.3 | 4.145 | 6.500 | 32.075 | 18.10 |
| Factory, default | NeoForge | 21.065 | 2168.9 | 3.835 | 4.015 | 39.835 | 22.35 |
| Factory, default | Calcite | 18.805 | 1743.8 | 4.280 | 6.480 | 31.955 | 18.70 |

In the flat world, all six Calcite sprints used less CPU and PSS and had lower MSPT than every NeoForge sprint. Medians fell 33.4%, 28.6% and 40.9%, respectively. At normal speed P50 fell from 7.45 to 5.05 ms and P95 rose from 11.35 to 14.35 ms. Each sprint yielded 18 dust. Each live window advanced 121 ticks and consumed 605 energy.

Every factory sprint produced 120 dust and loaded 16 requested chunks. Calcite ran 64,800 mod ticker callbacks per sprint. With Serial GC, sprint CPU fell 13.6% and PSS fell 27.5%. Sprint MSPT fell 0.6% in this series and rose 2.6% in a separate run. With the default collector, sprint CPU fell 10.7% and PSS fell 19.6%, while MSPT rose 11.6%.

The first six-second live window cost 61.9% more CPU with Serial GC and 61.4% more with the default collector. Over the full post-sprint interval of about 45 seconds, CPU fell 18.2% and 19.8%, respectively. With Serial GC the chunk workers, generation coordinator, chunk saver and chunk I/O used 2.11 CPU seconds in the first window and 0.41 in the later one. Some threads exited during sampling. The players stayed in their groups while turning and using items. Continuous exploration could keep generation active.

### Mixed pack with the earlier native patch at `aed1331`

Each series below uses two paired starts in alternating order. The table shows medians of six flat sprints or four factory sprints per server, and two six-second windows per live column. The live P95 column describes the first window. The final column measures CPU after the flush.

| Load | Server | Sprint CPU (s) | PSS (MiB) | MSPT | Elapsed (s) | Live CPU (s) | Live P95 (ms) | Next live CPU (s) |
| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| Flat, eight groups, Serial | NeoForge | 6.750 | 1381.7 | 1.695 | 3.454 | 2.180 | 11.05 | — |
| Flat, eight groups, Serial | Calcite | 4.665 | 1000.5 | 1.015 | 2.154 | 1.430 | 10.55 | — |
| Factory, one group, Serial | NeoForge | 12.700 | 1409.1 | 1.545 | 3.386 | 4.960 | 23.10 | 5.395 |
| Factory, one group, Serial | Calcite | 9.515 | 1287.0 | 1.865 | 3.607 | 3.285 | 14.35 | 2.495 |
| Factory, eight groups, Serial | NeoForge | 20.615 | 2110.1 | 3.945 | 8.062 | 3.965 | 25.45 | 5.035 |
| Factory, eight groups, Serial | Calcite | 20.255 | 1622.6 | 4.330 | 8.049 | 7.335 | 24.40 | 6.270 |
| Factory, eight groups, default | NeoForge | 20.990 | 2063.2 | 3.820 | 7.512 | 4.310 | 29.45 | 5.675 |
| Factory, eight groups, default | Calcite | 20.235 | 1877.4 | 4.345 | 8.077 | 8.325 | 26.00 | 6.295 |
| Factory, eight groups, Serial, 20-tick journal | NeoForge | 19.695 | 2116.1 | 3.940 | 7.855 | 3.740 | 25.60 | 5.430 |
| Factory, eight groups, Serial, 20-tick journal | Calcite | 18.080 | 1617.2 | 4.070 | 7.589 | 5.710 | 25.00 | 5.485 |

All 12 flat sprints produced 18 dust each. All four live windows advanced 121 ticks and consumed 605 energy. Median sprint CPU fell 30.9%, PSS fell 27.6% and MSPT fell 40.1%. Faster sprints received fewer wall-clock inputs. At normal speed, median CPU fell 34.4%, PSS fell 27.7% and P50 tick time fell from 7.50 to 5.05 ms.

Each of the 32 factory sprints produced 120 dust and loaded 16 requested chunks. Every native sprint made 64,800 mod ticker calls. Across the four series, each live window advanced 120 or 121 ticks. Every chamber gained 72 or 73 progress units. With players together, Calcite used 25.1% less sprint CPU and 8.7% less PSS, while sprint MSPT rose 20.7%. Stock sprint MSPT ranged from 1.37 to 3.14 on this shared host.

With players spread across eight groups the default journal setting reduced sprint PSS by 23.1% with Serial GC and 9.0% with the JVM's default collector. Sprint MSPT rose 9.8% and 13.7%, respectively. Both native runs used more CPU during live play. At 20 ticks between journal batches, machine data per sprint fell from 6.03 to 2.94 MB and the native Saver thread's runtime fell from 3.68 to 2.15 seconds. The interval affects both machine serialization and journal writes.

### Factory at 20 TPS after a further 30 seconds

We repeated the mixed eight-group factory command at `aed1331` with `--steady-control` in place of `--flush-control`. Serial GC used two pairs of fresh processes. The default collector used one pair (`--runs 1`). The players stayed in their groups, turning and using items throughout. Every six-second sample advanced 121 ticks, with 4,356 native mod ticker callbacks and 72 or 73 progress units in each of the 12 chambers. Both servers produced 120 dust per batch.

| Collector | Server | First CPU (s) | Later CPU (s) | Later PSS (MiB) | Later P50 (ms) | Later P95 (ms) |
| --- | --- | ---: | ---: | ---: | ---: | ---: |
| Serial | NeoForge | 4.275 | 4.790 | 2150.6 | 15.15 | 29.85 |
| Serial | Calcite | 6.515 | 3.650 | 1503.1 | 13.70 | 18.90 |
| Default | NeoForge | 4.230 | 5.170 | 2103.1 | 15.20 | 18.20 |
| Default | Calcite | 8.460 | 3.470 | 2022.2 | 13.30 | 20.20 |

With Serial GC, Calcite used 52.4% more CPU in the first window. In the later window CPU was 23.8% lower, PSS 30.1% lower and P95 tick time 36.7% lower. Median sprint MSPT was 4.24 on both servers in this series. The native chunk workers, chunk savers, chunk I/O and generation coordinator together dropped from 2.156 to 0.414 CPU seconds. Machine batches occupied 264 and 265 ms of elapsed time. Some generation threads exited during sampling, leaving part of the CPU difference unattributed. These short windows measure a fixed player distribution. Exploring fresh terrain can keep the generation work active.

### Flat-world control with separate client cores

For the extended flat-world command at 2,000 ticks, add `--client-processes 4 --client-cpus 12,13,14,15`. With the direct queue, two pairs and three sprints per process, median CPU fell from 7.005 to 4.615 seconds, PSS from 1,298.7 to 904.7 MiB and MSPT from 2.895 to 1.795. Live P95 medians were 17.15 and 12.65 ms. All four live samples advanced 121 ticks and consumed 605 energy. This control uses eight groups, XP Tome and one precharged chamber.

### Integrated launch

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

Standalone builds write this report to `dist/neoforge-data/mods.json`. Inspection verifies loading and dependencies. Test gameplay separately.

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
