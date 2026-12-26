package com.calcite.integrated.mixin;

import com.calcite.integrated.Calcite;
import net.minecraft.world.TickRateManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(TickRateManager.class)
abstract class TickRateMixin {
    @Shadow protected boolean isFrozen;
    @Shadow protected boolean runGameElements;
    @Shadow protected int frozenTicksToRun;

    @Inject(method = "tick", at = @At("HEAD"), cancellable = true)
    private void calxforge$tick(CallbackInfo ci) {
        long state = Calcite.tick(isFrozen, frozenTicksToRun);
        if (state < 0) throw new IllegalStateException("Calcite tick manager stopped");
        frozenTicksToRun = (int) state;
        runGameElements = (state >>> 32) != 0;
        ci.cancel();
    }
}
