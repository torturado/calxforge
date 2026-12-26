package com.calcite.integrated.mixin;

import com.calcite.integrated.Terrain;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.levelgen.densityfunction.DensityBuffer;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.synth.GradientNoise;
import net.minecraft.world.level.levelgen.synth.PerlinNoise;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(PerlinNoise.class)
abstract class TerrainPerlinMixin extends GradientNoise {
    protected TerrainPerlinMixin(RandomSource random) {
        super(random);
    }

    @Inject(method = "addToVolume", at = @At("HEAD"), cancellable = true)
    private void calcite$addPerlin(DensityBuffer buffer, DensityVolume volume,
                                   double xzScale, double yScale, float amplitude, CallbackInfo callback) {
        if (getClass().equals(PerlinNoise.class) && Terrain.addVolume(perms, offsetX, offsetY, offsetZ, 0.0,
                buffer, volume, xzScale, yScale, amplitude)) {
            callback.cancel();
        }
    }
}
