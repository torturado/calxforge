package com.calcite.dumper.worker;

import com.calcite.dumper.BlockInteraction;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(ServerLevel.class)
abstract class MachineServerLevelMixin {
    @Inject(method = "sendBlockUpdated", at = @At("HEAD"), cancellable = true)
    private void calxforge$blockUpdate(BlockPos pos, BlockState before, BlockState after, int flags, CallbackInfo ci) {
        var view = BlockInteraction.view((ServerLevel) (Object) this);
        if (view == null) return;
        var block = view.blocks().get(pos);
        if (block != null) block.blockUpdated();
        ci.cancel();
    }

    @Inject(method = "isPositionEntityTicking", at = @At("HEAD"), cancellable = true)
    private void calxforge$ticking(BlockPos pos, CallbackInfoReturnable<Boolean> ci) {
        var view = BlockInteraction.view((ServerLevel) (Object) this);
        if (view != null) ci.setReturnValue(view.blocks().containsKey(pos));
    }
}
