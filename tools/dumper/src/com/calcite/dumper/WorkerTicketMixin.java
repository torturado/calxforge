package com.calcite.dumper.worker;

import com.calcite.dumper.BlockInteraction;
import net.minecraft.world.level.TicketStorage;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(TicketStorage.class)
abstract class WorkerTicketMixin {
    // Both synchronous chunk requests and explicit mod tickets converge here.
    @Inject(method = "addTicket(JLnet/minecraft/server/level/Ticket;)Z", at = @At("HEAD"))
    private void calxforge$rejectTicket(CallbackInfoReturnable<Boolean> ci) {
        BlockInteraction.checkTerrainAccess();
        throw new UnsupportedOperationException("The native callback worker cannot load chunks");
    }
}
