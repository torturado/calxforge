#!/usr/bin/env python3
"""Supervise the private NeoForge runtime and the public Calcite server."""
import hashlib
import json
import os
from pathlib import Path
import signal
import socket
import subprocess
import sys
import tempfile
import time


ROOT = Path(__file__).resolve().parent
NEOFORGE = ROOT / "neoforge"
ARGS = "libraries/net/neoforged/neoforge/26.4.1.5-beta/unix_args.txt"


def native_jvm():
    flags = ["-Xms64M", "-Xmx2G"]
    collector = os.environ.get("CALXFORGE_GC", "serial")
    if collector == "serial":
        flags.append("-XX:+UseSerialGC")
    elif collector != "default":
        raise SystemExit("CALXFORGE_GC must be serial or default")
    return flags


def pack():
    hashes = {}
    for jar in sorted((NEOFORGE / "mods").iterdir()):
        if jar.suffix.lower() == ".jar":
            with jar.open("rb") as stream:
                hashes[jar.name] = hashlib.file_digest(stream, "sha256").hexdigest()
    return hashes


def stop(process):
    if process.poll() is None and process.stdin is not None:
        try:
            process.communicate(b"stop\n", timeout=30)
        except subprocess.TimeoutExpired:
            pass
    if process.poll() is None:
        process.terminate()
        try:
            process.wait(timeout=45)
        except subprocess.TimeoutExpired:
            process.kill()
            process.wait()


def stop_worker(java, endpoint):
    try:
        with socket.socket(socket.AF_UNIX) as channel:
            channel.settimeout(5)
            channel.connect(str(endpoint))
            channel.sendall(bytes(4))
            if channel.recv(1) != b"\x01" or channel.recv(1):
                raise SystemExit("Native mod worker rejected shutdown")
        if java.wait(timeout=45) != 0:
            raise SystemExit("Native mod worker failed during shutdown")
    except (OSError, subprocess.TimeoutExpired) as error:
        raise SystemExit(f"Cannot stop native mod worker: {error}") from error


def run(endpoint, native):
    flags = native_jvm() if native else ["-Xmx2G"]
    flags.extend(["-Dcalxforge.runtime=true", f"-Dcalxforge.socket={endpoint}"])
    args = [f"@{ARGS}", "nogui"]
    env = {**os.environ, "CALXFORGE_SOCKET": str(endpoint)}
    env.pop("CALXFORGE_NATIVE", None)
    if native:
        flags.append("-Dcalxforge.native=true")
        # Some mods persist player data under the level path. Keep that
        # metadata separate from Calcite's chunks across worker restarts.
        args.extend(["--world", "worker-data"])
        env["CALXFORGE_NATIVE"] = "1"
    java = subprocess.Popen(
        ["java", *flags, *args], cwd=NEOFORGE,
        stdin=subprocess.DEVNULL if native else subprocess.PIPE, start_new_session=True,
    )
    try:
        deadline = time.monotonic() + 240
        while not endpoint.is_socket():
            if java.poll() is not None or time.monotonic() > deadline:
                raise SystemExit("NeoForge failed to start. Check neoforge/logs/latest.log")
            time.sleep(0.1)
        calcite = subprocess.Popen([ROOT / "calcite"], cwd=ROOT, env=env)
        try:
            while calcite.poll() is None:
                if java.poll() is not None:
                    raise SystemExit("NeoForge stopped unexpectedly. Stopping Calcite.")
                time.sleep(0.2)
        finally:
            stop(calcite)
            if native:
                if java.poll() is not None:
                    raise SystemExit("Native mod worker exited before shutdown")
                stop_worker(java, endpoint)
        return calcite.returncode
    finally:
        stop(java)


def main():
    manifest = ROOT / "pack.json"
    if sys.argv[1:] in (["--seal"], ["--seal", "runtime"], ["--seal", "native"]):
        jars = pack()
        with manifest.open("x") as stream:
            json.dump({"native": jars} if sys.argv[-1] == "native" else jars, stream, indent=2)
        return 0
    if len(sys.argv) != 1:
        raise SystemExit("Usage: python3 run.py")
    sealed = json.loads(manifest.read_text())
    native = "native" in sealed
    if pack() != (sealed["native"] if native else sealed):
        raise SystemExit("NeoForge JARs changed. Rebuild the pack before starting Calcite.")
    signal.signal(signal.SIGTERM, signal.default_int_handler)
    with tempfile.TemporaryDirectory(prefix="calxforge-") as directory:
        try:
            return run(Path(directory) / "bridge.sock", native)
        except KeyboardInterrupt:
            return 130


if __name__ == "__main__":
    sys.exit(main())
