package com.calcite.dumper.worker;

import com.calcite.dumper.FeatureRuntime;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.LevelAccessor;
import net.minecraft.world.level.chunk.BulkSectionAccess;
import net.minecraft.world.level.chunk.LevelChunkSection;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(BulkSectionAccess.class)
abstract class FeatureSectionMixin {
    @Shadow @Final private LevelAccessor level;

    @Inject(method = "getSection", at = @At("HEAD"), cancellable = true)
    private void calxforge$section(BlockPos pos, CallbackInfoReturnable<LevelChunkSection> ci) {
        if (level instanceof FeatureRuntime.Region region) ci.setReturnValue(region.section(pos));
    }
}
