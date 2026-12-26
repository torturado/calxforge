package com.calcite.integrated;

import com.mojang.logging.LogUtils;
import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemoryLayout;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.invoke.MethodHandle;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import net.minecraft.util.Util;
import net.minecraft.world.level.ChunkPos;
import org.slf4j.Logger;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_BYTE;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;

/** A single Calcite RegionFile owned by Minecraft's existing region cache. */
public final class Regions implements AutoCloseable {
    private static final Logger LOG = LogUtils.getLogger();
    private static final SymbolLookup LIBRARY = SymbolLookup.libraryLookup(
            Path.of("libcalcite_regions.so").toAbsolutePath(), Arena.global());
    private static final MethodHandle INIT = bind("calx_init", FunctionDescriptor.ofVoid());
    private static final MethodHandle SHUTDOWN = bind("calx_shutdown", FunctionDescriptor.of(JAVA_INT));
    private static final MethodHandle OPEN = bind("regions_open", FunctionDescriptor.of(
            JAVA_LONG, JAVA_LONG, JAVA_LONG, JAVA_LONG, JAVA_LONG, JAVA_INT, JAVA_LONG));
    private static final MethodHandle HAS = bind("regions_has", FunctionDescriptor.of(
            JAVA_INT, ADDRESS, JAVA_INT, JAVA_INT, JAVA_INT));
    private static final MethodHandle READ = operation("read", JAVA_INT, JAVA_INT);
    private static final MethodHandle RELEASE = bind("regions_release", FunctionDescriptor.of(JAVA_INT, ADDRESS));
    private static final MethodHandle PREPARE = bind("regions_prepare", FunctionDescriptor.of(ADDRESS, ADDRESS, JAVA_LONG));
    private static final MethodHandle WRITE = operation("write", JAVA_INT, JAVA_INT, JAVA_INT, JAVA_LONG);
    private static final MethodHandle FLUSH = operation("flush");
    private static final MethodHandle CLOSE = operation("close");
    private static int openFiles;
    private static long totalReads;
    private static long totalWrites;

    private static MethodHandle bind(String name, FunctionDescriptor descriptor) {
        return Linker.nativeLinker().downcallHandle(LIBRARY.findOrThrow(name), descriptor);
    }

    private static MethodHandle operation(String name, MemoryLayout... arguments) {
        return bind("regions_" + name, FunctionDescriptor.of(JAVA_INT, ADDRESS)
                .appendArgumentLayouts(arguments).appendArgumentLayouts(JAVA_LONG));
    }

    private final Path path;
    private final Arena arena = Arena.ofShared();
    private final MemorySegment result = arena.allocate(256, Long.BYTES);
    private MemorySegment handle;
    private long reads;
    private long writes;

    public Regions(Path path, Path directory, boolean sync) throws IOException {
        this.path = path;
        try (Arena paths = Arena.ofConfined()) {
            MemorySegment name = paths.allocateFrom(path.toAbsolutePath().toString());
            MemorySegment folder = paths.allocateFrom(directory.toAbsolutePath().toString());
            synchronized (Regions.class) {
                if (openFiles == 0) INIT.invokeExact();
                long address = (long) OPEN.invokeExact(name.address(), name.byteSize() - 1,
                        folder.address(), folder.byteSize() - 1, sync ? 1 : 0, result.address());
                if (address == 0) {
                    if (openFiles == 0) shutdown();
                    throw new IOException("Opening " + path + " - " + result.getString(0));
                }
                handle = MemorySegment.ofAddress(address);
                openFiles++;
            }
        } catch (Throwable error) {
            arena.close();
            throw failure(error);
        }
    }

    private static void shutdown() throws Throwable {
        int status = (int) SHUTDOWN.invokeExact();
        if (status != 0) throw new IOException("Calcite region runtime stopped with status " + status);
    }

    private void requireOpen() throws IOException {
        if (handle == null) throw new IOException("Closed region file " + path);
    }

    private void check(int status) throws IOException {
        if (status < 0) {
            String reason = status == -3 ? "Calcite region runtime panicked" : result.getString(0);
            throw new IOException(path + " - " + reason);
        }
    }

    private static IOException failure(Throwable error) {
        if (error instanceof Error fatal) throw fatal;
        if (error instanceof IOException io) return io;
        return new IOException("Calling Calcite region storage", error);
    }

    public synchronized boolean has(ChunkPos pos, boolean verify) {
        if (handle == null) return false;
        try {
            int present = (int) HAS.invokeExact(handle, pos.x(), pos.z(), verify ? 1 : 0);
            check(present);
            return present == 1;
        } catch (Throwable error) {
            throw new IllegalStateException("Checking " + pos + " in " + path, error);
        }
    }

    public record Chunk(byte version, byte[] payload) {}

    public synchronized Chunk read(ChunkPos pos) throws IOException {
        requireOpen();
        try {
            int id = (int) READ.invokeExact(handle, pos.x(), pos.z(), result.address());
            if (id == -2) return null;
            if (id == -4) {
                LOG.error("Invalid chunk {} in {} - {}", pos, path, result.getString(0));
                return null;
            }
            check(id);
            byte[] bytes;
            try {
                long length = result.get(JAVA_LONG, Long.BYTES);
                bytes = result.get(ADDRESS, 0).reinterpret(length).toArray(JAVA_BYTE);
            } finally {
                check((int) RELEASE.invokeExact(handle));
            }
            reads++;
            return new Chunk((byte) id, bytes);
        } catch (Throwable error) {
            throw failure(error);
        }
    }

    public synchronized void write(ChunkPos pos, ByteBuffer record) throws IOException {
        requireOpen();
        long length = record == null ? 0 : record.remaining();
        if (record != null && length < 5) throw new IOException("Invalid chunk record at " + pos);
        try {
            if (record != null) {
                MemorySegment destination = (MemorySegment) PREPARE.invokeExact(handle, length);
                if (destination.equals(MemorySegment.NULL)) throw new IOException("Calcite failed to reserve chunk memory");
                try {
                    destination.reinterpret(length).copyFrom(MemorySegment.ofBuffer(record));
                } catch (Throwable error) {
                    check((int) RELEASE.invokeExact(handle));
                    throw error;
                }
            }
            int now = (int) (Util.getEpochMillis() / 1000);
            check((int) WRITE.invokeExact(handle, pos.x(), pos.z(), now, length, result.address()));
            if (record != null) {
                record.position(record.limit());
                writes++;
            }
        } catch (Throwable error) {
            throw failure(error);
        }
    }

    public synchronized void flush() throws IOException {
        requireOpen();
        try {
            check((int) FLUSH.invokeExact(handle, result.address()));
        } catch (Throwable error) {
            throw failure(error);
        }
    }

    @Override
    public synchronized void close() throws IOException {
        if (handle == null) return;
        try {
            try {
                check((int) CLOSE.invokeExact(handle, result.address()));
            } finally {
                handle = null;
                arena.close();
                synchronized (Regions.class) {
                    totalReads += reads;
                    totalWrites += writes;
                    if (--openFiles == 0) {
                        shutdown();
                        LOG.info("Calcite region files processed {} chunk reads and {} chunk writes", totalReads, totalWrites);
                        totalReads = 0;
                        totalWrites = 0;
                    }
                }
            }
        } catch (Throwable error) {
            throw failure(error);
        }
    }
}
