#!/usr/bin/env python3
"""Compare fresh NeoForge and native Calcite servers with real loopback clients on Linux."""
import argparse
import asyncio
from collections import deque
from contextlib import asynccontextmanager, contextmanager
import hashlib
import json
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

from run import ARGS, native_jvm

CLIENT = Path(__file__).with_name("bench_clients.py")
SPRINT = r"Sprint completed with (\d+) ticks per second, or ([\d.]+) ms per tick"
PERCENTILES = r"P50: ([\d.]+)ms P95: ([\d.]+)ms P99: ([\d.]+)ms\. Sample: 100"
WORKER = "CalxForge worker stopped with 0 ticks and 0 loaded chunks"


def digest(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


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
        (root / "calcite.properties").write_text(
            "auto-update=off\nheartbeat=false\nprofile-upload=false\npending-connections-per-address=0\n")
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
    (root / "server.properties").write_text(
        f"server-port={port}\nserver-ip=127.0.0.1\nwhite-list=false\nonline-mode=false\n"
        f"enforce-secure-profile=false\nmax-players={args.players}\nlevel-seed=12345\n"
        "level-type=minecraft:flat\ngamemode=creative\ndifficulty=peaceful\n"
        f"generator-settings={flat}\ngenerate-structures=false\n"
        "view-distance=6\nsimulation-distance=6\nuse-native-transport=false\n"
        "spawn-protection=0\npause-when-empty-seconds=-1\n")
    return command


class Console:
    def __init__(self, process):
        self.process = process
        self.tail = deque(maxlen=12)
        self.worker_stopped = False

    def send(self, command):
        self.process.stdin.write((command + "\n").encode())

    async def expect(self, pattern, timeout=20):
        async with asyncio.timeout(timeout):
            while line := await self.process.stdout.readline():
                text = line.decode(errors="replace").strip()
                self.tail.append(text[:500])
                if WORKER in text:
                    self.worker_stopped = True
                if any(error in text for error in ("Calcite event failed", "lost connection:",
                                                   " failed for Bench", "Machine tick failed",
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
            process.terminate()
            try:
                await asyncio.wait_for(process.communicate(), 65)
            except TimeoutError:
                for child in psutil.Process(process.pid).children(recursive=True):
                    child.kill()
                process.kill()
                await process.wait()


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


async def setup(console, args):
    console.send("gamerule minecraft:spawn_mobs false")
    await console.expect("spawn_mobs .*false")
    if args.groups == 1:
        console.send("tp @a -4.5 -60 -4.5")
        await console.expect("Teleported ")
    else:
        for index in range(args.players):
            x = 256 * (index % args.groups) - 4.5
            console.send(f"tp Bench{index + 1:03d} {x} -60 -4.5")
            await console.expect("Teleported ")
    console.send("forceload add 0 0 31 31")
    await console.expect("Marked 4 chunks")
    console.send("fill 0 -60 0 31 -60 31 minecraft:hopper")
    await console.expect("filled 1024 block")
    for x in range(0, 32, 4):
        for z in range(0, 32, 4):
            console.send(f"summon armor_stand {x}.5 -55 {z}.5")
            await console.expect("Summoned new Armor Stand")
    console.send("setblock -1 -60 0 minecraft:redstone_block")
    console.send("setblock -2 -60 0 minecraft:redstone_wire")
    console.send("execute if block -2 -60 0 minecraft:redstone_wire[power=15] run say circuit_on")
    await console.expect("circuit_on")
    if args.use_item:
        console.send("experience add @a 100 points")
        console.send(f"give @a {args.use_item}")
        await console.expect(r"Gave 1 \[")
    await arm_machine(console, args)
    console.send(f"tick sprint {args.ticks}")
    await console.expect(SPRINT, 240)
    await check_machine(console, args)
    console.send("execute if entity @e[type=armor_stand,y=-60,dy=2,x=0,dx=31,z=0,dz=31]")
    await console.expect(r"Test passed\. Count: 64\b")
    console.send("setblock -1 -60 0 minecraft:air")
    console.send("execute if block -2 -60 0 minecraft:redstone_wire[power=0] run say circuit_off")
    await console.expect("circuit_off")


def snapshot(server):
    processes = [server, *server.children(recursive=True)]
    cpu = 0.0
    rss = pss = swap = 0
    for process in processes:
        times = process.cpu_times()
        cpu += times.user + times.system
        memory = process.memory_full_info()
        rss += memory.rss
        pss += memory.pss
        swap += memory.swap
    return {p.pid for p in processes}, cpu, rss / 2**20, pss / 2**20, swap / 2**20


@contextmanager
def resources(server):
    sample = {}
    ids, cpu, rss, pss, swap = snapshot(server)
    host = psutil.cpu_times()
    start = time.monotonic()
    yield sample
    elapsed = time.monotonic() - start
    end_host = psutil.cpu_times()
    current, end_cpu, end_rss, end_pss, end_swap = snapshot(server)
    if current != ids:
        raise RuntimeError("Server process tree changed during measurement")
    busy = end_host.user + end_host.system - host.user - host.system
    sample.update(wall_s=elapsed, cpu_s=end_cpu - cpu, host_busy_cores=busy / elapsed,
                  rss_mib=(rss + end_rss) / 2, pss_mib=(pss + end_pss) / 2,
                  swap_mib=(swap + end_swap) / 2)


async def read_progress(console, args):
    console.send("time query gametime")
    if args.machine:
        console.send(f"data get block -7 -60 -7 {args.meter}")
    clock = await console.expect(r"The game time is (\d+) tick")
    reading = None
    if args.machine:
        meter = await console.expect(r"-7, -60, -7 has the following block data: (-?\d+)L?\b")
        reading = int(meter[1])
    return int(clock[1]), reading


async def measure(console, args):
    server = psutil.Process(console.process.pid)
    samples = []
    for _ in range(args.sprints):
        await arm_machine(console, args)
        with resources(server) as sample:
            console.send(f"tick sprint {args.ticks}")
            report = await console.expect(SPRINT, 240)
        await check_machine(console, args)
        samples.append(dict(tps=int(report[1]), mspt=float(report[2]), **sample))
    # Keep the same machine running while clients interact at 20 TPS.
    await arm_machine(console, args)
    with resources(server) as realtime:
        start, before = await read_progress(console, args)
        await asyncio.sleep(6)
        end, after = await read_progress(console, args)
    ticks = end - start
    realtime.update(ticks=ticks, tps=ticks / realtime["wall_s"])
    if ticks < 116 or ticks > 124:
        raise RuntimeError(f"Expected six seconds at 20 TPS, got {realtime}")
    if args.machine:
        realtime.update(meter_start=before, meter_end=after)
        if abs(after - before - ticks * args.per_tick) > 2 * abs(args.per_tick):
            raise RuntimeError(f"Machine did not keep up with game time: {realtime}")
    console.send("tick query")
    live = await console.expect(PERCENTILES)
    console.send("list")
    await console.expect(f"There are {args.players} of a max of ")
    realtime.update(zip(("p50_mspt", "p95_mspt", "p99_mspt"), map(float, live.groups())))
    result = dict(sprints=samples, realtime=realtime)
    if args.machine:
        # Finish this batch outside the real-time sample and verify the same output.
        console.send(f"tick sprint {args.ticks}")
        await console.expect(SPRINT, 240)
        await check_machine(console, args)
        result["verified_batches"] = args.sprints + 2
    if args.use_item:
        # Check the observable effect of alternating use on an XP storage item.
        points = []
        for _ in range(6):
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
            console = Console(server)
            try:
                await console.expect(r'Done \(.*\)! For help', 240)
                clients = [sys.executable, str(CLIENT.resolve()), "--port", str(port),
                           "--data", str(root / "neoforge-data" if native else args.dist / "neoforge-data"),
                           "--players", str(args.players), "--swing"]
                if args.use_item:
                    clients.append("--use")
                async with launch(clients, root) as group:
                    ready = await asyncio.wait_for(group.stdout.readline(), 130)
                    if ready.strip() != b"READY":
                        raise RuntimeError(f"Clients did not join: {ready!r}")
                    await setup(console, args)
                    result = await measure(console, args)
                    if group.returncode is not None:
                        raise RuntimeError(f"Clients disconnected: {await group.stdout.read()!r}")
                    group.terminate()
                    output, _ = await asyncio.wait_for(group.communicate(), 10)
                    if group.returncode or not output.startswith(b"SUMMARY "):
                        raise RuntimeError(f"Clients failed: {output!r}")
                    result["clients"] = json.loads(output.removeprefix(b"SUMMARY "))
                await console.stop()
                if native and not console.worker_stopped:
                    raise RuntimeError("Missing confirmation of zero worker ticks and chunks")
                return result
            except BaseException:
                print(*console.tail, sep="\n", file=sys.stderr)
                raise


async def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--dist", type=Path, required=True)
    parser.add_argument("--neoforge", type=Path, required=True)
    parser.add_argument("--players", type=int, default=16)
    parser.add_argument("--groups", type=int, default=1, help="player groups spaced 256 blocks apart")
    parser.add_argument("--ticks", type=int, default=10000)
    parser.add_argument("--sprints", type=int, default=3)
    parser.add_argument("--runs", type=int, default=2, help="pairs of fresh processes, alternating order")
    parser.add_argument("--use-item", help="exercise an XP storage item with 100 XP per player")
    parser.add_argument("--machine", help="block with initial NBT for each sprint")
    parser.add_argument("--feeder", help="hopper with its input inventory")
    parser.add_argument("--expect-machine", help="block predicate matching the completed output")
    parser.add_argument("--meter", help="numeric block data path measuring work during live ticks")
    parser.add_argument("--per-tick", type=int, help="expected signed change of that value per tick")
    args = parser.parse_args()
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
    medians = {}
    for name, trials in results.items():
        samples = [sample for trial in trials for sample in trial["sprints"]]
        medians[name] = {}
        for phase, rows in [("sprints", samples), ("realtime", [trial["realtime"] for trial in trials])]:
            medians[name][phase] = {key: statistics.median(row[key] for row in rows) for key in rows[0]}
    print(json.dumps(dict(arguments=vars(args), jars=jars, jvm=native_jvm(), cpus=sorted(os.sched_getaffinity(0)),
                          medians=medians, trials=results), indent=2, default=str))


if __name__ == "__main__":
    signal.signal(signal.SIGTERM, signal.default_int_handler)
    asyncio.run(main())
