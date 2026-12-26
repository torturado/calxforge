#!/usr/bin/env python3
"""Supervise the private NeoForge runtime and the public Calcite server."""
import hashlib
import json
import os
from pathlib import Path
import signal
import subprocess
import sys
import tempfile
import time


ROOT = Path(__file__).resolve().parent
NEOFORGE = ROOT / "neoforge"
ARGS = "libraries/net/neoforged/neoforge/26.4.1.5-beta/unix_args.txt"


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


def run(socket):
    java = subprocess.Popen(
        ["java", "-Xmx2G", "-Dcalxforge.runtime=true", f"-Dcalxforge.socket={socket}", f"@{ARGS}", "nogui"],
        cwd=NEOFORGE, stdin=subprocess.PIPE, start_new_session=True,
    )
    try:
        deadline = time.monotonic() + 240
        while not socket.is_socket():
            if java.poll() is not None or time.monotonic() > deadline:
                raise SystemExit("NeoForge failed to start. Check neoforge/logs/latest.log")
            time.sleep(0.1)
        calcite = subprocess.Popen(
            [ROOT / "calcite"], cwd=ROOT, env={**os.environ, "CALXFORGE_SOCKET": str(socket)},
        )
        try:
            while calcite.poll() is None:
                if java.poll() is not None:
                    raise SystemExit("NeoForge stopped unexpectedly. Stopping Calcite.")
                time.sleep(0.2)
            return calcite.returncode
        finally:
            stop(calcite)
    finally:
        stop(java)


def main():
    manifest = ROOT / "pack.json"
    if sys.argv[1:] == ["--seal"]:
        with manifest.open("x") as stream:
            json.dump(pack(), stream, indent=2)
        return 0
    if len(sys.argv) != 1:
        raise SystemExit("Usage: python3 run.py")
    if pack() != json.loads(manifest.read_text()):
        raise SystemExit("NeoForge JARs changed. Rebuild the pack before starting Calcite.")
    signal.signal(signal.SIGTERM, signal.default_int_handler)
    with tempfile.TemporaryDirectory(prefix="calxforge-") as directory:
        try:
            return run(Path(directory) / "bridge.sock")
        except KeyboardInterrupt:
            return 130


if __name__ == "__main__":
    sys.exit(main())
