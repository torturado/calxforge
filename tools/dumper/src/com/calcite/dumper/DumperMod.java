package com.calcite.dumper;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import io.netty.buffer.Unpooled;
import net.minecraft.core.*;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.ConnectionProtocol;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.resources.Identifier;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.level.block.*;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.block.state.properties.Property;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.ModList;
import net.neoforged.fml.common.Mod;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.server.ServerStartedEvent;
import net.neoforged.neoforge.network.payload.*;
import net.neoforged.neoforge.registries.RegistryManager;
import net.neoforged.neoforge.registries.RegistrySnapshot;
import java.io.*;
import java.lang.reflect.*;
import java.nio.file.*;
import java.util.*;

@Mod("cmkdumper")
public class DumperMod {
    public DumperMod(IEventBus modBus) {
        NeoForge.EVENT_BUS.addListener(this::onServerStarted);
    }

    private record Dependency(String id, String versionRange, String type, String side, String ordering) {}
    private record LoadedMod(String version, List<String> source, List<Dependency> dependencies) {}

    private static void exportMods(Path outDir) throws IOException {
        var mods = new TreeMap<String, LoadedMod>();
        for (var mod : ModList.get().getMods()) {
            if (mod.getModId().equals("cmkdumper")) continue;

            // NeoForge can load a mod from a dependency nested inside another JAR.
            var source = new ArrayList<String>();
            var file = mod.getOwningFile().getFile();
            while (file != null) {
                source.addFirst(file.getFileName());
                file = file.getDiscoveryAttributes().parent();
            }
            var dependencies = mod.getDependencies().stream().map(dep -> new Dependency(
                    dep.getModId(), dep.getVersionRange().toString(), dep.getType().name(),
                    dep.getSide().name(), dep.getOrdering().name()
            )).toList();
            mods.put(mod.getModId(), new LoadedMod(mod.getVersion().toString(), source, dependencies));
        }
        var gson = new GsonBuilder().setPrettyPrinting().create();
        Files.writeString(outDir.resolve("mods.json"), gson.toJson(mods) + "\n");
    }

    private void onServerStarted(ServerStartedEvent event) {
        try {
            Path outDir = Paths.get("../neoforge-data");
            Files.createDirectories(outDir);
            exportMods(outDir);
            if (Boolean.getBoolean("calxforge.inspect")) return;
            Map<String, Object> root = new LinkedHashMap<>();

            // 1. BlockEntityTypes
            Map<String, List<String>> blockEntities = new HashMap<>();
            List<Map<String, Object>> beList = new ArrayList<>();
            for (var entry : BuiltInRegistries.BLOCK_ENTITY_TYPE.entrySet()) {
                Identifier id = entry.getKey().identifier();
                if (id.getNamespace().equals("minecraft")) continue;
                BlockEntityType<?> bet = entry.getValue();
                int numId = BuiltInRegistries.BLOCK_ENTITY_TYPE.getId(bet);
                Map<String, Object> o = new LinkedHashMap<>();
                o.put("id", id.toString());
                o.put("num_id", numId);
                List<String> valid = new ArrayList<>();
                for (var be : BuiltInRegistries.BLOCK.entrySet()) {
                    if (bet.isValid(be.getValue().defaultBlockState())) {
                        String bname = be.getKey().identifier().toString();
                        valid.add(bname);
                        blockEntities.computeIfAbsent(bname, key -> new ArrayList<>()).add(id.toString());
                    }
                }
                Collections.sort(valid);
                o.put("blocks", valid);
                beList.add(o);
            }
            beList.sort(Comparator.comparingInt(entry -> (Integer) entry.get("num_id")));
            root.put("block_entity_types", beList);

            // 2. All BuiltInRegistries with custom entries
            Map<String, Object> regsObj = new LinkedHashMap<>();
            for (var regEntry : BuiltInRegistries.REGISTRY.entrySet()) {
                Identifier regId = regEntry.getKey().identifier();
                Registry<?> reg = regEntry.getValue();
                List<Map<String, Object>> custom = new ArrayList<>();
                int vanillaCount = 0;
                for (var e : reg.entrySet()) {
                    Identifier eid = e.getKey().identifier();
                    @SuppressWarnings("unchecked")
                    int numId = ((Registry<Object>) reg).getId(e.getValue());
                    if (eid.getNamespace().equals("minecraft")) {
                        vanillaCount++;
                    } else {
                        Map<String, Object> eo = new LinkedHashMap<>();
                        eo.put("id", eid.toString());
                        eo.put("num_id", numId);
                        eo.put("class", e.getValue().getClass().getName());
                        custom.add(eo);
                    }
                }
                if (!custom.isEmpty()) {
                    custom.sort(Comparator.comparingInt(a -> (Integer) a.get("num_id")));
                    Map<String, Object> ro = new LinkedHashMap<>();
                    ro.put("total", reg.size());
                    ro.put("vanilla_count", vanillaCount);
                    ro.put("custom", custom);
                    regsObj.put(regId.toString(), ro);
                }
            }
            root.put("registries", regsObj);

            // 3. Detailed custom blocks (sorted by num_id!)
            List<Map<String, Object>> blocksArr = new ArrayList<>();
            for (var entry : BuiltInRegistries.BLOCK.entrySet()) {
                Identifier id = entry.getKey().identifier();
                if (id.getNamespace().equals("minecraft")) continue;
                Block b = entry.getValue();
                Map<String, Object> bo = new LinkedHashMap<>();
                bo.put("id", id.toString());
                bo.put("num_id", BuiltInRegistries.BLOCK.getId(b));
                bo.put("class", b.getClass().getName());
                var states = b.getStateDefinition().getPossibleStates();
                int firstState = Block.getId(states.get(0));
                int defState = Block.getId(b.defaultBlockState());
                bo.put("first_state", firstState);
                bo.put("state_count", states.size());
                bo.put("default_offset", defState - firstState);
                float hardness = b.defaultDestroyTime();
                float resistance = b.getExplosionResistance();
                bo.put("hardness", Float.isFinite(hardness) ? hardness : -1.0f);
                bo.put("resistance", Float.isFinite(resistance) ? resistance : 3600000.0f);
                bo.put("requires_tool", b.defaultBlockState().requiresCorrectToolForDrops());
                bo.put("light", b.defaultBlockState().getLightEmission());
                List<String> types = blockEntities.get(id.toString());
                if (types != null) {
                    bo.put("block_entity", resolveBlockEntity(id, b, types));
                }
                StringBuilder superChain = new StringBuilder();
                Class<?> c = b.getClass();
                while (c != null && c != Object.class) {
                    superChain.append(c.getSimpleName()).append(",");
                    c = c.getSuperclass();
                }
                bo.put("hierarchy", superChain.toString());
                Map<String, List<String>> props = new LinkedHashMap<>();
                Map<String, String> defProps = new LinkedHashMap<>();
                for (Property<?> p : b.getStateDefinition().getProperties()) {
                    List<String> vals = new ArrayList<>();
                    for (Object v : p.getPossibleValues()) {
                        @SuppressWarnings("unchecked")
                        String name = ((Property) p).getName((Comparable) v);
                        vals.add(name);
                    }
                    props.put(p.getName(), vals);
                    @SuppressWarnings("unchecked")
                    String dname = ((Property) p).getName((Comparable) b.defaultBlockState().getValue(p));
                    defProps.put(p.getName(), dname);
                }
                bo.put("properties", props);
                bo.put("default", defProps);
                blocksArr.add(bo);
            }
            blocksArr.sort(Comparator.comparingInt(a -> (Integer) a.get("num_id")));
            root.put("blocks", blocksArr);

            // 4. Detailed custom items (sorted by num_id!)
            List<Map<String, Object>> itemsArr = new ArrayList<>();
            for (var entry : BuiltInRegistries.ITEM.entrySet()) {
                Identifier id = entry.getKey().identifier();
                if (id.getNamespace().equals("minecraft")) continue;
                Item item = entry.getValue();
                Map<String, Object> io = new LinkedHashMap<>();
                io.put("id", id.toString());
                io.put("num_id", BuiltInRegistries.ITEM.getId(item));
                io.put("class", item.getClass().getName());
                io.put("max_stack", item.getDefaultMaxStackSize());
                Integer maxDmg = item.components().get(DataComponents.MAX_DAMAGE);
                if (maxDmg != null) io.put("max_damage", maxDmg);
                if (item instanceof BlockItem bi) {
                    io.put("block", BuiltInRegistries.BLOCK.getKey(bi.getBlock()).toString());
                }
                itemsArr.add(io);
            }
            itemsArr.sort(Comparator.comparingInt(a -> (Integer) a.get("num_id")));
            root.put("items", itemsArr);

            // 5. Frozen registry snapshots (raw binary!)
            Path snapDir = outDir.resolve("frozen_registries");
            Files.createDirectories(snapDir);
            Map<Identifier, RegistrySnapshot> snaps = RegistryManager.getFrozenSnapshot();
            List<String> snapNames = new ArrayList<>();
            for (var e : snaps.entrySet()) {
                snapNames.add(e.getKey().toString());
                FriendlyByteBuf buf = new FriendlyByteBuf(Unpooled.buffer());
                FrozenRegistryPayload.STREAM_CODEC.encode(buf, new FrozenRegistryPayload(e.getKey(), e.getValue()));
                byte[] bytes = new byte[buf.readableBytes()];
                buf.readBytes(bytes);
                String fname = e.getKey().toString().replace(':', '_').replace('/', '_') + ".bin";
                Files.write(snapDir.resolve(fname), bytes);
            }
            root.put("frozen_registries", snapNames);

            {
                FriendlyByteBuf buf = new FriendlyByteBuf(Unpooled.buffer());
                FrozenRegistrySyncStartPayload.STREAM_CODEC.encode(buf, new FrozenRegistrySyncStartPayload(List.copyOf(snaps.keySet())));
                byte[] bytes = new byte[buf.readableBytes()];
                buf.readBytes(bytes);
                Files.write(outDir.resolve("frozen_registry_sync_start.bin"), bytes);
            }

            // 6. Payload registrations
            try {
                Class<?> nr = Class.forName("net.neoforged.neoforge.network.registration.NetworkRegistry");
                Field f = nr.getDeclaredField("PAYLOAD_REGISTRATIONS");
                f.setAccessible(true);
                @SuppressWarnings("unchecked")
                Map<ConnectionProtocol, Map<Identifier, Object>> map = (Map<ConnectionProtocol, Map<Identifier, Object>>) f.get(null);
                Map<String, Object> netObj = new LinkedHashMap<>();
                for (var pe : map.entrySet()) {
                    List<Map<String, Object>> arr = new ArrayList<>();
                    for (var ce : pe.getValue().entrySet()) {
                        Object reg = ce.getValue();
                        Map<String, Object> co = new LinkedHashMap<>();
                        co.put("id", ce.getKey().toString());
                        co.put("version", String.valueOf(reg.getClass().getMethod("version").invoke(reg)));
                        co.put("optional", reg.getClass().getMethod("optional").invoke(reg));
                        co.put("flow", String.valueOf(reg.getClass().getMethod("flow").invoke(reg)));
                        arr.add(co);
                    }
                    netObj.put(pe.getKey().id(), arr);
                }
                root.put("payload_registrations", netObj);
            } catch (Throwable t) {
                throw new IllegalStateException("Could not read payload registrations", t);
            }

            BlobDumper.export(event);
            RecipeDumper.export(event);
            Files.writeString(outDir.resolve("dump.json"), new Gson().toJson(root));
            System.out.println("[CMK-DUMPER] WROTE DUMP SUCCESSFULLY! blocks=" + blocksArr.size() + " items=" + itemsArr.size() + " snaps=" + snaps.size());
        } catch (Throwable t) {
            throw new IllegalStateException("Could not export registries", t);
        } finally {
            event.getServer().halt(false);
        }
    }

    // A type may accept a state temporarily, e.g. while a piston moves it.
    // For ambiguous states use the block's own factory instead of registry iteration order.
    private static String resolveBlockEntity(Identifier id, Block block, List<String> types) {
        if (types.size() == 1) return types.getFirst();
        if (id.toString().equals("securitycraft:reinforced_moving_piston")
                && types.contains("securitycraft:reinforced_piston")) {
            return "securitycraft:reinforced_piston";
        }
        if (block instanceof EntityBlock factory) {
            var entity = factory.newBlockEntity(BlockPos.ZERO, block.defaultBlockState());
            if (entity != null) {
                var key = BuiltInRegistries.BLOCK_ENTITY_TYPE.getKey(entity.getType());
                if (key != null && types.contains(key.toString())) return key.toString();
            }
        }
        throw new IllegalStateException("Ambiguous block entity for " + id + " " + types);
    }
}
