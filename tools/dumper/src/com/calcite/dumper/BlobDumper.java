package com.calcite.dumper;

import io.netty.buffer.Unpooled;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.resources.Identifier;
import net.neoforged.neoforge.event.server.ServerStartedEvent;
import net.neoforged.neoforge.network.configuration.CheckExtensibleEnums;
import net.neoforged.neoforge.network.payload.*;
import net.neoforged.neoforge.registries.RegistryManager;
import java.lang.reflect.*;
import java.nio.file.*;
import java.util.*;

public class BlobDumper {
    @SuppressWarnings({"unchecked", "rawtypes"})
    static void export(ServerStartedEvent event) {
        try {
            Path outDir = Paths.get("../neoforge-data");
            Files.createDirectories(outDir);

            // 1. ExtensibleEnumDataPayload
            Method getEnum = CheckExtensibleEnums.class.getDeclaredMethod("getEnumEntries");
            getEnum.setAccessible(true);
            Map enumEntries = (Map) getEnum.invoke(null);
            FriendlyByteBuf buf1 = new FriendlyByteBuf(Unpooled.buffer());
            ExtensibleEnumDataPayload.STREAM_CODEC.encode(buf1, new ExtensibleEnumDataPayload(enumEntries));
            byte[] b1 = new byte[buf1.readableBytes()];
            buf1.readBytes(b1);
            Files.write(outDir.resolve("extensible_enum_data.bin"), b1);

            // 2. KnownRegistryDataMapsPayload
            Map allDm = RegistryManager.getDataMaps();
            Map<net.minecraft.resources.ResourceKey, List<KnownRegistryDataMapsPayload.KnownDataMap>> known = new HashMap<>();
            for (Object entryObj : allDm.entrySet()) {
                Map.Entry entry = (Map.Entry) entryObj;
                net.minecraft.resources.ResourceKey rk = (net.minecraft.resources.ResourceKey) entry.getKey();
                Map inner = (Map) entry.getValue();
                List<KnownRegistryDataMapsPayload.KnownDataMap> list = new ArrayList<>();
                for (Object ieObj : inner.entrySet()) {
                    Map.Entry ie = (Map.Entry) ieObj;
                    Object dmt = ie.getValue();
                    boolean synced = dmt.getClass().getMethod("networkCodec").invoke(dmt) != null;
                    if (synced) {
                        boolean mandatory = (Boolean) dmt.getClass().getMethod("mandatorySync").invoke(dmt);
                        list.add(new KnownRegistryDataMapsPayload.KnownDataMap((Identifier) ie.getKey(), mandatory));
                    }
                }
                if (!list.isEmpty()) known.put(rk, list);
            }
            FriendlyByteBuf buf2 = new FriendlyByteBuf(Unpooled.buffer());
            KnownRegistryDataMapsPayload.STREAM_CODEC.encode(buf2, new KnownRegistryDataMapsPayload((Map) known));
            byte[] b2 = new byte[buf2.readableBytes()];
            buf2.readBytes(b2);
            Files.write(outDir.resolve("known_registry_data_maps.bin"), b2);

            System.out.println("[BLOB-DUMPER] OK enum=" + b1.length + " datamaps=" + b2.length);
        } catch (Throwable t) {
            throw new IllegalStateException("Could not export NeoForge data", t);
        }
    }
}
