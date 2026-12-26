package com.calcite.integrated;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.MemorySegment;
import java.lang.invoke.MethodHandle;
import java.util.concurrent.atomic.LongAdder;
import net.minecraft.SharedConstants;
import net.minecraft.world.level.levelgen.densityfunction.DensityBuffer;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.densityfunction.ScopedDensityBuffer;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_BYTE;
import static java.lang.foreign.ValueLayout.JAVA_DOUBLE;
import static java.lang.foreign.ValueLayout.JAVA_FLOAT;
import static java.lang.foreign.ValueLayout.JAVA_INT;

public final class Terrain {
    // On the 16- and 25-point vanilla grids the FFM transfer costs more than it saves.
    private static final int MIN_SAMPLES = 32;
    // Multiplying a scale by any signed block coordinate must stay finite.
    private static final double MAX_SCALE = Math.scalb(Double.MAX_VALUE, -31);
    static final NativeModule MODULE = new NativeModule("terrain");
    static final LongAdder COMPLETED = new LongAdder();
    private static final MethodHandle ADD_VOLUME = MODULE.bind("calcite_perlin_volume",
            FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS,
                    JAVA_DOUBLE, JAVA_DOUBLE, JAVA_DOUBLE, JAVA_DOUBLE, JAVA_DOUBLE, JAVA_FLOAT, JAVA_DOUBLE,
                    JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT));

    private Terrain() {}

    public static boolean addVolume(byte[] perms, double x, double y, double z, double fudge,
                                    DensityBuffer buffer, DensityVolume volume,
                                    double xzScale, double yScale, float amplitude) {
        // Only vanilla buffers have plain additive semantics. Calcite's SIMD
        // scratch arrays hold up to 16 columns per axis and 384 Y samples.
        if (SharedConstants.DEBUG_ENABLE_FARLANDS || perms.length != 256
                || (buffer.getClass() != DensityBuffer.class && buffer.getClass() != ScopedDensityBuffer.class)
                || volume.sizeX() > 16 || volume.sizeZ() > 16 || volume.sizeY() > 384
                || volume.size() < MIN_SAMPLES || volume.size() > buffer.size()
                || !(Math.abs(xzScale) <= MAX_SCALE && Math.abs(yScale) <= MAX_SCALE)
                || !(x >= 0 && x < 256 && y >= 0 && y < 256 && z >= 0 && z < 256)
                || !Float.isFinite(amplitude)) {
            return false;
        }

        int size = volume.size();
        float[] values = buffer.asArrayUnsafe();
        long stamp = MODULE.enter();
        if (stamp == 0) return false;
        try (var arena = Arena.ofConfined()) {
            var permutation = arena.allocateFrom(JAVA_BYTE, perms);
            var output = arena.allocate(JAVA_FLOAT, size);
            transfer(values, output, volume, true);
            int success = (int) ADD_VOLUME.invokeExact(permutation, output, x, y, z,
                    xzScale, yScale, amplitude, fudge,
                    volume.minBlockX(), volume.minBlockY(), volume.minBlockZ(),
                    volume.stepBlockX(), volume.stepBlockY(), volume.stepBlockZ(),
                    volume.sizeX(), volume.sizeY(), volume.sizeZ());
            if (success == 0) {
                return false;
            }
            transfer(values, output, volume, false);
            COMPLETED.increment();
            return true;
        } catch (Throwable failure) {
            throw new IllegalStateException("Calcite terrain generation failed", failure);
        } finally {
            MODULE.leave(stamp);
        }
    }

    // Both layouts keep Y contiguous. Minecraft advances Z between columns
    // while Calcite advances X. Preserve the accumulator across the transpose.
    private static void transfer(float[] values, MemorySegment nativeValues, DensityVolume volume, boolean toNative) {
        int height = volume.sizeY();
        for (int x = 0; x < volume.sizeX(); x++) {
            for (int z = 0; z < volume.sizeZ(); z++) {
                int index = volume.indexUnchecked(x, 0, z);
                long offset = (z * volume.sizeX() + x) * height * Float.BYTES;
                if (height == 1) {
                    if (toNative) {
                        nativeValues.set(JAVA_FLOAT, offset, values[index]);
                    } else {
                        values[index] = nativeValues.get(JAVA_FLOAT, offset);
                    }
                } else if (toNative) {
                    MemorySegment.copy(values, index, nativeValues, JAVA_FLOAT, offset, height);
                } else {
                    MemorySegment.copy(nativeValues, JAVA_FLOAT, offset, values, index, height);
                }
            }
        }
    }
}
