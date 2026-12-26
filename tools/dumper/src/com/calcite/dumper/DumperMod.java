package com.calcite.dumper;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import io.netty.buffer.Unpooled;
import net.minecraft.core.*;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.component.DataComponentType;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.Unit;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityAttachment;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.MoverType;
import net.minecraft.world.entity.PathfinderMob;
import net.minecraft.world.entity.ai.goal.FloatGoal;
import net.minecraft.world.entity.ai.navigation.GroundPathNavigation;
import net.minecraft.world.entity.vehicle.boat.AbstractBoat;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.level.block.*;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraft.world.phys.Vec3;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.ModList;
import net.neoforged.fml.common.Mod;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.server.ServerStartedEvent;
import net.neoforged.neoforge.network.payload.*;
import net.neoforged.neoforge.registries.RegistryManager;
import net.neoforged.neoforge.registries.RegistrySnapshot;
import java.io.*;
import java.nio.file.*;
import java.util.*;

@Mod("cmkdumper")
public class DumperMod {
    public DumperMod(IEventBus modBus) {
        String socket = System.getProperty("calxforge.socket");
        if (socket == null) {
            NeoForge.EVENT_BUS.addListener(this::onServerStarted);
        } else {
            new ModRuntime(Path.of(socket));
        }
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
                        if (e.getValue() instanceof DataComponentType<?> component && !component.isTransient()) {
                            eo.put("codec", componentCodec(component));
                        } else if (e.getValue() instanceof EntityType<?> type) {
                            exportEntityType(type, eo);
                            if (ModRuntime.NATIVE && type.canSummon()) {
                                exportMotion(event.getServer().overworld(), type, eo);
                            }
                        }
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
                    bo.put("block_entity", resolveBlockEntity(event.getServer().overworld(), id, b, types));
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

            BlobDumper.export(event);
            if (Boolean.getBoolean("calxforge.runtime")) {
                RecipeDumper.exportRuntime(event, root);
                if (Boolean.getBoolean("calxforge.worldgen")) WorldgenDumper.exportRuntime(event, root);
            } else {
                RecipeDumper.export(event);
            }
            Files.writeString(outDir.resolve("dump.json"), new Gson().toJson(root));
            System.out.println("[CMK-DUMPER] WROTE DUMP SUCCESSFULLY! blocks=" + blocksArr.size() + " items=" + itemsArr.size() + " snaps=" + snaps.size());
        } catch (Throwable t) {
            throw new IllegalStateException("Could not export registries", t);
        } finally {
            event.getServer().halt(false);
        }
    }

    // getBaseClass() returns Entity.class. Inspect a detached instance at export
    // time so a mod's registry name and optional tags play no role in physics.
    private static void exportMotion(ServerLevel level, EntityType<?> type, Map<String, Object> entry) {
        try {
            var entity = type.create(level, EntitySpawnReason.LOAD);
            if (entity == null || entity.noPhysics) return;
            boolean noGravity = entity.isNoGravity();
            if (entity instanceof AbstractBoat) {
                entry.put("boat_motion", true);
            } else if (entity instanceof PathfinderMob mob
                    && mob.getNavigation() instanceof GroundPathNavigation
                    && mob.getClass().getMethod("move", MoverType.class, Vec3.class).getDeclaringClass() == Entity.class
                    && mob.getClass().getMethod("travel", Vec3.class).getDeclaringClass() == LivingEntity.class) {
                boolean floats = mob.getGoalSelector().getAvailableGoals().stream()
                        .anyMatch(goal -> goal.getGoal().getClass() == FloatGoal.class);
                entry.put("ground_motion", true);
                entry.put("float_goal", floats);
            } else {
                return;
            }
            entry.put("no_gravity", noGravity);
        } catch (NoSuchMethodException | RuntimeException exception) {
            System.getLogger(DumperMod.class.getName()).log(System.Logger.Level.WARNING,
                    "Could not inspect motion for " + entry.get("id"), exception);
        }
    }

    private static void exportEntityType(EntityType<?> type, Map<String, Object> entry) {
        var dimensions = type.getDimensions();
        entry.put("width", dimensions.width());
        entry.put("height", dimensions.height());
        entry.put("eye_height", dimensions.eyeHeight());
        entry.put("category", type.getCategory().getSerializedName());
        entry.put("tracking_range", type.clientTrackingRange());
        entry.put("update_interval", type.updateInterval());
        entry.put("fire_immune", type.fireImmune());
        entry.put("summonable", type.canSummon());
        entry.put("sync_velocity", type.trackDeltas());
        entry.put("saved", type.canSerialize());
        // Entity.getVehicleAttachmentPoint uses the first vehicle attachment, rotated by yaw.
        var held = dimensions.attachments().get(EntityAttachment.VEHICLE, 0, 0.0F);
        entry.put("held", List.of(held.x(), held.y(), held.z()));
    }

    // Only identify known wire encodings. An unknown codec may consume an arbitrary
    // number of bytes, so guessing its format would desynchronize the client.
    private static String componentCodec(DataComponentType<?> type) {
        Object codec = type.streamCodec();
        if (codec == ByteBufCodecs.BOOL) return "bool";
        if (codec == ByteBufCodecs.BYTE) return "byte";
        if (codec == ByteBufCodecs.SHORT) return "short";
        if (codec == ByteBufCodecs.INT) return "int";
        if (codec == ByteBufCodecs.VAR_INT) return "varint";
        if (codec == ByteBufCodecs.LONG) return "long";
        if (codec == ByteBufCodecs.VAR_LONG) return "varlong";
        if (codec == ByteBufCodecs.FLOAT) return "float";
        if (codec == ByteBufCodecs.DOUBLE) return "double";
        if (codec == ByteBufCodecs.STRING_UTF8) return "string";
        if (codec == Identifier.STREAM_CODEC) return "id";
        if (type.codec() == Unit.CODEC && codec.getClass() == StreamCodec.unit(Unit.INSTANCE).getClass()) return "unit";
        return null;
    }

    // A type may accept a state temporarily, e.g. while a piston moves it.
    // For ambiguous states use the block's own factory instead of registry iteration order.
    private static String resolveBlockEntity(ServerLevel level, Identifier id, Block block, List<String> types) {
        if (types.size() == 1) return types.getFirst();
        if (block instanceof EntityBlock factory) {
            var entity = factory.newBlockEntity(BlockPos.ZERO, block.defaultBlockState());
            if (entity != null) {
                var key = BuiltInRegistries.BLOCK_ENTITY_TYPE.getKey(entity.getType());
                if (key != null && types.contains(key.toString())) return key.toString();
            }
            // Moving blocks can create their entity only during movement. A unique
            // ticker still identifies the type the block actually accepts.
            var ticking = types.stream().filter(name -> {
                var type = BuiltInRegistries.BLOCK_ENTITY_TYPE.getValue(Identifier.parse(name));
                return factory.getTicker(level, block.defaultBlockState(), type) != null;
            }).toList();
            if (ticking.size() == 1) return ticking.getFirst();
        }
        throw new IllegalStateException("Ambiguous block entity for " + id + " " + types);
    }
}
