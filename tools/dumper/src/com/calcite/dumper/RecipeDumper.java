package com.calcite.dumper;

import io.netty.buffer.Unpooled;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.world.item.crafting.RecipeType;
import net.neoforged.neoforge.event.server.ServerStartedEvent;
import net.neoforged.neoforge.network.connection.ConnectionType;
import net.neoforged.neoforge.network.payload.RecipeContentPayload;
import java.nio.file.*;
import java.util.*;

public class RecipeDumper {
    static void export(ServerStartedEvent event) {
        try {
            var server = event.getServer();
            List<RecipeType<?>> types = new ArrayList<>();
            for (var rt : BuiltInRegistries.RECIPE_TYPE) types.add(rt);
            var payload = RecipeContentPayload.create(types, server.getRecipeManager().recipeMap());
            RegistryFriendlyByteBuf buf = new RegistryFriendlyByteBuf(Unpooled.buffer(), server.registryAccess(), ConnectionType.NEOFORGE);
            RecipeContentPayload.STREAM_CODEC.encode(buf, payload);
            byte[] bytes = new byte[buf.readableBytes()];
            buf.readBytes(bytes);
            Files.write(Paths.get("../neoforge-data/recipe_content.bin"), bytes);
            System.out.println("[RECIPE-DUMPER] OK recipes=" + payload.recipes().size() + " bytes=" + bytes.length);
        } catch (Throwable t) {
            throw new IllegalStateException("Could not export NeoForge data", t);
        }
    }
}
