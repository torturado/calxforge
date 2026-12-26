package com.calcite.integrated.mixin;

import com.calcite.integrated.Regions;
import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.FileSystems;
import java.nio.file.Path;
import net.minecraft.util.profiling.jfr.JvmProfiler;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.storage.RegionFile;
import net.minecraft.world.level.chunk.storage.RegionFileVersion;
import net.minecraft.world.level.chunk.storage.RegionStorageInfo;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(RegionFile.class)
abstract class RegionFileMixin {
    @Shadow @Final private RegionStorageInfo info;
    @Shadow @Final private RegionFileVersion version;
    @Unique private Regions calcite$region;

    @Shadow
    private DataInputStream createChunkInputStream(ChunkPos pos, byte id, InputStream input) throws IOException {
        throw new AssertionError();
    }

    // Take ownership before the initial header read. Minecraft retains its
    // RegionFile cache, including direct access by alternate I/O workers.
    @Redirect(method = "<init>(Lnet/minecraft/world/level/chunk/storage/RegionStorageInfo;"
            + "Ljava/nio/file/Path;Ljava/nio/file/Path;Lnet/minecraft/world/level/chunk/storage/RegionFileVersion;Z)V",
            at = @At(value = "INVOKE",
            target = "Ljava/nio/channels/FileChannel;read(Ljava/nio/ByteBuffer;J)I"))
    private int calcite$open(FileChannel channel, ByteBuffer header, long offset, RegionStorageInfo info,
            Path path, Path directory, RegionFileVersion version, boolean sync) throws IOException {
        if (path.getFileSystem() != FileSystems.getDefault() || directory.getFileSystem() != FileSystems.getDefault()) {
            return channel.read(header, offset);
        }
        channel.close();
        calcite$region = new Regions(path, directory, sync);
        return -1;
    }

    @Inject(method = "getChunkDataInputStream", at = @At("HEAD"), cancellable = true)
    private void calcite$read(ChunkPos pos, CallbackInfoReturnable<DataInputStream> callback) throws IOException {
        if (calcite$region == null) return;
        Regions.Chunk chunk = calcite$region.read(pos);
        if (chunk == null) {
            callback.setReturnValue(null);
            return;
        }
        JvmProfiler.INSTANCE.onRegionFileRead(info, pos, version, chunk.payload().length);
        callback.setReturnValue(createChunkInputStream(pos, chunk.version(), new ByteArrayInputStream(chunk.payload())));
    }

    @Inject(method = "hasChunk", at = @At("HEAD"), cancellable = true)
    private void calcite$has(ChunkPos pos, CallbackInfoReturnable<Boolean> callback) {
        if (calcite$region != null) callback.setReturnValue(calcite$region.has(pos, false));
    }

    @Inject(method = "doesChunkExist", at = @At("HEAD"), cancellable = true)
    private void calcite$exists(ChunkPos pos, CallbackInfoReturnable<Boolean> callback) {
        if (calcite$region != null) callback.setReturnValue(calcite$region.has(pos, true));
    }

    @Inject(method = "write", at = @At("HEAD"), cancellable = true)
    private void calcite$write(ChunkPos pos, ByteBuffer record, CallbackInfo callback) throws IOException {
        if (calcite$region == null) return;
        if (record == null) throw new IOException("Missing chunk record at " + pos);
        calcite$region.write(pos, record);
        callback.cancel();
    }

    @Inject(method = "clear", at = @At("HEAD"), cancellable = true)
    private void calcite$clear(ChunkPos pos, CallbackInfo callback) throws IOException {
        if (calcite$region == null) return;
        calcite$region.write(pos, null);
        callback.cancel();
    }

    @Inject(method = "flush", at = @At("HEAD"), cancellable = true)
    private void calcite$flush(CallbackInfo callback) throws IOException {
        if (calcite$region == null) return;
        calcite$region.flush();
        callback.cancel();
    }

    @Inject(method = "close", at = @At("HEAD"), cancellable = true)
    private void calcite$close(CallbackInfo callback) throws IOException {
        if (calcite$region == null) return;
        calcite$region.close();
        callback.cancel();
    }
}
