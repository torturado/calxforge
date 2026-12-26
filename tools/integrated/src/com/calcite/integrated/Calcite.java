package com.calcite.integrated;

import com.mojang.logging.LogUtils;
import io.netty.buffer.ByteBuf;
import io.netty.handler.codec.DecoderException;
import io.netty.handler.codec.EncoderException;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.MemorySegment;
import java.lang.invoke.MethodHandle;
import java.util.concurrent.atomic.LongAdder;
import net.neoforged.fml.common.Mod;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.server.ServerStoppedEvent;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;

@Mod("calxforge")
public final class Calcite {
    private static final NativeModule ENGINE = new NativeModule("engine");
    private static final MethodHandle PACKET = ENGINE.bind("calcite_packet",
            FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT, ADDRESS, JAVA_INT, JAVA_INT, JAVA_INT));
    private static final MethodHandle TICK = ENGINE.bind("calcite_tick",
            FunctionDescriptor.of(JAVA_LONG, JAVA_INT, JAVA_INT));
    private static final LongAdder ENCODED = new LongAdder();
    private static final LongAdder DECODED = new LongAdder();

    public Calcite() {
        NeoForge.EVENT_BUS.addListener(Calcite::stopped);
    }

    private static void stopped(ServerStoppedEvent event) {
        try (ENGINE; Terrain.MODULE; SpatialIndex.MODULE) {
            // Close all three even if a native runtime reports a failure.
        }
        LogUtils.getLogger().info("Calcite processed {} outbound and {} inbound compressed packets, "
                + "{} terrain volumes and {} spatial snapshots", ENCODED.sum(), DECODED.sum(),
                Terrain.COMPLETED.sum(), SpatialIndex.COMPLETED.sum());
    }

    public static long tick(boolean frozen, int remaining) {
        long stamp = ENGINE.enter();
        if (stamp == 0) throw new IllegalStateException("Calcite tick after shutdown");
        try {
            return (long) TICK.invokeExact(frozen ? 1 : 0, remaining);
        } catch (Throwable error) {
            throw new IllegalStateException("Calcite tick failed", error);
        } finally {
            ENGINE.leave(stamp);
        }
    }

    // Netty retains ownership of both buffers. Only contiguous direct buffers
    // can expose a writable NIO view without an implicit copy.
    public static boolean direct(ByteBuf buf) {
        return buf.isDirect() && buf.nioBufferCount() == 1;
    }

    public static boolean packet(ByteBuf input, ByteBuf output, int threshold, boolean inbound) {
        int length = input.readableBytes();
        int capacity = output.writableBytes();
        var src = MemorySegment.ofBuffer(input.nioBuffer(input.readerIndex(), length));
        var dst = MemorySegment.ofBuffer(output.nioBuffer(output.writerIndex(), capacity));
        long stamp = ENGINE.enter();
        if (stamp == 0) return false;
        int written;
        try {
            written = (int) PACKET.invokeExact(src, length, dst, capacity, threshold, inbound ? 1 : 0);
        } catch (Throwable error) {
            throw new IllegalStateException("Calcite packet codec failed", error);
        } finally {
            ENGINE.leave(stamp);
        }
        if (written <= 0 || written > capacity) {
            if (inbound) throw new DecoderException("Invalid compressed packet");
            throw new EncoderException("Packet exceeds Calcite encoding limits");
        }
        input.skipBytes(length);
        output.writerIndex(output.writerIndex() + written);
        (inbound ? DECODED : ENCODED).increment();
        return true;
    }
}
