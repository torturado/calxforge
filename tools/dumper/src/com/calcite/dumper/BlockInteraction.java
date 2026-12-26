package com.calcite.dumper;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtOps;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.item.context.UseOnContext;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.common.CommonHooks;

/** The NeoForge hooks preceding native block use. The worker never installs a block in a chunk. */
public record BlockInteraction(InteractionHand hand, BlockHitResult hit, BlockState state, CompoundTag tag) {
    public record Snapshot(BlockState initialState, BlockEntity entity, int power) {
        private static final Snapshot AIR = new Snapshot(Blocks.AIR.defaultBlockState(), null, 0);

        public BlockState state() {
            return entity == null ? initialState : entity.getBlockState();
        }

        public void blockUpdated() {
            if (entity != null) MachineRuntime.blockUpdated(entity);
        }
    }

    public record View(Map<BlockPos, Snapshot> blocks, Set<Long> chunks, Map<Long, Integer> heights, long gameTime,
                       boolean ticking, boolean single) {
        static View single(BlockPos pos, Snapshot block, long time) {
            return new View(Map.of(pos, block), Set.of(ChunkPos.pack(pos)), Map.of(), time, false, true);
        }

        View at(long time, boolean ticking) {
            return new View(blocks, chunks, heights, time, ticking, single);
        }

        public Snapshot block(BlockPos pos) {
            var block = blocks.get(pos);
            if (block != null) return block;
            if (single) throw new UnsupportedOperationException("Block outside native snapshot at " + pos);
            return Snapshot.AIR;
        }

        public boolean hasChunk(int x, int z) {
            return chunks.contains(ChunkPos.pack(x, z));
        }

        public Integer height(int x, int z) {
            return heights.get(ChunkPos.pack(x, z));
        }
    }

    static final ScopedValue<Map<Level, View>> ACTIVE = ScopedValue.newInstance();
    private static final ScopedValue<AtomicBoolean> WITHOUT_TERRAIN = ScopedValue.newInstance();

    // A standalone payload has no authoritative block position. Reject the
    // entire result even if the mod catches the exception inside its handler.
    static boolean withoutTerrain(Runnable action) {
        var attempted = new AtomicBoolean();
        try {
            ScopedValue.where(WITHOUT_TERRAIN, attempted).run(action);
        } catch (RuntimeException e) {
            if (!attempted.get()) throw e;
        }
        return !attempted.get();
    }

    public static void checkTerrainAccess() {
        if (WITHOUT_TERRAIN.isBound()) {
            WITHOUT_TERRAIN.get().set(true);
            throw new UnsupportedOperationException("Play payload requires native terrain");
        }
    }

    static BlockInteraction read(FriendlyByteBuf in) {
        var hand = in.readEnum(InteractionHand.class);
        var face = in.readEnum(Direction.class);
        var pos = new BlockPos(in.readInt(), in.readInt(), in.readInt());
        var location = Vec3.atLowerCornerOf(pos).add(in.readFloat(), in.readFloat(), in.readFloat());
        var hit = new BlockHitResult(location, face, pos, in.readBoolean(), in.readBoolean());
        var state = in.readWithCodec(NbtOps.INSTANCE, BlockState.FULL_CODEC, NbtAccounter.defaultQuota());
        return new BlockInteraction(hand, hit, state, MachineRuntime.readSaved(in));
    }

    public static View view(Level level) {
        checkTerrainAccess();
        return activeView(level);
    }

    // The level clock is supplied by Calcite even when there is no block view.
    public static View activeView(Level level) {
        if (!ACTIVE.isBound()) return null;
        var view = ACTIVE.get().get(level);
        if (view == null) throw new UnsupportedOperationException("Outside native dimension");
        return view;
    }

    public static void rejectWrite() {
        checkTerrainAccess();
        if (ACTIVE.isBound()) throw new UnsupportedOperationException("Native block snapshot is read-only");
    }

    boolean interact(ServerPlayer player) {
        var level = player.level();
        var pos = hit.getBlockPos();
        if (tag != null && !BuiltInRegistries.BLOCK.getKey(state.getBlock()).getNamespace().equals("minecraft")) {
            var entity = MachineRuntime.machine(level, pos, state, tag);
            return MachineRuntime.withMachine(entity, () -> interact(player, entity));
        }
        // A modded item can also be used on a vanilla container. Calcite never sends
        // machine unloads for those, so keep that snapshot local to the interaction.
        var entity = tag == null ? null : BlockEntity.loadStatic(pos, state, tag, level.registryAccess());
        if (entity == null && (tag != null || state.hasBlockEntity())) {
            throw new IllegalArgumentException("Missing or unreadable block entity at " + pos);
        }
        var view = View.single(pos, new Snapshot(state, entity, 0), level.getGameTime());
        return ScopedValue.where(ACTIVE, Map.of(level, view)).call(() -> {
            if (entity == null) return dispatch(player);
            if (!entity.isValidBlockState(state)) throw new IllegalArgumentException("Wrong block entity at " + pos);
            entity.setLevel(level);
            return interact(player, entity);
        });
    }

    private boolean interact(ServerPlayer player, BlockEntity entity) {
        // Compare the mod's own normalized saves. Never commit inventory effects from
        // a callback that also changed a container we cannot write back atomically.
        var registries = player.level().registryAccess();
        var before = entity.saveWithFullMetadata(registries).copy();
        boolean stop = dispatch(player);
        if (entity.isRemoved() || entity.getBlockState() != state
                || !before.equals(entity.saveWithFullMetadata(registries))) {
            throw new UnsupportedOperationException("Native block entity changed at " + hit.getBlockPos());
        }
        return stop;
    }

    private boolean dispatch(ServerPlayer player) {
        var event = CommonHooks.onRightClickBlock(player, hand, hit.getBlockPos(), hit);
        // Calcite's continuation runs block and item together. A partial veto must
        // not let the prohibited half through.
        if (event.isCanceled() || event.getUseBlock().isFalse() || event.getUseItem().isFalse()) return true;
        if (player.isSpectator()) return false;
        var stack = player.getItemInHand(hand);
        return stack.onItemUseFirst(new UseOnContext(player, hand, hit)) != InteractionResult.PASS;
    }
}
