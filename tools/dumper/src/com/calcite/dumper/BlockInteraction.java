package com.calcite.dumper;

import java.util.Map;
import java.util.Set;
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
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.context.UseOnContext;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.common.CommonHooks;

/** The NeoForge hooks preceding native block use. The worker never installs a block in a chunk. */
public record BlockInteraction(InteractionHand hand, BlockHitResult hit, BlockState state, CompoundTag tag,
                               InteractionRegion region) {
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
                       boolean ticking, boolean single, InteractionRegion region) {
        View(Map<BlockPos, Snapshot> blocks, Set<Long> chunks, Map<Long, Integer> heights, long gameTime,
             boolean ticking, boolean single) {
            this(blocks, chunks, heights, gameTime, ticking, single, null);
        }

        static View single(BlockPos pos, Snapshot block, long time) {
            return new View(Map.of(pos, block), Set.of(ChunkPos.pack(pos)), Map.of(), time, false, true);
        }

        View at(long time, boolean ticking) {
            return new View(blocks, chunks, heights, time, ticking, single, region);
        }

        public Snapshot block(BlockPos pos) {
            var block = blocks.get(pos);
            if (block != null) return block;
            if (single || region != null) throw unsupported("Block outside native snapshot at " + pos);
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

    // WorkerTicketMixin also intercepts requests made directly through the chunk source.
    public static void checkTerrainAccess() {
        if (ACTIVE.isBound()) throw unsupported("Cannot load chunks in a native snapshot");
    }

    public static UnsupportedOperationException unsupported(String message) {
        var failure = new UnsupportedOperationException(message);
        if (ACTIVE.isBound()) {
            for (var view : ACTIVE.get().values()) {
                if (view.region() != null) view.region().reject(failure);
            }
        }
        return failure;
    }

    static BlockInteraction read(FriendlyByteBuf in) {
        var hand = in.readEnum(InteractionHand.class);
        var face = in.readEnum(Direction.class);
        var pos = new BlockPos(in.readInt(), in.readInt(), in.readInt());
        var location = Vec3.atLowerCornerOf(pos).add(in.readFloat(), in.readFloat(), in.readFloat());
        var hit = new BlockHitResult(location, face, pos, in.readBoolean(), in.readBoolean());
        var state = in.readWithCodec(NbtOps.INSTANCE, BlockState.FULL_CODEC, NbtAccounter.defaultQuota());
        var tag = MachineRuntime.readSaved(in);
        var region = InteractionRegion.read(in, pos, state);
        if (region != null && tag != null) throw new IllegalArgumentException("Unexpected block entity in placement region");
        return new BlockInteraction(hand, hit, state, tag, region);
    }

    void writePlacements(FriendlyByteBuf out) {
        if (region == null) out.writeVarInt(0);
        else region.writeChanges(out);
    }

    public static View view(Level level) {
        if (!ACTIVE.isBound()) return null;
        var view = ACTIVE.get().get(level);
        if (view == null) throw unsupported("Outside native dimension");
        return view;
    }

    public static void rejectWrite() {
        if (ACTIVE.isBound()) throw unsupported("Native block snapshot is read-only");
    }

    boolean interact(ServerPlayer player) {
        var level = player.level();
        var pos = hit.getBlockPos();
        if (region != null) return region.run(level, () -> dispatch(player));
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

    // Buttons and doors must run their native interaction before item use.
    // A subclass with neither hook (e.g. grass) inherits the same pass as stone.
    private boolean hasBlockUse() {
        for (Class<?> type = state.getBlock().getClass(); type != Block.class; type = type.getSuperclass()) {
            for (var method : type.getDeclaredMethods()) {
                if (method.getName().equals("useWithoutItem") || method.getName().equals("useItemOn")) return true;
            }
        }
        return false;
    }

    private boolean dispatch(ServerPlayer player) {
        var event = CommonHooks.onRightClickBlock(player, hand, hit.getBlockPos(), hit);
        // Calcite's continuation runs block and item together. A partial veto must
        // not let the prohibited half through.
        if (event.isCanceled() || event.getUseBlock().isFalse() || event.getUseItem().isFalse()) {
            if (region != null) region.checkSpawnResult(event.getCancellationResult());
            return true;
        }
        if (player.isSpectator()) return false;
        var stack = player.getItemInHand(hand);
        var context = new UseOnContext(player, hand, hit);
        var first = stack.onItemUseFirst(context);
        if (region != null) region.checkSpawnResult(first);
        if (first != InteractionResult.PASS) return true;
        if (region == null || (player.gameMode() != GameType.SURVIVAL && player.gameMode() != GameType.CREATIVE)
                || stack.isEmpty() || stack != player.getItemInHand(hand) || stack.getItem() instanceof BlockItem
                || BuiltInRegistries.ITEM.getKey(stack.getItem()).getNamespace().equals("minecraft")
                || !BuiltInRegistries.BLOCK.getKey(state.getBlock()).getNamespace().equals("minecraft") || hasBlockUse()
                || (!event.getUseItem().isTrue() && player.getCooldowns().isOnCooldown(stack))) return false;

        int count = stack.getCount();
        var result = stack.useOn(context);
        region.checkSpawnResult(result);
        if (player.hasInfiniteMaterials()) {
            stack.setCount(count);
        } else if (result instanceof InteractionResult.Success success && success.heldItemTransformedTo() != null) {
            player.setItemInHand(hand, success.heldItemTransformedTo());
        }
        return result != InteractionResult.PASS;
    }
}
