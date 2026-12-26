package com.calcite.dumper.worker;

import com.calcite.dumper.BlockInteraction;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.entity.EntityAccess;
import net.minecraft.world.level.entity.PersistentEntitySectionManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(PersistentEntitySectionManager.class)
abstract class WorkerEntityMixin {
    // NeoForge has accepted the join event. Keep addFreshEntity's success and
    // onAddedToLevel callback, but leave section storage entirely to Calcite.
    @Inject(method = "addEntityWithoutEvent", at = @At("HEAD"), cancellable = true)
    private void calxforge$stage(EntityAccess access, boolean loaded, CallbackInfoReturnable<Boolean> ci) {
        if (loaded || !(access instanceof Entity entity)) return;
        var view = BlockInteraction.view(entity.level());
        if (view == null || view.region() == null) return;
        view.region().stageSpawn(entity);
        ci.setReturnValue(true);
    }
}
