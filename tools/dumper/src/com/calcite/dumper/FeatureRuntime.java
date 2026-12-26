package com.calcite.dumper;

import io.netty.buffer.Unpooled;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Predicate;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.SectionPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtOps;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeResolver;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.PalettedContainerFactory;
import net.minecraft.world.level.chunk.PalettedContainerRO;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.WorldgenRandom;
import net.minecraft.world.level.levelgen.XoroshiroRandomSource;
import net.minecraft.world.level.levelgen.placement.FeaturePlacer;
import net.minecraft.world.level.material.FluidState;

/** One synchronous decoration batch on the worker's generation thread. */
public final class FeatureRuntime implements InvocationHandler {
    private static final int MAX_CHANGES = 8192;
    private static final int MAX_BYTES = 1 << 20;

    // Slot zero covers the whole batch. The remaining slots use the terrain wire opcodes.
    // The "heights" counter counts requests for whole chunk maps.
    private static final int BATCH = 0, CUBE = 1, BIOME = 2, HEIGHTMAP = 3;
    private static final long[] totalCounts = new long[4];
    private static final long[] totalNanos = new long[4];
    private final long[] counts = new long[4];
    private final long[] nanos = new long[4];

    // Publish completed batches atomically without locking individual terrain reads.
    private static synchronized void recordBatch(FeatureRuntime batch, long elapsed) {
        batch.counts[BATCH] = 1;
        batch.nanos[BATCH] = elapsed;
        for (int i = 0; i < totalCounts.length; i++) {
            totalCounts[i] += batch.counts[i];
            totalNanos[i] += batch.nanos[i];
        }
    }

    static synchronized void writeStats(FriendlyByteBuf out) {
        for (int i = 0; i < totalCounts.length; i++) {
            out.writeLong(totalCounts[i]);
            out.writeLong(totalNanos[i]);
        }
    }

    /** BulkSectionAccess must bypass its chunk lookup only for this view. */
    public interface Region extends WorldGenLevel {
        LevelChunkSection section(BlockPos pos);
    }

    private record HeightmapKey(int originX, Heightmap.Types type, int originZ) {}

    private final RegistryAccess registries;
    private final PalettedContainerFactory palettes;
    private final DataInputStream reads;
    private final DataOutputStream requests;
    private final long seed;
    private final int cx, cz, minY, height, seaLevel;
    private final Map<BlockPos, BlockState[]> cubes = new HashMap<>();
    private final Map<HeightmapKey, int[]> heightmaps = new HashMap<>();
    private final Map<SectionPos, LevelChunkSection> sections = new HashMap<>();
    private final Map<BlockPos, BlockState> changes = new LinkedHashMap<>();

    private FeatureRuntime(ServerLevel level, FriendlyByteBuf in, DataInputStream reads, DataOutputStream requests) {
        registries = level.registryAccess();
        palettes = level.palettedContainerFactory();
        this.reads = reads;
        this.requests = requests;
        seed = in.readLong();
        cx = in.readInt();
        cz = in.readInt();
        minY = in.readInt();
        height = in.readInt();
        seaLevel = in.readInt();
        if (height <= 0 || minY < DimensionType.MIN_Y || (long) minY + height - 1 > DimensionType.MAX_Y
                || (minY & 15) != 0 || (height & 15) != 0) {
            throw new IllegalArgumentException("Invalid feature region height");
        }
    }

    static void place(MinecraftServer server, FriendlyByteBuf in, FriendlyByteBuf out,
                      DataInputStream reads, DataOutputStream requests) throws IOException {
        long started = System.nanoTime();
        var level = server.overworld();
        var batch = new FeatureRuntime(level, in, reads, requests);
        var view = (Region) Proxy.newProxyInstance(Region.class.getClassLoader(), new Class<?>[]{Region.class}, batch);
        var placer = new FeaturePlacer(view, level.getChunkSource().getGenerator());
        var features = batch.registries.lookupOrThrow(Registries.PLACED_FEATURE);
        var origin = SectionPos.of(batch.cx, batch.minY >> 4, batch.cz).origin();
        var random = new WorldgenRandom(new XoroshiroRandomSource(0L));
        int count = in.readVarInt();
        if (count < 0) throw new IOException("Invalid feature count " + count);
        try {
            for (int i = 0; i < count; i++) {
                var key = ResourceKey.create(Registries.PLACED_FEATURE, Identifier.parse(in.readUtf()));
                random.setSeed(in.readLong());
                placer.placeWithBiomeCheck(features.getValueOrThrow(key), random, origin);
            }
        } catch (UncheckedIOException error) {
            throw error.getCause();
        }
        if (in.isReadable()) throw new IOException("Trailing bytes in feature request");
        batch.writeChanges(out);
        recordBatch(batch, System.nanoTime() - started);
    }

    @Override public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
        if (method.getDeclaringClass() == LevelHeightAccessor.class && method.isDefault()) {
            return InvocationHandler.invokeDefault(proxy, method, args);
        }
        return switch (method.getName()) {
            case "getSeed" -> seed;
            case "getMinY" -> minY;
            case "getSeaLevel" -> seaLevel;
            case "registryAccess" -> registries;
            case "isClientSide" -> false;
            case "hasChunk" -> containsChunk((int) args[0], (int) args[1]);
            case "ensureCanWrite" -> canWrite((BlockPos) args[0]);
            case "section" -> section((BlockPos) args[0]);
            case "getBlockState" -> state((BlockPos) args[0]);
            case "getFluidState" -> state((BlockPos) args[0]).getFluidState();
            case "setBlock" -> {
                var pos = (BlockPos) args[0];
                if (!canWrite(pos)) yield false;
                set(pos, (BlockState) args[1]);
                yield true;
            }
            case "getHeight" -> {
                if (method.getParameterCount() == 0) yield height;
                if (args.length == 2) yield InvocationHandler.invokeDefault(proxy, method, args);
                yield getHeight((Heightmap.Types) args[0], (int) args[1], (int) args[2]);
            }
            case "getBiome" -> args.length == 1 ? InvocationHandler.invokeDefault(proxy, method, args)
                    : biome((int) args[0], (int) args[1], (int) args[2]);
            case "getHeightmapPos", "anyHeightMatches", "isEmptyBlock", "isWaterAt", "hasChunkAt", "hasChunksAt" ->
                    InvocationHandler.invokeDefault(proxy, method, args);
            case "equals" -> proxy == args[0];
            case "hashCode" -> System.identityHashCode(proxy);
            case "toString" -> "Native feature region [" + cx + ", " + cz + "]";
            default -> throw new UnsupportedOperationException("Unsupported feature operation " + method);
        };
    }

    private boolean containsChunk(int x, int z) {
        return Math.abs((long) x - cx) <= 1 && Math.abs((long) z - cz) <= 1;
    }

    private boolean canWrite(BlockPos pos) {
        return containsChunk(pos.getX() >> 4, pos.getZ() >> 4) && pos.getY() >= minY && pos.getY() < minY + height;
    }

    private LevelChunkSection section(BlockPos pos) {
        if (pos.getY() < minY || pos.getY() >= minY + height) return null;
        if (!canWrite(pos)) throw new UnsupportedOperationException("Section outside native region at " + pos);
        return sections.computeIfAbsent(SectionPos.of(pos), VirtualSection::new);
    }

    private Holder<Biome> biome(int x, int y, int z) {
        var id = read(BIOME, x, y, z, buf -> Identifier.parse(buf.readUtf()));
        return registries.lookupOrThrow(Registries.BIOME).getOrThrow(ResourceKey.create(Registries.BIOME, id));
    }

    private int getHeight(Heightmap.Types type, int x, int z) {
        // Calcite applies the batch's edits only after all placements finish.
        var key = new HeightmapKey(x & ~15, type, z & ~15);
        var heights = heightmaps.computeIfAbsent(key, k ->
                read(HEIGHTMAP, k.originX(), k.type().ordinal(), k.originZ(), FeatureRuntime::decodeHeightmap));
        return heights[(x & 15) | ((z & 15) << 4)];
    }

    private BlockState state(BlockPos pos) {
        if (pos.getY() < minY || pos.getY() >= minY + height) return Blocks.VOID_AIR.defaultBlockState();
        var changed = changes.get(pos);
        return changed == null ? original(pos) : changed;
    }

    private BlockState original(BlockPos pos) {
        int x = pos.getX(), y = pos.getY(), z = pos.getZ();
        var base = new BlockPos(x & ~3, y & ~3, z & ~3);
        var cube = cubes.computeIfAbsent(base, p -> read(CUBE, p.getX(), p.getY(), p.getZ(), FeatureRuntime::decodeCube));
        return cube[(x & 3) | ((z & 3) << 2) | ((y & 3) << 4)];
    }

    private BlockState set(BlockPos pos, BlockState state) {
        if (!canWrite(pos)) throw new UnsupportedOperationException("Write outside native region at " + pos);
        var initial = original(pos);
        var previous = changes.getOrDefault(pos, initial);
        if (previous == state) return previous;
        if (previous.hasBlockEntity() || state.hasBlockEntity()) {
            throw new UnsupportedOperationException("Feature changed a block entity at " + pos);
        }
        if (initial == state) changes.remove(pos);
        else changes.put(pos.immutable(), state);
        if (changes.size() > MAX_CHANGES) throw new IllegalStateException("Too many feature changes");
        return previous;
    }

    private <T> T read(int op, int x, int y, int z, Function<FriendlyByteBuf, T> decode) {
        if (!containsChunk(x >> 4, z >> 4)) {
            throw new UnsupportedOperationException("Read outside native region at " + x + ", " + z);
        }
        long started = System.nanoTime();
        try {
            requests.writeByte(op);
            requests.writeInt(x);
            requests.writeInt(y);
            requests.writeInt(z);
            requests.flush();
            int length = reads.readInt();
            if (length <= 0 || length > MAX_BYTES) throw new IOException("Invalid feature reply length " + length);
            byte[] data = new byte[length];
            reads.readFully(data);
            var buf = new FriendlyByteBuf(Unpooled.wrappedBuffer(data));
            try {
                T value = decode.apply(buf);
                if (buf.isReadable()) throw new IOException("Trailing bytes in feature reply " + op);
                nanos[op] += System.nanoTime() - started;
                counts[op]++;
                return value;
            } finally {
                buf.release();
            }
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
    }

    private static int[] decodeHeightmap(FriendlyByteBuf buf) {
        var heights = new int[16 * 16];
        for (int i = 0; i < heights.length; i++) heights[i] = buf.readInt();
        return heights;
    }

    private static BlockState[] decodeCube(FriendlyByteBuf buf) {
        int size = buf.readVarInt();
        if (size < 1 || size > 64) throw new IllegalArgumentException("Invalid cube palette size " + size);
        var palette = new BlockState[size];
        var quota = NbtAccounter.defaultQuota();
        for (int i = 0; i < size; i++) {
            palette[i] = BlockState.FULL_CODEC.parse(NbtOps.INSTANCE, buf.readNbt(quota)).getOrThrow();
        }
        var cube = new BlockState[64];
        for (int i = 0; i < cube.length; i++) {
            int index = buf.readUnsignedByte();
            if (index >= size) throw new IllegalArgumentException("Invalid cube palette index " + index);
            cube[i] = palette[index];
        }
        return cube;
    }

    private void writeChanges(FriendlyByteBuf out) throws IOException {
        int start = out.writerIndex();
        out.writeVarInt(changes.size());
        for (var entry : changes.entrySet()) {
            var pos = entry.getKey();
            out.writeInt(pos.getX()).writeInt(pos.getY()).writeInt(pos.getZ());
            out.writeNbt(BlockState.FULL_CODEC.encodeStart(NbtOps.INSTANCE, entry.getValue()).getOrThrow());
            if (out.writerIndex() - start > MAX_BYTES) throw new IOException("Feature result exceeds 1 MiB");
        }
    }

    private final class VirtualSection extends LevelChunkSection {
        private final BlockPos origin;

        VirtualSection(SectionPos section) {
            super(palettes);
            origin = section.origin();
        }

        @Override public BlockState getBlockState(int x, int y, int z) {
            return state(origin.offset(x, y, z));
        }

        @Override public FluidState getFluidState(int x, int y, int z) {
            return getBlockState(x, y, z).getFluidState();
        }

        @Override public BlockState setBlockState(int x, int y, int z, BlockState state, boolean check) {
            return set(origin.offset(x, y, z), state);
        }

        @Override public Holder<Biome> getBiome(int x, int y, int z) {
            return biome(origin.getX() + x, origin.getY() + y, origin.getZ() + z);
        }

        // The superclass's empty palettes and counts never describe the native section.
        private UnsupportedOperationException unsupported() {
            return new UnsupportedOperationException("Feature requires a materialized section at " + origin);
        }

        @Override public boolean hasOnlyAir() { throw unsupported(); }
        @Override public boolean hasFluid() { throw unsupported(); }
        @Override public boolean isRandomlyTicking() { throw unsupported(); }
        @Override public boolean isRandomlyTickingBlocks() { throw unsupported(); }
        @Override public boolean isRandomlyTickingFluids() { throw unsupported(); }
        @Override public void recalcBlockCounts() { throw unsupported(); }
        // Constructor hooks can inspect the initial empty palettes before this
        // section is attached to a position. Later reads must use the region.
        @Override public PalettedContainer<BlockState> getStates() {
            if (origin == null) return super.getStates();
            throw unsupported();
        }

        @Override public PalettedContainerRO<Holder<Biome>> getBiomes() {
            if (origin == null) return super.getBiomes();
            throw unsupported();
        }
        @Override public boolean maybeHas(Predicate<BlockState> predicate) { throw unsupported(); }
        @Override public void fillBiome(BiomeResolver resolver, int x, int y, int z) { throw unsupported(); }
        @Override public void read(FriendlyByteBuf buf) { throw unsupported(); }
        @Override public void readBiomes(FriendlyByteBuf buf) { throw unsupported(); }
        @Override public void write(FriendlyByteBuf buf) { throw unsupported(); }
        @Override public int getSerializedSize() { throw unsupported(); }
        @Override public LevelChunkSection copy() { throw unsupported(); }
    }
}
