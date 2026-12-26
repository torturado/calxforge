package com.calcite.dumper.worker;

import com.calcite.dumper.BlockInteraction;
import net.minecraft.core.BlockPos;
import net.minecraft.world.Difficulty;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LevelAccessor;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.material.FluidState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(Level.class)
abstract class BlockLevelMixin implements LevelAccessor {
    @Override public Difficulty getDifficulty() {
        var view = BlockInteraction.view((Level) (Object) this);
        return view == null || view.region() == null ? LevelAccessor.super.getDifficulty() : view.region().difficulty;
    }

    @Override public long getGameTime() {
        var view = BlockInteraction.view((Level) (Object) this);
        return view == null ? LevelAccessor.super.getGameTime() : view.gameTime();
    }

    @Override public boolean hasChunk(int x, int z) {
        var view = BlockInteraction.view((Level) (Object) this);
        return view == null ? LevelAccessor.super.hasChunk(x, z) : view.hasChunk(x, z);
    }

    @Override public boolean canSeeSky(BlockPos pos) {
        var level = (Level) (Object) this;
        var view = BlockInteraction.view(level);
        if (view == null) return LevelAccessor.super.canSeeSky(pos);
        // Calcite supplies the motion-blocking height, not a light engine.
        var height = view.height(pos.getX(), pos.getZ());
        return height != null && level.dimensionType().hasSkyLight() && pos.getY() >= height;
    }

    @Inject(method = "getHeight", at = @At("HEAD"), cancellable = true)
    private void calxforge$height(Heightmap.Types type, int x, int z, CallbackInfoReturnable<Integer> ci) {
        var level = (Level) (Object) this;
        var view = BlockInteraction.view(level);
        if (view == null) return;
        var height = view.height(x, z);
        ci.setReturnValue(height == null ? level.getMinY() : height);
    }

    @Inject(method = "getChunk(IILnet/minecraft/world/level/chunk/status/ChunkStatus;Z)Lnet/minecraft/world/level/chunk/ChunkAccess;",
            at = @At("HEAD"), cancellable = true)
    private void calxforge$chunk(int x, int z, ChunkStatus status, boolean create, CallbackInfoReturnable<ChunkAccess> ci) {
        if (BlockInteraction.view((Level) (Object) this) == null) return;
        if (create) throw BlockInteraction.unsupported("Cannot create chunks in a native snapshot");
        ci.setReturnValue(null);
    }

    // EntityType.getYOffset reads collision shapes through this BlockGetter.
    // Level.getBlockState below resolves those reads against the staged blocks.
    @Inject(method = "getChunkForCollisions", at = @At("HEAD"), cancellable = true)
    private void calxforge$collisionBlocks(int x, int z, CallbackInfoReturnable<BlockGetter> ci) {
        var level = (Level) (Object) this;
        var view = BlockInteraction.view(level);
        if (view != null && view.region() != null && view.region().writable) ci.setReturnValue(level);
    }

    // CommonHooks.onPlaceItemIntoWorld fetches a chunk solely for markAndNotifyBlock
    // after the place events succeed. Calcite notifies neighbors after the batch commits.
    @Inject(method = "getChunkAt", at = @At("HEAD"), cancellable = true)
    private void calxforge$placementChunk(BlockPos pos, CallbackInfoReturnable<LevelChunk> ci) {
        var level = (Level) (Object) this;
        var view = BlockInteraction.view(level);
        if (view == null || view.region() == null || !view.region().writable || level.captureBlockSnapshots) return;
        view.block(pos);
        ci.setReturnValue(null);
    }

    @Inject(method = "markAndNotifyBlock", at = @At("HEAD"), cancellable = true)
    private void calxforge$placementUpdate(BlockPos pos, LevelChunk chunk, BlockState before, BlockState after,
                                          int flags, int recursion, CallbackInfo ci) {
        var view = BlockInteraction.view((Level) (Object) this);
        if (view == null || view.region() == null) return;
        view.block(pos);
        ci.cancel();
    }

    @Override public boolean hasNeighborSignal(BlockPos pos) {
        var view = BlockInteraction.view((Level) (Object) this);
        return view == null ? LevelAccessor.super.hasNeighborSignal(pos) : view.block(pos).power() > 0;
    }

    @Override public int getBestNeighborSignal(BlockPos pos) {
        var view = BlockInteraction.view((Level) (Object) this);
        if (view == null) return LevelAccessor.super.getBestNeighborSignal(pos);
        return view.block(pos).power();
    }

    @Inject(method = "isLoaded", at = @At("HEAD"), cancellable = true)
    private void calxforge$loaded(BlockPos pos, CallbackInfoReturnable<Boolean> ci) {
        var view = BlockInteraction.view((Level) (Object) this);
        if (view != null) ci.setReturnValue(view.blocks().containsKey(pos));
    }

    @Inject(method = "getBlockState", at = @At("HEAD"), cancellable = true)
    private void calxforge$state(BlockPos pos, CallbackInfoReturnable<BlockState> ci) {
        var view = BlockInteraction.view((Level) (Object) this);
        if (view != null) ci.setReturnValue(view.block(pos).state());
    }

    @Inject(method = "getFluidState", at = @At("HEAD"), cancellable = true)
    private void calxforge$fluid(BlockPos pos, CallbackInfoReturnable<FluidState> ci) {
        var view = BlockInteraction.view((Level) (Object) this);
        if (view != null) ci.setReturnValue(view.block(pos).state().getFluidState());
    }

    @Inject(method = "getBlockEntity", at = @At("HEAD"), cancellable = true)
    private void calxforge$entity(BlockPos pos, CallbackInfoReturnable<BlockEntity> ci) {
        var view = BlockInteraction.view((Level) (Object) this);
        if (view != null) ci.setReturnValue(view.block(pos).entity());
    }

    @Inject(method = "setBlock", at = @At("HEAD"), cancellable = true)
    private void calxforge$setState(BlockPos pos, BlockState state, int flags, int recursion,
                                   CallbackInfoReturnable<Boolean> ci) {
        var level = (Level) (Object) this;
        var view = BlockInteraction.view(level);
        if (view == null) return;
        if (view.region() != null) {
            ci.setReturnValue(view.region().setBlock(level, pos, state, flags));
            return;
        }
        var block = view.block(pos);
        if (!view.ticking() || block.entity() == null || block.state().getBlock() != state.getBlock()
                || !block.entity().isValidBlockState(state)) {
            throw new UnsupportedOperationException("Cannot replace native block at " + pos);
        }
        boolean changed = block.state() != state;
        if (changed) {
            block.entity().setBlockState(state);
            block.blockUpdated();
            level.invalidateCapabilities(pos);
        }
        ci.setReturnValue(changed);
    }

    // A dirty save can wait for a checkpoint. Only client notifications request an update tag.
    @Inject(method = "blockEntityChanged", at = @At("HEAD"), cancellable = true)
    private void calxforge$dirty(BlockPos pos, CallbackInfo ci) {
        if (BlockInteraction.view((Level) (Object) this) != null) ci.cancel();
    }

    @Inject(method = "updateNeighbourForOutputSignal", at = @At("HEAD"), cancellable = true)
    private void calxforge$comparator(BlockPos pos, Block block, CallbackInfo ci) {
        if (BlockInteraction.view((Level) (Object) this) != null) ci.cancel();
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
