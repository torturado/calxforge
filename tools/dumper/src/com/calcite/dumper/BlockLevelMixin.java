package com.calcite.dumper.worker;

import com.calcite.dumper.BlockInteraction;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LevelAccessor;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(Level.class)
abstract class BlockLevelMixin implements LevelAccessor {
    @Override public long getGameTime() {
        var view = BlockInteraction.view((Level) (Object) this);
        return view == null ? LevelAccessor.super.getGameTime() : view.gameTime();
    }

    @Override public boolean hasChunk(int x, int z) {
        var view = BlockInteraction.view((Level) (Object) this);
        if (view == null) return LevelAccessor.super.hasChunk(x, z);
        return SectionPos.blockToSectionCoord(view.pos().getX()) == x
                && SectionPos.blockToSectionCoord(view.pos().getZ()) == z;
    }

    @Override public boolean hasNeighborSignal(BlockPos pos) {
        var view = BlockInteraction.view((Level) (Object) this, pos);
        return view == null ? LevelAccessor.super.hasNeighborSignal(pos) : view.power() > 0;
    }

    @Override public int getBestNeighborSignal(BlockPos pos) {
        var view = BlockInteraction.view((Level) (Object) this, pos);
        if (view == null) return LevelAccessor.super.getBestNeighborSignal(pos);
        return view.power();
    }

    @Inject(method = "isLoaded", at = @At("HEAD"), cancellable = true)
    private void calxforge$loaded(BlockPos pos, CallbackInfoReturnable<Boolean> ci) {
        var view = BlockInteraction.view((Level) (Object) this);
        if (view != null) ci.setReturnValue(view.pos().equals(pos));
    }

    @Inject(method = "getBlockState", at = @At("HEAD"), cancellable = true)
    private void calxforge$state(BlockPos pos, CallbackInfoReturnable<BlockState> ci) {
        var view = BlockInteraction.view((Level) (Object) this, pos);
        if (view != null) ci.setReturnValue(view.state());
    }

    @Inject(method = "getFluidState", at = @At("HEAD"), cancellable = true)
    private void calxforge$fluid(BlockPos pos, CallbackInfoReturnable<FluidState> ci) {
        var view = BlockInteraction.view((Level) (Object) this, pos);
        if (view != null) ci.setReturnValue(view.state().getFluidState());
    }

    @Inject(method = "getBlockEntity", at = @At("HEAD"), cancellable = true)
    private void calxforge$entity(BlockPos pos, CallbackInfoReturnable<BlockEntity> ci) {
        var view = BlockInteraction.view((Level) (Object) this, pos);
        if (view != null) ci.setReturnValue(view.entity());
    }

    @Inject(method = "setBlock", at = @At("HEAD"), cancellable = true)
    private void calxforge$setState(BlockPos pos, BlockState state, int flags, int recursion,
                                   CallbackInfoReturnable<Boolean> ci) {
        var view = BlockInteraction.view((Level) (Object) this, pos);
        if (view == null) return;
        if (!view.ticking() || view.state().getBlock() != state.getBlock()
                || !view.entity().isValidBlockState(state)) {
            throw new UnsupportedOperationException("Cannot replace native block at " + pos);
        }
        boolean changed = view.state() != state;
        if (changed) view.entity().setBlockState(state);
        ci.setReturnValue(changed);
    }

    // The response carries the complete save and state. Calcite owns chunk dirtiness and neighbors.
    @Inject(method = "blockEntityChanged", at = @At("HEAD"), cancellable = true)
    private void calxforge$dirty(BlockPos pos, CallbackInfo ci) {
        if (BlockInteraction.view((Level) (Object) this, pos) != null) ci.cancel();
    }

    @Inject(method = "updateNeighbourForOutputSignal", at = @At("HEAD"), cancellable = true)
    private void calxforge$comparator(BlockPos pos, Block block, CallbackInfo ci) {
        if (BlockInteraction.view((Level) (Object) this, pos) != null) ci.cancel();
    }

    @Inject(method = "destroyBlock", at = @At("HEAD"))
    private void calxforge$blockWrite(CallbackInfoReturnable<Boolean> ci) {
        BlockInteraction.rejectWrite();
    }

    @Inject(method = {"setBlockEntity", "removeBlockEntity"}, at = @At("HEAD"))
    private void calxforge$entityWrite(CallbackInfo ci) {
        BlockInteraction.rejectWrite();
    }
}
