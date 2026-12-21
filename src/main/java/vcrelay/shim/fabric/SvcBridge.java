package vcrelay.shim.fabric;

import de.maxhenkel.voicechat.intercompatibility.CommonCompatibilityManager;
import de.maxhenkel.voicechat.net.AddGroupPacket;
import de.maxhenkel.voicechat.net.Channel;
import de.maxhenkel.voicechat.net.ClientServerChannel;
import de.maxhenkel.voicechat.net.CreateGroupPacket;
import de.maxhenkel.voicechat.net.JoinGroupPacket;
import de.maxhenkel.voicechat.net.JoinedGroupPacket;
import de.maxhenkel.voicechat.net.LeaveGroupPacket;
import de.maxhenkel.voicechat.net.NetManager;
import de.maxhenkel.voicechat.net.Packet;
import de.maxhenkel.voicechat.net.PlayerStatePacket;
import de.maxhenkel.voicechat.net.PlayerStatesPacket;
import de.maxhenkel.voicechat.net.RemoveGroupPacket;
import de.maxhenkel.voicechat.net.RemovePlayerStatePacket;
import de.maxhenkel.voicechat.net.RequestSecretPacket;
import de.maxhenkel.voicechat.net.SecretPacket;
import de.maxhenkel.voicechat.net.UpdateStatePacket;
import de.maxhenkel.voicechat.voice.client.ClientManager;
import io.netty.buffer.Unpooled;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.FriendlyByteBuf;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import vcrelay.codec.ControlPayload;
import vcrelay.codec.ServerName;
import vcrelay.shim.RelayLink;
import vcrelay.shim.ShimConfig;

import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Supplier;

public final class SvcBridge {
    static final Logger LOG = LoggerFactory.getLogger("vcrelay-shim");
    static final int VISIBILITY_INTERVAL_TICKS = 10; // 2x per second
    static final int MAX_DELIVERIES_PER_TICK = 32;
    static final int MAX_PENDING_DELIVERIES = 256;
    static final int MAX_VISIBLE = 256;

    private static final Map<Class<?>, String> OUTGOING = Map.of(
            RequestSecretPacket.class, "voicechat:request_secret",
            UpdateStatePacket.class, "voicechat:update_state",
            CreateGroupPacket.class, "voicechat:create_group",
            JoinGroupPacket.class, "voicechat:set_group",
            LeaveGroupPacket.class, "voicechat:leave_group");

    private record Inbound(Supplier<Packet<?>> factory, Function<NetManager, Channel<?>> channel) {
    }

    private static final Map<String, Inbound> INCOMING = Map.of(
            "voicechat:secret", new Inbound(SecretPacket::new, nm -> nm.secretChannel),
            "voicechat:state", new Inbound(PlayerStatePacket::new, nm -> nm.playerStateChannel),
            "voicechat:states", new Inbound(PlayerStatesPacket::new, nm -> nm.playerStatesChannel),
            "voicechat:remove_state", new Inbound(RemovePlayerStatePacket::new, nm -> nm.removePlayerStateChannel),
            "voicechat:add_group", new Inbound(AddGroupPacket::new, nm -> nm.addGroupChannel),
            "voicechat:remove_group", new Inbound(RemoveGroupPacket::new, nm -> nm.removeGroupChannel),
            "voicechat:joined_group", new Inbound(JoinedGroupPacket::new, nm -> nm.joinedGroupChannel));

    private static ShimConfig config = ShimConfig.off("not initialized");
    private static String clientVersion = "vcrelay-shim";
    private static volatile RelayLink link;
    private static boolean svcRequestedSecret;
    private static volatile boolean inSession;
    private static volatile boolean tunnelling;
    private static boolean injecting;
    private static final java.util.ArrayDeque<Runnable> DELIVERIES = new java.util.ArrayDeque<>();
    private static boolean warnedOverflow;
    private static boolean warnedDecode;
    private static int ticks;
    private static boolean svcClosedAfterFatal;

    private SvcBridge() {
    }

    public static Map<Class<?>, String> outgoingChannels() {
        return OUTGOING;
    }

    public static Map<String, Supplier<Packet<?>>> incomingDecoders() {
        Map<String, Supplier<Packet<?>>> decoders = new java.util.HashMap<>();
        INCOMING.forEach((channel, inbound) -> decoders.put(channel, inbound.factory()));
        return decoders;
    }

    static synchronized void init(ShimConfig shimConfig, String version) {
        config = shimConfig;
        clientVersion = version;
    }

    public static boolean interceptOutgoing(Packet<?> packet) {
        if (!inSession || !Mc.inWorld()) {
            return false;
        }
        RelayLink current = linkForCurrentServer();
        if (current == null) {
            return false;
        }
        String channel = OUTGOING.get(packet.getClass());
        if (channel == null) {
            LOG.warn("not tunnelling unknown SVC packet {}", packet.getClass().getName());
            return true;
        }
        FriendlyByteBuf buf = new FriendlyByteBuf(Unpooled.buffer());
        try {
            packet.toBytes(buf);
            byte[] body = new byte[buf.readableBytes()];
            buf.readBytes(body);
            synchronized (SvcBridge.class) {
                if (packet instanceof RequestSecretPacket) {
                    svcRequestedSecret = true;
                }
            }
            current.sendVoicechat(channel, body);
        } finally {
            buf.release();
        }
        return true;
    }

    private static synchronized RelayLink linkForCurrentServer() {
        if (!config.usable() || !inSession) {
            return null;
        }
        String host = Mc.currentServerHost();
        if (host == null || !config.servers.matches(host)) {
            tunnelling = false;
            stopLink();
            return null;
        }
        String server = ServerName.normalize(host);
        tunnelling = true;
        if (link != null && link.mcServer().equals(server)
                && (link.state() != RelayLink.State.STOPPED || link.stoppedFatally())) {
            return link;
        }
        stopLink();
        svcClosedAfterFatal = false;
        LOG.info("tunnelling Simple Voice Chat for {} through {}", server, config.relayUrl);
        link = new RelayLink(config.relayUrl, server, clientVersion, new Callbacks(), Mc.profileKeys());
        link.start();
        return link;
    }

    private static synchronized void stopLink() {
        if (link != null) {
            link.close();
            link = null;
        }
    }

    // "/vcbridge debug" typed in chat: answered on this PC and never sent to the server
    public static boolean handleCommand(String command) {
        String typed = command.trim();
        if (!typed.equals("vcbridge") && !typed.startsWith("vcbridge ")) {
            return false;
        }
        if (typed.substring("vcbridge".length()).trim().equals("debug")) {
            RelayLink current = activeLink();
            if (current == null) {
                Mc.chat("not connected to a voice relay right now (voice only runs on 2b2t)");
            } else {
                current.debug(Mc::playerName, (text, problem) -> Mc.chat(text));
            }
        } else {
            Mc.chat("Voice Chat Bridge: /vcbridge debug shows why voice works or doesn't");
        }
        return true;
    }

    // the link voice goes through right now, or null when SVC talks to the Minecraft server's own voice chat
    static RelayLink activeLink() {
        RelayLink current = link;
        return tunnelling ? current : null;
    }

    static boolean tunnelling() {
        return tunnelling;
    }

    public static boolean servicesValidatorFound() {
        return Mc.servicesValidator() != null;
    }

    static void onSessionStart() {
        inSession = true;
        tunnelling = false;
    }

    public static boolean blockFromServer() {
        return tunnelling && !injecting;
    }

    static void onJoin() {
        linkForCurrentServer();
    }

    static synchronized void onDisconnect() {
        inSession = false;
        tunnelling = false;
        stopLink();
        svcRequestedSecret = false;
        synchronized (DELIVERIES) {
            DELIVERIES.clear();
            warnedOverflow = false;
        }
    }

    static void onTick() {
        drainDeliveries();
        RelayLink current;
        synchronized (SvcBridge.class) {
            current = link;
        }
        if (current != null && current.stoppedFatally() && !svcClosedAfterFatal) {
            svcClosedAfterFatal = true;
            closeSvcVoice();
        }
        if (current != null && tunnelling && !svcClosedAfterFatal && svcSocketIsBare()) {
            svcClosedAfterFatal = true; // never let SVC talk to the relay without the end-to-end layer
            closeSvcVoice();
            Mc.chat("voice is off: the end-to-end layer couldn't attach to Simple Voice Chat (another voice chat addon?)");
        }
        if (current == null || current.state() != RelayLink.State.AUTHED || ++ticks % VISIBILITY_INTERVAL_TICKS != 0
                || !svcVoiceActive()) {
            return;
        }
        List<ControlPayload.Seen> seen = Mc.visiblePlayers(MAX_VISIBLE);
        if (seen != null) {
            current.sendVisible(seen);
        }
    }

    private static boolean svcSocketIsBare() {
        de.maxhenkel.voicechat.voice.client.ClientVoicechat client = ClientManager.getClient();
        de.maxhenkel.voicechat.voice.client.ClientVoicechatConnection connection = client == null ? null : client.getConnection();
        return connection != null && !(connection.getSocket() instanceof E2eSocket);
    }

    private static boolean svcVoiceActive() {
        de.maxhenkel.voicechat.voice.client.ClientVoicechat client = ClientManager.getClient();
        if (client == null || client.getConnection() == null || !client.getConnection().isConnected()) {
            return false;
        }
        return !ClientManager.getPlayerStateManager().isDisabled();
    }

    private static void drainDeliveries() {
        for (int i = 0; i < MAX_DELIVERIES_PER_TICK; i++) {
            Runnable next;
            synchronized (DELIVERIES) {
                next = DELIVERIES.pollFirst();
            }
            if (next == null) {
                return;
            }
            injecting = true;
            try {
                next.run();
            } catch (RuntimeException e) {
                LOG.warn("Simple Voice Chat rejected a relay packet: {}", e.toString());
            } finally {
                injecting = false;
            }
        }
    }

    private static void deliver(String channel, byte[] body) {
        Inbound inbound = INCOMING.get(channel);
        if (inbound == null) {
            LOG.debug("ignoring relay message on {}", channel);
            return;
        }
        Packet<?> packet;
        try {
            packet = inbound.factory().get().fromBytes(new FriendlyByteBuf(Unpooled.wrappedBuffer(body)));
        } catch (RuntimeException e) {
            if (!warnedDecode) {
                warnedDecode = true;
                LOG.warn("relay sent an undecodable {} ({})", channel, e.toString());
            }
            return;
        }
        Channel<?> target = inbound.channel().apply(CommonCompatibilityManager.INSTANCE.getNetManager());
        Runnable delivery = () -> {
            LocalPlayer player = Mc.player();
            if (player != null && target instanceof ClientServerChannel<?> clientChannel) {
                dispatch(clientChannel, player, packet);
            }
        };
        synchronized (DELIVERIES) {
            if (DELIVERIES.size() >= MAX_PENDING_DELIVERIES) {
                if (!warnedOverflow) {
                    warnedOverflow = true;
                    LOG.warn("voice relay is sending faster than the game can take; dropping packets");
                }
                return;
            }
            DELIVERIES.addLast(delivery);
        }
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static void dispatch(ClientServerChannel channel, LocalPlayer player, Packet<?> packet) {
        channel.onClientPacket(player, (Packet) packet);
    }

    private static void closeSvcVoice() {
        try {
            Method onDisconnect = ClientManager.class.getDeclaredMethod("onDisconnect");
            onDisconnect.setAccessible(true);
            onDisconnect.invoke(ClientManager.instance());
            LOG.info("closed Simple Voice Chat's voice connection after the relay link stopped");
        } catch (ReflectiveOperationException | RuntimeException e) {
            LOG.warn("could not close Simple Voice Chat's connection: {}", e.toString());
            Mc.chat("voice relay stopped: leave the server to make sure your microphone is off");
        }
    }

    private static void rejoinVoice() {
        try {
            Method onJoinWorld = ClientManager.class.getDeclaredMethod("onJoinWorld");
            onJoinWorld.setAccessible(true);
            onJoinWorld.invoke(ClientManager.instance());
        } catch (ReflectiveOperationException | RuntimeException e) {
            LOG.warn("could not restart Simple Voice Chat's connection: {}", e.toString());
            Mc.chat("voice relay reconnected; rejoin the server to restore voice chat");
        }
    }

    private static final class Callbacks implements RelayLink.Listener {
        @Override
        public void joinServer(String serverId) throws Exception {
            Mc.joinServer(serverId);
        }

        @Override
        public String username() {
            return Mc.username();
        }

        @Override
        public void onVoicechat(String channel, byte[] body) {
            deliver(channel, body);
        }

        @Override
        public void onAuthenticated(UUID player, String name, boolean reconnect) {
            if (!player.equals(Mc.profileId())) {
                LOG.warn("relay authenticated us as {} ({}), but this client is {}", name, player, Mc.profileId());
            }
            boolean rejoin;
            synchronized (SvcBridge.class) {
                rejoin = reconnect && svcRequestedSecret;
            }
            if (rejoin) {
                Mc.onMainThread(SvcBridge::rejoinVoice);
            }
        }

        @Override
        public void onStatus(String message, boolean error) {
            if (error) {
                LOG.warn(message);
            } else {
                LOG.info(message);
            }
            Mc.chat(message);
        }
    }
}
