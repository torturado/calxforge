package com.calcite.dumper.worker;

import com.calcite.dumper.BlockInteraction;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ServerLevel.class)
abstract class MachineServerLevelMixin {
    @Inject(method = "sendBlockUpdated", at = @At("HEAD"), cancellable = true)
    private void calxforge$blockUpdate(BlockPos pos, BlockState before, BlockState after, int flags, CallbackInfo ci) {
        if (BlockInteraction.view((ServerLevel) (Object) this, pos) != null) ci.cancel();
    }
}
