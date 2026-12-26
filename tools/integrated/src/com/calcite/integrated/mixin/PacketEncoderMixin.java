package com.calcite.integrated.mixin;

import com.calcite.integrated.Calcite;
import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelHandlerContext;
import net.minecraft.network.CompressionDecoder;
import net.minecraft.network.CompressionEncoder;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(CompressionEncoder.class)
abstract class PacketEncoderMixin {
    @Shadow private int threshold;

    @Inject(method = "encode(Lio/netty/channel/ChannelHandlerContext;Lio/netty/buffer/ByteBuf;Lio/netty/buffer/ByteBuf;)V",
            at = @At("HEAD"), cancellable = true)
    private void calxforge$encode(ChannelHandlerContext context, ByteBuf input, ByteBuf output, CallbackInfo ci) {
        int length = input.readableBytes();
        if (length < threshold || length == 0 || length > CompressionDecoder.MAXIMUM_UNCOMPRESSED_LENGTH
                || !Calcite.direct(input) || !Calcite.direct(output)) return;
        // Leave space for incompressible DEFLATE blocks and the VarInt prefix.
        output.ensureWritable(length + length / 8 + 64);
        if (Calcite.packet(input, output, threshold, false)) ci.cancel();
    }
}
