package com.calcite.dumper;

import com.mojang.logging.LogUtils;
import io.netty.buffer.ByteBufUtil;
import io.netty.buffer.Unpooled;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.Channels;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.file.Path;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.server.MinecraftServer;

/** Generation threads need to query their own native region while a callback is running.
 * Keep that traffic independent of server-thread events and machine ticks. */
final class FeatureBridge implements AutoCloseable {
    private final ServerSocketChannel listener;
    private final ScheduledThreadPoolExecutor deadlines = new ScheduledThreadPoolExecutor(1,
            Thread.ofPlatform().daemon().name("Feature timer").factory());

    FeatureBridge(MinecraftServer server, Path socket) throws IOException {
        deadlines.setRemoveOnCancelPolicy(true);
        listener = ServerSocketChannel.open(StandardProtocolFamily.UNIX);
        try {
            listener.bind(UnixDomainSocketAddress.of(socket + ".features"));
        } catch (IOException failure) {
            listener.close();
            throw failure;
        }
        Thread.ofPlatform().daemon().name("Feature accept").start(() -> accept(server));
    }

    private void accept(MinecraftServer server) {
        // A placement alternates short local reads and writes for each cube.
        // Keep the entire batch on one thread, including blocking socket I/O.
        int parallelism = Math.clamp(Runtime.getRuntime().availableProcessors(), 2, 32);
        var factory = Thread.ofPlatform().daemon().name("Feature IO ", 0).factory();
        try (var workers = Executors.newFixedThreadPool(parallelism, factory)) {
            while (listener.isOpen()) {
                try {
                    var channel = listener.accept();
                    workers.execute(() -> serve(server, channel));
                } catch (IOException failure) {
                    if (listener.isOpen()) LogUtils.getLogger().error("Feature listener failed", failure);
                    return;
                }
            }
        } finally {
            deadlines.shutdown();
        }
    }

    private void serve(MinecraftServer server, SocketChannel channel) {
        try (channel) {
            var timeout = deadlines.schedule(() -> {
                channel.close();
                return null;
            }, 10, TimeUnit.SECONDS);
            try {
                var reads = new DataInputStream(Channels.newInputStream(channel));
                var requests = new DataOutputStream(new BufferedOutputStream(Channels.newOutputStream(channel)));
                int size = reads.readInt();
                if (size <= 0 || size > 1048576) throw new IOException("Invalid feature request");
                var bytes = new byte[size];
                reads.readFully(bytes);
                var in = new FriendlyByteBuf(Unpooled.wrappedBuffer(bytes));
                var out = new FriendlyByteBuf(Unpooled.buffer(256, 1048576));
                try {
                    FeatureRuntime.place(server, in, out, reads, requests);
                    requests.writeByte(0);
                    requests.write(ByteBufUtil.getBytes(out));
                    requests.flush();
                } finally {
                    in.release();
                    out.release();
                }
            } finally {
                timeout.cancel(false);
            }
        } catch (Exception failure) {
            if (listener.isOpen()) LogUtils.getLogger().error("Feature callback failed", failure);
        }
    }

    @Override public void close() throws IOException {
        listener.close();
    }
}
