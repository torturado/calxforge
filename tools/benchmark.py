#!/usr/bin/env python3
"""Compare fresh NeoForge and native Calcite servers with real loopback clients on Linux."""
import argparse
import asyncio
from collections import Counter, deque
from contextlib import AsyncExitStack, ExitStack, asynccontextmanager, contextmanager, nullcontext, suppress
import hashlib
import json
import math
import os
from pathlib import Path
import re
import shutil
import signal
import socket
import statistics
import sys
import tempfile
import time

import psutil

from bench_clients import VIEW_DISTANCE, VIEW_OFFSETS, view_signature
from run import ARGS, native_jvm

CLIENT = Path(__file__).with_name("bench_clients.py")
FULL_VIEW = view_signature(VIEW_OFFSETS)
NATIVE_THREADS = {
    "Saver", "Chunk saver", "Save writer", "Chunk worker", "Worldgen", "Worldgen main",
    "Chunk IO", "Entity IO", "Codec", "Anti-xray rays", "Light", "Light shard",
    "Journal merge", "World store", "File writer", "Templates",
}
SPRINT = r"Sprint completed with (\d+) ticks per second, or ([\d.]+) ms per tick"
PERCENTILES = r"P50: ([\d.]+)ms P95: ([\d.]+)ms P99: ([\d.]+)ms\. Sample: 100"
WORKER = "CalxForge worker stopped with 0 ticks and 0 loaded chunks"
MACHINES = (r"CalxForge machines ticks=(\d+) callbacks=(\d+) calls=(\d+) "
            r"sent=(\d+) received=(\d+) elapsed_ns=(\d+) "
            r"java_ns=(\d+) codecs_ns=(\d+) native_ns=(\d+) nbt=(\d+)\b")
COUNTERS = ("machine_ticks", "machine_callbacks", "machine_calls", "machine_sent_bytes",
            "machine_received_bytes", "machine_elapsed_ns", "machine_java_ns",
            "machine_codecs_ns", "machine_native_ns", "machine_nbt_bytes")
PROFILE_COUNTERS = ("tick_ns", "world_ns", "machines_ns", "levels_ns", "saves_ns", "snapshots",
                    "copy_ns", "match_ns", "neighbors_ns", "neighbor_codec_ns",
                    "feature_batches", "feature_ns", "cubes", "cube_ns", "biomes", "biome_ns",
                    "heights", "height_ns")
PROFILE = "CalxForge profile " + " ".join(name + r"=(\d+)" for name in PROFILE_COUNTERS) + r"\b"


def factory_config(path):
    with path.open(encoding="utf-8") as stream:
        config = json.load(stream)
    if not isinstance(config, dict) or set(config) - {"meter"} != {"chains", "setup", "output", "expect"}:
        raise ValueError("Expected factory JSON with chains, setup, output and expect")
    if "meter" in config:
        meter = config["meter"]
        if not isinstance(meter, dict) or set(meter) != {"position", "path", "per_tick"}:
            raise ValueError("Expected meter position, path and per_tick")
        if not isinstance(meter["position"], str) or not meter["position"].isprintable():
            raise ValueError("Expected a relative meter position")
        check_position(meter["position"].split())
        if not isinstance(meter["path"], str) or not re.fullmatch(r"[a-zA-Z0-9_]+(?:\.[a-zA-Z0-9_]+)*", meter["path"]):
            raise ValueError("Expected a numeric meter data path")
        rate = meter["per_tick"]
        if type(rate) not in (int, float) or not rate or not math.isfinite(rate):
            raise ValueError("Expected a nonzero meter rate")
    if type(config["chains"]) is not int or not 1 <= config["chains"] <= 16:
        raise ValueError("Expected 1–16 factory chains")
    if not isinstance(config["setup"], list) or not config["setup"]:
        raise ValueError("Expected a nonempty setup array")
    for value in [*config["setup"], config["output"], config["expect"]]:
        if not isinstance(value, str) or not value or value != value.strip() or not value.isprintable():
            raise ValueError("Expected nonempty single-line factory strings")
    check_position(config["output"].split())
    for command in config["setup"]:
        parts = command.split()
        if parts[0] == "fill" and len(parts) >= 8:
            check_position(parts[4:7])
        elif parts[0] != "setblock" or len(parts) < 5:
            raise ValueError(f"Expected a relative setblock or fill command: {command}")
        check_position(parts[1:4])
    return config


def check_position(coords):
    # Keep every chain inside its own chunk and the volume cleared between sprints.
    if len(coords) != 3:
        raise ValueError(f"Expected three relative coordinates: {coords}")
    for coord, low, high in zip(coords, (-7, -5, -7), (7, 10, 7), strict=True):
        if not re.fullmatch(r"~(?:-?[0-9]+)?", coord) or not low <= int(coord[1:] or 0) <= high:
            raise ValueError(f"Expected relative coordinates within ~-7 ~-5 ~-7 to ~7 ~10 ~7: {coords}")


def digest(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def client_cpus(value):
    if not re.fullmatch(r"[0-9]+(?:,[0-9]+)*", value):
        raise argparse.ArgumentTypeError("Use comma-separated logical CPU numbers")
    clients = sorted(set(map(int, value.split(","))))
    server = os.sched_getaffinity(0)
    topology = Path("/sys/devices/system/cpu")

    def core(cpu):
        directory = topology / f"cpu{cpu}" / "topology"
        return (directory / "physical_package_id").read_text(), (directory / "core_id").read_text()

    try:
        shared = set(map(core, server)).intersection(map(core, clients))
    except OSError as error:
        raise argparse.ArgumentTypeError(f"Cannot determine CPU topology: {error}") from error
    if shared:
        raise argparse.ArgumentTypeError("Use physical cores separate from the server's taskset")
    return clients


def stage(source, dest, entries):
    for entry in entries:
        path = source / entry
        if path.is_dir():
            shutil.copytree(path, dest / entry)
        elif path.is_file():
            shutil.copy2(path, dest / entry)


def prepare(args, root, native, port):
    # Stage only inputs, even when dist has already hosted a game.
    jvm = root / "neoforge" if native else root
    if native:
        jvm.mkdir()
        stage(args.dist, root, ["calcite", "libwasmtime.so", "plugins", "neoforge-data",
                                "run.py", "pack.json", "eula.txt"])
        cache = root / "cache"
        cache.mkdir()
        stage(args.dist / "cache", cache, ["vanilla-26.4.1.data"])
        settings = "auto-update=off\nheartbeat=false\nprofile-upload=false\npending-connections-per-address=0\n"
        if args.rescue_interval_ticks is not None:
            settings += f"rescue-interval-ticks={args.rescue_interval_ticks}\n"
        (root / "calcite.properties").write_text(settings)
        stage(args.dist / "neoforge", jvm, ["eula.txt", "libraries", "mods", "server.properties"])
        command = [sys.executable, "run.py"]
    else:
        stage(args.neoforge, root, ["eula.txt", "libraries", "mods"])
        command = ["java", *native_jvm(), "@" + ARGS, "nogui"]
    stage(args.neoforge, jvm, ["config", "defaultconfigs", "kubejs", "scripts"])
    flat = json.dumps({
        "biome": "minecraft:plains",
        "layers": [{"block": "minecraft:bedrock", "height": 1},
                   {"block": "minecraft:dirt", "height": 2},
                   {"block": "minecraft:grass_block", "height": 1}],
    })
    terrain = ("level-type=minecraft:normal\ngenerate-structures=true\n" if args.factory else
               f"level-type=minecraft:flat\ngenerator-settings={flat}\ngenerate-structures=false\n")
    (root / "server.properties").write_text(
        f"server-port={port}\nserver-ip=127.0.0.1\nwhite-list=false\nonline-mode=false\n"
        f"enforce-secure-profile=false\nmax-players={args.players}\nlevel-seed=12345\n"
        f"{terrain}gamemode=creative\ndifficulty=peaceful\n"
        f"view-distance={VIEW_DISTANCE}\nsimulation-distance=6\nuse-native-transport=false\n"
        "spawn-protection=0\npause-when-empty-seconds=-1\n")
    return command


def group_x(group):
    return 256 * group - 4.5


class Console:
    def __init__(self, process, args):
        self.process = process
        self.tail = deque(maxlen=12)
        self.worker_stopped = False
        self.clients = []
        self.client_groups = []
        self.initial_views = {}
        self.expected_centers = Counter(
            f"{math.floor(group_x(index % args.groups) / 16)},-1" for index in range(args.players)
        )
        self.platforms_ready = False

    async def activity(self):
        for group in self.client_groups:
            group.send_signal(signal.SIGUSR1)
        counters = Counter()
        views = {}
        inputs = []
        async with asyncio.timeout(10):
            for group in self.client_groups:
                line = await group.stdout.readline()
                if not line.startswith(b"ACTIVITY "):
                    raise RuntimeError(f"Missing client activity: {line[:256]!r}")
                report = json.loads(line.removeprefix(b"ACTIVITY "))
                counters.update(report["counters"])
                stats = report["counters"]
                inputs.append((report["time"], stats["movements"] // stats["players"]))
                for center, shapes in report["views"].items():
                    views.setdefault(center, Counter()).update(shapes)
        return dict(counters=counters, views=views, inputs=inputs)

    def complete_views(self, views):
        centers = Counter()
        for center, shapes in views.items():
            for shape, count in shapes.items():
                # Extra chunks from spawn are reported separately and cannot fill a hole.
                if shape.rpartition(":")[0] != FULL_VIEW:
                    return False
                centers[center] += count
        return centers == self.expected_centers

    async def wait_for_views(self):
        deadline = time.monotonic() + 120
        while True:
            sample = await self.activity()
            if self.complete_views(sample["views"]):
                self.initial_views = sample["views"]
                return sample
            if time.monotonic() >= deadline:
                raise RuntimeError(f"Expected {FULL_VIEW} at {self.expected_centers}, got {sample['views']}")
            await asyncio.sleep(0.25)

    def send(self, command):
        self.process.stdin.write((command + "\n").encode())

    async def expect(self, pattern, timeout=20):
        async with asyncio.timeout(timeout):
            while line := await self.process.stdout.readline():
                text = line.decode(errors="replace").strip()
                self.tail.append(text[:500])
                if WORKER in text:
                    self.worker_stopped = True
                if self.platforms_ready and "standing on air" in text:
                    raise RuntimeError(text)
                if any(error in text for error in ("Calcite event failed", "lost connection:",
                                                   " failed for Bench", "Machine batch failed", "Machine snapshot failed",
                                                   "Feature callback failed",
                                                   "Machine unload failed", "Machine worker unavailable",
                                                   "NeoForge level tick failed")):
                    raise RuntimeError(text)
                if match := re.search(pattern, text):
                    return match
        raise RuntimeError(f"Server exited waiting for {pattern}")

    async def stop(self):
        if self.process.returncode is None:
            self.send("stop")
        output, _ = await asyncio.wait_for(self.process.communicate(), 90)
        self.worker_stopped |= WORKER.encode() in output
        if b"Calcite event failed" in output:
            raise RuntimeError("Mod event failed during shutdown")
        if self.process.returncode:
            raise RuntimeError(f"Server exited with {self.process.returncode}: {output[-1500:]!r}")


@asynccontextmanager
async def launch(command, root):
    process = await asyncio.create_subprocess_exec(
        *command, cwd=root, stdin=asyncio.subprocess.PIPE, stdout=asyncio.subprocess.PIPE,
        stderr=asyncio.subprocess.STDOUT, limit=1024 * 1024)
    try:
        yield process
    finally:
        if process.returncode is None:
            # A failed launcher can exit while Calcite still holds the output
            # pipe open. Keep the child handles before requesting shutdown.
            launcher = None
            children = set()
            with suppress(psutil.NoSuchProcess):
                launcher = psutil.Process(process.pid)
                children.update(launcher.children(recursive=True))
            with suppress(ProcessLookupError):
                process.terminate()
            try:
                await asyncio.wait_for(process.communicate(), 65)
            except TimeoutError:
                if launcher is not None:
                    with suppress(psutil.NoSuchProcess):
                        children.update(launcher.children(recursive=True))
                for child in children:
                    with suppress(psutil.NoSuchProcess):
                        child.kill()
                with suppress(ProcessLookupError):
                    process.kill()
                await process.communicate()


async def arm_machine(console, args):
    if not args.machine:
        return
    for pos, block in (("-7 -60 -7", args.machine), ("-7 -59 -7", args.feeder)):
        console.send(f"setblock {pos} {block}")
        await console.expect("Changed the block at ")


async def check_machine(console, args):
    if not args.machine:
        return
    console.send(f"execute if block -7 -60 -7 {args.expect_machine} "
                 "if block -7 -59 -7 minecraft:hopper{Items:[]} run say processed")
    await console.expect(r"\[Server\] processed")
    for pos in ("-7 -59 -7", "-7 -60 -7"):
        console.send(f"setblock {pos} air")
        await console.expect("Changed the block at ")


def origins(factory):
    for i in range(factory["chains"]):
        yield f"execute positioned {8 + 16 * (i % 4)} 240 {-8 - 16 * (i // 4)}"


async def arm_factory(console, factory):
    for origin in origins(factory):
        for command in factory["setup"]:
            console.send(f"{origin} run {command}")
        console.send(f"{origin} unless items block {factory['output']} container.* *")
        for command in factory["setup"]:
            pattern = "Changed the block at " if command.startswith("setblock") else "Successfully filled "
            reply = await console.expect(f"{pattern}|Could not set the block|No blocks were filled|Test ")
            if reply[0] != pattern:
                raise RuntimeError(f"Factory setup failed: {origin} run {command}")
        if (await console.expect("Test (passed|failed)"))[1] != "passed":
            raise RuntimeError(f"Expected an empty output container at {origin}")


async def check_factory(console, factory):
    counts = []
    for origin in origins(factory):
        console.send(f"{origin} if block {factory['output']} {factory['expect']}")
        console.send(f"{origin} if items block {factory['output']} container.* *")
    for origin in origins(factory):
        if (await console.expect("Test (passed|failed)"))[1] != "passed":
            raise RuntimeError(f"Factory output predicate failed at {origin}")
        result = await console.expect(r"Test passed\. Count: (\d+)|Test failed")
        counts.append(int(result[1] or 0))
    if len(set(counts)) != 1 or not counts[0]:
        raise RuntimeError(f"Expected equal positive output in every container, got {counts}")
    return sum(counts)


def chunk_grid(x, z):
    return [(x + dx, z + dz) for dx in range(0, 64, 16) for dz in range(0, 64, 16)]


async def loaded_chunks(console, positions):
    for x, z in positions:
        console.send(f"execute if loaded {x} 0 {z}")
    loaded = set()
    for pos in positions:
        reply = await console.expect("Test (passed|failed)", 120)
        if reply[1] == "passed":
            loaded.add(pos)
    return loaded


async def wait_loaded(console, positions):
    async with asyncio.timeout(240):
        pending = set(positions)
        while pending:
            pending -= await loaded_chunks(console, pending)
            if pending:
                await asyncio.sleep(0.1)


async def setup(console, args, native):
    console.send("gamerule minecraft:spawn_mobs false")
    await console.expect("spawn_mobs .*false")
    y = 220 if args.factory else -60
    if args.groups == 1:
        console.send(f"tp @a {group_x(0)} {y} -4.5")
        await console.expect("Teleported ", 120)
    else:
        for index in range(args.players):
            x = group_x(index % args.groups)
            console.send(f"tp Bench{index + 1:03d} {x} {y} -4.5")
            await console.expect("Teleported ", 120)
    console.send("forceload add 0 0 31 31")
    await console.expect("Marked 4 chunks")
    if args.factory:
        console.send("forceload add 0 -64 63 -1")
        await console.expect("Marked 16 chunks")
        # Protocol clients send on-ground rotations. Support every group at its
        # destination so the server doesn't repeatedly resend blocks below them.
        platforms = [256 * group for group in range(args.groups)]
        platform_chunks = [(x - 5, z) for x in platforms for z in (-5, 0)]
        await wait_loaded(console, chunk_grid(0, -64) + [(0, 0), (0, 16), (16, 0), (16, 16)] + platform_chunks)
        for x in platforms:
            console.send(f"fill {x - 7} 219 -7 {x - 1} 219 0 minecraft:stone")
            await console.expect("Successfully filled ")
        console.platforms_ready = True
    console.send(f"fill 0 {y} 0 31 {y} 31 minecraft:hopper")
    await console.expect("filled 1024 block")
    for x in range(0, 32, 4):
        for z in range(0, 32, 4):
            console.send(f"summon armor_stand {x}.5 {y+5} {z}.5")
            await console.expect("Summoned new Armor Stand")
    console.send(f"setblock -1 {y} 0 minecraft:redstone_block")
    console.send(f"setblock -2 {y} 0 minecraft:redstone_wire")
    console.send(f"execute if block -2 {y} 0 minecraft:redstone_wire[power=15] run say circuit_on")
    await console.expect("circuit_on")
    if args.use_item:
        console.send("experience add @a 100 points")
        console.send(f"item replace entity @a weapon.mainhand with {args.use_item}")
        console.send(f'execute if entity @a[nbt={{SelectedItem:{{id:"{args.use_item}"}}}}]')
        held = await console.expect(r"Test passed\. Count: (\d+)|Test failed")
        if int(held[1] or 0) != args.players:
            raise RuntimeError(f"Expected all {args.players} players to hold {args.use_item}")
    if args.factory:
        console.send("tick freeze")
        await console.expect("The game is frozen")
        await factory_sprint(console, args, native, 0)
    else:
        await arm_machine(console, args)
        console.send(f"tick sprint {args.ticks}")
        await console.expect(SPRINT, 240)
        await check_machine(console, args)
    console.send(f"execute if entity @e[type=armor_stand,y={y},dy=2,x=0,dx=31,z=0,dz=31]")
    await console.expect(r"Test passed\. Count: 64\b")
    console.send(f"setblock -1 {y} 0 minecraft:air")
    console.send(f"execute if block -2 {y} 0 minecraft:redstone_wire[power=0] run say circuit_off")
    await console.expect("circuit_off")


def process_role(process):
    executable = Path(process.exe()).name
    if executable == "java":
        return "jvm"
    if executable == "calcite":
        return "calcite" if process.name() == "Server thread" else "supervisor"
    return "other"


def server_threads(processes):
    # Calcite runs its tick loop on the game process leader. Its supervisor
    # uses the same executable, and worker threads can inherit the leader's name.
    threads = {}
    for process in processes:
        task = Path("/proc", str(process.pid), "task")
        kind = process_role(process)
        if kind == "calcite":
            threads["main"] = [task / str(process.pid) / "schedstat"]
            for name in task.glob("*/comm"):
                try:
                    label = name.read_text().strip()
                except FileNotFoundError:
                    continue
                if label.startswith("worker "):
                    threads.setdefault("tick_work", []).append(name.with_name("schedstat"))
                elif label in NATIVE_THREADS:
                    key = label.lower().replace(" ", "_").replace("-", "_")
                    threads.setdefault(key, []).append(name.with_name("schedstat"))
        elif kind == "jvm":
            role = "main" if process == processes[0] else "worker"
            for name in task.glob("*/comm"):
                try:
                    if name.read_text().strip() == "Server thread":
                        threads[role] = [name.with_name("schedstat")]
                        break
                except FileNotFoundError:
                    # A JVM service thread may exit during enumeration.
                    continue
    return threads


def scheduling(threads):
    times = {}
    for role, paths in threads.items():
        running = waiting = 0
        try:
            for path in paths:
                used, queued, _ = map(int, path.read_text().split())
                running += used
                waiting += queued
        except (FileNotFoundError, PermissionError, ProcessLookupError):
            continue
        times[f"{role}_run_ns"] = running
        times[f"{role}_runqueue_ns"] = waiting
    return times


def memory_snapshot(roles):
    memory = dict(rss=0, pss=0, swap=0, jvm_pss=0, calcite_pss=0, supervisor_pss=0, other_pss=0)
    for process, role in roles.items():
        pages = process.memory_full_info()
        memory["rss"] += pages.rss
        memory["pss"] += pages.pss
        memory["swap"] += pages.swap
        memory[f"{role}_pss"] += pages.pss
    return memory


def cpu_snapshot(roles, clients):
    cpu = Counter()
    for process, role in roles.items():
        times = process.cpu_times()
        cpu[role] += times.user + times.system
    return cpu, sum(sum(client.cpu_times()[:2]) for client in clients)


def host_cpu():
    times = psutil.cpu_times()
    # Linux accounts interrupt time and niced tasks separately. Guest time is
    # already included in user and nice. I/O wait is idle time.
    return times.user + times.nice + times.system + times.irq + times.softirq


@contextmanager
def resources(server, clients):
    sample = {}
    processes = [server, *server.children(recursive=True)]
    threads = server_threads(processes)
    roles = {process: process_role(process) for process in processes}
    memory = memory_snapshot(roles)
    before = scheduling(threads)
    host = host_cpu()
    cpu, client_start = cpu_snapshot(roles, clients)
    start = time.monotonic()
    yield sample
    elapsed = time.monotonic() - start
    end_cpu, client_end = cpu_snapshot(roles, clients)
    busy = host_cpu() - host
    after = scheduling(threads)
    current = [server, *server.children(recursive=True)]
    if set(current) != set(processes):
        raise RuntimeError("Server process tree changed during measurement")
    end_memory = memory_snapshot(roles)
    client_cpu = client_end - client_start
    server_cpu = end_cpu.total() - cpu.total()
    sample.update(wall_s=elapsed, cpu_s=server_cpu, host_busy_cores=busy / elapsed,
                  client_cpu_s=client_cpu, other_busy_cores=(busy - server_cpu - client_cpu) / elapsed)
    for role, value in cpu.items():
        sample[f"{role}_cpu_s"] = end_cpu[role] - value
    for key, value in memory.items():
        sample[f"{key}_mib"] = (value + end_memory[key]) / 2 / 2**20
    for key, value in before.items():
        if key in after:
            sample[key] = after[key] - value
    if "calcite" in cpu:
        assigned = sum(value for key, value in sample.items()
                       if key.endswith("_run_ns") and key != "worker_run_ns")
        sample["unassigned_calcite_cpu_s"] = sample["calcite_cpu_s"] - assigned / 1e9


@asynccontextmanager
async def measured_interval(console, server, *, on_finish=None):
    # Read client counters outside the CPU measurement. Client activity follows
    # wall time, so record the actual packet deltas for each measured phase.
    before = await console.activity()
    with resources(server, console.clients) as sample:
        yield sample
    if on_finish is not None:
        on_finish()
    after = await console.activity()
    # Compare each sender with its own clock. Short flushes can straddle a
    # single input tick. Longer phases must sustain the requested 20 Hz.
    sample["client_inputs"] = []
    for group, (start, end) in enumerate(zip(before["inputs"], after["inputs"], strict=True)):
        start_time, start_ticks = start
        end_time, end_ticks = end
        elapsed = end_time - start_time
        ticks = end_ticks - start_ticks
        if abs(ticks - 20 * elapsed) > 2 + elapsed:
            raise RuntimeError(f"Client process {group} sent {ticks} input ticks in {elapsed:.3f}s")
        sample["client_inputs"].append(dict(ticks=ticks, elapsed_s=elapsed))
    for key in ("chunks", "forgotten", "resends", "movements", "swings", "uses"):
        sample[f"client_{key}"] = after["counters"][key] - before["counters"][key]
    for endpoint, views in (("start", before["views"]), ("end", after["views"])):
        if views != console.initial_views:
            if not console.complete_views(views):
                raise RuntimeError(f"Incomplete player views at interval {endpoint}: {views}")
            sample[f"views_{endpoint}"] = views


async def read_progress(console, args, native, *, sample_meters=False):
    # Console commands can straddle game ticks. Bracket every live factory
    # reading so all meters and the machine counters refer to one game time.
    if not args.factory:
        return await read_sample(console, args, native, sample_meters)
    for _ in range(3):
        sample = await read_sample(console, args, native, sample_meters)
        end = await console.expect(r"The game time is (\d+) tick")
        if sample[0] == int(end[1]):
            return sample
    raise RuntimeError("Could not read all factory meters during one tick")


async def read_sample(console, args, native, sample_meters):
    meter = args.factory.get("meter") if args.factory and sample_meters else None
    commands = ["time query gametime"]
    if args.machine:
        commands.append(f"data get block -7 -60 -7 {args.meter}")
    if meter:
        for origin in origins(args.factory):
            commands.append(f"{origin} run data get block {meter['position']} {meter['path']}")
    if args.factory:
        commands.append("tick query")
        commands.append("time query gametime")
    console.send("\n".join(commands))
    clock = await console.expect(r"The game time is (\d+) tick")
    reading = None
    counters = {}
    live = None
    if args.machine:
        value = await console.expect(r"-7, -60, -7 has the following block data: (-?\d+)L?\b")
        reading = int(value[1])
    if meter:
        reading = []
        for origin in origins(args.factory):
            value = await console.expect(r"has the following block data: (-?\d+)L?\b|P50:|Found no elements")
            if value[1] is None:
                raise RuntimeError(f"Missing factory meter at {origin}")
            reading.append(int(value[1]))
    if args.factory:
        if native:
            report = await console.expect(MACHINES + "|P50:")
            if report[1] is None:
                raise RuntimeError("Expected CalxForge machine counters before tick query percentiles")
            counters = dict(zip(COUNTERS, map(int, report.groups()), strict=True))
            profile = await console.expect(PROFILE + "|P50:")
            if profile[1] is None:
                raise RuntimeError("Expected CalxForge profile counters before tick query percentiles")
            counters.update(zip(PROFILE_COUNTERS, map(int, profile.groups()), strict=True))
        live = await console.expect(PERCENTILES)
    return int(clock[1]), reading, counters, live


def counter_delta(before, after):
    delta = {key: after[key] - value for key, value in before.items()}
    if delta and (min(delta.values()) < 0 or not delta["machine_calls"] or not delta["machine_ticks"]):
        raise RuntimeError(f"Invalid tick query counter deltas: {delta}")
    return delta


async def factory_sprint(console, args, native, index, *, post_sprint=None):
    await arm_factory(console, args.factory)
    # Each fresh world uses disjoint regions well outside the players' view and
    # the generation halo of earlier requests. Count only the 16 requested chunks.
    x = 8192 + index * 1024
    area = f"{x} 8192 {x+63} 8255"
    targets = chunk_grid(x, 8192)
    if await loaded_chunks(console, targets):
        raise RuntimeError(f"Generation targets already loaded: {area}")
    start, _, before, _ = await read_progress(console, args, native)
    # Index zero warms up the world and worker before sampling the process tree.
    interval = measured_interval(console, psutil.Process(console.process.pid),
                                 on_finish=post_sprint) if index else nullcontext({})
    async with interval as sample:
        # A frozen 26.4 server resumes for one ordinary tick before the timed ticks.
        console.send(f"tick sprint {args.ticks - 1}")
        console.send(f"forceload add {area}")
        await console.expect("Marked 16 chunks", 120)
        report = await console.expect(SPRINT, 240)
        finished = time.monotonic()
        await wait_loaded(console, targets)
        sample["chunk_wait_s"] = time.monotonic() - finished
    end, _, after, _ = await read_progress(console, args, native)
    if end - start != args.ticks:
        raise RuntimeError(f"Factory advanced {end - start} ticks, expected {args.ticks}")
    delta = counter_delta(before, after)
    if native and delta["machine_ticks"] != args.ticks:
        raise RuntimeError(f"Expected a machine batch on every game tick, got {delta}")
    production = await check_factory(console, args.factory)
    console.send(f"forceload remove {area}")
    await console.expect("Unmarked 16 chunks")
    for origin in origins(args.factory):
        console.send(f"{origin} run fill ~-7 ~-5 ~-7 ~7 ~10 ~7 minecraft:air")
    for _ in origins(args.factory):
        await console.expect("Successfully filled ")
    return dict(tps=int(report[1]), mspt=float(report[2]), ticks=end - start, production=production,
                new_chunks=len(targets), **delta, **sample)


async def live_window(console, args, native, server, *, seconds=6):
    # A long control can span recipe resets. Count ticks and callbacks there,
    # then check the per-chamber meters in each short window.
    sample_meters = seconds == 6
    async with measured_interval(console, server) as realtime:
        start, before, counters, _ = await read_progress(console, args, native, sample_meters=sample_meters)
        await asyncio.sleep(seconds)
        end, after, final_counters, live = await read_progress(console, args, native, sample_meters=sample_meters)
    ticks = end - start
    realtime.update(ticks=ticks, tps=ticks / realtime["wall_s"], **counter_delta(counters, final_counters))
    if abs(ticks - 20 * seconds) > 4:
        raise RuntimeError(f"Expected {seconds} seconds at 20 TPS, got {realtime}")
    if native and args.factory and realtime["machine_ticks"] != ticks:
        raise RuntimeError(f"Expected a machine batch on every live tick, got {realtime}")
    if args.machine:
        realtime.update(meter_start=before, meter_end=after)
        if abs(after - before - ticks * args.per_tick) > 2 * abs(args.per_tick):
            raise RuntimeError(f"Machine did not keep up with game time: {realtime}")
    if not args.factory:
        console.send("tick query")
        live = await console.expect(PERCENTILES)
    console.send("list")
    await console.expect(f"There are {args.players} of a max of ")
    realtime.update(zip(("p50_mspt", "p95_mspt", "p99_mspt"), map(float, live.groups())))
    meters = None
    if sample_meters and args.factory and "meter" in args.factory:
        rate = args.factory["meter"]["per_tick"]
        progress = [b - a for a, b in zip(before, after, strict=True)]
        if any(abs(change - ticks * rate) > 1 + 2 * abs(rate) for change in progress):
            raise RuntimeError(f"Factory progress over {ticks} ticks: {before} to {after}")
        meters = {"start": before, "end": after}
        realtime.update(min_progress=min(progress), max_progress=max(progress))
    return realtime, meters


async def measure(console, args, native):
    server = psutil.Process(console.process.pid)
    result = {}
    with ExitStack() as intervals:
        def start_post_sprint():
            result["post_sprint"] = intervals.enter_context(resources(server, console.clients))

        samples = []
        for index in range(1, args.sprints + 1):
            if args.factory:
                last = args.steady_control and index == args.sprints
                sample = await factory_sprint(console, args, native, index,
                                              post_sprint=start_post_sprint if last else None)
                samples.append(sample)
                continue
            await arm_machine(console, args)
            async with measured_interval(console, server) as sample:
                console.send(f"tick sprint {args.ticks}")
                report = await console.expect(SPRINT, 240)
            await check_machine(console, args)
            samples.append(dict(tps=int(report[1]), mspt=float(report[2]), **sample))
        # Keep the same machine running while clients interact at 20 TPS.
        if args.factory:
            await arm_factory(console, args.factory)
            console.send("tick unfreeze")
            await console.expect("The game is running normally")
            # Allow the real-time scheduler to settle after the last sprint.
            await asyncio.sleep(2)
        else:
            await arm_machine(console, args)
        realtime, meters = await live_window(console, args, native, server)
        result.update(sprints=samples, realtime=realtime)
        if meters:
            result["live_meters"] = meters
        if args.steady_control:
            # Leave the same production cycle and the normal scheduler running.
            result["between"], _ = await live_window(console, args, native, server, seconds=30)
            steady, meters = await live_window(console, args, native, server)
            result["steady"] = steady
            if meters:
                result["steady_meters"] = meters
    if args.flush_control:
        # Keep the same machines and players. Charge the flush separately so
        # the two live windows show how much background work persists.
        console.send("tick freeze")
        await console.expect("The game is frozen")
        async with measured_interval(console, server) as flush:
            console.send("save-all flush")
            await console.expect("Saved the game", 180)
        console.send("tick unfreeze")
        await console.expect("The game is running normally")
        after_flush, meters = await live_window(console, args, native, server)
        result.update(flush=flush, after_flush=after_flush)
        if meters:
            result["after_flush_meters"] = meters
    if args.machine or args.factory:
        # Finish this batch outside the real-time sample and verify the same output.
        console.send(f"tick sprint {args.ticks}")
        await console.expect(SPRINT, 240)
        if args.factory:
            result["live_batch_production"] = await check_factory(console, args.factory)
        else:
            await check_machine(console, args)
        result["verified_batches"] = args.sprints + 2
    if args.use_item:
        # Allow a full four-second sneak/use cycle after verifying output.
        points = []
        for _ in range(11):
            console.send("data get entity Bench001 XpTotal")
            value = await console.expect(r"Bench001 has the following entity data: (\d+)")
            points.append(int(value[1]))
            if set(points) == {0, 100}:
                break
            await asyncio.sleep(0.5)
        else:
            raise RuntimeError(f"Expected XP storage and withdrawal, got {points}")
        result["xp_samples"] = points
    return result


async def trial(args, native):
    with tempfile.TemporaryDirectory(prefix="calxforge-bench-") as directory:
        root = Path(directory)
        with socket.socket() as sock:
            sock.bind(("127.0.0.1", 0))
            port = sock.getsockname()[1]
            command = prepare(args, root, native, port)
        async with launch(command, root) as server:
            console = Console(server, args)
            try:
                await console.expect(r'Done \(.*\)! For help', 240)
                clients = [sys.executable, str(CLIENT.resolve()), "--port", str(port), "--swing",
                           "--data", str(root / "neoforge-data" if native else args.dist / "neoforge-data")]
                if args.client_cpus:
                    clients = ["taskset", "-c", ",".join(map(str, args.client_cpus)), *clients]
                if args.use_item:
                    clients.append("--use")
                async with AsyncExitStack() as stack:
                    # Several readers keep up with broadcasts while a busy server sprints.
                    groups = []
                    for i in range(args.client_processes):
                        start = args.players * i // args.client_processes
                        end = args.players * (i + 1) // args.client_processes
                        cmd = [*clients, "--offset", str(start), "--players", str(end - start)]
                        groups.append(await stack.enter_async_context(launch(cmd, root)))
                    for group in groups:
                        ready = await asyncio.wait_for(group.stdout.readline(), 130)
                        if ready.strip() != b"READY":
                            raise RuntimeError(f"Clients did not join: {ready!r}")
                        client = psutil.Process(group.pid)
                        if client.cpu_affinity() != (args.client_cpus or sorted(os.sched_getaffinity(0))):
                            raise RuntimeError("Client CPU affinity differs from the requested set")
                        console.clients.append(client)
                    console.client_groups = groups
                    login = await console.activity()
                    await setup(console, args, native)
                    warm = await console.wait_for_views()
                    result = await measure(console, args, native)
                    result["login_activity"] = login["counters"]
                    result["setup_activity"] = warm["counters"] - login["counters"]
                    result["initial_views"] = warm["views"]
                    for group in groups:
                        if group.returncode is not None:
                            raise RuntimeError(f"Clients disconnected: {await group.stdout.read()!r}")
                        group.terminate()
                    activity = Counter()
                    for group in groups:
                        output, _ = await asyncio.wait_for(group.communicate(), 10)
                        if group.returncode or not output.startswith(b"SUMMARY "):
                            raise RuntimeError(f"Clients failed: {output!r}")
                        activity.update(json.loads(output.removeprefix(b"SUMMARY ")))
                    result["clients"] = dict(activity)
                await console.stop()
                if native and not console.worker_stopped:
                    raise RuntimeError("Missing confirmation of zero worker ticks and chunks")
                return result
            except BaseException:
                print(*console.tail, sep="\n", file=sys.stderr)
                raise


def sample_medians(rows):
    return {key: statistics.median(row[key] for row in rows)
            for key, value in rows[0].items() if isinstance(value, (float, int)) and all(key in row for row in rows)}


async def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--dist", type=Path, required=True)
    parser.add_argument("--neoforge", type=Path, required=True)
    parser.add_argument("--players", type=int, help="default: 32 with --factory, otherwise 16")
    parser.add_argument("--client-processes", type=int, default=1, help="processes sharing the protocol clients")
    parser.add_argument("--client-cpus", type=client_cpus, help="separate logical CPUs, e.g. 12,13,14,15")
    parser.add_argument("--groups", type=int, default=1, help="player groups spaced 256 blocks apart")
    parser.add_argument("--ticks", type=int, default=10000)
    parser.add_argument("--sprints", type=int, default=3)
    parser.add_argument("--runs", type=int, default=2, help="pairs of fresh processes, alternating order")
    parser.add_argument("--use-item", help="exercise an XP storage item with 100 XP per player")
    parser.add_argument("--factory", type=Path, metavar="PATH",
                        help="normal-world JSON: chains (1–16), setup (relative setblock/fill commands), "
                             "output (relative container position), expect (final block predicate)")
    control = parser.add_mutually_exclusive_group()
    control.add_argument("--flush-control", action="store_true",
                         help="with --factory, repeat the live window after a measured save-all flush")
    control.add_argument("--steady-control", action="store_true",
                         help="with --factory, repeat the live window after 30 more seconds at 20 TPS")
    parser.add_argument("--rescue-interval-ticks", type=int,
                        help="Calcite crash recovery journal interval, 1–1200 ticks (server default 5)")
    parser.add_argument("--machine", help="block with initial NBT for each sprint")
    parser.add_argument("--feeder", help="hopper with its input inventory")
    parser.add_argument("--expect-machine", help="block predicate matching the completed output")
    parser.add_argument("--meter", help="numeric block data path measuring work during live ticks")
    parser.add_argument("--per-tick", type=int, help="expected signed change of that value per tick")
    args = parser.parse_args()
    if (args.flush_control or args.steady_control) and not args.factory:
        parser.error("--flush-control and --steady-control require --factory")
    if args.rescue_interval_ticks is not None and not 1 <= args.rescue_interval_ticks <= 1200:
        parser.error("--rescue-interval-ticks must be between 1 and 1200")
    if args.players is None:
        args.players = 32 if args.factory else 16
    if not 1 <= args.client_processes <= args.players:
        parser.error("Choose between one client process and one per player")
    if args.factory:
        try:
            args.factory = factory_config(args.factory)
        except (ValueError, OSError) as error:
            parser.error(f"Invalid --factory: {error}")
    args.dist = args.dist.resolve()
    args.neoforge = args.neoforge.resolve()
    if digest(args.dist / "run.py") != digest(Path(__file__).with_name("run.py")):
        parser.error("Rebuild the distribution with the matching JVM launcher")
    if min(args.runs, args.sprints, args.players) < 1 or args.ticks < 100:
        parser.error("Use positive counts and at least 100 ticks")
    if not 1 <= args.groups <= args.players:
        parser.error("Use between one group and one group per player")
    if args.use_item and not re.fullmatch(r"[a-z0-9_.-]+:[a-z0-9_./-]+", args.use_item):
        parser.error("Expected a namespaced item ID")
    machine = (args.machine, args.feeder, args.expect_machine)
    if any(value is not None for value in (*machine, args.meter, args.per_tick)):
        if args.factory:
            parser.error("Choose either --factory or the single-machine options")
        if not all(value and value.isprintable() for value in machine) or not args.per_tick or not (
                args.meter and re.fullmatch(r"[a-zA-Z0-9_]+(?:\.[a-zA-Z0-9_]+)*", args.meter)):
            parser.error("Supply --machine, --feeder, --expect-machine, --meter and nonzero --per-tick together")
    jars = {jar.name: digest(jar) for jar in (args.neoforge / "mods").iterdir()
            if jar.suffix.lower() == ".jar"}
    sealed = json.loads((args.dist / "pack.json").read_text()).get("native", {})
    if not sealed.pop("calxforge-export.jar", None) or jars != sealed:
        parser.error("Expected a native distribution built with these NeoForge mods")
    results = {"stock": [], "native": []}
    for run in range(args.runs):
        for name in (["native", "stock"] if run % 2 else ["stock", "native"]):
            print(f"Pair {run+1}: {name}", flush=True, file=sys.stderr)
            result = await trial(args, name == "native")
            results[name].append(result)
            print(json.dumps(result), flush=True, file=sys.stderr)
            if args.factory:
                expected = results["stock"][0]["sprints"][0]["production"]
                batches = [row["production"] for row in result["sprints"]]
                batches.append(result["live_batch_production"])
                if any(quantity != expected for quantity in batches):
                    raise RuntimeError(f"Expected {expected} items per factory batch, got {batches}")
    medians = {}
    for name, trials in results.items():
        samples = [sample for trial in trials for sample in trial["sprints"]]
        medians[name] = {}
        phases = ["realtime"]
        if args.flush_control:
            phases.extend(["flush", "after_flush"])
        if args.steady_control:
            phases.extend(["between", "steady", "post_sprint"])
        medians[name]["sprints"] = sample_medians(samples)
        for phase in phases:
            rows = [trial[phase] for trial in trials]
            medians[name][phase] = sample_medians(rows)
    print(json.dumps(dict(arguments=vars(args), jars=jars, jvm=native_jvm(), cpus=sorted(os.sched_getaffinity(0)),
                          medians=medians, trials=results), indent=2, default=str))


if __name__ == "__main__":
    signal.signal(signal.SIGTERM, signal.default_int_handler)
    asyncio.run(main())
