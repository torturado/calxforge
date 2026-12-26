"""Convert NeoForge data packs into the subset used by Calcite."""

import hashlib
import json
from pathlib import Path
import re
import zipfile


STICK_TAGS = {
    "dusts/redstone", "ender_pearls", "feathers", "gems/diamond",
    "glass_blocks", "glass_blocks/cheap", "glass_blocks/colorless", "glass_blocks/tinted",
    "ingots/copper", "ingots/gold", "ingots/iron", "ingots/netherite",
    "nether_stars", "obsidians/crying", "rods/wooden",
    "storage_blocks/copper", "storage_blocks/redstone",
}


def runtime_recipe(recipe, tags):
    # NeoForge has already applied resource priority and loading conditions.
    # Omit ingredients and outputs that need a custom predicate or component codec.
    if not isinstance(recipe, dict) or recipe.get("mirrored", True) is not True:
        return False
    result = recipe.get("result")
    if isinstance(result, dict) and result.keys() - {"id", "count"}:
        return False

    kind = recipe.get("type")
    if kind == "minecraft:crafting_shaped":
        ingredients = recipe["key"]
        keys = ingredients.keys()
    elif kind == "minecraft:crafting_shapeless":
        ingredients = recipe["ingredients"]
        keys = range(len(ingredients))
    elif kind == "minecraft:smithing_transform":
        ingredients = recipe
        keys = ("template", "base", "addition")
    elif kind in ("minecraft:smelting", "minecraft:blasting", "minecraft:smoking",
                  "minecraft:campfire_cooking", "minecraft:stonecutting"):
        ingredients = recipe
        keys = ("ingredient",)
    else:
        return False

    for key in keys:
        if ingredients is recipe and key not in recipe:
            return False
        ingredient = ingredients[key]
        if isinstance(ingredient, str) and ingredient.startswith("#"):
            choices = tags.get(ingredient[1:])
            if not choices:
                return False
            ingredients[key] = choices[0] if len(choices) == 1 else choices
        elif not isinstance(ingredient, str) and not (
            isinstance(ingredient, list) and all(isinstance(item, str) for item in ingredient)
        ):
            return False
    return True


def write_resource(plugin, name, content):
    # Calcite bundle names have a 200-byte total and 100-byte component limit.
    if len(name) > 200 or any(
        not re.fullmatch(r"[a-z0-9_-][a-z0-9_.-]{0,99}", part)
        or part.endswith(".")
        or re.fullmatch(r"con|prn|aux|nul|com[0-9]|lpt[0-9]", part.split(".")[0])
        for part in name.split("/")
    ):
        return False
    target = plugin / name
    target.parent.mkdir(parents=True, exist_ok=True)
    target.write_text(json.dumps(content) + "\n")
    return True


def extract_runtime_tags(dump, plugins):
    # A tag may belong to a shared namespace with no registry plugin of its own.
    if not plugins:
        return
    shared = next(iter(plugins.values()))
    for kind in ("item", "block"):
        for name, entries in dump[f"{kind}_tags"].items():
            namespace, path = name.split(":")
            if namespace == "minecraft":
                entries = [entry for entry in entries if not entry.startswith("minecraft:")]
                if not entries:
                    continue
            plugin = plugins.get(namespace, shared)
            write_resource(plugin, f"data/{namespace}/tags/{kind}/{path}.json", {"values": entries})


def native_worldgen(value, blocks, tags, field=None):
    # PlacedFeature.DIRECT_CODEC has inlined the feature graph. Only block IDs
    # and block tags can refer to mod content supplied by the registry plugins.
    if isinstance(value, dict):
        return all(native_worldgen(v, blocks, tags, k) for k, v in value.items())
    if isinstance(value, list):
        return all(native_worldgen(v, blocks, tags, field) for v in value)
    if not isinstance(value, str) or ":" not in value or value.removeprefix("#").startswith("minecraft:"):
        return True
    if field == "tag" or value.startswith("#"):
        return value.removeprefix("#") in tags
    return field not in ("type", "predicate_type") and value in blocks


def extract_runtime_worldgen(dump, plugins):
    worldgen = dump.get("worldgen")
    if not worldgen:
        return
    shared = next(iter(plugins.values()))
    blocks = {block["id"] for block in dump["blocks"]}
    skipped = set()
    callbacks = set()
    ores = set(worldgen.get("ores", []))
    for name, placed in worldgen["placed"].items():
        namespace, path = name.split(":")
        resource = f"data/{namespace}/worldgen/placed_feature/{path}.json"
        if not placed or not native_worldgen(placed, blocks, dump["block_tags"]):
            if name in ores:
                # Keep the registry slot and global feature index for the original callback.
                placed = {"calxforge:callback": True}
                callbacks.add(name)
            else:
                skipped.add(name)
                print(f"[worldgen] Skipping unsupported placed feature {name}")
                # The global feature index contributes to the random seed. Dropping
                # this slot would move every subsequent deposit in the step.
                placed = {"feature": {"type": "minecraft:no_op"}, "placement": []}
        if not write_resource(plugins.get(namespace, shared), resource, placed):
            raise ValueError(f"Invalid placed feature resource path for {name}")

    changed = 0
    for name, biome in worldgen["biomes"].items():
        steps = biome["resolved_features"]
        if steps == biome["features"]:
            continue
        resource = dict(biome, features=steps)
        del resource["resolved_features"]
        namespace, path = name.split(":")
        if not write_resource(shared, f"data/{namespace}/worldgen/biome/{path}.json", resource):
            raise ValueError(f"Invalid biome resource path for {name}")
        changed += 1
    print(f"[worldgen] placed_features={len(worldgen['placed']) - len(skipped)} "
          f"callbacks={len(callbacks)} biomes={changed}")


def extract_runtime_recipes(namespace, dump, plugin):
    count = 0
    for path, recipe in dump["recipes"].get(namespace, {}).items():
        name = f"data/{namespace}/recipe/{path}.json"
        if runtime_recipe(recipe, dump["item_tags"]) and write_resource(plugin, name, recipe):
            count += 1
    return count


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
