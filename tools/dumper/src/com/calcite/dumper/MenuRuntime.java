package com.calcite.dumper;

import io.netty.channel.ChannelFutureListener;
import io.netty.channel.embedded.EmbeddedChannel;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.Connection;
import net.minecraft.network.ConnectionProtocol;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.network.protocol.common.ClientboundCustomPayloadPacket;
import net.minecraft.network.protocol.common.ServerboundCustomPayloadPacket;
import net.minecraft.network.protocol.game.ClientboundBundlePacket;
import net.minecraft.network.protocol.game.ServerboundContainerClickPacket;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.CommonListenerCookie;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.util.Prediction;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.neoforged.neoforge.network.connection.ConnectionType;
import net.neoforged.neoforge.network.registration.ChannelAttributes;
import net.neoforged.neoforge.network.registration.NetworkPayloadSetup;
import net.neoforged.neoforge.network.registration.NetworkRegistry;

/** Negotiated play traffic and menus for one native player. */
public final class MenuRuntime extends ServerGamePacketListenerImpl {
    private static final ScopedValue<MenuRuntime> ACTIVE = ScopedValue.newInstance();
    private final MenuPackets packets;
    private BlockEntity target;
    private ItemStack carried = ItemStack.EMPTY;
    private CompoundTag saved;
    private CompoundTag update;

    MenuRuntime(ServerPlayer player) {
        super(player.level().getServer(), new MenuConnection(), player,
                CommonListenerCookie.createInitial(player.getGameProfile(), false));
        connectionType = ConnectionType.NEOFORGE;
        packets = new MenuPackets(player.registryAccess());
    }

    // NeoForge keeps channel negotiation on the Netty channel. Calcite owns the real socket.
    private static final class MenuConnection extends Connection {
        private final EmbeddedChannel attributes = new EmbeddedChannel();

        MenuConnection() {
            super(PacketFlow.SERVERBOUND);
        }

        @Override public EmbeddedChannel channel() {
            return attributes;
        }
    }

    void configure(FriendlyByteBuf in) {
        var setup = NetworkPayloadSetup.STREAM_CODEC.decode(in);
        ChannelAttributes.setPayloadSetup(getConnection(), setup);
        ChannelAttributes.setConnectionType(getConnection(), ConnectionType.NEOFORGE);
    }

    void logout() {
        try {
            abort();
        } finally {
            getConnection().channel().close();
        }
    }

    public static boolean canOpen(ServerPlayer player) {
        return ACTIVE.isBound() && ACTIVE.get().player == player && ACTIVE.get().target == null
                && player.containerMenu == player.inventoryMenu;
    }

    @Override public boolean hasChannel(Identifier channel) {
        var setup = ChannelAttributes.getPayloadSetup(getConnection());
        return setup != null && setup.getChannel(ConnectionProtocol.PLAY, channel) != null;
    }

    @Override public void send(Packet<?> packet, ChannelFutureListener listener) {
        if (!RuntimeInventory.handling(player)) return;
        if (packet instanceof ClientboundBundlePacket bundle) {
            for (var child : bundle.subPackets()) send(child, null);
            return;
        }
        if (packet instanceof ClientboundCustomPayloadPacket custom) {
            if (!hasChannel(custom.payload().type().id())) return;
        } else if (!ACTIVE.isBound() || ACTIVE.get() != this) {
            return;
        }
        packets.capture(packet);
    }

    Packet<?> readAction(String event, FriendlyByteBuf in) {
        if (!event.equals("menu_click") && !event.equals("menu_payload") && !event.equals("play_payload")) return null;
        var buffer = new RegistryFriendlyByteBuf(in, player.registryAccess(), ConnectionType.NEOFORGE);
        if (event.equals("menu_click")) return ServerboundContainerClickPacket.STREAM_CODEC.decode(buffer);
        var channel = in.readIdentifier();
        if (!hasChannel(channel)) throw new IllegalArgumentException("Unnegotiated play payload " + channel);
        var codec = NetworkRegistry.getCodec(channel, ConnectionProtocol.PLAY, PacketFlow.SERVERBOUND);
        if (codec == null) throw new IllegalArgumentException("No serverbound codec for " + channel);
        var payload = codec.decode(buffer);
        if (!channel.equals(payload.type().id())) throw new IllegalArgumentException("Mismatched play payload");
        return new ServerboundCustomPayloadPacket(payload);
    }

    void playPayload(ServerboundCustomPayloadPacket payload) {
        if (target != null || player.containerMenu != player.inventoryMenu) {
            throw new IllegalStateException("Open menu requires a current block snapshot");
        }
        NetworkRegistry.handleModdedPayload(this, payload);
    }

    void begin() {
        saved = null;
        update = null;
        packets.begin(player.containerMenu.containerId);
    }

    boolean interact(String event, BlockInteraction block, Packet<?> action) {
        var pos = block.hit().getBlockPos();
        var level = player.level();
        boolean opening = event.equals("use_block");
        if (opening) {
            if (target != null || !player.isWithinBlockInteractionRange(pos, 1)) return true;
            if (block.interact(player)) return true;
            if (!block.state().hasBlockEntity() || player.isSpectator()
                    || BuiltInRegistries.BLOCK.getKey(block.state().getBlock()).getNamespace().equals("minecraft")) {
                return false;
            }
        } else {
            if (target == null) return false;
            if (target.isRemoved() || target.getLevel() != level || !target.getBlockPos().equals(pos)
                    || !player.isWithinBlockInteractionRange(pos, 1) || !target.isValidBlockState(block.state())) {
                invalidate();
                return false;
            }
        }

        var entity = MachineRuntime.machine(level, pos, block.state(), block.tag());
        if (!opening && target != entity) {
            invalidate();
            return false;
        }
        return MachineRuntime.withMachine(entity, () -> ScopedValue.where(ACTIVE, this).call(() -> {
            boolean consumed = false;
            if (opening) {
                consumed = useBlock(block);
            } else if (event.equals("menu_close")) {
                player.doCloseContainer();
            } else if (!player.containerMenu.stillValid(player)) {
                player.closeContainer();
            } else if (action instanceof ServerboundContainerClickPacket click) {
                if (validClick(click)) handleContainerClick(click);
                else player.containerMenu.sendAllDataToRemote();
            } else if (action instanceof ServerboundCustomPayloadPacket payload) {
                NetworkRegistry.handleModdedPayload(this, payload);
                player.containerMenu.broadcastChanges();
            } else {
                player.containerMenu.broadcastChanges();
            }
            target = player.containerMenu == player.inventoryMenu ? null : entity;
            var current = MachineRuntime.save(entity);
            if (!current.equals(block.tag())) {
                saved = current;
                update = entity.getUpdateTag(level.registryAccess());
            }
            return consumed || opening && target != null;
        }));
    }

    private boolean useBlock(BlockInteraction block) {
        var level = player.level();
        var pos = block.hit().getBlockPos();
        var main = player.getMainHandItem();
        var off = player.getOffhandItem();
        if (player.isSecondaryUseActive() && (!main.isEmpty() || !off.isEmpty())
                && !(main.doesSneakBypassUse(level, pos, player) && off.doesSneakBypassUse(level, pos, player))) {
            return false;
        }
        var result = block.state().useItemOn(player.getItemInHand(block.hand()), level, player, block.hand(), block.hit());
        if (result == InteractionResult.TRY_WITH_EMPTY_HAND && block.hand() == InteractionHand.MAIN_HAND) {
            result = block.state().useWithoutItem(level, player, block.hit());
        }
        return result.consumesAction() || result == InteractionResult.FAIL;
    }

    private boolean validClick(ServerboundContainerClickPacket click) {
        var menu = player.containerMenu;
        if (menu == player.inventoryMenu || click.containerId() != menu.containerId) return false;
        int size = menu.slots.size();
        for (int changed : click.changedSlots().keySet()) {
            if (changed < 0 || changed >= size) return false;
        }
        int slot = click.slotNum();
        int button = click.buttonNum();
        boolean outside = slot == AbstractContainerMenu.SLOT_CLICKED_OUTSIDE;
        if (!outside && (slot < 0 || slot >= size)) return false;
        return switch (click.containerInput()) {
            case PICKUP -> button == 0 || button == 1;
            case QUICK_MOVE, THROW, PICKUP_ALL -> !outside && (button == 0 || button == 1);
            case SWAP -> !outside && (button >= 0 && button < 9 || button == 40);
            case CLONE -> !outside && button == 2 && player.hasInfiniteMaterials();
            case QUICK_CRAFT -> {
                int header = AbstractContainerMenu.getQuickcraftHeader(button);
                int type = AbstractContainerMenu.getQuickcraftType(button);
                yield header <= 2 && (header == 1) != outside
                        && button == AbstractContainerMenu.getQuickcraftMask(header, type)
                        && AbstractContainerMenu.isValidQuickcraftType(type, player);
            }
        };
    }

    private void invalidate() {
        ScopedValue.where(ACTIVE, this).run(() -> close(player::closeContainer));
    }

    void abort() {
        // A failed click may have changed the cursor before the block and inventory
        // could be serialized. Return only the cursor from the last completed response.
        if (player.containerMenu != player.inventoryMenu) {
            player.containerMenu.setCarried(carried.copy());
            close(player::doCloseContainer);
        } else if (!carried.isEmpty()) {
            player.getInventory().placeItemBackInInventory(carried.copy(), Prediction.SERVER_ONLY);
        }
        carried = ItemStack.EMPTY;
    }

    private void close(Runnable action) {
        if (target == null || target.isRemoved()) action.run();
        else MachineRuntime.withMachine(target, action);
        target = null;
    }

    void writeChanges(FriendlyByteBuf out) {
        int id = target == null ? 0 : player.containerMenu.containerId;
        out.writeVarInt(id);
        out.writeBoolean(saved != null);
        if (saved != null) {
            out.writeNbt(saved);
            out.writeNbt(update);
        }
        packets.write(out, player.containerMenu);
        carried = target == null ? ItemStack.EMPTY : player.containerMenu.getCarried().copy();
    }
}
