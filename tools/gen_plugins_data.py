#!/usr/bin/env python3
"""
Generates exact Calcite 26.4.1 registry definitions (definitions.bin) and data packs
for gravestone, constructionstick, and securitycraft from neoforge-data/dump.json
and the 5 NeoForge 26.4.1 mod JARs.
"""
import json, os, struct, sys, zipfile
from datapacks import extract_data
from pathlib import Path

dump = json.load(open("neoforge-data/dump.json"))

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

def choose_template(b):
    h = b["hierarchy"]
    cid = b["id"]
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

# Map block id -> item id
block_to_item = {}
for it in dump["items"]:
    if "block" in it:
        block_to_item[it["block"]] = it["id"]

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

def build_definitions_for_ns(ns):
    entries = [] # list of (registry_str, entry_id, nbt_bytes)

    # 1. Sound events
    for e in dump["registries"].get("minecraft:sound_event", {}).get("custom", []):
        if e["id"].startswith(ns + ":"):
            entries.append(("sound_event", e["id"], encode_tag(comp({}))))

    # 2. Particles
    for e in dump["registries"].get("minecraft:particle_type", {}).get("custom", []):
        if e["id"].startswith(ns + ":"):
            entries.append(("particle_type", e["id"], encode_tag(comp({"codec": ("str", "unit")}))))

    # 3. Fluids
    for e in dump["registries"].get("minecraft:fluid", {}).get("custom", []):
        if e["id"].startswith(ns + ":"):
            phys = "lava" if "lava" in e["id"] else "water"
            entries.append(("fluid", e["id"], encode_tag(comp({"physics": ("str", phys)}))))

    # 4. Data component types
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

    # 5. Block entity types
    for be in dump["block_entity_types"]:
        if be["id"].startswith(ns + ":"):
            entries.append(("block_entity_type", be["id"], encode_tag(comp({
                "blocks": ("list_str", be["blocks"]),
                "sync": ("byte", 1),
                "ticks": ("byte", 0),
            }))))

    # 6. Blocks (exact sorted num_id order!)
    for b in dump["blocks"]:
        if not b["id"].startswith(ns + ":"):
            continue
        bd = {}
        bd["template"] = ("str", choose_template(b))
        if b["hardness"] >= 0:
            bd["hardness"] = ("float", float(b["hardness"]))
        else:
            bd["hardness"] = ("float", -1.0)
        bd["resistance"] = ("float", float(min(b["resistance"], 3600000.0)))
        if b["light"] > 0:
            bd["light"] = ("int", int(b["light"]))
        if "block_entity" in b:
            bd["block_entity"] = ("str", b["block_entity"])
        if b["id"] in block_to_item:
            bd["item"] = ("str", block_to_item[b["id"]])
        if "DoorBlock" in b["hierarchy"]:
            bd["door"] = ("str", "iron")
        elif "TrapDoorBlock" in b["hierarchy"]:
            bd["door"] = ("str", "trapdoor")
        # Mark SecurityCraft reinforced/ownable blocks as immoveable
        if ns == "securitycraft" and ("block_entity" in b or "reinforced" in b["id"]):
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
        if b["id"] == "gravestone:gravestone":
            bd["tool"] = ("byte", 0)
        entries.append(("block", b["id"], encode_tag(comp(bd))))

    # 7. Items (exact sorted num_id order!)
    for it in dump["items"]:
        if not it["id"].startswith(ns + ":"):
            continue
        idict = {
            "max_stack": ("int", int(it["max_stack"])),
        }
        if "block" in it:
            idict["block"] = ("str", it["block"])
        if "max_damage" in it and it["max_damage"] > 0:
            idict["components"] = comp({
                "minecraft:max_damage": ("int", int(it["max_damage"])),
            })
        entries.append(("item", it["id"], encode_tag(comp(idict))))

    # 8. Entities
    for e in dump["registries"].get("minecraft:entity_type", {}).get("custom", []):
        if e["id"].startswith(ns + ":"):
            entries.append(("entity_type", e["id"], encode_tag(comp({
                "width": ("float", 0.6),
                "height": ("float", 1.8),
                "category": ("str", "misc"),
            }))))

    # 9. Menus
    for e in dump["registries"].get("minecraft:menu", {}).get("custom", []):
        if e["id"].startswith(ns + ":"):
            entries.append(("menu", e["id"], encode_tag(comp({
                "slots": ("int", 27),
            }))))

    # 10. Recipe serializers
    for e in dump["registries"].get("minecraft:recipe_serializer", {}).get("custom", []):
        if e["id"].startswith(ns + ":"):
            entries.append(("recipe_serializer", e["id"], encode_tag(comp({
                "codec": ("str", "nbt"),
                "crafting": ("byte", 1),
            }))))

    # Pack binary table: [u8 reg_len][reg][u8 name_len][name][u32_le def_len][def]
    buf = bytearray()
    for reg, name, defb in entries:
        rb = reg.encode("utf-8")
        nb = name.encode("utf-8")
        buf.append(len(rb)); buf += rb
        buf.append(len(nb)); buf += nb
        buf += struct.pack("<I", len(defb))
        buf += defb
    return entries, bytes(buf)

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


mods = json.loads(Path("neoforge-data/mods.json").read_text())
for ns in ("gravestone", "constructionstick", "securitycraft"):
    source = mods[ns]["source"]
    if len(source) != 1:
        raise ValueError(f"Data extraction requires a top-level JAR for {ns}: {source}")
    jar = Path("reference/mods") / source[0]
    pdir = f"plugins/{ns}"
    os.makedirs(f"{pdir}/gen", exist_ok=True)
    entries, blob = build_definitions_for_ns(ns)
    open(f"{pdir}/gen/definitions.bin", "wb").write(blob)
    # Write a tiny Calx module embedding definitions.bin
    open(f"{pdir}/gen/tables.calx", "w").write(
        'module gen.tables\n\npub const DEFINITIONS: [u8; ' + str(len(blob)) + '] = embed("definitions.bin")\n'
    )
    extract_data(ns, jar, Path(pdir), sys.argv[1])
    count = extract_advancements(jar, f"{pdir}/data", ns)
    print(f"[{ns}] entries={len(entries)} definitions.bin={len(blob)}B recipe advancements={count}")
