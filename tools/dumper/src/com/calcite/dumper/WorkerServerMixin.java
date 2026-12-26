package com.calcite.dumper.worker;

import com.mojang.logging.LogUtils;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.dedicated.DedicatedPlayerList;
import net.minecraft.server.dedicated.DedicatedServer;
import net.minecraft.world.level.storage.PlayerDataStorage;
import net.neoforged.neoforge.server.ServerLifecycleHooks;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(MinecraftServer.class)
abstract class WorkerServerMixin {
    @Shadow @Final protected PlayerDataStorage playerDataStorage;
    @Shadow protected abstract void createLevels();

    // Keep runServer's lifecycle, crash handling and teardown. DedicatedServer.initServer
    // would start the console, game listener, query/RCON, LAN pinger and watchdog.
    @Redirect(method = "runServer", at = @At(value = "INVOKE", target = "Lnet/minecraft/server/MinecraftServer;initServer()Z"))
    private boolean calxforge$initialize(MinecraftServer server) {
        if (!Boolean.getBoolean("calxforge.native") || !Boolean.getBoolean("calxforge.runtime")
                || System.getProperty("calxforge.socket", "").isBlank()) {
            throw new IllegalStateException("The callback worker requires a native runtime socket");
        }
        var dedicated = (DedicatedServer) server;
        server.setPlayerList(new DedicatedPlayerList(dedicated, server.registries(), playerDataStorage));
        ServerLifecycleHooks.handleServerAboutToStart(server);
        // FakePlayer and level-load callbacks need dimension contexts. Skip both
        // spawn selection in createLevels and ticket activation in prepareLevels.
        server.getWorldData().overworldData().setInitialized(true);
        createLevels();
        // A fresh worker already has level.dat. Persist its matching dimension
        // settings before accepting callbacks so an interrupted first run can reopen.
        server.getDataStorage().saveAndJoin();
        ServerLifecycleHooks.handleServerStarting(server);
        return true;
    }

    @Redirect(method = "runServer", at = @At(value = "FIELD", target = "Lnet/minecraft/server/MinecraftServer;running:Z"))
    private boolean calxforge$processRequests(MinecraftServer server) {
        server.managedBlock(() -> !server.isRunning());
        int chunks = 0;
        for (var level : server.getAllLevels()) chunks += level.getChunkSource().getLoadedChunksCount();
        LogUtils.getLogger().info("CalxForge worker stopped with {} ticks and {} loaded chunks", server.getTickCount(), chunks);
        return false;
    }

    // Submitting a callback unparks the server thread. External shutdown can
    // also clear the running flag without queuing a task.
    @Inject(method = "waitForTasks", at = @At("HEAD"), cancellable = true)
    private void calxforge$waitForRequests(CallbackInfo ci) {
        LockSupport.parkNanos(TimeUnit.SECONDS.toNanos(1));
        ci.cancel();
    }

    @Inject(method = "saveAllChunks", at = @At("HEAD"), cancellable = true)
    private void calxforge$skipWorldSave(CallbackInfoReturnable<Boolean> ci) {
        ci.setReturnValue(false);
    }
}
