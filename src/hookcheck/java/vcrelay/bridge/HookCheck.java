package vcrelay.bridge;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import de.maxhenkel.voicechat.net.ClientServerChannel;
import de.maxhenkel.voicechat.net.ClientServerNetManager;
import de.maxhenkel.voicechat.net.NetManager;
import de.maxhenkel.voicechat.net.Packet;
import de.maxhenkel.voicechat.voice.client.ClientManager;
import io.netty.buffer.Unpooled;
import net.fabricmc.loader.api.Version;
import net.fabricmc.loader.api.metadata.version.VersionPredicate;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.FriendlyByteBuf;
import vcrelay.codec.AudioCodec;
import vcrelay.codec.ClientGroup;
import vcrelay.codec.ControlPayload;
import vcrelay.codec.GroupType;
import vcrelay.codec.PlayerState;
import vcrelay.codec.Secret;
import vcrelay.shim.fabric.SvcBridge;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.zip.ZipFile;

// Run by `gradlew hookCheck` for every Minecraft version, against that version's real Simple Voice Chat jar.
public final class HookCheck {
    private static int passed;
    private static int failed;

    public static void main(String[] args) throws Exception {
        Path svcJar = Path.of(args[0]);
        Path ourModJson = Path.of(args[1]);

        check("mixin target: public static void ClientServerNetManager.sendToServer(Packet)", () -> {
            Method m = ClientServerNetManager.class.getDeclaredMethod("sendToServer", Packet.class);
            require(Modifier.isStatic(m.getModifiers()) && Modifier.isPublic(m.getModifiers()) && m.getReturnType() == void.class,
                    "unexpected shape: " + m);
        });
        check("shutdown hook: private void ClientManager.onDisconnect()", () -> {
            Method m = ClientManager.class.getDeclaredMethod("onDisconnect");
            require(!Modifier.isStatic(m.getModifiers()) && m.getParameterCount() == 0 && m.getReturnType() == void.class,
                    "unexpected shape: " + m);
        });
        check("rejoin hook: private void ClientManager.onJoinWorld()", () -> {
            Method m = ClientManager.class.getDeclaredMethod("onJoinWorld");
            require(!Modifier.isStatic(m.getModifiers()) && m.getReturnType() == void.class, "unexpected shape: " + m);
            require(Modifier.isStatic(ClientManager.class.getMethod("instance").getModifiers()), "instance() not static");
        });
        check("dispatch hook: ClientServerChannel.onClientPacket(LocalPlayer, Packet)", () ->
                ClientServerChannel.class.getMethod("onClientPacket", LocalPlayer.class, Packet.class));
        check("Minecraft exposes authlib's session service (joinServer(UUID, String, String))", () -> {
            boolean found = false;
            for (Method m : net.minecraft.client.Minecraft.class.getMethods()) {
                if (m.getParameterCount() != 0 || Modifier.isStatic(m.getModifiers())) {
                    continue;
                }
                found |= hasJoin(m.getReturnType());
                if (m.getReturnType().isRecord()) {
                    for (Method inner : m.getReturnType().getMethods()) {
                        found |= inner.getParameterCount() == 0 && hasJoin(inner.getReturnType());
                    }
                }
            }
            require(found, "no getter (or record component) returns an authlib type with joinServer");
        });
        check("socket hook: SVC builds each connection's socket from ClientVoicechatInitializationEvent", () -> {
            Method m = Class.forName("de.maxhenkel.voicechat.plugins.ClientPluginManager")
                    .getMethod("getClientSocketImplementation");
            require(m.getReturnType() == de.maxhenkel.voicechat.api.ClientVoicechatSocket.class, "unexpected shape: " + m);
            de.maxhenkel.voicechat.api.events.ClientVoicechatInitializationEvent.class
                    .getMethod("setSocketImplementation", de.maxhenkel.voicechat.api.ClientVoicechatSocket.class);
            de.maxhenkel.voicechat.plugins.impl.ClientVoicechatSocketImpl.class.getConstructor();
            de.maxhenkel.voicechat.voice.client.ClientVoicechatConnection.class.getMethod("getSocket");
        });
        check("our fabric.mod.json registers the end-to-end plugin with SVC", () -> {
            var entry = modJson(Files.readString(ourModJson)).getAsJsonObject("entrypoints").getAsJsonArray("voicechat");
            require(entry != null && entry.size() == 1, "no voicechat entrypoint");
            Class<?> plugin = Class.forName(entry.get(0).getAsString());
            require(de.maxhenkel.voicechat.api.VoicechatPlugin.class.isAssignableFrom(plugin), plugin + " isn't a VoicechatPlugin");
        });
        check("Minecraft holds the account's chat key: getProfileKeyPairManager().prepareKeyPair()", () -> {
            net.minecraft.client.Minecraft.class.getMethod("getProfileKeyPairManager");
            net.minecraft.client.multiplayer.ProfileKeyPairManager.class.getMethod("prepareKeyPair");
            net.minecraft.world.entity.player.ProfileKeyPair.class.getMethod("privateKey");
            net.minecraft.world.entity.player.ProfilePublicKey.Data.class.getConstructor(
                    java.time.Instant.class, java.security.PublicKey.class, byte[].class);
            net.minecraft.world.entity.player.ProfilePublicKey.class.getMethod("createValidated",
                    net.minecraft.util.SignatureValidator.class, UUID.class, net.minecraft.world.entity.player.ProfilePublicKey.Data.class);
        });
        check("Mojang's chat key validator is reachable by type, one way only", () -> {
            int direct = 0;
            boolean services = false;
            for (Method m : net.minecraft.client.Minecraft.class.getMethods()) {
                if (m.getParameterCount() != 0 || Modifier.isStatic(m.getModifiers())) {
                    continue;
                }
                direct += m.getReturnType() == net.minecraft.util.SignatureValidator.class ? 1 : 0;
                services |= m.getReturnType() == net.minecraft.server.Services.class;
            }
            boolean viaServices = services && vcrelay.shim.fabric.SvcBridge.servicesValidatorFound();
            require(direct + (viaServices ? 1 : 0) == 1, "direct getters " + direct + ", via services() " + viaServices);
        });
        check("/vcbridge is answered locally: ClientPacketListener.sendCommand(String)", () -> {
            Method m = net.minecraft.client.multiplayer.ClientPacketListener.class.getMethod("sendCommand", String.class);
            require(m.getReturnType() == void.class, "unexpected shape: " + m);
        });
        check("/vcbridge debug names players: Level.getPlayerByUUID(UUID)", () -> {
            Method m = net.minecraft.world.level.Level.class.getMethod("getPlayerByUUID", UUID.class);
            require(net.minecraft.world.entity.player.Player.class.isAssignableFrom(m.getReturnType()), "unexpected shape: " + m);
        });
        check("every tunnelled incoming channel is a NetManager field", () -> {
            for (String field : List.of("secretChannel", "playerStateChannel", "playerStatesChannel", "removePlayerStateChannel",
                    "addGroupChannel", "removeGroupChannel", "joinedGroupChannel")) {
                Field f = NetManager.class.getField(field);
                require(!Modifier.isStatic(f.getModifiers()), field + " is static");
            }
        });
        check("SVC compatibility version is 20 (what the relay speaks)", () -> {
            int version = Class.forName("de.maxhenkel.voicechat.BuildConstants").getField("COMPATIBILITY_VERSION").getInt(null);
            require(version == 20, "got " + version);
        });
        check("our fabric.mod.json accepts this SVC build and no other (Fabric Loader's own semver)", () -> {
            String range = modJson(Files.readString(ourModJson)).getAsJsonObject("depends").get("voicechat").getAsString();
            String svcVersion;
            try (ZipFile zip = new ZipFile(svcJar.toFile())) {
                svcVersion = modJson(new String(zip.getInputStream(zip.getEntry("fabric.mod.json")).readAllBytes(),
                        StandardCharsets.UTF_8)).get("version").getAsString();
            }
            VersionPredicate predicate = VersionPredicate.parse(range);
            require(predicate.test(Version.parse(svcVersion)), "\"" + range + "\" rejects " + svcVersion);
            if (svcVersion.contains("+")) { // 26.x: 2.6.28+26.3
                require(!predicate.test(Version.parse("2.7.0")), "\"" + range + "\" would accept 2.7.0");
            } else { // 1.21.x: 1.21.11-2.6.28
                String mc = svcVersion.substring(0, svcVersion.lastIndexOf('-'));
                require(!predicate.test(Version.parse(mc + "-2.7.0")), "\"" + range + "\" would accept 2.7.0");
                require(!predicate.test(Version.parse("1.20.1-2.6.28")), "\"" + range + "\" would accept another MC version");
            }
        });

        for (Sample sample : samples()) {
            check("byte-identical through SVC's packet classes: " + sample.label(), () -> roundTrip(sample.channel(), sample.bytes()));
        }

        System.out.printf("%n%d passed, %d failed%n", passed, failed);
        System.exit(failed == 0 ? 0 : 1);
    }

    private static boolean hasJoin(Class<?> type) {
        if (!type.getName().startsWith("com.mojang.authlib.")) {
            return false;
        }
        try {
            type.getMethod("joinServer", UUID.class, String.class, String.class);
            return true;
        } catch (NoSuchMethodException e) {
            return false;
        }
    }

    private static JsonObject modJson(String json) {
        return JsonParser.parseString(json).getAsJsonObject();
    }

    private static void roundTrip(String channel, byte[] ours) {
        Packet<?> fresh = freshPacket(channel);
        FriendlyByteBuf in = new FriendlyByteBuf(Unpooled.wrappedBuffer(ours));
        Packet<?> decoded = fresh.fromBytes(in);
        require(in.readableBytes() == 0, "SVC left " + in.readableBytes() + " bytes unread");
        FriendlyByteBuf out = new FriendlyByteBuf(Unpooled.buffer());
        decoded.toBytes(out);
        byte[] theirs = new byte[out.readableBytes()];
        out.readBytes(theirs);
        if (!Arrays.equals(ours, theirs)) {
            throw new AssertionError("\n    ours " + HexFormat.of().formatHex(ours) + "\n    svc  " + HexFormat.of().formatHex(theirs));
        }
        String id = decoded.type().id().toString();
        require(id.equals(channel), "SVC registers this packet as " + id);
    }

    private static Packet<?> freshPacket(String channel) {
        Supplier<Packet<?>> incoming = SvcBridge.incomingDecoders().get(channel);
        if (incoming != null) {
            return incoming.get();
        }
        for (Map.Entry<Class<?>, String> outgoing : SvcBridge.outgoingChannels().entrySet()) {
            if (outgoing.getValue().equals(channel)) {
                try {
                    return (Packet<?>) outgoing.getKey().getConstructor().newInstance();
                } catch (ReflectiveOperationException e) {
                    throw new AssertionError("can't construct " + outgoing.getKey().getName(), e);
                }
            }
        }
        throw new AssertionError("the bridge doesn't tunnel " + channel);
    }

    private record Sample(String label, String channel, byte[] bytes) {
    }

    private static List<Sample> samples() {
        UUID a = UUID.randomUUID();
        UUID group = UUID.randomUUID();
        List<Sample> samples = new ArrayList<>();
        put(samples, new ControlPayload.RequestSecret(20), "");
        put(samples, new ControlPayload.UpdateState(true), "");
        put(samples, new ControlPayload.CreateGroup("queue gang", "hunter2", GroupType.ISOLATED), " (password, isolated)");
        put(samples, new ControlPayload.CreateGroup("crew", null, GroupType.OPEN), " (no password, open)");
        put(samples, new ControlPayload.JoinGroup(group, "hunter2"), " (password)");
        put(samples, new ControlPayload.JoinGroup(group, null), " (no password)");
        put(samples, new ControlPayload.LeaveGroup(), "");
        put(samples, new ControlPayload.SecretInfo(Secret.random(), 24454, a, AudioCodec.VOIP, 1275, 48.0, 1000, true,
                "vc.example.com:24454", false), "");
        put(samples, new ControlPayload.State(new PlayerState(false, true, a, "Notch", group)), " (in group)");
        put(samples, new ControlPayload.State(new PlayerState(true, false, a, "jeb_", null)), " (no group)");
        put(samples, new ControlPayload.States(List.of(new PlayerState(false, false, a, "alice", null),
                new PlayerState(true, true, UUID.randomUUID(), "bob", group))), "");
        put(samples, new ControlPayload.RemoveState(a), "");
        put(samples, new ControlPayload.AddGroup(new ClientGroup(group, "queue gang", true, false, false, GroupType.ISOLATED)), "");
        put(samples, new ControlPayload.RemoveGroup(group), "");
        put(samples, new ControlPayload.JoinedGroup(group, false), " (joined)");
        put(samples, new ControlPayload.JoinedGroup(null, true), " (wrong password)");
        return samples;
    }

    private static void put(List<Sample> samples, ControlPayload payload, String variant) {
        samples.add(new Sample(payload.channel() + variant, payload.channel(), ControlPayload.encodeBody(payload)));
    }

    @FunctionalInterface
    private interface Body {
        void run() throws Exception;
    }

    private static void check(String name, Body body) {
        try {
            body.run();
            passed++;
            System.out.println("  PASS " + name);
        } catch (Throwable t) {
            failed++;
            Throwable cause = t instanceof java.lang.reflect.InvocationTargetException ite ? ite.getCause() : t;
            System.out.println("  FAIL " + name + ": " + cause);
        }
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
