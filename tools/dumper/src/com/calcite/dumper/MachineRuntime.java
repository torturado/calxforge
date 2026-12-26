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

/** Server-thread only. Calcite holds checkpoints while the worker advances the live entities. */
final class MachineRuntime {
    private record Location(ServerLevel level, BlockPos pos) {}

    private static final int SERVER_PRE = 1;
    private static final int SERVER_POST = 2;
    private static final int CHECKPOINT = 4;
    private static final Map<Location, MachineRuntime> LOADED = new HashMap<>();
    private static final Map<ServerLevel, BlockInteraction.View> REGIONS = new HashMap<>();
    private static final BlockInteraction.View EMPTY = new BlockInteraction.View(
            Map.of(), Set.of(), Map.of(), 0, true, false);

    private final Location location;
    private final BlockEntity entity;
    // The revision tracks the live instance. Its last checkpoint can be many ticks older.
    private static long nextRevision;
    private long revision;
    private boolean clientUpdate;
    private CompoundTag saved;
    // Only a subsequent batch carrying our revision acknowledges a sent checkpoint.
    private boolean checkpointInBatch;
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
        // A full retry can carry the last checkpoint of an otherwise current machine.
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
            if (block != null && block.entity() == entity) return region.at(region.gameTime(), false);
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

    private static void discard(Location location) {
        try {
            unload(location.level(), location.pos());
        } catch (RuntimeException | Error failure) {
            LogUtils.getLogger().warn("Failed to unload machine at {}", location, failure);
        }
    }

    private static void discard(ServerLevel level) {
        // A failed callback can have mutated any connected machine in this projection.
        var view = REGIONS.get(level);
        if (view == null) return;
        for (var block : List.copyOf(view.blocks().values())) {
            if (block.entity() != null) discard(new Location(level, block.entity().getBlockPos()));
        }
        REGIONS.remove(level);
    }

    static void unloadAll() {
        for (var location : List.copyOf(LOADED.keySet())) discard(location);
        REGIONS.clear();
    }

    private static void withServer(MinecraftServer server, long time, Runnable action) {
        Map<Level, BlockInteraction.View> views = new HashMap<>();
        for (var level : server.getAllLevels()) {
            views.put(level, REGIONS.getOrDefault(level, EMPTY).at(time, true));
        }
        try {
            ScopedValue.where(BlockInteraction.ACTIVE, views).run(action);
        } catch (RuntimeException | Error failure) {
            for (var level : server.getAllLevels()) discard(level);
            throw failure;
        }
    }

    static void blockUpdated(BlockEntity entity) {
        if (!(entity.getLevel() instanceof ServerLevel level)) return;
        var machine = LOADED.get(new Location(level, entity.getBlockPos()));
        if (machine != null && machine.entity == entity) machine.clientUpdate = true;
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
        var previous = machine.saved;
        var tag = machine.checkpoint();
        if (!tag.equals(previous)) machine.revision = 0;
        return tag;
    }

    private CompoundTag saveData() {
        return entity.saveWithFullMetadata(location.level().registryAccess());
    }

    private CompoundTag checkpoint() {
        var tag = saveData();
        saved = tag.copy();
        checkpointInBatch = false;
        return tag;
    }

    private static MachineRuntime lookup(Location location, long revision) {
        if (revision <= 0) return null;
        var machine = LOADED.get(location);
        if (machine == null || machine.revision != revision || machine.entity.isRemoved()) return null;
        return machine;
    }

    static void snapshot(MinecraftServer server, FriendlyByteBuf in, FriendlyByteBuf out) {
        var level = readLevel(server, in);
        int count = readCount(in);
        if (in.readableBytes() != count * (3 * Integer.BYTES + Long.BYTES)) {
            throw new IllegalArgumentException("Invalid snapshot request length");
        }
        var checkpoints = new HashMap<MachineRuntime, CompoundTag>();
        // Return a complete prefix when the next tag would cross the 1 MiB reply limit.
        // Calcite requests the remaining positions with their original revisions.
        out.writeInt(0);
        for (int i = 0; i < count; i++) {
            var machine = lookup(new Location(level, readPos(in)), in.readLong());
            CompoundTag tag = null;
            if (machine != null) {
                var scope = ScopedValue.where(BlockInteraction.ACTIVE, Map.of(level, machine.view()));
                tag = scope.call(machine::saveData);
            }
            int before = out.writerIndex();
            try {
                out.writeNbt(tag);
            } catch (IndexOutOfBoundsException tooLarge) {
                if (i == 0) throw tooLarge;
                out.writerIndex(before);
                break;
            }
            if (tag != null) checkpoints.put(machine, tag.copy());
            out.setInt(0, i + 1);
        }
        // A failed serialization must leave the entire batch on its previous checkpoint.
        checkpoints.forEach((machine, tag) -> {
            machine.saved = tag;
            machine.checkpointInBatch = false;
        });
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
            stack = face == null ? ItemStack.EMPTY : in.readWithCodec(
                    level.registryAccess().createSerializationContext(NbtOps.INSTANCE), ItemStack.CODEC, quota);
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

        void write(FriendlyByteBuf out, long revision, boolean checkpoint) {
            var level = location.level();
            var entity = machine.entity;
            boolean stateChanged = entity.getBlockState() != state;
            boolean full = !reused || accepted || !extracted.isEmpty() || stateChanged;
            CompoundTag tag = null;
            boolean unchanged = false;
            if (checkpoint || full) {
                tag = machine.saveData();
                unchanged = !full && machine.checkpointInBatch && saved == machine.saved && saved.equals(tag);
                if (!unchanged) machine.saved = tag.copy();
                machine.checkpointInBatch = true;
            }
            // Status 2 confirms the saved data for this revision. A null tag
            // with status 0 still leaves an outstanding checkpoint.
            out.writeByte(unchanged ? 2 : accepted ? 1 : 0);
            out.writeNbt(unchanged ? null : tag);
            boolean update = !reused || stateChanged || machine.clientUpdate;
            machine.clientUpdate = false;
            out.writeNbt(update ? entity.getUpdateTag(level.registryAccess()) : null);
            machine.savedState = entity.getBlockState();
            machine.revision = revision;
            if (!stateChanged) out.writeNbt(null);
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
        int flags = in.readUnsignedByte();
        if ((flags & ~(SERVER_PRE | SERVER_POST | CHECKPOINT)) != 0) {
            throw new IllegalArgumentException("Invalid machine batch flags " + flags);
        }
        long reading = System.nanoTime();
        int count = readCount(in);
        var frames = new ArrayList<Frame>(count);
        var blocks = new HashMap<BlockPos, BlockInteraction.Snapshot>();
        var chunks = new HashSet<Long>();
        var heights = new HashMap<Long, Integer>();
        for (int i = 0; i < count; i++) {
            var location = new Location(level, readPos(in));
            long revision = in.readLong();
            var cached = lookup(location, revision);
            if (revision != 0 && cached == null) {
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
        var palette = new ArrayList<BlockState>();
        for (int i = 0; i < neighbors; i++) {
            var pos = readPos(in);
            int index = in.readVarInt();
            if (index < 0 || index > palette.size()) {
                throw new IllegalArgumentException("Invalid neighbor palette index " + index);
            }
            if (index == palette.size()) {
                palette.add(in.readWithCodec(NbtOps.INSTANCE, BlockState.FULL_CODEC, NbtAccounter.defaultQuota()));
            }
            var state = palette.get(index);
            var previous = blocks.putIfAbsent(pos, new BlockInteraction.Snapshot(state, null, 0));
            if (previous != null && previous.state() != state) {
                throw new IllegalArgumentException("Conflicting neighbor at " + pos);
            }
        }
        if (in.isReadable()) throw new IllegalArgumentException("Trailing batch data");
        long readNanos = System.nanoTime() - reading;
        for (var pos : blocks.keySet()) chunks.add(ChunkPos.pack(pos));

        // An empty batch still runs the event cycle against the last known region.
        var view = frames.isEmpty() ? REGIONS.getOrDefault(level, EMPTY).at(time, true)
                : new BlockInteraction.View(blocks, chunks, heights, time, true, false);
        int start = out.writerIndex();
        try {
            server.getWorldData().overworldData().setGameTime(time);
            var fresh = new ArrayList<MachineRuntime>();
            for (var frame : frames) {
                frame.prepare(time);
                blocks.put(frame.location.pos(), frame.machine.snapshot());
                if (!frame.machine.entity.hasLevel()) fresh.add(frame.machine);
            }
            var previous = REGIONS.put(level, view);
            long writeNanos = ScopedValue.where(BlockInteraction.ACTIVE, Map.of(level, view)).call(() -> {
                // All positions and capabilities must resolve before the first load callback.
                for (var machine : fresh) machine.entity.setLevel(level);
                if (previous != null && !frames.isEmpty()) invalidateChanges(level, previous, view, frames);
                for (var machine : fresh) machine.entity.clearRemoved();
                for (var machine : fresh) machine.entity.onLoad();
                if ((flags & SERVER_PRE) != 0) {
                    withServer(server, time, () -> EventHooks.fireServerTickPre(() -> false, server));
                }
                EventHooks.fireLevelTickPre(level, () -> false);
                for (var frame : frames) frame.tick(previous, view);
                // A later ticker may have transferred resources into an earlier machine.
                for (var frame : frames) {
                    if (frame.extract) frame.extracted = frame.machine.extract();
                }
                // Post callbacks can transfer resources before we take checkpoints.
                EventHooks.fireLevelTickPost(level, () -> false);
                if ((flags & SERVER_POST) != 0) {
                    withServer(server, time, () -> EventHooks.fireServerTickPost(() -> false, server));
                }
                long revision = ++nextRevision;
                out.writeVarInt(count);
                out.writeLong(revision);
                long writing = System.nanoTime();
                for (var frame : frames) frame.write(out, revision, (flags & CHECKPOINT) != 0);
                return System.nanoTime() - writing;
            });
            out.writeLong(System.nanoTime() - started);
            out.writeLong(readNanos + writeNanos);
        } catch (RuntimeException | Error failure) {
            out.writerIndex(start);
            if (REGIONS.get(level) == view) {
                discard(level);
            } else {
                // Preparation may have loaded only part of the batch before installing the view.
                for (var frame : frames) {
                    if (frame.machine != null) discard(frame.location);
                }
            }
            throw failure;
        }
    }

    private static void invalidateChanges(ServerLevel level, BlockInteraction.View previous,
                                          BlockInteraction.View view, List<Frame> frames) {
        // A projection only describes ticking positions. Keep inactive entities available
        // for explicit snapshots until Calcite releases them with machine_unload.
        for (var entry : previous.blocks().entrySet()) {
            var pos = entry.getKey();
            var before = entry.getValue();
            var after = view.block(pos);
            if (after.entity() == null && (before.entity() != null || before.state() != after.state())) {
                level.invalidateCapabilities(pos);
            }
        }
        // A returning machine can have a cached negative lookup from its inactive period.
        for (var frame : frames) {
            var pos = frame.location.pos();
            if (frame.machine.ticked && previous.block(pos).entity() != frame.machine.entity) {
                frame.neighborChanged = true;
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
