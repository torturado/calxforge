package com.calcite.dumper;

import com.mojang.authlib.GameProfile;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.tree.CommandNode;
import com.mojang.logging.LogUtils;
import io.netty.buffer.ByteBufUtil;
import io.netty.buffer.Unpooled;
import java.io.DataInputStream;
import java.io.IOException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.Channels;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.ComponentSerialization;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.common.ServerboundCustomPayloadPacket;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.permissions.LevelBasedPermissionSet;
import net.minecraft.server.permissions.PermissionLevel;
import net.minecraft.server.permissions.PermissionSet;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.PositionMoveRotation;
import net.minecraft.world.entity.Relative;
import net.minecraft.world.item.ItemCooldowns;
import net.minecraft.world.level.GameType;
import net.minecraft.world.phys.Vec3;
import net.neoforged.bus.api.EventPriority;
import net.neoforged.neoforge.common.CommonHooks;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.common.util.FakePlayer;
import net.neoforged.neoforge.event.OnDatapackSyncEvent;
import net.neoforged.neoforge.event.RegisterCommandsEvent;
import net.neoforged.neoforge.event.ServerChatEvent;
import net.neoforged.neoforge.event.entity.player.PlayerEvent;
import net.neoforged.neoforge.event.server.ServerStartedEvent;
import net.neoforged.neoforge.event.server.ServerStoppingEvent;
import org.slf4j.Logger;

/** One authenticated Calcite session per player. All mod calls run on the Minecraft thread. */
final class ModRuntime {
    private static final Logger LOG = LogUtils.getLogger();
    static final boolean NATIVE = Boolean.getBoolean("calxforge.native");
    private final Path socket;
    private final Map<UUID, Player> players = new HashMap<>();
    private ServerSocketChannel listener;
    private FeatureBridge features;
    private static final byte[] FAILED_BATCH = new byte[Integer.BYTES];
    private byte[] lastBatch;
    private byte[] lastReply;
    private CommandDispatcher<CommandSourceStack> commands;
    private Set<String> vanilla;

    ModRuntime(Path socket) {
        this.socket = socket;
        NeoForge.EVENT_BUS.addListener(EventPriority.HIGHEST, this::beforeCommands);
        NeoForge.EVENT_BUS.addListener(EventPriority.LOWEST, RuntimeInventory::captureDrop);
        NeoForge.EVENT_BUS.addListener(NATIVE ? EventPriority.LOWEST : EventPriority.NORMAL, this::start);
        NeoForge.EVENT_BUS.addListener(this::stop);
    }

    private void beforeCommands(RegisterCommandsEvent event) {
        commands = event.getDispatcher();
        vanilla = commands.getRoot().getChildren().stream().map(CommandNode::getName).collect(Collectors.toSet());
    }

    private void start(ServerStartedEvent event) {
        MinecraftServer server = event.getServer();
        if (!NATIVE) server.getConnection().stopTcpServerListener();
        try {
            BlobDumper.export(event);
            if (NATIVE) features = new FeatureBridge(server, socket);
            listener = ServerSocketChannel.open(StandardProtocolFamily.UNIX);
            listener.bind(UnixDomainSocketAddress.of(socket));
        } catch (IOException | ReflectiveOperationException e) {
            throw new IllegalStateException("Cannot start the Calcite bridge", e);
        }
        Thread.ofPlatform().daemon().name("CalxForge bridge").start(() -> {
            try {
                serve(server);
            } finally {
                if (NATIVE) server.halt(false);
            }
        });
    }

    private void stop(ServerStoppingEvent event) {
        if (listener != null) {
            try {
                listener.close();
                if (features != null) features.close();
            } catch (IOException e) {
                LOG.warn("Cannot close CalxForge listener", e);
            }
        }
        for (Player player : players.values()) {
            player.logout();
        }
        players.clear();
        if (NATIVE) MachineRuntime.unloadAll();
    }

    // One exchange per connection. EOF delimits the response, so a timeout can never
    // cause a late response to be interpreted as the next player's result.
    private void serve(MinecraftServer server) {
        if (!NATIVE) {
            serve(server, null);
            return;
        }
        try (var deadlines = new ScheduledThreadPoolExecutor(1, Thread.ofPlatform()
                .daemon().name("CalxForge bridge timer").factory())) {
            // Release completed requests immediately, even during tick sprints.
            deadlines.setRemoveOnCancelPolicy(true);
            serve(server, deadlines);
        }
    }

    private void serve(MinecraftServer server, ScheduledThreadPoolExecutor deadlines) {
        while (listener.isOpen()) {
            SocketChannel channel;
            try {
                channel = listener.accept();
            } catch (IOException e) {
                if (listener.isOpen()) LOG.error("Calcite listener failed", e);
                return;
            }
            // Unix channels have no SO_TIMEOUT. A partial frame or a client
            // that stops reading must not block the launcher's shutdown frame.
            var timeout = deadlines == null ? null
                    : deadlines.schedule(() -> closeStalled(channel), 2500, TimeUnit.MILLISECONDS);
            try (channel) {
                var in = new DataInputStream(Channels.newInputStream(channel));
                int size = in.readInt();
                // Native launchers reserve a zero-length frame for shutdown.
                // Stop even if the launcher disconnects before receiving the ACK.
                if (NATIVE && size == 0) {
                    try {
                        Channels.newOutputStream(channel).write(1);
                    } catch (IOException e) {
                        LOG.warn("Cannot acknowledge native worker shutdown", e);
                    }
                    return;
                }
                if (size <= 0 || size > 2097152) throw new IOException("Invalid event length");
                byte[] request = new byte[size];
                in.readFully(request);
                var result = server.submit(() -> dispatch(server, request));
                try {
                    Channels.newOutputStream(channel).write(result.get(2, TimeUnit.SECONDS));
                } finally {
                    result.cancel(false);
                }
            } catch (Exception e) {
                if (listener.isOpen()) LOG.error("Calcite event failed", e);
            } finally {
                if (timeout != null) timeout.cancel(false);
            }
        }
    }

    private static void closeStalled(SocketChannel channel) {
        try {
            channel.close();
        } catch (IOException e) {
            LOG.warn("Cannot close stalled Calcite connection", e);
        }
    }

    private byte[] dispatch(MinecraftServer server, byte[] request) {
        // Calcite sends one request at a time and retries immediately on a
        // broken reply. Never run the same tick or transfer twice. A failed
        // callback can also have side effects, so cache a zero-length failure.
        if (lastBatch != null) {
            if (Arrays.equals(lastBatch, request)) return lastReply;
            lastBatch = null;
            lastReply = null;
        }
        var in = new FriendlyByteBuf(Unpooled.wrappedBuffer(request));
        var out = new FriendlyByteBuf(Unpooled.buffer(256, 1048576));
        try {
            String event = in.readUtf(16);
            if (NATIVE && event.equals("snapshot")) {
                MachineRuntime.snapshot(server, in, out);
                return ByteBufUtil.getBytes(out);
            }
            if (NATIVE && event.equals("feature_stats")) {
                if (in.isReadable()) throw new IllegalArgumentException("Invalid feature statistics request");
                FeatureRuntime.writeStats(out);
                return ByteBufUtil.getBytes(out);
            }
            if (NATIVE && event.equals("machines_v2")) {
                lastBatch = request;
                lastReply = FAILED_BATCH;
                out.writeInt(0);
                MachineRuntime.tickBatch(server, in, out);
                out.setInt(0, out.writerIndex() - Integer.BYTES);
                lastReply = ByteBufUtil.getBytes(out);
                return lastReply;
            }
            if (NATIVE && event.equals("machine_unload")) {
                var dimension = ResourceKey.create(Registries.DIMENSION, Identifier.parse(in.readUtf()));
                var world = server.getLevel(dimension);
                var pos = new BlockPos(in.readInt(), in.readInt(), in.readInt());
                if (world == null || in.isReadable()) throw new IllegalArgumentException("Invalid machine unload");
                MachineRuntime.unload(world, pos);
                return new byte[] {1};
            }
            UUID id = in.readUUID();
            long session = in.readLong();
            String name = in.readUtf(16);
            int level = in.readInt();
            var dimension = ResourceKey.create(Registries.DIMENSION, Identifier.parse(in.readUtf()));
            Vec3 position = new Vec3(in.readDouble(), in.readDouble(), in.readDouble());
            float yaw = in.readFloat();
            float pitch = in.readFloat();
            String text = in.readUtf();
            int mode = in.readInt();
            boolean shift = in.readBoolean();
            if (!GameType.isValidId(mode) || level < 0 || level > 4) throw new IllegalArgumentException("Invalid player snapshot");
            var world = server.getLevel(dimension);
            if (world == null) throw new IllegalArgumentException("Unknown dimension " + dimension);
            Player player = session(event, id, session, name, world);
            if (player.level() != world) player.setServerLevel(world);
            player.snapTo(position, yaw, pitch);
            player.access = LevelBasedPermissionSet.forLevel(PermissionLevel.byId(level));
            player.setShiftKeyDown(shift);
            if (player.gameMode() != GameType.byId(mode)) player.setGameMode(GameType.byId(mode));
            player.experienceLevel = in.readInt();
            player.experienceProgress = in.readFloat();
            player.totalExperience = in.readInt();
            var inventory = new RuntimeInventory(player, in);
            var block = NATIVE ? switch (event) {
                case "use_block", "menu_click", "menu_sync", "menu_close", "menu_payload" -> BlockInteraction.read(in);
                default -> null;
            } : null;
            if (NATIVE && event.equals("join")) player.menus.configure(in);
            player.messages.clear();
            player.cooldowns.clear();
            if (NATIVE) player.menus.begin();
            Runnable dispatch = () -> {
                var action = NATIVE ? player.menus.readAction(event, in) : null;
                if (in.isReadable()) throw new IllegalArgumentException("Trailing player data");
                inventory.runAction(() -> handle(server, player, event, text, out, block, action));
            };
            var preview = NATIVE && event.equals("play_payload")
                    ? InteractionRegion.read(in, player.blockPosition(), null) : null;
            try {
                if (preview == null) {
                    dispatch.run();
                } else {
                    preview.run(world, () -> {
                        dispatch.run();
                        return false;
                    });
                }
            } catch (RuntimeException e) {
                var region = block == null ? preview : block.region();
                if (region == null || !region.rejected()) throw e;
                return new byte[] {2};
            }
            out.writeVarInt(player.messages.size());
            for (var message : player.messages) {
                out.writeBoolean(message.overlay());
                ComponentSerialization.TRUSTED_CONTEXT_FREE_STREAM_CODEC.encode(out, message.content());
            }
            boolean moved = !position.equals(player.position()) || yaw != player.getYRot() || pitch != player.getXRot();
            out.writeBoolean(moved);
            if (moved) {
                out.writeDouble(player.getX()).writeDouble(player.getY()).writeDouble(player.getZ());
                out.writeFloat(player.getYRot()).writeFloat(player.getXRot());
            }
            inventory.writeChanges(out);
            out.writeInt(player.experienceLevel);
            out.writeFloat(player.experienceProgress);
            out.writeInt(player.totalExperience);
            out.writeVarInt(player.cooldowns.size());
            player.cooldowns.forEach((group, ticks) -> {
                out.writeUtf(group.toString());
                out.writeInt(ticks);
            });
            if (NATIVE) {
                player.menus.writeChanges(out);
                if (block == null) out.writeVarInt(0);
                else block.writePlacements(out);
            }
            byte[] bytes = ByteBufUtil.getBytes(out);
            if (event.equals("join")) players.put(id, player);
            return bytes;
        } finally {
            in.release();
            out.release();
        }
    }

    private Player session(String event, UUID id, long session, String name, ServerLevel world) {
        Player player = players.get(id);
        if (event.equals("join")) {
            if (player != null) {
                if (player.session == session) throw new IllegalStateException("Duplicate session for " + id);
                // A previous leave reply may have been lost. Only Calcite can admit a new session.
                players.remove(id);
                player.logout();
            }
            player = new Player(world, new GameProfile(id, name), session);
        } else if (player == null || player.session != session) {
            throw new IllegalStateException("Stale session for " + id);
        }
        return player;
    }

    private void handle(MinecraftServer server, Player player, String event, String text,
                        FriendlyByteBuf out, BlockInteraction block, Packet<?> action) {
        Component replacement = null;
        boolean cancelled = false;
        List<String> roots = List.of();
        switch (event) {
            case "join", "commands" -> {
                if (event.equals("join")) {
                    if (NATIVE) {
                        var sync = NeoForge.EVENT_BUS.post(new OnDatapackSyncEvent(server.getPlayerList(), player));
                        CommonHooks.sendRecipes(player, sync.getRecipeTypesToSend(), server.getRecipeManager().recipeMap());
                    }
                    NeoForge.EVENT_BUS.post(new PlayerEvent.PlayerLoggedInEvent(player));
                }
                var source = player.createCommandSourceStack();
                roots = commands.getRoot().getChildren().stream()
                        .filter(node -> !vanilla.contains(node.getName()) && node.canUse(source))
                        .map(CommandNode::getName).sorted().toList();
            }
            case "use_main" -> player.use(InteractionHand.MAIN_HAND);
            case "play_payload" -> {
                if (!(action instanceof ServerboundCustomPayloadPacket payload)) {
                    throw new IllegalArgumentException("Expected a native play payload");
                }
                player.menus.playPayload(payload);
            }
            case "use_block", "menu_click", "menu_sync", "menu_close", "menu_payload" -> {
                if (block == null) throw new IllegalArgumentException("Expected a native block snapshot");
                cancelled = player.menus.interact(event, block, action);
            }
            case "menu_abort" -> {
                if (!NATIVE) throw new IllegalArgumentException("Expected native menu");
                player.menus.abort();
            }
            case "use_off" -> player.use(InteractionHand.OFF_HAND);
            case "leave" -> {
                players.remove(player.getUUID());
                player.logout();
            }
            case "command" -> {
                String root = text.split(" ", 2)[0];
                var node = commands.getRoot().getChild(root);
                var source = player.createCommandSourceStack();
                if (node == null || vanilla.contains(root) || !node.canUse(source)) {
                    throw new IllegalArgumentException("Unavailable command " + root);
                }
                server.getCommands().performPrefixedCommand(source, text);
            }
            case "chat" -> {
                Component original = Component.literal(text);
                var chat = NeoForge.EVENT_BUS.post(new ServerChatEvent(player, text, original.copy()));
                cancelled = chat.isCanceled();
                if (!cancelled && !original.equals(chat.getMessage())) replacement = chat.getMessage();
            }
            default -> throw new IllegalArgumentException("Unknown event " + event);
        }
        out.writeBoolean(cancelled);
        out.writeBoolean(replacement != null);
        if (replacement != null) ComponentSerialization.TRUSTED_CONTEXT_FREE_STREAM_CODEC.encode(out, replacement);
        out.writeVarInt(roots.size());
        for (String root : roots) out.writeUtf(root);
    }

    private record Message(Component content, boolean overlay) {}

    private static final class Player extends FakePlayer {
        final long session;
        final MenuRuntime menus;
        final List<Message> messages = new ArrayList<>();
        final Map<Identifier, Integer> cooldowns = new HashMap<>();
        PermissionSet access = LevelBasedPermissionSet.forLevel(PermissionLevel.byId(0));

        Player(ServerLevel world, GameProfile profile, long session) {
            super(world, profile);
            this.session = session;
            menus = NATIVE ? new MenuRuntime(this) : null;
        }

        void logout() {
            if (NATIVE) menus.logout();
            NeoForge.EVENT_BUS.post(new PlayerEvent.PlayerLoggedOutEvent(this));
        }

        void use(InteractionHand hand) {
            gameMode.useItem(this, level(), getItemInHand(hand), hand);
        }

        @Override public PermissionSet permissions() {
            return access;
        }

        // Calcite owns the cooldown clock and checks it before forwarding use.
        @Override protected ItemCooldowns createItemCooldowns() {
            return new ItemCooldowns() {
                @Override public void addCooldown(Identifier group, int ticks) {
                    cooldowns.put(group, ticks);
                }

                @Override public void removeCooldown(Identifier group) {
                    cooldowns.put(group, 0);
                }
            };
        }

        @Override public void sendSystemMessage(Component text, boolean overlay) {
            if (messages.size() < 256) messages.add(new Message(text.copy(), overlay));
        }

        @Override public void teleportTo(double x, double y, double z) {
            snapTo(x, y, z);
        }

        @Override public boolean teleportTo(ServerLevel target, double x, double y, double z,
                                             Set<Relative> relative, float yaw, float pitch, boolean camera) {
            if (target != level()) return false;
            var change = new PositionMoveRotation(new Vec3(x, y, z), Vec3.ZERO, yaw, pitch);
            var result = PositionMoveRotation.calculateAbsolute(PositionMoveRotation.of(this), change, relative);
            snapTo(result.position(), result.yRot(), result.xRot());
            return true;
        }
    }
}
