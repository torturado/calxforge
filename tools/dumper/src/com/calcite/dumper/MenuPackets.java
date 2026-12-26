package com.calcite.dumper;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufUtil;
import io.netty.buffer.Unpooled;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.core.RegistryAccess;
import net.minecraft.network.ConnectionProtocol;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.network.protocol.common.ClientboundCustomPayloadPacket;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundBundlePacket;
import net.minecraft.network.protocol.game.ClientboundContainerClosePacket;
import net.minecraft.network.protocol.game.ClientboundContainerSetContentPacket;
import net.minecraft.network.protocol.game.ClientboundContainerSetDataPacket;
import net.minecraft.network.protocol.game.ClientboundContainerSetSlotPacket;
import net.minecraft.network.protocol.game.ClientboundOpenScreenPacket;
import net.minecraft.network.protocol.game.ClientboundSetCursorItemPacket;
import net.minecraft.network.protocol.game.GameProtocols;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.neoforged.neoforge.network.connection.ConnectionType;
import net.neoforged.neoforge.network.payload.AdvancedContainerSetDataPayload;
import net.neoforged.neoforge.network.payload.AdvancedOpenScreenPayload;
import net.neoforged.neoforge.network.registration.NetworkRegistry;

/** initMenu sends content before ServerPlayer assigns containerMenu, so validate against the final menu. */
final class MenuPackets {
    private final StreamCodec<ByteBuf, Packet<? super ClientGamePacketListener>> codec;
    private final List<Packet<? super ClientGamePacketListener>> pending = new ArrayList<>();
    private int previousId;

    MenuPackets(RegistryAccess registries) {
        codec = GameProtocols.CLIENTBOUND_TEMPLATE.bind(
                RegistryFriendlyByteBuf.decorator(registries, ConnectionType.NEOFORGE)).codec();
    }

    void begin(int previousId) {
        this.previousId = previousId;
        pending.clear();
    }

    void capture(Packet<?> packet) {
        if (pending.size() >= 512) throw new IllegalStateException("Too many menu packets");
        switch (packet) {
            case ClientboundBundlePacket bundle -> bundle.subPackets().forEach(this::capture);
            case ClientboundOpenScreenPacket open when previousId == 0 -> pending.add(open);
            case ClientboundContainerSetContentPacket content -> pending.add(content);
            case ClientboundContainerSetSlotPacket slot -> pending.add(slot);
            case ClientboundContainerSetDataPacket data -> pending.add(data);
            case ClientboundSetCursorItemPacket cursor -> pending.add(cursor);
            case ClientboundContainerClosePacket close when previousId > 0 && close.getContainerId() == previousId ->
                    pending.add(close);
            case ClientboundCustomPayloadPacket custom -> pending.add(custom);
            default -> {}
        }
    }

    private boolean matches(Packet<?> packet, AbstractContainerMenu menu) {
        int id = menu.containerId;
        if (id == 0) return packet instanceof ClientboundContainerClosePacket;
        return switch (packet) {
            case ClientboundOpenScreenPacket open -> open.getContainerId() == id && open.getType() == menu.getType();
            case ClientboundContainerSetContentPacket content ->
                    content.containerId() == id && content.items().size() == menu.slots.size();
            case ClientboundContainerSetSlotPacket slot ->
                    slot.getContainerId() == id && slot.getSlot() >= 0 && slot.getSlot() < menu.slots.size();
            case ClientboundContainerSetDataPacket data -> data.getContainerId() == id;
            case ClientboundSetCursorItemPacket cursor -> true;
            case ClientboundCustomPayloadPacket custom -> switch (custom.payload()) {
                case AdvancedOpenScreenPayload open ->
                        previousId == 0 && open.windowId() == id && open.menuType() == menu.getType();
                case AdvancedContainerSetDataPayload data -> data.containerId() == id;
                default -> NetworkRegistry.isModdedPayload(custom.payload())
                        && NetworkRegistry.getCodec(custom.payload().type().id(),
                                ConnectionProtocol.PLAY, PacketFlow.CLIENTBOUND) != null;
            };
            default -> false;
        };
    }

    void write(FriendlyByteBuf out, AbstractContainerMenu menu) {
        pending.removeIf(packet -> !matches(packet, menu));
        out.writeVarInt(pending.size());
        if (pending.isEmpty()) return;
        var buffer = Unpooled.buffer(256, out.maxCapacity());
        try {
            for (var packet : pending) {
                codec.encode(buffer, packet);
                out.writeByteArray(ByteBufUtil.getBytes(buffer));
                buffer.clear();
            }
        } finally {
            buffer.release();
            pending.clear();
        }
    }
}
