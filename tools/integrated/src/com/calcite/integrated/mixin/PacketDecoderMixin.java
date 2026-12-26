package com.calcite.integrated.mixin;

import com.calcite.integrated.Calcite;
import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelHandlerContext;
import java.util.List;
import net.minecraft.network.CompressionDecoder;
import net.minecraft.network.VarInt;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(CompressionDecoder.class)
abstract class PacketDecoderMixin {
    @Shadow private int threshold;
    @Shadow private boolean validateDecompressed;

    @Inject(method = "decode", at = @At("HEAD"), cancellable = true)
    private void calxforge$decode(ChannelHandlerContext context, ByteBuf input, List<Object> out, CallbackInfo ci) {
        if (!validateDecompressed || !input.isReadable() || !Calcite.direct(input) || input.getByte(input.readerIndex()) == 0) return;
        int length = VarInt.read(input.duplicate());
        if (length <= 0 || length < threshold || length > CompressionDecoder.MAXIMUM_UNCOMPRESSED_LENGTH) return;
        var decoded = context.alloc().directBuffer(length, length);
        try {
            if (!Calcite.packet(input, decoded, threshold, true)) {
                decoded.release();
                return;
            }
            out.add(decoded);
        } catch (Throwable error) {
            decoded.release();
            throw error;
        }
        ci.cancel();
    }
}
