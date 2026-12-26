package com.calcite.dumper;

import com.mojang.logging.LogUtils;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.IntTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtOps;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.block.state.BlockState;
import net.neoforged.neoforge.capabilities.Capabilities;
import net.neoforged.neoforge.event.EventHooks;
import net.neoforged.neoforge.transfer.item.ItemResource;
import net.neoforged.neoforge.transfer.transaction.Transaction;

/** Server-thread only. Calcite owns the durable state, the worker owns transient mod state. */
final class MachineRuntime {
    private record Location(ServerLevel level, BlockPos pos) {}

    private static final Map<Location, MachineRuntime> LOADED = new HashMap<>();
    private static final Map<ServerLevel, BlockInteraction.View> REGIONS = new HashMap<>();
    private static final BlockInteraction.View EMPTY = new BlockInteraction.View(
            Map.of(), Set.of(), Map.of(), 0, true, false);

    private final Location location;
    private final BlockEntity entity;
    // A reference is valid only for the exact snapshot acknowledged by Calcite.
    // Menus, unloads and failed transfers force a full frame on the next exchange.
    private static long nextRevision;
    private long revision;
    private CompoundTag client;
    private CompoundTag saved;
    private BlockState savedState;
    private long gameTime;
    private int power;
    private boolean ticked;

    private MachineRuntime(Location location, BlockEntity entity, CompoundTag saved) {
        this.location = location;
        this.entity = entity;
        this.saved = saved.copy();
        this.savedState = entity.getBlockState();
    }

    static BlockEntity machine(ServerLevel level, BlockPos pos, BlockState state, CompoundTag saved) {
        var machine = resolve(new Location(level, pos.immutable()), state, saved);
        if (!machine.entity.hasLevel()) {
            machine.gameTime = level.getGameTime();
            machine.call(() -> {
                machine.entity.setLevel(level);
                machine.entity.clearRemoved();
                machine.entity.onLoad();
                return null;
            });
        }
        return machine.entity;
    }

    static CompoundTag readSaved(FriendlyByteBuf in) {
        var tag = in.readNbt();
        // The last client update belongs to Calcite and is absent from the mod's own save.
        if (tag != null) tag.remove("calcite:client");
        return tag;
    }

    private static MachineRuntime resolve(Location location, BlockState state, CompoundTag saved) {
        var level = location.level();
        var pos = location.pos();
        var previous = LOADED.get(location);
        // Post-tick callbacks can change the live entity after the last reply.
        if (previous != null && !previous.entity.isRemoved() && previous.savedState == state
                && previous.saved.equals(saved)) return previous;
        if (saved == null || !state.hasBlockEntity() || !level.isInWorldBounds(pos)
                || !IntTag.valueOf(pos.getX()).equals(saved.get("x"))
                || !IntTag.valueOf(pos.getY()).equals(saved.get("y"))
                || !IntTag.valueOf(pos.getZ()).equals(saved.get("z"))) {
            throw new IllegalArgumentException("Invalid block entity snapshot at " + pos);
        }
        var entity = BlockEntity.loadStatic(pos, state, saved, level.registryAccess());
        if (entity == null || !entity.isValidBlockState(state)) {
            throw new IllegalArgumentException("Unreadable block entity at " + pos);
        }
        if (previous != null) unload(level, pos);
        var machine = new MachineRuntime(location, entity, saved);
        LOADED.put(location, machine);
        return machine;
    }

    private BlockInteraction.Snapshot snapshot() {
        return new BlockInteraction.Snapshot(entity.getBlockState(), entity, power);
    }

    private BlockInteraction.View view() {
        var region = REGIONS.get(location.level());
        if (region != null) {
            var block = region.blocks().get(location.pos());
            if (block != null && block.entity() == entity) return region.at(gameTime, false);
        }
        return BlockInteraction.View.single(location.pos(), snapshot(), gameTime);
    }

    static void unload(ServerLevel level, BlockPos pos) {
        var machine = LOADED.remove(new Location(level, pos));
        if (machine == null) return;
        var view = machine.view();
        if (!view.single()) view.blocks().remove(pos);
        ScopedValue.where(BlockInteraction.ACTIVE, Map.of(level, view)).run(machine::detach);
    }

    private void detach() {
        if (!entity.hasLevel()) return;
        try {
            entity.onChunkUnloaded();
        } finally {
            if (!entity.isRemoved()) entity.setRemoved();
        }
    }

    private static void discard(ServerLevel level) {
        // A callback can have mutated any connected machine. Rehydrate from Calcite on retry.
        for (var location : List.copyOf(LOADED.keySet())) {
            if (location.level() != level) continue;
            try {
                unload(level, location.pos());
            } catch (RuntimeException | Error failure) {
                LogUtils.getLogger().warn("Failed to unload machine at {}", location, failure);
            }
        }
        REGIONS.remove(level);
    }

    static void unloadAll() {
        for (var location : List.copyOf(LOADED.keySet())) {
            if (LOADED.containsKey(location)) discard(location.level());
        }
        REGIONS.clear();
    }

    static void withLevel(ServerLevel level, long time, Runnable action) {
        var view = REGIONS.getOrDefault(level, EMPTY).at(time, true);
        try {
            ScopedValue.where(BlockInteraction.ACTIVE, Map.of(level, view)).run(action);
        } catch (RuntimeException | Error failure) {
            discard(level);
            throw failure;
        }
    }

    static void withServer(MinecraftServer server, long time, Runnable action) {
        Map<Level, BlockInteraction.View> views = new HashMap<>();
        for (var level : server.getAllLevels()) {
            views.put(level, REGIONS.getOrDefault(level, EMPTY).at(time, true));
        }
        try {
            ScopedValue.where(BlockInteraction.ACTIVE, views).run(action);
        } catch (RuntimeException | Error failure) {
            unloadAll();
            throw failure;
        }
    }

    private static MachineRuntime current(BlockEntity entity) {
        var machine = LOADED.get(new Location((ServerLevel) entity.getLevel(), entity.getBlockPos()));
        if (machine == null || machine.entity != entity || entity.isRemoved()) {
            throw new IllegalStateException("Stale machine at " + entity.getBlockPos());
        }
        return machine;
    }

    private <T> T call(Supplier<T> action) {
        var view = view();
        try {
            return ScopedValue.where(BlockInteraction.ACTIVE, Map.of(location.level(), view)).call(action::get);
        } catch (RuntimeException | Error failure) {
            if (view.single()) unload(location.level(), location.pos());
            else discard(location.level());
            throw failure;
        }
    }

    static <T> T withMachine(BlockEntity entity, Supplier<T> action) {
        return current(entity).call(action);
    }

    static void withMachine(BlockEntity entity, Runnable action) {
        withMachine(entity, () -> {
            action.run();
            return null;
        });
    }

    static CompoundTag save(BlockEntity entity) {
        var machine = current(entity);
        var tag = entity.saveWithFullMetadata(machine.location.level().registryAccess());
        machine.revision = 0;
        machine.saved = tag.copy();
        machine.savedState = entity.getBlockState();
        return tag;
    }

    private static ServerLevel readLevel(MinecraftServer server, FriendlyByteBuf in) {
        var dimension = ResourceKey.create(Registries.DIMENSION, Identifier.parse(in.readUtf()));
        var level = server.getLevel(dimension);
        if (level == null) throw new IllegalArgumentException("Unknown dimension " + dimension);
        return level;
    }

    private static BlockPos readPos(FriendlyByteBuf in) {
        return new BlockPos(in.readInt(), in.readInt(), in.readInt());
    }

    private static final class Frame {
        final Location location;
        final boolean reused;
        final BlockState state;
        final CompoundTag saved;
        final int power;
        final Direction face;
        final ItemStack stack;
        final boolean extract;
        final int height;
        MachineRuntime machine;
        boolean neighborChanged;
        boolean accepted;
        ItemStack extracted = ItemStack.EMPTY;

        Frame(ServerLevel level, FriendlyByteBuf in, Location location, MachineRuntime cached) {
            this.location = location;
            reused = cached != null;
            var quota = NbtAccounter.defaultQuota();
            state = reused ? cached.savedState : in.readWithCodec(NbtOps.INSTANCE, BlockState.FULL_CODEC, quota);
            saved = reused ? cached.saved : readSaved(in);
            power = in.readUnsignedByte();
            face = in.readBoolean() ? in.readEnum(Direction.class) : null;
            var ops = level.registryAccess().createSerializationContext(NbtOps.INSTANCE);
            stack = face == null ? ItemStack.EMPTY : in.readWithCodec(ops, ItemStack.CODEC, quota);
            extract = in.readBoolean();
            height = in.readInt();
            if (power > 15 || (face != null && stack.getCount() != 1)
                    || BuiltInRegistries.BLOCK.getKey(state.getBlock()).getNamespace().equals("minecraft")) {
                throw new IllegalArgumentException("Invalid machine frame at " + location.pos());
            }
        }

        void prepare(long time) {
            machine = resolve(location, state, saved);
            if (machine.ticked && machine.gameTime == time) {
                throw new IllegalStateException("Duplicate tick at " + location.pos());
            }
            neighborChanged = !machine.ticked || machine.power != power;
            machine.gameTime = time;
            machine.power = power;
        }

        void tick(BlockInteraction.View previous, BlockInteraction.View view) {
            var level = location.level();
            var pos = location.pos();
            var entity = machine.entity;
            if (neighborChanged || neighborsChanged(previous, view, pos)) {
                entity.getBlockState().handleNeighborChanged(level, pos, Blocks.AIR, null, false);
            }
            accepted = face != null && machine.insert(face, stack);
            runTicker(level, pos, entity.getBlockState(), entity.getType());
            machine.ticked = true;
        }

        void write(FriendlyByteBuf out, long revision) {
            var level = location.level();
            var entity = machine.entity;
            out.writeBoolean(accepted);
            var data = entity.saveWithFullMetadata(level.registryAccess());
            var update = entity.getUpdateTag(level.registryAccess());
            boolean changed = !reused || !data.equals(saved) || !update.equals(machine.client);
            out.writeBoolean(changed);
            if (changed) {
                out.writeNbt(data);
                out.writeNbt(update);
                machine.saved = data.copy();
                machine.client = update.copy();
            }
            machine.savedState = entity.getBlockState();
            machine.revision = revision;
            if (entity.getBlockState() == state) out.writeNbt(null);
            else out.writeWithCodec(NbtOps.INSTANCE, BlockState.FULL_CODEC, entity.getBlockState());
            if (extracted.isEmpty()) out.writeNbt(null);
            else out.writeWithCodec(level.registryAccess().createSerializationContext(NbtOps.INSTANCE),
                    ItemStack.CODEC, extracted);
        }
    }

    private static int readCount(FriendlyByteBuf in) {
        int count = in.readVarInt();
        if (count < 0 || count > in.readableBytes() / (3 * Integer.BYTES)) {
            throw new IllegalArgumentException("Invalid native snapshot count " + count);
        }
        return count;
    }

    static void tickBatch(MinecraftServer server, FriendlyByteBuf in, FriendlyByteBuf out) {
        long started = System.nanoTime();
        var level = readLevel(server, in);
        long time = in.readLong();
        boolean serverBoundary = in.readBoolean();
        long reading = System.nanoTime();
        int count = readCount(in);
        var frames = new ArrayList<Frame>(count);
        var blocks = new HashMap<BlockPos, BlockInteraction.Snapshot>();
        var chunks = new HashSet<Long>();
        var heights = new HashMap<Long, Integer>();
        for (int i = 0; i < count; i++) {
            var location = new Location(level, readPos(in));
            long revision = in.readLong();
            var cached = revision == 0 ? null : LOADED.get(location);
            if (revision != 0 && (cached == null || cached.revision != revision || cached.entity.isRemoved())) {
                // No callbacks have run. Ask for the authoritative snapshot once.
                out.writeVarInt(-1);
                return;
            }
            var frame = new Frame(level, in, location, cached);
            var pos = frame.location.pos();
            if (blocks.put(pos, new BlockInteraction.Snapshot(frame.state, null, frame.power)) != null) {
                throw new IllegalArgumentException("Duplicate machine at " + pos);
            }
            var previous = heights.put(ChunkPos.pack(pos.getX(), pos.getZ()), frame.height);
            if (previous != null && previous != frame.height) {
                throw new IllegalArgumentException("Conflicting column heights");
            }
            frames.add(frame);
        }
        int neighbors = readCount(in);
        for (int i = 0; i < neighbors; i++) {
            var pos = readPos(in);
            var state = in.readWithCodec(NbtOps.INSTANCE, BlockState.FULL_CODEC, NbtAccounter.defaultQuota());
            var previous = blocks.putIfAbsent(pos, new BlockInteraction.Snapshot(state, null, 0));
            if (previous != null && previous.state() != state) {
                throw new IllegalArgumentException("Conflicting neighbor at " + pos);
            }
        }
        if (in.isReadable()) throw new IllegalArgumentException("Trailing batch data");
        long readNanos = System.nanoTime() - reading;
        for (var pos : blocks.keySet()) chunks.add(ChunkPos.pack(pos));

        int start = out.writerIndex();
        try {
            server.getWorldData().overworldData().setGameTime(time);
            var fresh = new ArrayList<MachineRuntime>();
            for (var frame : frames) {
                frame.prepare(time);
                blocks.put(frame.location.pos(), frame.machine.snapshot());
                if (!frame.machine.entity.hasLevel()) fresh.add(frame.machine);
            }
            var view = new BlockInteraction.View(blocks, chunks, heights, time, true, false);
            var previous = REGIONS.put(level, view);
            long writeNanos = ScopedValue.where(BlockInteraction.ACTIVE, Map.of(level, view)).call(() -> {
                // All positions and capabilities must resolve before the first load callback.
                for (var machine : fresh) machine.entity.setLevel(level);
                if (previous != null) invalidateChanges(level, previous, view);
                for (var machine : fresh) machine.entity.clearRemoved();
                for (var machine : fresh) machine.entity.onLoad();
                for (var frame : frames) frame.tick(previous, view);
                // A later ticker may have transferred resources into an earlier machine.
                for (var frame : frames) {
                    if (frame.extract) frame.extracted = frame.machine.extract();
                }
                // Network mods transfer resources during Post. Save the resulting
                // balances, including transfers to machines ticked earlier.
                EventHooks.fireLevelTickPost(level, () -> false);
                if (serverBoundary) {
                    withServer(server, time, () -> EventHooks.fireServerTickPost(() -> false, server));
                }
                long revision = ++nextRevision;
                out.writeVarInt(count);
                out.writeLong(revision);
                long writing = System.nanoTime();
                for (var frame : frames) frame.write(out, revision);
                return System.nanoTime() - writing;
            });
            out.writeLong(System.nanoTime() - started);
            out.writeLong(readNanos + writeNanos);
        } catch (RuntimeException | Error failure) {
            out.writerIndex(start);
            discard(level);
            throw failure;
        }
    }

    private static void invalidateChanges(ServerLevel level, BlockInteraction.View previous, BlockInteraction.View view) {
        // A capability cache can retain an inventory even after it disappears from the projection.
        for (var entry : previous.blocks().entrySet()) {
            var pos = entry.getKey();
            var before = entry.getValue();
            var after = view.block(pos);
            if (before.entity() != null && after.entity() == null) {
                var removed = LOADED.remove(new Location(level, pos));
                if (removed != null) removed.detach();
            } else if (before.entity() == null && before.state() != after.state()) {
                level.invalidateCapabilities(pos);
            }
        }
    }

    private static boolean neighborsChanged(BlockInteraction.View previous, BlockInteraction.View view, BlockPos pos) {
        if (previous == null) return true;
        for (var side : Direction.values()) {
            var neighbor = pos.relative(side);
            var before = previous.blocks().get(neighbor);
            var after = view.blocks().get(neighbor);
            if (before == null || after == null) {
                if (before != after) return true;
            } else if (before.entity() != after.entity() || before.initialState() != after.state()) {
                return true;
            }
        }
        return false;
    }

    private boolean insert(Direction face, ItemStack stack) {
        var handler = location.level().getCapability(Capabilities.Item.BLOCK, location.pos(),
                entity.getBlockState(), entity, face);
        if (handler == null) return false;
        try (var transaction = Transaction.openRoot()) {
            if (handler.insert(ItemResource.of(stack), 1, transaction) != 1) return false;
            transaction.commit();
            return true;
        }
    }

    private ItemStack extract() {
        var handler = location.level().getCapability(Capabilities.Item.BLOCK, location.pos(),
                entity.getBlockState(), entity, Direction.DOWN);
        if (handler == null) return ItemStack.EMPTY;
        for (int slot = 0; slot < handler.size(); slot++) {
            var resource = handler.getResource(slot);
            if (resource.isEmpty()) continue;
            try (var transaction = Transaction.openRoot()) {
                if (handler.extract(slot, resource, 1, transaction) != 1) continue;
                transaction.commit();
                return resource.toStack(1);
            }
        }
        return ItemStack.EMPTY;
    }

    private static <T extends BlockEntity> void runTicker(ServerLevel level, BlockPos pos, BlockState state,
                                                          BlockEntityType<T> type) {
        var ticker = state.getTicker(level, type);
        if (ticker != null) ticker.tick(level, pos, state, type.getBlockEntity(level, pos));
    }
}
