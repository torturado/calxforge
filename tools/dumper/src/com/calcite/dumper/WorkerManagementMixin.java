package com.calcite.dumper.worker;

import net.minecraft.server.jsonrpc.JsonRpc;
import net.minecraft.server.jsonrpc.ManagementServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(JsonRpc.class)
abstract class WorkerManagementMixin {
    // Main can start this listener before the dedicated server even exists.
    @Inject(method = "create", at = @At("HEAD"), cancellable = true)
    private static void calxforge$disableManagement(CallbackInfoReturnable<ManagementServer> ci) {
        ci.setReturnValue(null);
    }
}
