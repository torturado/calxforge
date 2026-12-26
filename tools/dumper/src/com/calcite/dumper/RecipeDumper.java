package com.calcite.dumper;

import com.google.gson.JsonElement;
import com.mojang.serialization.JsonOps;
import io.netty.buffer.Unpooled;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.world.item.crafting.Recipe;
import net.minecraft.world.item.crafting.RecipeType;
import net.neoforged.neoforge.event.server.ServerStartedEvent;
import net.neoforged.neoforge.network.connection.ConnectionType;
import net.neoforged.neoforge.network.payload.RecipeContentPayload;
import java.nio.file.*;
import java.util.*;

public class RecipeDumper {
    static void exportRuntime(ServerStartedEvent event, Map<String, Object> output) {
        var server = event.getServer();
        var ops = server.registryAccess().createSerializationContext(JsonOps.INSTANCE);
        var recipes = new TreeMap<String, Map<String, JsonElement>>();
        for (var holder : server.getRecipeManager().getRecipes()) {
            var id = holder.id().identifier();
            if (id.getNamespace().equals("minecraft") || holder.value().isSpecial()) continue;
            var serializer = BuiltInRegistries.RECIPE_SERIALIZER.getKey(holder.value().getSerializer());
            if (serializer == null || !serializer.getNamespace().equals("minecraft")) continue;
            Recipe.DIRECT_CODEC.encodeStart(ops, holder.value()).result().ifPresent(recipe ->
                    recipes.computeIfAbsent(id.getNamespace(), key -> new TreeMap<>()).put(id.getPath(), recipe));
        }
        output.put("recipes", recipes);
        output.put("item_tags", tags(BuiltInRegistries.ITEM));
        output.put("block_tags", tags(BuiltInRegistries.BLOCK));
    }

    private static <T> Map<String, List<String>> tags(Registry<T> registry) {
        var tags = new TreeMap<String, List<String>>();
        registry.getTags().forEach(tag -> tags.put(tag.key().location().toString(),
                tag.stream().map(entry -> registry.getKey(entry.value()).toString()).toList()));
        return tags;
    }

    static void export(ServerStartedEvent event) {
        try {
            var server = event.getServer();
            List<RecipeType<?>> types = new ArrayList<>();
            for (var rt : BuiltInRegistries.RECIPE_TYPE) types.add(rt);
            var payload = RecipeContentPayload.create(types, server.getRecipeManager().recipeMap());
            RegistryFriendlyByteBuf buf = new RegistryFriendlyByteBuf(Unpooled.buffer(), server.registryAccess(), ConnectionType.NEOFORGE);
            try {
                RecipeContentPayload.STREAM_CODEC.encode(buf, payload);
                byte[] bytes = new byte[buf.readableBytes()];
                buf.readBytes(bytes);
                Files.write(Paths.get("../neoforge-data/recipe_content.bin"), bytes);
                System.out.println("[RECIPE-DUMPER] OK recipes=" + payload.recipes().size() + " bytes=" + bytes.length);
            } finally {
                buf.release();
            }
        } catch (Throwable t) {
            throw new IllegalStateException("Could not export NeoForge data", t);
        }
    }
}
