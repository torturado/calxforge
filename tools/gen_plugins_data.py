#!/usr/bin/env python3
"""Generate Calcite registry tables and data packs from a loaded NeoForge server."""
import argparse
from collections import defaultdict
import json
from pathlib import Path
import re
import shutil
import struct
import zipfile

from datapacks import extract_data, extract_runtime_recipes, extract_runtime_tags, extract_runtime_worldgen

# --- Unnamed (Network) NBT encoder matching Calcite's std.nbt.encode_any ---
def nbt_str(s):
    b = s.encode("utf-8")
    return struct.pack(">H", len(b)) + b

def encode_tag(val):
    if isinstance(val, tuple):
        kind, v = val
        if kind == "byte": return b"\x01" + struct.pack(">b", v)
        if kind == "int": return b"\x03" + struct.pack(">i", v)
        if kind == "float": return b"\x05" + struct.pack(">f", v)
        if kind == "str": return b"\x08" + nbt_str(v)
        if kind == "list_double":
            return b"\x09\x06" + struct.pack(f">i{len(v)}d", len(v), *v)
        if kind == "list_compound":
            return b"\x09\x0a" + struct.pack(">i", len(v)) + b"".join(encode_tag(comp(entry))[1:] for entry in v)
        if kind == "list_str":
            out = bytearray(b"\x09\x08" + struct.pack(">i", len(v)))
            for s in v:
                out += nbt_str(s)
            return bytes(out)
        if kind == "compound":
            out = bytearray(b"\x0a")
            for k, cv in v.items():
                enc = encode_tag(cv)
                out.append(enc[0])
                out += nbt_str(k)
                out += enc[1:]
            out.append(0)
            return bytes(out)
    raise ValueError(f"Unsupported NBT value: {val}")

def comp(d):
    return ("compound", d)

def choose_template(h, cid):
    if "DoorBlock" in h: return "minecraft:iron_door"
    if "TrapDoorBlock" in h: return "minecraft:iron_trapdoor"
    if "StairBlock" in h: return "minecraft:stone_stairs"
    if "SlabBlock" in h: return "minecraft:stone_slab"
    if "WallBlock" in h: return "minecraft:cobblestone_wall"
    if "FenceGateBlock" in h: return "minecraft:oak_fence_gate"
    if "FenceBlock" in h: return "minecraft:oak_fence"
    if "ButtonBlock" in h: return "minecraft:stone_button"
    if "PressurePlateBlock" in h or "BasePressurePlateBlock" in h: return "minecraft:stone_pressure_plate"
    if "ChestBlock" in h: return "minecraft:chest"
    if "BarrelBlock" in h: return "minecraft:barrel"
    if "HopperBlock" in h: return "minecraft:hopper"
    if "FurnaceBlock" in h or "AbstractFurnaceBlock" in h: return "minecraft:furnace"
    if "IronBarsBlock" in h or "CrossCollisionBlock" in h: return "minecraft:glass_pane"
    if "RotatedPillarBlock" in h: return "minecraft:oak_log"
    if "CarpetBlock" in h: return "minecraft:white_carpet"
    if "LanternBlock" in h: return "minecraft:lantern"
    if "ChainBlock" in h: return "minecraft:iron_chain"
    if "LightningRodBlock" in h: return "minecraft:lightning_rod"
    if "StandingSignBlock" in h: return "minecraft:oak_sign"
    if "WallSignBlock" in h: return "minecraft:oak_wall_sign"
    if "CeilingHangingSignBlock" in h: return "minecraft:oak_hanging_sign"
    if "WallHangingSignBlock" in h: return "minecraft:oak_wall_hanging_sign"
    if "LecternBlock" in h: return "minecraft:lectern"
    if "GlassBlock" in h or "TransparentBlock" in h: return "minecraft:glass"
    if "LiquidBlock" in h:
        return "minecraft:lava" if "lava" in cid else "minecraft:water"
    if "LadderBlock" in h: return "minecraft:ladder"
    if "LeverBlock" in h: return "minecraft:lever"
    if "RedstoneLampBlock" in h: return "minecraft:redstone_lamp"
    if "DispenserBlock" in h or "DropperBlock" in h: return "minecraft:dispenser"
    if "CauldronBlock" in h: return "minecraft:cauldron"
    if "CobwebBlock" in h or "WebBlock" in h: return "minecraft:cobweb"
    return "minecraft:stone"

# Data component codecs
CS_BOOL_COMPS = {
    "constructionstick:replace", "constructionstick:random", "constructionstick:angel",
    "constructionstick:destruction", "constructionstick:unbreakable", "constructionstick:battery_enabled",
    "constructionstick:replacement"
}
CS_VARINT_COMPS = {"constructionstick:lock", "constructionstick:direction", "constructionstick:match"}

def data_component_codec(cid):
    if cid in CS_BOOL_COMPS: return "bool"
    if cid == "constructionstick:battery": return "int"
    if cid == "constructionstick:selected": return "id"
    if cid in CS_VARINT_COMPS: return "varint"
    return "nbt"

def alpha_definitions(dump, ns, content):
    entries = [] # list of (registry_str, entry_id, nbt_bytes)

    # Sound events
    for e in dump["registries"].get("minecraft:sound_event", {}).get("custom", []):
        if e["id"].startswith(ns + ":"):
            entries.append(("sound_event", e["id"], encode_tag(comp({}))))

    # Particles
    for e in dump["registries"].get("minecraft:particle_type", {}).get("custom", []):
        if e["id"].startswith(ns + ":"):
            entries.append(("particle_type", e["id"], encode_tag(comp({"codec": ("str", "unit")}))))

    # Fluids
    for e in dump["registries"].get("minecraft:fluid", {}).get("custom", []):
        if e["id"].startswith(ns + ":"):
            phys = "lava" if "lava" in e["id"] else "water"
            entries.append(("fluid", e["id"], encode_tag(comp({"physics": ("str", phys)}))))

    # Data component types
    for e in dump["registries"].get("minecraft:data_component_type", {}).get("custom", []):
        if e["id"].startswith(ns + ":"):
            codec = ("str", data_component_codec(e["id"]))
            if e["id"] == "gravestone:death":
                codec = comp({
                    "type": ("str", "record"),
                    "fields": ("list_compound", [
                        {"name": ("str", name), "type": ("str", "uuid")}
                        for name in ("PlayerUUID", "DeathID")
                    ]),
                })
            entries.append(("data_component_type", e["id"], encode_tag(comp({
                "codec": codec,
                "persistent": ("byte", 1),
                "synced": ("byte", 1),
            }))))

    entries.extend(content)

    # Menus
    for e in dump["registries"].get("minecraft:menu", {}).get("custom", []):
        if e["id"].startswith(ns + ":"):
            entries.append(("menu", e["id"], encode_tag(comp({
                "slots": ("int", 27),
            }))))

    # Recipe serializers
    for e in dump["registries"].get("minecraft:recipe_serializer", {}).get("custom", []):
        if e["id"].startswith(ns + ":"):
            entries.append(("recipe_serializer", e["id"], encode_tag(comp({
                "codec": ("str", "nbt"),
                "crafting": ("byte", 1),
            }))))
    return entries


def content_definitions(dump, runtime):
    # Each array is in NeoForge numeric ID order. Keep that order within each namespace.
    by_namespace = defaultdict(list)
    if runtime:
        for component in dump["registries"].get("minecraft:data_component_type", {}).get("custom", []):
            if codec := component.get("codec"):
                name = component["id"]
                by_namespace[name.split(":")[0]].append(("data_component_type", name, encode_tag(comp({
                    "codec": ("str", codec),
                    "persistent": ("byte", 1),
                    "synced": ("byte", 1),
                }))))
    block_to_item = {it["block"]: it["id"] for it in dump["items"] if "block" in it}
    for be in dump["block_entity_types"]:
        ns = be["id"].split(":")[0]
        by_namespace[ns].append(("block_entity_type", be["id"], encode_tag(comp({
            "blocks": ("list_str", be["blocks"]),
            "sync": ("byte", 1),
            "ticks": ("byte", 0),
        }))))

    for b in dump["blocks"]:
        ns = b["id"].split(":")[0]
        # Match complete class names in runtime packs (TrapDoorBlock also ends
        # in DoorBlock). The alpha uses its original substring matching.
        hierarchy = b["hierarchy"].split(",") if runtime else b["hierarchy"]
        bd = {}
        bd["template"] = ("str", choose_template(hierarchy, b["id"]))
        if b["hardness"] >= 0:
            bd["hardness"] = ("float", float(b["hardness"]))
        else:
            bd["hardness"] = ("float", -1.0)
        bd["resistance"] = ("float", float(min(b["resistance"], 3600000.0)))
        if runtime or b["light"] > 0:
            bd["light"] = ("int", int(b["light"]))
        if "block_entity" in b:
            bd["block_entity"] = ("str", b["block_entity"])
        if b["id"] in block_to_item:
            bd["item"] = ("str", block_to_item[b["id"]])
        if "DoorBlock" in hierarchy:
            bd["door"] = ("str", "iron")
        elif "TrapDoorBlock" in hierarchy:
            bd["door"] = ("str", "trapdoor")
        if runtime:
            bd["tool"] = ("byte", int(b["requires_tool"]))
        elif ns == "securitycraft" and ("block_entity" in b or "reinforced" in b["id"]):
            bd["push"] = ("str", "immoveable")
        # Exact state properties & default
        if b["properties"]:
            pmap = {}
            for pname in sorted(b["properties"].keys()):
                pmap[pname] = ("list_str", b["properties"][pname])
            bd["properties"] = comp(pmap)
            dmap = {}
            for pname, dval in b["default"].items():
                dmap[pname] = ("str", dval)
            bd["default"] = comp(dmap)
        if not runtime and b["id"] == "gravestone:gravestone":
            bd["tool"] = ("byte", 0)
        by_namespace[ns].append(("block", b["id"], encode_tag(comp(bd))))

    for it in dump["items"]:
        ns = it["id"].split(":")[0]
        idict = {
            "max_stack": ("int", int(it["max_stack"])),
        }
        if "block" in it:
            idict["block"] = ("str", it["block"])
        if "max_damage" in it and it["max_damage"] > 0:
            idict["components"] = comp({
                "minecraft:max_damage": ("int", int(it["max_damage"])),
            })
        by_namespace[ns].append(("item", it["id"], encode_tag(comp(idict))))

    for entity in dump["registries"].get("minecraft:entity_type", {}).get("custom", []):
        name = entity["id"]
        ns = name.split(":")[0]
        if "width" not in entity:
            raise ValueError(f"Missing EntityType data for {name}. Regenerate the NeoForge dump.")
        if entity["width"] < 0 or entity["height"] < 0:
            raise ValueError(f"{name}: Calcite requires nonnegative entity dimensions")
        if entity["tracking_range"] < 0 or entity["update_interval"] < 1:
            raise ValueError(f"{name}: Calcite requires tracking_range >= 0 and update_interval >= 1")
        definition = {
            "width": ("float", entity["width"]),
            "height": ("float", entity["height"]),
            "eye_height": ("float", entity["eye_height"]),
            "category": ("str", entity["category"]),
            "tracking_range": ("int", entity["tracking_range"]),
            "update_interval": ("int", entity["update_interval"]),
            "fire_immune": ("byte", entity["fire_immune"]),
            "summonable": ("byte", entity["summonable"]),
            "sync_velocity": ("byte", entity["sync_velocity"]),
            "saved": ("byte", entity["saved"]),
            "held": ("list_double", entity["held"]),
        }
        for motion in ("boat_motion", "ground_motion"):
            if entity.get(motion):
                definition[motion] = ("byte", True)
                definition["no_gravity"] = ("byte", entity["no_gravity"])
        if entity.get("float_goal"):
            definition["float_goal"] = ("byte", True)
        by_namespace[ns].append(("entity_type", name, encode_tag(comp(definition))))
    return by_namespace


def write_definitions(plugin, entries):
    # Pack binary table: [u8 reg_len][reg][u8 name_len][name][u32_le def_len][def]
    buf = bytearray()
    for reg, name, defb in entries:
        rb = reg.encode("utf-8")
        nb = name.encode("utf-8")
        if len(nb) > 255:
            raise ValueError(f"Registry ID exceeds the plugin table's 255-byte limit: {name}")
        buf.append(len(rb))
        buf += rb
        buf.append(len(nb))
        buf += nb
        buf += struct.pack("<I", len(defb))
        buf += defb
    gen = plugin / "gen"
    gen.mkdir(parents=True, exist_ok=True)
    (gen / "definitions.bin").write_bytes(buf)
    (gen / "tables.calx").write_text(
        f'module gen.tables\n\npub const DEFINITIONS: [u8; {len(buf)}] = embed("definitions.bin")\n'
    )
    return len(buf)

# Only unlock recipes present in the generated pack, including converted smithing recipes.
def extract_advancements(jar_path, data_dir, namespace):
    base = Path(data_dir) / namespace
    count = 0
    with zipfile.ZipFile(jar_path) as jar:
        for name in jar.namelist():
            if not name.startswith(f"data/{namespace}/advancement/recipes/") or not name.endswith(".json"):
                continue
            raw = jar.read(name)
            rewards = json.loads(raw).get("rewards", {}).get("recipes", [])
            if not rewards or not all(
                key.startswith(namespace + ":") and (base / "recipe" / (key.split(":")[1] + ".json")).is_file()
                for key in rewards
            ):
                continue
            target = base / name.removeprefix(f"data/{namespace}/")
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_bytes(raw)
            count += 1
    return count


def generate_alpha(dump, mods, neoforge):
    content = content_definitions(dump, runtime=False)
    for ns in ("gravestone", "constructionstick", "securitycraft"):
        source = mods[ns]["source"]
        if len(source) != 1:
            raise ValueError(f"Data extraction requires a top-level JAR for {ns}: {source}")
        jar = Path("reference/mods") / source[0]
        plugin = Path("plugins") / ns
        entries = alpha_definitions(dump, ns, content[ns])
        size = write_definitions(plugin, entries)
        extract_data(ns, jar, plugin, neoforge)
        count = extract_advancements(jar, plugin / "data", ns)
        print(f"[{ns}] entries={len(entries)} definitions.bin={size}B recipe advancements={count}")


def generate_runtime(dump):
    content = content_definitions(dump, runtime=True)
    namespaces = sorted(content.keys() | dump["recipes"].keys())
    if not namespaces and dump.get("worldgen"):
        namespaces = ["calxforge_worldgen"]
    # Calcite checks the registry namespace against the manifest ID at registration.
    for ns in namespaces:
        if ns in {"minecraft", "calcite"} or not re.fullmatch(r"[a-z][a-z0-9_-]{0,63}", ns):
            raise ValueError(f"Calcite cannot register namespace {ns!r} as a plugin ID")

    plugins = {ns: Path("runtime-plugins") / ns for ns in namespaces}
    for ns, plugin in plugins.items():
        shutil.copytree("plugins/runtime", plugin)
        (plugin / "plugin.toml").write_text(
            f'id = "{ns}"\n'
            'version = "1.0.0"\n'
            'api_version = "1.26"\n'
            'capabilities = ["registries", "modded_clients"]\n'
        )
        size = write_definitions(plugin, content[ns])
        count = extract_runtime_recipes(ns, dump, plugin)
        print(f"[{ns}] entries={len(content[ns])} definitions.bin={size}B recipes={count}")
    extract_runtime_tags(dump, plugins)
    extract_runtime_worldgen(dump, plugins)
    Path("runtime-plugins.txt").write_text("".join(f"{ns}\n" for ns in namespaces))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("neoforge", type=Path)
    parser.add_argument("--runtime", action="store_true")
    args = parser.parse_args()
    dump = json.loads(Path("neoforge-data/dump.json").read_text())
    if args.runtime:
        generate_runtime(dump)
    else:
        mods = json.loads(Path("neoforge-data/mods.json").read_text())
        generate_alpha(dump, mods, args.neoforge)
