"""Convert the pinned mods' data packs into the subset used by Calcite."""

import hashlib
import json
from pathlib import Path
import zipfile


STICK_TAGS = {
    "dusts/redstone", "ender_pearls", "feathers", "gems/diamond",
    "glass_blocks", "glass_blocks/cheap", "glass_blocks/colorless", "glass_blocks/tinted",
    "ingots/copper", "ingots/gold", "ingots/iron", "ingots/netherite",
    "nether_stars", "obsidians/crying", "rods/wooden",
    "storage_blocks/copper", "storage_blocks/redstone",
}


def convert_recipe(path, recipe):
    kind = recipe["type"]
    if kind == "constructionstick:smithing_upgrade":
        recipe["type"] = "minecraft:smithing_transform"
        del recipe["upgrade"]
        components = recipe["result"]["components"]
        if components.get("constructionstick:unbreakable"):
            components["minecraft:unbreakable"] = {}
    elif kind.startswith("securitycraft:") or kind == "minecraft:crafting_dye":
        return None
    elif path.stem in ("bucket_f_lava", "bucket_f_water"):
        # The alpha handles the ingredient's item choices, without the potion predicate.
        recipe["ingredients"][1] = recipe["ingredients"][1]["children"][0]["items"]
    return recipe


def extract_data(namespace, jar_path, plugin, neoforge):
    with zipfile.ZipFile(jar_path) as jar:
        for name in jar.namelist():
            if not name.startswith("data/") or not name.endswith(".json"):
                continue
            path = Path(name)
            if ".." in path.parts:
                raise ValueError(f"Invalid data path: {name}")
            if "/advancement/" in name or "/tags/fluid/" in name:
                continue
            if name == "data/securitycraft/loot_table/blocks/reinforced_iron_bars.json":
                continue  # Uses SecurityCraft's custom block entity loot condition.
            content = json.loads(jar.read(name))
            if "/recipe/" in name:
                content = convert_recipe(path, content)
                if content is None:
                    continue
                # Calcite limits the file name of a packed recipe.
                if len(path.name) > 95:
                    suffix = hashlib.sha256(path.name.encode()).hexdigest()[:10]
                    path = path.with_name(f"{path.stem[:78]}_{suffix}.json")
            elif name == "data/constructionstick/tags/block/non_replaceable.json":
                content["values"][0] = {"id": "#c:relocation_not_supported", "required": False}
            elif name == "data/securitycraft/dispense_behavior/block_reinforcer.json":
                content = [{"type": "minecraft:drop_item"}]
            target = plugin / path
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_text(json.dumps(content) + "\n")

    # Preserve the shared tag definitions used by the tested reference pack.
    with zipfile.ZipFile(neoforge) as loader:
        if namespace == "constructionstick":
            for tag in sorted(STICK_TAGS):
                loader.extract(f"data/c/tags/item/{tag}.json", plugin)
        if namespace == "securitycraft":
            for name in loader.namelist():
                if name.startswith(("data/c/tags/item/", "data/c/tags/block/", "data/c/tags/entity_type/")):
                    loader.extract(name, plugin)
