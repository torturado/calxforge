package com.calcite.dumper;

import io.netty.buffer.Unpooled;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistrySynchronization;
import net.minecraft.nbt.NbtOps;
import net.minecraft.network.ConnectionProtocol;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.network.protocol.common.ClientboundUpdateTagsPacket;
import net.minecraft.network.protocol.configuration.ClientboundRegistryDataPacket;
import net.minecraft.resources.ResourceKey;
import net.minecraft.tags.TagNetworkSerialization;
import net.minecraft.world.flag.FeatureFlags;
import net.neoforged.fml.config.ModConfig;
import net.neoforged.fml.config.ModConfigs;
import net.neoforged.neoforge.common.CommonHooks;
import net.neoforged.neoforge.event.server.ServerStartedEvent;
import net.neoforged.neoforge.network.configuration.CheckExtensibleEnums;
import net.neoforged.neoforge.network.payload.*;
import net.neoforged.neoforge.network.registration.NetworkRegistry;
import net.neoforged.neoforge.registries.RegistryManager;

public final class BlobDumper extends NetworkRegistry {
    private static final Path OUTPUT = Path.of("../neoforge-data");

    private static <T> byte[] encode(StreamCodec<? super FriendlyByteBuf, T> codec, T payload) {
        var buffer = new FriendlyByteBuf(Unpooled.buffer());
        try {
            codec.encode(buffer, payload);
            byte[] bytes = new byte[buffer.readableBytes()];
            buffer.readBytes(bytes);
            return bytes;
        } finally {
            buffer.release();
        }
    }

    private static void writePackets(String name, List<byte[]> packets) throws IOException {
        var buffer = new FriendlyByteBuf(Unpooled.buffer());
        try (var stream = Files.newOutputStream(OUTPUT.resolve(name))) {
            buffer.writeVarInt(packets.size());
            for (var packet : packets) buffer.writeByteArray(packet);
            buffer.readBytes(stream, buffer.readableBytes());
        } finally {
            buffer.release();
        }
    }

    private static void exportConfigs() throws IOException {
        // Match ConfigSync's source of truth, including custom names and nested paths.
        var configs = new ArrayList<>(ModConfigs.getConfigSet(ModConfig.Type.SYNCED));
        configs.sort(Comparator.comparing(ModConfig::getFileName));
        var packets = new ArrayList<byte[]>();
        for (var config : configs) {
            var payload = new ConfigFilePayload(config.getFileName(), Files.readAllBytes(config.getFullPath()));
            packets.add(encode(ConfigFilePayload.STREAM_CODEC, payload));
        }
        writePackets("configs.bin", packets);
    }

    private static void exportRegistries(ServerStartedEvent event) throws IOException {
        // Client registry packets append entries. Keep Calcite's existing numeric IDs
        // and let NeoForge serialize the extra data needed by client initializers.
        var packets = new ArrayList<byte[]>();
        if (Boolean.getBoolean("calxforge.runtime")) {
            // Frozen registries use NeoForge's wire IDs. Dynamic registries retain
            // Calcite's ordering, so leave their tags to Calcite.
            var tags = new HashMap<>(TagNetworkSerialization.serializeTagsToNetwork(event.getServer().registries()));
            var frozen = RegistryManager.getFrozenSnapshot();
            tags.keySet().removeIf(key -> !frozen.containsKey(key.identifier()));
            Files.write(OUTPUT.resolve("frozen_tags.bin"), encode(ClientboundUpdateTagsPacket.STREAM_CODEC,
                    new ClientboundUpdateTagsPacket(tags)));
            // The modded recipe book codec appends two booleans per extension
            // in enum order, without sending a count.
            Files.write(OUTPUT.resolve("recipe_tabs.bin"), new byte[2 * CommonHooks.MODDED_RECIPE_BOOK_TYPES.size()]);
            var access = event.getServer().registryAccess();
            RegistrySynchronization.packRegistries(access.createSerializationContext(NbtOps.INSTANCE),
                    access, Set.of(), (registry, entries) -> {
                var extra = entries.stream().filter(entry -> !entry.id().getNamespace().equals("minecraft")).toList();
                if (!extra.isEmpty()) {
                    packets.add(encode(ClientboundRegistryDataPacket.STREAM_CODEC,
                            new ClientboundRegistryDataPacket(registry, extra)));
                }
            });
        }
        writePackets("dynamic_registries.bin", packets);
    }

    @SuppressWarnings("unchecked")
    private static ExtensibleEnumDataPayload enums() throws ReflectiveOperationException {
        var getEntries = CheckExtensibleEnums.class.getDeclaredMethod("getEnumEntries");
        getEntries.setAccessible(true);
        var entries = (Map<String, CheckExtensibleEnums.EnumEntry>) getEntries.invoke(null);
        return new ExtensibleEnumDataPayload(entries);
    }

    static void export(ServerStartedEvent event) throws IOException, ReflectiveOperationException {
        Files.createDirectories(OUTPUT);
        exportConfigs();
        exportRegistries(event);
        Files.write(OUTPUT.resolve("initial_register.bin"), encode(MinecraftRegisterPayload.STREAM_CODEC,
                new MinecraftRegisterPayload(getInitialListeningChannels(PacketFlow.SERVERBOUND))));
        Files.write(OUTPUT.resolve("server_channels.bin"), encode(ModdedNetworkQueryPayload.STREAM_CODEC,
                ModdedNetworkQueryPayload.fromRegistry(PAYLOAD_REGISTRATIONS)));
        Files.write(OUTPUT.resolve("c_register.bin"), encode(CommonRegisterPayload.STREAM_CODEC,
                new CommonRegisterPayload(1, ConnectionProtocol.PLAY, getCommonPlayChannels(PacketFlow.SERVERBOUND))));

        var flags = FeatureFlags.REGISTRY.getAllFlags().entrySet().stream()
                .filter(entry -> entry.getValue().isModded())
                .map(Map.Entry::getKey).collect(Collectors.toSet());
        Files.write(OUTPUT.resolve("feature_flags.bin"), encode(FeatureFlagDataPayload.STREAM_CODEC,
                new FeatureFlagDataPayload(flags)));
        Files.write(OUTPUT.resolve("extensible_enum_data.bin"), encode(ExtensibleEnumDataPayload.STREAM_CODEC, enums()));

        Map<ResourceKey<? extends Registry<?>>, List<KnownRegistryDataMapsPayload.KnownDataMap>> known = new HashMap<>();
        RegistryManager.getDataMaps().forEach((key, maps) -> {
            var list = new ArrayList<KnownRegistryDataMapsPayload.KnownDataMap>();
            maps.forEach((id, type) -> {
                if (type.networkCodec() != null) {
                    list.add(new KnownRegistryDataMapsPayload.KnownDataMap(id, type.mandatorySync()));
                }
            });
            known.put(key, list);
        });
        Files.write(OUTPUT.resolve("known_registry_data_maps.bin"), encode(KnownRegistryDataMapsPayload.STREAM_CODEC,
                new KnownRegistryDataMapsPayload(known)));
    }
}
