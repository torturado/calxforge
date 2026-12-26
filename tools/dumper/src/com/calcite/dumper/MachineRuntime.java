package com.calcite.dumper;

import com.mojang.logging.LogUtils;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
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
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.block.state.BlockState;
import net.neoforged.neoforge.capabilities.Capabilities;
import net.neoforged.neoforge.transfer.item.ItemResource;
import net.neoforged.neoforge.transfer.transaction.Transaction;

/** Server-thread only. Calcite owns the durable state, the worker owns transient mod state. */
final class MachineRuntime {
    private record Location(ServerLevel level, BlockPos pos) {}

    private static final Map<Location, MachineRuntime> LOADED = new HashMap<>();
    private final Location location;
    private final BlockEntity entity;
    private CompoundTag saved;
    private long gameTime;
    private int power;
    private boolean ticked;

    private MachineRuntime(Location location, BlockEntity entity, CompoundTag saved) {
        this.location = location;
        this.entity = entity;
        this.saved = saved.copy();
    }

    static BlockEntity machine(ServerLevel level, BlockPos pos, BlockState state, CompoundTag saved) {
        return resolve(level, pos, state, saved, level.getGameTime(), 0).entity;
    }

    static CompoundTag readSaved(FriendlyByteBuf in) {
        var tag = in.readNbt();
        // The last client update belongs to Calcite and is absent from the mod's own save.
        if (tag != null) tag.remove("calcite:client");
        return tag;
    }

    private static MachineRuntime resolve(ServerLevel level, BlockPos pos, BlockState state,
                                          CompoundTag saved, long gameTime, int power) {
        var location = new Location(level, pos.immutable());
        var previous = LOADED.get(location);
        // A lost reply, external NBT edit or block replacement invalidates the local instance.
        if (previous != null) {
            if (!previous.entity.isRemoved() && previous.entity.getBlockState() == state
                    && previous.saved.equals(saved)) return previous;
            unload(level, pos);
        }
        if (saved == null || !state.hasBlockEntity() || !level.isInWorldBounds(pos)
                || !IntTag.valueOf(pos.getX()).equals(saved.get("x"))
                || !IntTag.valueOf(pos.getY()).equals(saved.get("y"))
                || !IntTag.valueOf(pos.getZ()).equals(saved.get("z"))) {
            throw new IllegalArgumentException("Invalid block entity snapshot at " + pos);
        }
        var entity = BlockEntity.loadStatic(location.pos(), state, saved, level.registryAccess());
        if (entity == null || !entity.isValidBlockState(state)) {
            throw new IllegalArgumentException("Unreadable block entity at " + pos);
        }
        var machine = new MachineRuntime(location, entity, saved);
        machine.gameTime = gameTime;
        machine.power = power;
        LOADED.put(location, machine);
        machine.call(false, () -> {
            entity.setLevel(level);
            entity.clearRemoved();
            entity.onLoad();
            return null;
        });
        return machine;
    }

    private BlockInteraction.View view(boolean ticking) {
        return new BlockInteraction.View(location.level(), location.pos(), entity.getBlockState(),
                entity, gameTime, power, ticking);
    }

    static void unload(ServerLevel level, BlockPos pos) {
        var machine = LOADED.remove(new Location(level, pos));
        if (machine == null) return;
        ScopedValue.where(BlockInteraction.ACTIVE, machine.view(false)).run(() -> {
            try {
                machine.entity.onChunkUnloaded();
            } finally {
                if (!machine.entity.isRemoved()) machine.entity.setRemoved();
            }
        });
    }

    static void unloadAll() {
        for (var location : List.copyOf(LOADED.keySet())) {
            try {
                unload(location.level(), location.pos());
            } catch (RuntimeException failure) {
                LogUtils.getLogger().warn("Failed to unload machine at {}", location, failure);
            }
        }
    }

    private static MachineRuntime current(BlockEntity entity) {
        var machine = LOADED.get(new Location((ServerLevel) entity.getLevel(), entity.getBlockPos()));
        if (machine == null || machine.entity != entity || entity.isRemoved()) {
            throw new IllegalStateException("Stale machine at " + entity.getBlockPos());
        }
        return machine;
    }

    private <T> T call(boolean ticking, Supplier<T> action) {
        try {
            return ScopedValue.where(BlockInteraction.ACTIVE, view(ticking)).call(action::get);
        } catch (RuntimeException | Error failure) {
            // Even a failed callback may already have modified transient state or inventory.
            unload(location.level(), location.pos());
            throw failure;
        }
    }

    static <T> T withMachine(BlockEntity entity, Supplier<T> action) {
        return current(entity).call(false, action);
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
        machine.saved = tag.copy();
        return tag;
    }

    static void tick(MinecraftServer server, FriendlyByteBuf in, FriendlyByteBuf out) {
        var dimension = ResourceKey.create(Registries.DIMENSION, Identifier.parse(in.readUtf()));
        var level = server.getLevel(dimension);
        if (level == null) throw new IllegalArgumentException("Unknown dimension " + dimension);
        long time = in.readLong();
        var pos = new BlockPos(in.readInt(), in.readInt(), in.readInt());
        var quota = NbtAccounter.defaultQuota();
        var state = in.readWithCodec(NbtOps.INSTANCE, BlockState.FULL_CODEC, quota);
        var saved = readSaved(in);
        int power = in.readUnsignedByte();
        var face = in.readBoolean() ? in.readEnum(Direction.class) : null;
        var ops = level.registryAccess().createSerializationContext(NbtOps.INSTANCE);
        var stack = face == null ? ItemStack.EMPTY : in.readWithCodec(ops, ItemStack.CODEC, quota);
        if (power > 15 || in.isReadable() || (face != null && stack.getCount() != 1)
                || BuiltInRegistries.BLOCK.getKey(state.getBlock()).getNamespace().equals("minecraft")) {
            throw new IllegalArgumentException("Invalid machine frame");
        }

        var machine = resolve(level, pos, state, saved, time, power);
        if (machine.ticked && machine.gameTime == time) {
            throw new IllegalStateException("Duplicate tick at " + pos);
        }
        boolean updatePower = !machine.ticked || machine.power != power;
        machine.gameTime = time;
        machine.power = power;
        machine.call(true, () -> {
            if (updatePower) state.handleNeighborChanged(level, pos, Blocks.AIR, null, false);
            var entity = machine.entity;
            boolean accepted = face != null && machine.insert(face, stack);
            runTicker(level, pos, entity.getBlockState(), entity.getType());
            machine.ticked = true;
            out.writeBoolean(accepted);
            out.writeNbt(save(entity));
            out.writeNbt(entity.getUpdateTag(level.registryAccess()));
            if (entity.getBlockState() == state) out.writeNbt(null);
            else out.writeWithCodec(NbtOps.INSTANCE, BlockState.FULL_CODEC, entity.getBlockState());
            return null;
        });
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

    private static <T extends BlockEntity> void runTicker(ServerLevel level, BlockPos pos, BlockState state,
                                                          BlockEntityType<T> type) {
        var ticker = state.getTicker(level, type);
        if (ticker != null) ticker.tick(level, pos, state, type.getBlockEntity(level, pos));
    }
}
