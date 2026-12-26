#!/usr/bin/env python3
"""Loopback-only Minecraft 26.4.1 load clients for offline NeoForge benchmarks."""
import argparse
import asyncio
from collections import Counter
from dataclasses import asdict, dataclass
import hashlib
from io import BytesIO
import json
from pathlib import Path
import signal
import struct
import sys
import time
import uuid
import zlib

from build_neoforge_data import varint


HOST = "127.0.0.1"
PROTOCOL = 779
MAX_PACKET = 8 * 1024 * 1024
VIEW_DISTANCE = 6

# ChunkTrackingView.isWithinDistance includes two neighboring chunks on
# each axis. A late packet from a previous location can lie outside this set.
VIEW_OFFSETS = {
    (x, z)
    for x in range(-VIEW_DISTANCE - 1, VIEW_DISTANCE + 2)
    for z in range(-VIEW_DISTANCE - 1, VIEW_DISTANCE + 2)
    if max(0, abs(x) - 2) ** 2 + max(0, abs(z) - 2) ** 2 < VIEW_DISTANCE ** 2
}


def view_signature(offsets: set[tuple[int, int]]) -> str:
    digest = hashlib.sha256(json.dumps(sorted(offsets)).encode()).hexdigest()[:16]
    return f"{len(offsets)}:{digest}"


def string(value: str) -> bytes:
    data = value.encode()
    return varint(len(data)) + data


def number(stream: BytesIO) -> int:
    result = 0
    for shift in range(0, 35, 7):
        byte = stream.read(1)
        if not byte:
            raise ValueError("truncated VarInt")
        result |= (byte[0] & 127) << shift
        if byte[0] < 128:
            return result
    raise ValueError("invalid VarInt")


def read_string(stream: BytesIO) -> str:
    size = number(stream)
    data = stream.read(size)
    if len(data) != size:
        raise ValueError("truncated string")
    return data.decode()


def common_channels(query: bytes) -> bytes:
    # c_register.bin describes the server's listeners. The client's list needs
    # the optional play channels that accept clientbound or bidirectional data.
    stream = BytesIO(query)
    channels = []
    for _ in range(number(stream)):
        protocol = number(stream)
        for _ in range(number(stream)):
            name = read_string(stream)
            read_string(stream)  # version
            flow = number(stream) if number(stream) else None
            optional = number(stream)
            if protocol == 1 and optional and flow in (None, 1):
                channels.append(string(name))
    if stream.read():
        raise ValueError("invalid server_channels.bin")
    return varint(1) + string("play") + varint(len(channels)) + b"".join(channels)


def data_maps(stream: BytesIO) -> bytes:
    # KnownRegistryDataMapsReplyPayload omits each map's mandatorySync flag.
    count = number(stream)
    reply = bytearray(varint(count))
    for _ in range(count):
        reply.extend(string(read_string(stream)))
        maps = number(stream)
        reply.extend(varint(maps))
        for _ in range(maps):
            reply.extend(string(read_string(stream)))
            number(stream)
    if stream.read():
        raise ValueError("invalid known_registry_data_maps.bin")
    return bytes(reply)


def configuration_replies(data: Path) -> dict[str, bytes]:
    query = (data / "server_channels.bin").read_bytes()
    maps = data_maps(BytesIO((data / "known_registry_data_maps.bin").read_bytes()))
    return {
        "neoforge:register": string("neoforge:register") + query,
        "neoforge:frozen_registry_sync_completed": string("neoforge:frozen_registry_sync_completed"),
        "c:version": string("c:version") + b"\x01\x01",
        "c:register": string("c:register") + common_channels(query),
        "neoforge:known_registry_data_maps": string("neoforge:known_registry_data_maps_reply") + maps,
        "neoforge:extensible_enum_data": string("neoforge:extensible_enum_ack"),
        "neoforge:feature_flags": string("neoforge:feature_flags_ack"),
    }


@dataclass
class Activity:
    players: int
    ready: int = 0
    chunks: int = 0
    forgotten: int = 0
    resends: int = 0
    batches: int = 0
    teleports: int = 0
    keepalives: int = 0
    movements: int = 0
    swings: int = 0
    uses: int = 0


class Client:
    def __init__(self, index: int, stats: Activity):
        self.name = f"Bench{index:03d}"
        self.stats = stats
        self.chunks: set[tuple[int, int]] = set()
        self.threshold = -1
        self.ready = False
        self.position = (0.0, 0.0, 0.0)
        self.yaw = self.pitch = 0.0
        self.sequence = 0
        self.writer: asyncio.StreamWriter
        self.reader: asyncio.StreamReader
        self.buffer = b""
        self.offset = 0

    def send(self, packet: int, body: bytes = b"") -> None:
        payload = varint(packet) + body
        if self.threshold >= 0:
            if len(payload) >= self.threshold:
                payload = varint(len(payload)) + zlib.compress(payload)
            else:
                payload = b"\0" + payload
        self.writer.write(varint(len(payload)) + payload)

    async def receive(self) -> tuple[int, BytesIO]:
        # A sprint can deliver thousands of small packets per socket read.
        # Only wait on the transport when the buffered frame is incomplete.
        start = self.offset
        size = 0
        for shift in (0, 7, 14):
            if start == len(self.buffer):
                await self.writer.drain()
                async with asyncio.timeout(45):
                    self.buffer = await self.reader.read(65536)
                if not self.buffer:
                    raise EOFError("connection closed before frame header")
                start = 0
            byte = self.buffer[start]
            start += 1
            size |= (byte & 127) << shift
            if byte < 128:
                break
        else:
            raise ValueError("invalid frame length")
        end = start + size
        if end > len(self.buffer):
            async with asyncio.timeout(45):
                rest = await self.reader.readexactly(end - len(self.buffer))
            stream = BytesIO(self.buffer[start:] + rest)
            self.offset = len(self.buffer)
        else:
            stream = BytesIO(self.buffer[start:end])
            self.offset = end
        if self.threshold >= 0:
            expected = number(stream)
            if expected:
                if expected > MAX_PACKET:
                    raise ValueError("oversized compressed packet")
                decoder = zlib.decompressobj()
                body = decoder.decompress(stream.read(), expected + 1)
                if len(body) != expected or not decoder.eof or decoder.unused_data:
                    raise ValueError("invalid compressed packet")
                stream = BytesIO(body)
        return number(stream), stream

    async def login(self, port: int) -> None:
        self.send(0, varint(PROTOCOL) + string(HOST) + struct.pack(">HB", port, 2))
        digest = hashlib.md5(f"OfflinePlayer:{self.name}".encode(), usedforsecurity=False)
        self.send(0, string(self.name) + uuid.UUID(bytes=digest.digest(), version=3).bytes)
        threshold = -1
        while True:
            packet, body = await self.receive()
            if packet == 0:
                raise ValueError(f"login refused: {read_string(body)}")
            if packet == 1:
                raise ValueError("expected an offline server")
            if packet == 2:
                # Protocol 779 defers compression until LoginAcknowledged.
                options = body.read()[-1]
                if options & 1 or (options & 2 and threshold < 0):
                    raise ValueError("invalid offline login options")
                self.send(3)
                if options & 2:
                    self.threshold = threshold
                return
            if packet == 3:
                threshold = number(body)
            elif packet == 4:
                self.send(2, varint(number(body)) + b"\0")
            else:
                raise ValueError(f"unexpected login packet {packet}")

    async def configure(self, replies: dict[str, bytes], initial: bytes) -> None:
        self.send(0, string("en_us") + bytes((32, 0, 1, 127, 1, 0, 1, 0)))
        self.send(2, string("minecraft:register") + initial)
        pending = set(replies) | {"neoforge:network", "neoforge:frozen_registry_sync_start"}
        registries = set()
        while True:
            packet, body = await self.receive()
            if packet == 1:
                channel = read_string(body)
                pending.discard(channel)
                if channel == "neoforge:frozen_registry_sync_start":
                    registries = {read_string(body) for _ in range(number(body))}
                elif channel == "neoforge:frozen_registry":
                    registry = read_string(body)
                    if registry not in registries:
                        raise ValueError(f"unexpected frozen registry: {registry}")
                    registries.remove(registry)
                elif channel == "neoforge:frozen_registry_sync_completed" and registries:
                    raise ValueError(f"missing frozen registries: {sorted(registries)}")
                elif channel == "neoforge:modded_network_setup_failed":
                    raise ValueError(f"NeoForge negotiation failed: {body.read(512)!r}")
                elif channel in replies:
                    self.send(2, replies[channel])
            elif packet == 2:
                raise ValueError(f"configuration disconnect: {body.read(512)!r}")
            elif packet == 3:
                if pending:
                    raise ValueError(f"incomplete NeoForge negotiation: {sorted(pending)}")
                self.send(3)
                return
            elif packet == 4:
                self.send(4, body.read())
                self.stats.keepalives += 1
            elif packet == 5:
                self.send(5, body.read())
            elif packet == 15:
                self.send(7, b"\0")  # Request full registry data.

    def teleport(self, body: BytesIO) -> bytes:
        token = number(body)
        x, y, z, yaw, pitch, flags = struct.unpack(">ddd24xffI", body.read())
        old_x, old_y, old_z = self.position
        self.position = (
            x + (old_x if flags & 1 else 0),
            y + (old_y if flags & 2 else 0),
            z + (old_z if flags & 4 else 0),
        )
        self.yaw = yaw + (self.yaw if flags & 8 else 0)
        self.pitch = pitch + (self.pitch if flags & 16 else 0)
        return varint(token) + struct.pack(">dddff", *self.position, self.yaw, self.pitch)

    async def play(self) -> None:
        joined = loaded = placed = False
        pending = []
        batch = None
        received = 0
        while True:
            # Buffered reads can complete synchronously for an entire sprint.
            # Let the 20 Hz input task and activity snapshots run between batches.
            if received == 128:
                await asyncio.sleep(0)
                received = 0
            packet, body = await self.receive()
            received += 1
            if packet == 51:  # login
                joined = True
            elif packet == 74:  # player_position
                pending.append(self.teleport(body))
            elif packet == 13:  # chunk_batch_start
                batch = 0
            elif packet == 39:  # forget_level_chunk uses a packed ChunkPos
                z, x = struct.unpack(">ii", body.read(8))
                self.chunks.discard((x, z))
                self.stats.forgotten += 1
            elif packet == 47:  # level_chunk_with_light
                pos = struct.unpack(">ii", body.read(8))
                if pos in self.chunks:
                    self.stats.resends += 1
                self.chunks.add(pos)
                if batch is not None:
                    batch += 1
                self.stats.chunks += 1
            elif packet == 12:  # chunk_batch_finished
                if batch != number(body):
                    raise ValueError("chunk batch size mismatch")
                loaded |= batch > 0
                batch = None
                self.send(11, struct.pack(">f", 25.0))
                self.stats.batches += 1
            elif packet == 46:
                self.send(28, body.read())
                self.stats.keepalives += 1
            elif packet == 63:
                self.send(45, body.read())
            elif packet == 33:
                raise ValueError(f"play disconnect: {body.read(512)!r}")
            elif packet in (70, 121):
                raise ValueError("player died or left play")

            # Wait for the first batch so stock has reset the spawn position.
            if loaded and pending:
                for reply in pending:
                    self.send(0, reply)
                    self.stats.teleports += 1
                pending.clear()
                placed = True
            if joined and placed and not self.ready:
                self.send(44)  # player_loaded
                await self.writer.drain()
                self.ready = True
                self.stats.ready += 1

    def tick(self, swing: bool) -> None:
        self.yaw = (self.yaw + 3.0) % 360
        self.send(32, struct.pack(">ffB", self.yaw, self.pitch, 1))  # move_player_rot
        self.stats.movements += 1
        if swing:
            self.send(46)  # punch
            self.stats.swings += 1
        self.send(13)  # client_tick_end

    def use(self) -> None:
        self.sequence += 1
        self.send(43, bytes([32 if self.sequence % 2 else 0]))  # Alternate sneak and normal use.
        self.send(67, varint(0) + varint(self.sequence) + struct.pack(">ff", self.yaw, self.pitch))
        self.stats.uses += 1

    async def run(self, port: int, replies: dict[str, bytes], initial: bytes) -> None:
        try:
            self.reader, self.writer = await asyncio.open_connection(HOST, port)
            try:
                await self.login(port)
                await self.configure(replies, initial)
                await self.play()
            finally:
                self.writer.close()
        except TimeoutError:
            raise RuntimeError(f"{self.name}: timed out receiving a packet") from None
        except Exception as error:
            raise RuntimeError(f"{self.name}: {error}") from error


async def benchmark(args: argparse.Namespace, stats: Activity) -> None:
    stop = asyncio.Event()
    loop = asyncio.get_running_loop()
    for sig in (signal.SIGTERM, signal.SIGINT):
        loop.add_signal_handler(sig, stop.set)
    replies = configuration_replies(args.data)
    initial = (args.data / "initial_register.bin").read_bytes()
    clients = [Client(args.offset + index + 1, stats) for index in range(stats.players)]

    def report_activity():
        # Compare actual coordinates relative to each player's chunk. Equal
        # counts alone can hide a hole in the view or a stale spawn chunk.
        views = {}
        for client in clients:
            cx, cz = int(client.position[0] // 16), int(client.position[2] // 16)
            layout = {(x - cx, z - cz) for x, z in client.chunks}
            tracked = layout & VIEW_OFFSETS
            shapes = views.setdefault(f"{cx},{cz}", Counter())
            shapes[f"{view_signature(tracked)}:{len(layout) - len(tracked)}"] += 1
        print("ACTIVITY", json.dumps(dict(counters=asdict(stats), views=views, time=time.monotonic())), flush=True)

    loop.add_signal_handler(signal.SIGUSR1, report_activity)
    async with asyncio.TaskGroup() as group:
        tasks = [group.create_task(client.run(args.port, replies, initial)) for client in clients]
        deadline = loop.time() + args.timeout
        while stats.ready < stats.players and not stop.is_set():
            if loop.time() >= deadline:
                raise RuntimeError(f"startup timed out: {stats.ready}/{stats.players} ready")
            await asyncio.sleep(0.01)
        if not stop.is_set():
            print("READY", flush=True)
        tick = 0
        next_tick = loop.time()
        while not stop.is_set():
            tick += 1
            for client in clients:
                if args.use and tick % 40 == 0:
                    client.use()
                client.tick(args.swing and tick % 20 == 0)
            next_tick = max(next_tick + 0.05, loop.time())
            await asyncio.sleep(next_tick - loop.time())
        for task in tasks:
            task.cancel()


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--port", type=int, required=True)
    parser.add_argument("--players", type=int, required=True)
    parser.add_argument("--offset", type=int, default=0, help="number of clients in preceding processes")
    parser.add_argument("--data", type=Path, required=True, help="neoforge-data directory")
    parser.add_argument("--timeout", type=int, default=120, help="startup timeout in seconds")
    parser.add_argument("--swing", action="store_true", help="punch once per second")
    parser.add_argument("--use", action="store_true", help="use the held item every two seconds")
    args = parser.parse_args()
    if not 1 <= args.port <= 65535 or args.players < 1 or args.timeout < 1 or args.offset < 0:
        parser.error("expected a valid port, positive players and timeout, and a nonnegative offset")
    stats = Activity(args.players)
    try:
        asyncio.run(benchmark(args, stats))
    except ExceptionGroup as errors:
        print(errors.exceptions[0], file=sys.stderr)
        return 1
    except (OSError, ValueError) as error:
        print(error, file=sys.stderr)
        return 1
    finally:
        print("SUMMARY", json.dumps(asdict(stats)), flush=True)
    return 0


if __name__ == "__main__":
    sys.exit(main())
