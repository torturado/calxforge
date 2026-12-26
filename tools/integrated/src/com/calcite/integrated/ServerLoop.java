package com.calcite.integrated;

import com.mojang.logging.LogUtils;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.SymbolLookup;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.nio.file.Path;
import net.minecraft.util.Util;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;

/** Scoped callbacks on the dedicated server thread. Java exceptions must never
 * unwind through the native scheduler, including exceptions raised by mods. */
public final class ServerLoop {
    public interface Host {
        long calcite$plan();
        void calcite$simulate(long deadline, long duration, long skipped);
    }

    private static final Linker LINKER = Linker.nativeLinker();
    private static final SymbolLookup LIBRARY = SymbolLookup.libraryLookup(
            Path.of("libcalcite_scheduler.so").toAbsolutePath(), Arena.global());
    private static final MethodHandle RUN = LINKER.downcallHandle(LIBRARY.findOrThrow("calcite_run"),
            FunctionDescriptor.of(JAVA_LONG, JAVA_LONG, ADDRESS, ADDRESS, ADDRESS));

    private final Host host;
    private Throwable failure;

    public ServerLoop(Host host) {
        this.host = host;
    }

    private long clock() {
        try {
            return Util.getNanos();
        } catch (Throwable error) {
            failure = error;
            return 0;
        }
    }

    private long plan() {
        if (failure != null) return -1;
        try {
            return host.calcite$plan();
        } catch (Throwable error) {
            failure = error;
            return -1;
        }
    }

    private int tick(long deadline, long duration, long skipped) {
        if (failure != null) return 0;
        try {
            host.calcite$simulate(deadline, duration, skipped);
            return 1;
        } catch (Throwable error) {
            failure = error;
            return 0;
        }
    }

    public void run(long first) throws Throwable {
        var lookup = MethodHandles.lookup();
        var nanos = FunctionDescriptor.of(JAVA_LONG);
        var simulate = FunctionDescriptor.of(JAVA_INT, JAVA_LONG, JAVA_LONG, JAVA_LONG);
        try (var arena = Arena.ofConfined()) {
            var clock = LINKER.upcallStub(lookup.findVirtual(ServerLoop.class, "clock", nanos.toMethodType())
                    .bindTo(this), nanos, arena);
            var plan = LINKER.upcallStub(lookup.findVirtual(ServerLoop.class, "plan", nanos.toMethodType())
                    .bindTo(this), nanos, arena);
            var tick = LINKER.upcallStub(lookup.findVirtual(ServerLoop.class, "tick", simulate.toMethodType())
                    .bindTo(this), simulate, arena);
            LINKER.downcallHandle(LIBRARY.findOrThrow("calx_init"), FunctionDescriptor.ofVoid()).invokeExact();
            long ticks;
            int status;
            try {
                ticks = (long) RUN.invokeExact(first, clock, plan, tick);
            } finally {
                status = (int) LINKER.downcallHandle(LIBRARY.findOrThrow("calx_shutdown"),
                        FunctionDescriptor.of(JAVA_INT)).invokeExact();
            }
            if (failure != null) throw failure;
            if (ticks < 0 || status != 0) throw new IllegalStateException("Calcite scheduler stopped with status " + status);
            LogUtils.getLogger().info("Calcite dispatched {} server ticks", ticks);
        }
    }
}
