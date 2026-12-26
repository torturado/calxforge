package com.calcite.integrated.mixin;

import com.calcite.integrated.SpatialIndex;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.AABB;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(Entity.class)
abstract class SpatialEntityMixin implements SpatialIndex.Member {
    @Unique private volatile SpatialIndex calcite$index;

    @Override
    public void calcite$watchBounds(SpatialIndex index) {
        SpatialIndex previous = calcite$index;
        if (previous != null && previous != index) {
            previous.invalidate();
        }
        calcite$index = index;
    }

    // Both movement within a section and pose/size changes write Entity.bb here.
    @Inject(method = "setBoundingBox", at = @At("RETURN"))
    private void calcite$boundsChanged(AABB box, CallbackInfo callback) {
        SpatialIndex index = calcite$index;
        // Only a new snapshot replaces the observer. Clearing it here could
        // detach one installed while this setter was completing.
        if (index != null && !index.invalid()) {
            index.invalidate();
        }
    }
}
