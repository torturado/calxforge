package com.calcite.dumper;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.serialization.JsonOps;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.FileToIdConverter;
import net.minecraft.resources.RegistryOps;
import net.minecraft.server.packs.PackType;
import net.minecraft.server.packs.repository.ServerPacksSource;
import net.minecraft.server.packs.resources.FallbackResourceManager;
import net.minecraft.tags.BiomeTags;
import net.minecraft.world.level.levelgen.feature.AbstractOreFeature;
import net.minecraft.world.level.levelgen.placement.PlacedFeature;
import net.neoforged.neoforge.event.server.ServerStartedEvent;

import java.io.IOException;
import java.util.HashSet;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;

final class WorldgenDumper {
    static void exportRuntime(ServerStartedEvent event, Map<String, Object> output) throws IOException {
        var registries = event.getServer().registryAccess();
        // RegistryFileCodec writes holders inline when their registry is absent. Keep
        // block references and tags, but include nested features and state providers.
        var ops = HolderLookup.Provider.create(registries.listRegistries().filter(registry ->
                registry.key() != Registries.FEATURE && registry.key() != Registries.PLACED_FEATURE
                        && registry.key() != Registries.BLOCK_STATE_PROVIDER))
                .createSerializationContext(JsonOps.INSTANCE);
        var vanilla = new FallbackResourceManager(PackType.SERVER_DATA, "minecraft");
        vanilla.push(ServerPacksSource.createVanillaPackSource().fullResources());
        var biomeFiles = FileToIdConverter.registry(Registries.BIOME);
        var placedFiles = FileToIdConverter.registry(Registries.PLACED_FEATURE);
        var vanillaPlacements = placedFiles.listMatchingResources(vanilla);
        var placed = new TreeMap<String, JsonElement>();
        var biomes = new TreeMap<String, JsonObject>();
        var ores = new TreeSet<String>();
        var outsideOverworld = new HashSet<String>();
        var registry = registries.lookupOrThrow(Registries.BIOME);
        for (var entry : registry.entrySet()) {
            var id = entry.getKey().identifier();
            if (!id.getNamespace().equals("minecraft")) continue;
            var resource = vanilla.getResource(biomeFiles.idToFile(id));
            if (resource.isEmpty()) continue;
            boolean overworld = registry.getOrThrow(entry.getKey()).is(BiomeTags.IS_OVERWORLD);
            var biome = JsonParser.parseString(resource.get().readAllAsString()).getAsJsonObject();
            var steps = new JsonArray();
            // Read the live settings after every biome modifier, including removals and
            // ordering changes. The biome codec itself may serialize the original settings.
            for (var step : entry.getValue().getGenerationSettings().features()) {
                var ids = new JsonArray();
                for (var holder : step) {
                    var key = holder.unwrapKey();
                    if (key.isEmpty()) continue;
                    var feature = key.get().identifier();
                    String name = feature.toString();
                    if (!vanillaPlacements.containsKey(placedFiles.idToFile(feature))) {
                        if (!overworld) outsideOverworld.add(name);
                        if (holder.value().feature().value() instanceof AbstractOreFeature) ores.add(name);
                        placed.computeIfAbsent(name, ignored -> encode(ops, name, holder.value()));
                    }
                    ids.add(name);
                }
                steps.add(ids);
            }
            if (!steps.equals(biome.get("features"))) {
                biome.add("resolved_features", steps);
                biomes.put(id.toString(), biome);
            }
        }
        ores.removeAll(outsideOverworld);
        if (!biomes.isEmpty()) output.put("worldgen", Map.of("biomes", biomes, "placed", placed, "ores", ores));
    }

    private static JsonElement encode(RegistryOps<JsonElement> ops, String name, PlacedFeature feature) {
        try {
            return PlacedFeature.DIRECT_CODEC.encodeStart(ops, feature).getOrThrow();
        } catch (RuntimeException error) {
            // A mod's codec may be decode-only. Omit the whole placement in every biome.
            System.err.println("[worldgen] Cannot encode " + name + ": " + error);
            return JsonNull.INSTANCE;
        }
    }
}
