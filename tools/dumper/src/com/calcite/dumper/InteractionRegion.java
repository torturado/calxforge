package com.calcite.dumper;

import com.calcite.dumper.BlockInteraction.Snapshot;
import com.calcite.dumper.BlockInteraction.View;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.BooleanSupplier;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtOps;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.world.Difficulty;
import net.minecraft.world.DifficultyInstance;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.neoforged.neoforge.common.util.BlockSnapshot;

/** A bounded view for play payloads and staged item placements. */
public final class InteractionRegion {
    private static final int RADIUS = 4;
    private static final int SIDE = 2 * RADIUS + 1;
    private static final int MAX_CHANGES = 64;

    private final Map<BlockPos, Snapshot> blocks = new HashMap<>();
    private final Map<BlockPos, Snapshot> originals = new LinkedHashMap<>();
    private final Map<Long, Long> inhabitedTimes = new HashMap<>();
    private final long overworldClock;
    private final float moonBrightness;
    public final Difficulty difficulty;
    private Entity spawn;
    private UnsupportedOperationException failure;
    public final boolean writable;

    private InteractionRegion(boolean writable, Difficulty difficulty, long overworldClock, float moonBrightness) {
        this.writable = writable;
        this.difficulty = difficulty;
        this.overworldClock = overworldClock;
        this.moonBrightness = moonBrightness;
    }

    // Only the validated hit of a block interaction supplies a writable target.
    static InteractionRegion read(FriendlyByteBuf in, BlockPos center, BlockState target) {
        int radius = in.readVarInt();
        if (radius == 0 && target != null) return null;
        if (radius != RADIUS) throw new IllegalArgumentException("Invalid placement radius " + radius);
        int difficulty = in.readVarInt();
        long clock = in.readLong();
        float moon = in.readFloat();
        int chunkCount = in.readVarInt();
        if (difficulty < 0 || difficulty > Difficulty.HARD.getId() || !Float.isFinite(moon) || moon < 0 || moon > 1
                || chunkCount < 0 || chunkCount > 4) {
            throw new IllegalArgumentException("Invalid region difficulty");
        }
        var region = new InteractionRegion(target != null, Difficulty.byId(difficulty), clock, moon);
        var min = ChunkPos.containing(center.offset(-radius, 0, -radius));
        var max = ChunkPos.containing(center.offset(radius, 0, radius));
        for (int i = 0; i < chunkCount; i++) {
            int x = in.readInt();
            int z = in.readInt();
            long inhabited = in.readLong();
            if (x < min.x() || x > max.x() || z < min.z() || z > max.z()
                    || inhabited < 0 || region.inhabitedTimes.putIfAbsent(ChunkPos.pack(x, z), inhabited) != null) {
                throw new IllegalArgumentException("Invalid region chunk");
            }
        }
        int size = in.readVarInt();
        if (size < 0 || size > SIDE * SIDE * SIDE) throw new IllegalArgumentException("Invalid region palette size");
        var palette = new Snapshot[size + 1];
        var quota = NbtAccounter.defaultQuota();
        for (int i = 1; i <= size; i++) {
            var state = in.readWithCodec(NbtOps.INSTANCE, BlockState.FULL_CODEC, quota);
            if (state.hasBlockEntity()) throw new IllegalArgumentException("Block entity in placement palette");
            palette[i] = new Snapshot(state, null, 0);
        }
        for (int y = -radius; y <= radius; y++) {
            for (int z = -radius; z <= radius; z++) {
                for (int x = -radius; x <= radius; x++) {
                    int index = in.readVarInt();
                    if (index == 0) continue;
                    if (index < 0 || index > size) throw new IllegalArgumentException("Invalid placement palette index");
                    var pos = center.offset(x, y, z);
                    if (!region.inhabitedTimes.containsKey(ChunkPos.pack(pos))) {
                        throw new IllegalArgumentException("Missing difficulty data for region blocks");
                    }
                    region.blocks.put(pos, palette[index]);
                }
            }
        }
        var hit = region.blocks.get(center);
        if (target != null && (hit == null || hit.state() != target)) throw new IllegalArgumentException("Inconsistent placement target");
        return region;
    }

    public DifficultyInstance difficultyAt(BlockPos pos) {
        var inhabited = inhabitedTimes.get(ChunkPos.pack(pos));
        // ServerLevel uses zero inhabited time and moon brightness for absent chunks.
        return new DifficultyInstance(difficulty, overworldClock, inhabited == null ? 0 : inhabited,
                inhabited == null ? 0 : moonBrightness);
    }

    public void stageSpawn(Entity entity) {
        if (!writable || spawn != null || entity.isPassenger() || entity.isVehicle()
                || !blocks.containsKey(entity.blockPosition())) {
            throw BlockInteraction.unsupported("Unsupported native spawn at " + entity.blockPosition());
        }
        spawn = entity;
    }

    void checkSpawnResult(InteractionResult result) {
        if (spawn != null && result instanceof InteractionResult.Fail) {
            throw BlockInteraction.unsupported("Native interaction failed after spawning an entity");
        }
    }

    void reject(UnsupportedOperationException cause) {
        if (failure == null) failure = cause;
    }

    boolean rejected() {
        return failure != null;
    }

    boolean run(Level level, BooleanSupplier action) {
        if (level.captureBlockSnapshots || level.restoringBlockSnapshots || !level.capturedBlockSnapshots.isEmpty()) {
            throw new IllegalStateException("Nested block snapshot capture");
        }
        try {
            var view = new View(blocks, inhabitedTimes.keySet(), Map.of(), level.getGameTime(), false, false, this);
            boolean stop = ScopedValue.where(BlockInteraction.ACTIVE, Map.of(level, view)).call(() -> {
                boolean consumed = action.getAsBoolean();
                if (spawn != null && failure == null) {
                    // Save final mod state while terrain access is still bounded by the snapshot.
                    RuntimeInventory.saveSpawn(spawn);
                    if (!originals.isEmpty()) throw BlockInteraction.unsupported("Cannot combine spawn and placement");
                }
                return consumed;
            });
            // A handler may catch a failed terrain access after consuming items. Abort
            // the entire reply so Calcite cannot apply a partial inventory or world delta.
            if (failure != null) throw failure;
            return stop || spawn != null || !originals.isEmpty();
        } catch (RuntimeException cause) {
            if (spawn != null && failure == null) reject(new UnsupportedOperationException("Native spawn failed", cause));
            throw cause;
        } finally {
            level.captureBlockSnapshots = false;
            level.restoringBlockSnapshots = false;
            level.capturedBlockSnapshots.clear();
        }
    }

    public boolean setBlock(Level level, BlockPos pos, BlockState state, int flags) {
        if (!writable) throw BlockInteraction.unsupported("Payload region is read-only");
        pos = pos.immutable();
        var current = blocks.get(pos);
        var original = originals.getOrDefault(pos, current);
        if (original == null || !original.state().isAir() || !level.isInWorldBounds(pos)
                || (!level.captureBlockSnapshots && !level.restoringBlockSnapshots)) {
            throw BlockInteraction.unsupported("Cannot place at " + pos);
        }
        if (level.restoringBlockSnapshots) {
            // NeoForge restores the held stack count on a veto, but the item may
            // also have taken materials from other slots. Discard all those deltas.
            reject(new UnsupportedOperationException("Native placement cancelled by NeoForge"));
        }
        if (current.state() == state) return false;
        if (!state.isAir()) {
            // Restrict writes to plain cubes to exclude subclass placement and neighbor callbacks.
            if (state.getBlock().getClass() != Block.class || state.hasBlockEntity() || state.isRandomlyTicking()
                    || !BuiltInRegistries.BLOCK.getKey(state.getBlock()).getNamespace().equals("minecraft")
                    || !state.getFluidState().isEmpty() || !state.isCollisionShapeFullBlock(level, pos)) {
                throw BlockInteraction.unsupported("Unsupported placement " + state);
            }
            if (originals.size() >= MAX_CHANGES && !originals.containsKey(pos)) {
                throw BlockInteraction.unsupported("Too many native placements");
            }
        }
        if (level.captureBlockSnapshots) {
            level.capturedBlockSnapshots.add(BlockSnapshot.create(level.dimension(), level, pos, flags));
        }
        if (state.isAir()) {
            originals.remove(pos);
            blocks.put(pos, original);
        } else {
            originals.put(pos, original);
            blocks.put(pos, new Snapshot(state, null, 0));
        }
        return true;
    }

    void writeChanges(FriendlyByteBuf out) {
        out.writeVarInt(originals.size());
        for (var pos : originals.keySet()) {
            out.writeInt(pos.getX()).writeInt(pos.getY()).writeInt(pos.getZ());
            out.writeWithCodec(NbtOps.INSTANCE, BlockState.FULL_CODEC, blocks.get(pos).state());
        }
    }
}
