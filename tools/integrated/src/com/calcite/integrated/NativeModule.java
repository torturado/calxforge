package com.calcite.integrated;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.SymbolLookup;
import java.lang.invoke.MethodHandle;
import java.nio.file.Path;
import java.util.concurrent.locks.StampedLock;

import static java.lang.foreign.ValueLayout.JAVA_INT;

/** One server-lifetime Calx runtime. Drain active Netty and generation calls
 * before shutdown. Late tasks can still take the original Java path. */
final class NativeModule implements AutoCloseable {
    private final SymbolLookup library;
    private final MethodHandle shutdown;
    private final StampedLock lifecycle = new StampedLock();
    private final String name;
    private boolean closed;

    NativeModule(String name) {
        this.name = name;
        library = SymbolLookup.libraryLookup(Path.of("libcalcite_" + name + ".so").toAbsolutePath(), Arena.global());
        shutdown = bind("calx_shutdown", FunctionDescriptor.of(JAVA_INT));
        try {
            bind("calx_init", FunctionDescriptor.ofVoid()).invokeExact();
        } catch (Throwable failure) {
            throw new ExceptionInInitializerError(failure);
        }
    }

    MethodHandle bind(String symbol, FunctionDescriptor descriptor) {
        return Linker.nativeLinker().downcallHandle(library.findOrThrow(symbol), descriptor);
    }

    long enter() {
        long stamp = lifecycle.readLock();
        if (!closed) return stamp;
        lifecycle.unlockRead(stamp);
        return 0;
    }

    void leave(long stamp) {
        lifecycle.unlockRead(stamp);
    }

    @Override
    public void close() {
        long stamp = lifecycle.writeLock();
        try {
            if (closed) return;
            closed = true;
            int status = (int) shutdown.invokeExact();
            if (status != 0) throw new IllegalStateException("Calx shutdown status " + status);
        } catch (Throwable failure) {
            throw new IllegalStateException("Calcite " + name + " shutdown failed", failure);
        } finally {
            lifecycle.unlockWrite(stamp);
        }
    }
}
