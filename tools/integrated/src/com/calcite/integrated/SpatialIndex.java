package com.calcite.integrated;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.invoke.MethodHandle;
import java.util.Collection;
import java.util.concurrent.atomic.LongAdder;
import net.minecraft.world.level.entity.EntityAccess;
import net.minecraft.world.phys.AABB;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_DOUBLE;
import static java.lang.foreign.ValueLayout.JAVA_INT;

/** A conservative snapshot. Entities retain only this value, never the section or its members. */
public final class SpatialIndex {
    public interface Member {
        void calcite$watchBounds(SpatialIndex index);
    }

    static final NativeModule MODULE = new NativeModule("spatial");
    static final LongAdder COMPLETED = new LongAdder();
    private static final MethodHandle BUILD = MODULE.bind("calcite_spatial_build",
            FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT, ADDRESS));

    private int[] rows;
    private AABB bounds;
    private volatile boolean invalid;

    public void invalidate() {
        invalid = true;
    }

    public boolean invalid() {
        return invalid;
    }

    public void build(Collection<? extends EntityAccess> storage) {
        int count = storage.size();
        double[] boxes = new double[count * 6];
        int offset = 0;
        for (EntityAccess entity : storage) {
            if (!(entity instanceof Member member)) {
                return;
            }
            member.calcite$watchBounds(this);
            AABB box = entity.getBoundingBox();
            // A modded subclass may implement different intersection semantics.
            if (box == null || box.getClass() != AABB.class || box.hasNaN()) {
                return;
            }
            boxes[offset++] = box.minX;
            boxes[offset++] = box.minY;
            boxes[offset++] = box.minZ;
            boxes[offset++] = box.maxX;
            boxes[offset++] = box.maxY;
            boxes[offset++] = box.maxZ;
        }
        long stamp = MODULE.enter();
        if (stamp == 0) return;
        try (var arena = Arena.ofConfined()) {
            var input = arena.allocateFrom(JAVA_DOUBLE, boxes);
            var footprint = arena.allocate(JAVA_INT, 16);
            int success = (int) BUILD.invokeExact(input, count, footprint);
            if (success != 0) {
                COMPLETED.increment();
                rows = footprint.toArray(JAVA_INT);
                bounds = new AABB(input.getAtIndex(JAVA_DOUBLE, 0), input.getAtIndex(JAVA_DOUBLE, 1),
                        input.getAtIndex(JAVA_DOUBLE, 2), input.getAtIndex(JAVA_DOUBLE, 3),
                        input.getAtIndex(JAVA_DOUBLE, 4), input.getAtIndex(JAVA_DOUBLE, 5));
            }
        } catch (Throwable failure) {
            throw new IllegalStateException("Calcite spatial index failed", failure);
        } finally {
            MODULE.leave(stamp);
        }
    }

    public boolean excludes(AABB query) {
        if (bounds == null) {
            return false;
        }
        if (!bounds.intersects(query)) {
            return true;
        }
        // A query contained in one block column needs just one bit. An
        // exact upper face cannot touch the next column (strict overlap).
        double x = Math.floor(query.minX);
        double z = Math.floor(query.minZ);
        return query.maxX <= x + 1 && query.maxZ <= z + 1
                && (rows[(int) z & 15] & (1 << ((int) x & 15))) == 0;
    }
}
