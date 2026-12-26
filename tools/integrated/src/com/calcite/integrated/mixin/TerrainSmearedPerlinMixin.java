package com.calcite.integrated.mixin;

import com.calcite.integrated.Terrain;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.levelgen.densityfunction.DensityBuffer;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.synth.PerlinNoise;
import net.minecraft.world.level.levelgen.synth.SmearedPerlinNoise;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(SmearedPerlinNoise.class)
abstract class TerrainSmearedPerlinMixin extends PerlinNoise {
    @Shadow @Final private double fudgeYScale;

    protected TerrainSmearedPerlinMixin(RandomSource random) {
        super(random);
    }

    @Inject(method = "addToVolume", at = @At("HEAD"), cancellable = true)
    private void calcite$addSmearedPerlin(DensityBuffer buffer, DensityVolume volume,
                                          double xzScale, double yScale, float amplitude, CallbackInfo callback) {
        if (getClass().equals(SmearedPerlinNoise.class) && fudgeYScale > 0 && Double.isFinite(fudgeYScale)
                && Terrain.addVolume(perms, offsetX, offsetY, offsetZ, fudgeYScale,
                        buffer, volume, xzScale, yScale, amplitude)) {
            callback.cancel();
        }
    }
}
