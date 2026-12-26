package com.calcite.integrated.mixin;

import com.calcite.integrated.SpatialIndex;
import net.minecraft.util.AbortableIterationConsumer;
import net.minecraft.util.ClassInstanceMultiMap;
import net.minecraft.util.Continuation;
import net.minecraft.world.level.entity.EntityAccess;
import net.minecraft.world.level.entity.EntitySection;
import net.minecraft.world.phys.AABB;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(EntitySection.class)
abstract class SpatialSectionMixin<T extends EntityAccess> {
    @Shadow @Final private ClassInstanceMultiMap<T> storage;
    @Unique private final Thread calcite$owner = Thread.currentThread();
    @Unique private volatile SpatialIndex calcite$index;
    @Unique private int calcite$queries;

    @Inject(method = {"remove", "updateChunkStatus"}, at = @At("RETURN"))
    private void calcite$resetAfterChange(CallbackInfoReturnable<?> callback) {
        calcite$reset();
    }

    @Inject(method = "add", at = @At("RETURN"))
    private void calcite$resetAfterAdd(CallbackInfo callback) {
        calcite$reset();
    }

    @Unique
    private void calcite$reset() {
        calcite$index = null;
        calcite$queries = 0;
    }

    // Typed searches can run user-defined tryCast before checking the box.
    @Inject(method = "getEntities(Lnet/minecraft/world/phys/AABB;Lnet/minecraft/util/AbortableIterationConsumer;)Lnet/minecraft/util/Continuation;",
            at = @At("HEAD"), cancellable = true)
    private void calcite$skipEmpty(AABB query, AbortableIterationConsumer<T> consumer,
                                   CallbackInfoReturnable<Continuation> callback) {
        if (Thread.currentThread() != calcite$owner) {
            return;
        }
        SpatialIndex index = calcite$index;
        if (index == null || index.invalid()) {
            // Amortize rebuilding across repeated searches and bound the
            // batch size even in overcrowded sections.
            if (storage.size() < 4 || storage.size() > 256 || ++calcite$queries < 16) {
                return;
            }
            calcite$queries = 0;
            index = new SpatialIndex();
            calcite$index = index;
            index.build(storage);
        }
        if (index.excludes(query) && !index.invalid() && index == calcite$index) {
            callback.setReturnValue(Continuation.CONTINUE);
        }
    }
}
