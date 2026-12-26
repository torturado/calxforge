#!/usr/bin/env python3
import argparse
import json
from pathlib import Path
import shutil


DATA = Path("neoforge-data")


def varint(n):
    out = bytearray()
    while n >= 128:
        out.append((n & 0x7F) | 0x80)
        n >>= 7
    out.append(n)
    return bytes(out)


def write_frozen_order(registries):
    # The start packet and every snapshot must describe the same ordered set.
    # DumperMod flattens names for disk, so two distinct IDs can collide.
    start = bytearray(varint(len(registries)))
    filenames = []
    for registry in registries:
        raw = registry.encode("utf-8")
        prefix = varint(len(raw)) + raw
        start.extend(prefix)
        filename = registry.replace(":", "_").replace("/", "_") + ".bin"
        with (DATA / "frozen_registries" / filename).open("rb") as stream:
            if stream.read(len(prefix)) != prefix or not stream.read(1):
                raise ValueError(f"Invalid frozen registry snapshot for {registry} in {filename}")
        filenames.append(filename)
    if len(set(filenames)) != len(filenames):
        raise ValueError("Duplicate frozen registry filename")
    if start != (DATA / "frozen_registry_sync_start.bin").read_bytes():
        raise ValueError("Frozen registry order differs from the sync start payload")
    (DATA / "frozen_order.txt").write_text("".join(f"{name}\n" for name in filenames))


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--runtime", action="store_true", help="Build without the native JEI plugin")
    args = parser.parse_args()
    dump_path = DATA / "dump.json"
    dump = json.loads(dump_path.read_text())
    for name in ("server_channels", "initial_register", "c_register", "configs", "dynamic_registries", "feature_flags",
                 "known_registry_data_maps", "extensible_enum_data"):
        if not (DATA / f"{name}.bin").stat().st_size:
            raise ValueError(f"Empty NeoForge payload for {name}")
    write_frozen_order(dump["frozen_registries"])

    if not args.runtime:
        recipes = DATA / "recipe_content.bin"
        size = recipes.stat().st_size
        if not size:
            raise ValueError("Empty NeoForge recipe payload")
        shutil.copyfile(recipes, "plugins/jei/recipe_content.bin")
        Path("plugins/jei/recipe_data.calx").write_text(
            f'module recipe_data\n\npub const RECIPE_CONTENT: [u8; {size}] = embed("recipe_content.bin")\n'
        )
    dump_path.unlink()


if __name__ == "__main__":
    main()
