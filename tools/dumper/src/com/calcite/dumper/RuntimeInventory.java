package com.calcite.dumper;

import com.mojang.serialization.DynamicOps;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.Tag;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.ExperienceOrb;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.storage.TagValueOutput;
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
    private CompoundTag spawn;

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
        var entity = event.getEntity();
        var active = ACTIVE.isBound() ? ACTIVE.get() : null;
        boolean local = active != null && event.getLevel() == active.player.level();
        if (local && entity instanceof ItemEntity item && item.distanceToSqr(active.player) <= 4) {
            active.drops.add(item.getItem().copy());
            event.setCanceled(true);
            return;
        }
        if (!ModRuntime.NATIVE) return;
        if (local) {
            if (entity instanceof ExperienceOrb orb) {
                active.orbs.add(orb);
                event.setCanceled(true);
                return;
            }
            var view = BlockInteraction.view(event.getLevel());
            if (view != null && view.region() != null && !(entity instanceof Player)
                    && !BuiltInRegistries.ENTITY_TYPE.getKey(entity.getType()).getNamespace().equals("minecraft")) {
                // Allow remaining join listeners to veto. Only the storage hook stages a spawn.
                return;
            }
        }
        event.setCanceled(true);
        throw BlockInteraction.unsupported("Unsupported native spawn: " + entity.getType());
    }

    static void saveSpawn(Entity entity) {
        var active = ACTIVE.get();
        var level = active.player.level();
        if (entity.level() != level || entity.isRemoved() || entity.isVehicle() || !entity.shouldBeSaved()
                || !entity.getType().canSerialize()
                || !entity.position().isFinite() || !level.isInWorldBounds(entity.blockPosition())) {
            throw BlockInteraction.unsupported("Invalid native spawn: " + entity.getType());
        }
        BlockInteraction.view(level).block(entity.blockPosition());
        var problems = new ProblemReporter.Collector();
        var output = TagValueOutput.createWithContext(problems, level.registryAccess());
        if (!entity.save(output) || problems.hasErrors()) {
            throw BlockInteraction.unsupported("Cannot save native spawn: " + entity.getType());
        }
        var tag = output.buildResult();
        if (!entity.getEncodeId().equals(tag.getStringOr("id", "")) || !tag.contains("UUID")
                || !tag.contains("Pos") || tag.contains("Passengers")) {
            throw BlockInteraction.unsupported("Invalid native entity data: " + entity.getType());
        }
        active.spawn = tag;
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
            out.writeNbt(spawn);
        }
    }
}
