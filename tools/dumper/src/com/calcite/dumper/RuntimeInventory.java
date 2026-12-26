package com.calcite.dumper;

import com.mojang.serialization.DynamicOps;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.Tag;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.ExperienceOrb;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import net.neoforged.neoforge.event.entity.EntityJoinLevelEvent;

/** Transfer by registry name and component NBT. Numeric IDs belong to each server. */
final class RuntimeInventory {
    private static final int SLOT_COUNT = 41; // 36 storage, four armor, offhand
    private static final ScopedValue<RuntimeInventory> ACTIVE = ScopedValue.newInstance();
    private final List<ItemStack> before = new ArrayList<>(SLOT_COUNT);
    private final List<ItemStack> drops = new ArrayList<>();
    private final List<ExperienceOrb> orbs = new ArrayList<>();
    private final DynamicOps<Tag> ops;
    private final ServerPlayer player;

    RuntimeInventory(ServerPlayer player, FriendlyByteBuf in) {
        this.player = player;
        ops = player.level().registryAccess().createSerializationContext(NbtOps.INSTANCE);
        var inventory = player.getInventory();
        int selected = in.readInt();
        var quota = NbtAccounter.defaultQuota();
        for (int slot = 0; slot < SLOT_COUNT; slot++) {
            before.add(in.readBoolean() ? in.readWithCodec(ops, ItemStack.CODEC, quota) : ItemStack.EMPTY);
        }
        inventory.setSelectedSlot(selected);
        for (int slot = 0; slot < SLOT_COUNT; slot++) inventory.setItem(slot, before.get(slot).copy());
    }

    // Collect drops and outbound packets only for the current player callback.
    void runAction(Runnable action) {
        ScopedValue.where(ACTIVE, this).run(action);
    }

    static boolean handling(ServerPlayer player) {
        return ACTIVE.isBound() && ACTIVE.get().player == player;
    }

    static void captureDrop(EntityJoinLevelEvent event) {
        if (event.loadedFromDisk()) return;
        if (ACTIVE.isBound() && event.getLevel() == ACTIVE.get().player.level()) {
            var active = ACTIVE.get();
            if (event.getEntity() instanceof ItemEntity item && item.distanceToSqr(active.player) <= 4) {
                active.drops.add(item.getItem().copy());
                event.setCanceled(true);
                return;
            }
            if (ModRuntime.NATIVE && event.getEntity() instanceof ExperienceOrb orb) {
                active.orbs.add(orb);
                event.setCanceled(true);
                return;
            }
        }
        // The worker has no entity chunks. Its storage cannot flush a pending spawn.
        if (ModRuntime.NATIVE) {
            event.setCanceled(true);
            throw new UnsupportedOperationException("Unsupported native spawn: " + event.getEntity().getType());
        }
    }

    void writeChanges(FriendlyByteBuf out) {
        var inventory = player.getInventory();
        long mask = 0;
        for (int slot = 0; slot < SLOT_COUNT; slot++) {
            if (!ItemStack.matches(before.get(slot), inventory.getItem(slot))) mask |= 1L << slot;
        }
        out.writeLong(mask);
        for (int slot = 0; slot < SLOT_COUNT; slot++) {
            if ((mask & (1L << slot)) == 0) continue;
            var stack = inventory.getItem(slot);
            out.writeBoolean(!stack.isEmpty());
            if (!stack.isEmpty()) out.writeWithCodec(ops, ItemStack.CODEC, stack);
        }
        out.writeVarInt(drops.size());
        for (var drop : drops) out.writeWithCodec(ops, ItemStack.CODEC, drop);
        if (ModRuntime.NATIVE) {
            out.writeVarInt(orbs.size());
            for (var orb : orbs) {
                out.writeDouble(orb.getX()).writeDouble(orb.getY()).writeDouble(orb.getZ());
                out.writeVarInt(orb.getValue());
            }
        }
    }
}
