package com.calcite.dumper;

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
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.common.CommonHooks;

/** The NeoForge hooks preceding native block use. The worker never installs a block in a chunk. */
public record BlockInteraction(InteractionHand hand, BlockHitResult hit, BlockState state, CompoundTag tag) {
    public record View(Level level, BlockPos pos, BlockState initialState, BlockEntity entity,
                       long gameTime, int power, boolean ticking) {
        public BlockState state() {
            return entity == null ? initialState : entity.getBlockState();
        }
    }

    static final ScopedValue<View> ACTIVE = ScopedValue.newInstance();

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
        if (!ACTIVE.isBound()) return null;
        var view = ACTIVE.get();
        if (view.level() != level) throw new UnsupportedOperationException("Outside native dimension");
        return view;
    }

    public static View view(Level level, BlockPos pos) {
        var view = view(level);
        if (view != null && !view.pos().equals(pos)) {
            throw new UnsupportedOperationException("Block outside native snapshot at " + pos);
        }
        return view;
    }

    public static void rejectWrite() {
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
        var view = new View(level, pos, state, entity, level.getGameTime(), 0, false);
        return ScopedValue.where(ACTIVE, view).call(() -> {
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
