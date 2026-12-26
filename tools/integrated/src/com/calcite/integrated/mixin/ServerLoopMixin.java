package com.calcite.integrated.mixin;

import com.calcite.integrated.ServerLoop;
import com.mojang.logging.LogUtils;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.ServerTickRateManager;
import net.minecraft.util.Util;
import net.minecraft.util.profiling.Profiler;
import net.minecraft.util.profiling.ProfilerFiller;
import net.minecraft.util.profiling.jfr.JvmProfiler;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

@Mixin(MinecraftServer.class)
abstract class ServerLoopMixin implements ServerLoop.Host {
    @Shadow private volatile boolean running;
    @Shadow private volatile boolean isReady;
    @Shadow private boolean debugCommandProfilerDelayStart;
    @Shadow protected long nextTickTimeNanos;
    @Shadow private long lastOverloadWarningNanos;
    @Shadow private long delayedTasksMaxNextTickTimeNanos;
    @Shadow private boolean mayHaveDelayedTasks;
    @Shadow private float smoothedTickTimeMillis;
    @Shadow public abstract boolean isPaused();
    @Shadow public abstract ServerTickRateManager tickRateManager();
    @Shadow protected abstract void processPacketsAndTick(boolean sprint);
    @Shadow protected abstract void waitUntilNextTick();
    @Shadow protected abstract void endMetricsRecordingTick();
    @Shadow protected abstract ProfilerFiller createProfiler();
    @Shadow protected abstract void startMeasuringTaskExecutionTime();
    @Shadow protected abstract void finishMeasuringTaskExecutionTime();
    @Shadow protected abstract void logFullTickTime();

    // Enter after initialization and leave through NeoForge's own shutdown
    // and crash handling. The /debug start transition needs one JVM iteration
    // to construct its private TimeProfiler before handing control back.
    @Redirect(method = "runServer", at = @At(value = "FIELD", target = "Lnet/minecraft/server/MinecraftServer;running:Z"))
    private boolean calcite$run(MinecraftServer server) throws Throwable {
        if (running && !debugCommandProfilerDelayStart) {
            new ServerLoop(this).run(nextTickTimeNanos);
        }
        return running;
    }

    @Override
    public long calcite$plan() {
        if (!running || debugCommandProfilerDelayStart) return -1;
        ServerTickRateManager rate = tickRateManager();
        if (!isPaused() && rate.isSprinting() && rate.checkShouldSprintThisTick()) return 0;
        return rate.nanosecondsPerTick();
    }

    @Override
    public void calcite$simulate(long deadline, long duration, long skipped) {
        boolean sprint = duration == 0;
        if (skipped > 0) LogUtils.getLogger().warn("Calcite is {} ticks behind schedule", skipped);
        if (sprint || skipped > 0) lastOverloadWarningNanos = deadline - duration;
        nextTickTimeNanos = deadline;
        try (var scope = Profiler.use(createProfiler())) {
            processPacketsAndTick(sprint);
            var profiler = Profiler.get();
            profiler.push("nextTickWait");
            mayHaveDelayedTasks = true;
            delayedTasksMaxNextTickTimeNanos = Math.max(Util.getNanos() + duration, nextTickTimeNanos);
            startMeasuringTaskExecutionTime();
            waitUntilNextTick();
            finishMeasuringTaskExecutionTime();
            if (sprint) tickRateManager().endTickWork();
            profiler.pop();
            logFullTickTime();
        } finally {
            endMetricsRecordingTick();
        }
        isReady = true;
        JvmProfiler.INSTANCE.onServerTick(smoothedTickTimeMillis);
    }
}
