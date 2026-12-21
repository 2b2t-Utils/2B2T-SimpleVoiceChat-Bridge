package vcrelay.shim.fabric;

import de.maxhenkel.voicechat.voice.client.ChatUtils;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.client.User;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.player.AbstractClientPlayer;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.chat.Component;
import net.minecraft.server.Services;
import net.minecraft.util.SignatureValidator;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.entity.player.ProfileKeyPair;
import net.minecraft.world.entity.player.ProfilePublicKey;
import vcrelay.codec.ControlPayload;
import vcrelay.shim.ProfileKeys;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

final class Mc {
    private static volatile SessionAccess session;
    private static volatile SignatureValidator mojangKeys;

    private Mc() {
    }

    static Minecraft client() {
        return Minecraft.getInstance();
    }

    static boolean inWorld() {
        ClientPacketListener connection = client().getConnection();
        return connection != null && connection.getLevel() != null;
    }

    static String currentServerHost() {
        ServerData server = client().getCurrentServer();
        return server == null ? null : server.ip;
    }

    static void joinServer(String serverId) throws Exception {
        User user = client().getUser();
        SessionAccess access = sessionAccess();
        try {
            access.join().invoke(access.service(), user.getProfileId(), user.getAccessToken(), serverId);
        } catch (InvocationTargetException e) {
            if (e.getCause() instanceof Exception cause) {
                throw cause; // e.g. authlib's AuthenticationUnavailableException, which RelayLink retries
            }
            throw e;
        }
    }

    record SessionAccess(Object service, Method join) {
    }

    private static SessionAccess sessionAccess() throws ReflectiveOperationException {
        SessionAccess cached = session;
        if (cached == null) {
            cached = findSessionService(client());
            session = cached;
        }
        return cached;
    }

    // The game's authlib session service moved between versions (getMinecraftSessionService(), then
    // services().sessionService()), authlib renamed MinecraftSessionService to SessionService, and 1.21.x runs with
    // obfuscated names: find the authlib object with joinServer(UUID, String, String), by type alone.
    static SessionAccess findSessionService(Object minecraft) throws ReflectiveOperationException {
        for (Method m : minecraft.getClass().getMethods()) {
            if (m.getParameterCount() != 0 || Modifier.isStatic(m.getModifiers())) {
                continue;
            }
            Method join = joinMethod(m.getReturnType());
            if (join != null) {
                Object service = m.invoke(minecraft);
                if (service != null) {
                    return new SessionAccess(service, join);
                }
            }
        }
        for (Method m : minecraft.getClass().getMethods()) {
            if (m.getParameterCount() != 0 || Modifier.isStatic(m.getModifiers()) || !m.getReturnType().isRecord()) {
                continue;
            }
            for (Method inner : m.getReturnType().getMethods()) {
                if (inner.getParameterCount() != 0 || Modifier.isStatic(inner.getModifiers())) {
                    continue;
                }
                Method join = joinMethod(inner.getReturnType());
                if (join != null) {
                    Object holder = m.invoke(minecraft);
                    Object service = holder == null ? null : inner.invoke(holder);
                    if (service != null) {
                        return new SessionAccess(service, join);
                    }
                }
            }
        }
        throw new NoSuchMethodException("no authlib session service on " + minecraft.getClass().getName());
    }

    // only authlib's own type counts, so nothing else called joinServer is ever used
    static Method joinMethod(Class<?> type) {
        if (!type.getName().startsWith("com.mojang.authlib.")) {
            return null;
        }
        try {
            return type.getMethod("joinServer", UUID.class, String.class, String.class);
        } catch (NoSuchMethodException e) {
            return null;
        }
    }

    // the account's chat key, which signs our end-to-end identity, and Mojang's check of everyone else's
    static ProfileKeys profileKeys() {
        return new ProfileKeys() {
            @Override
            public Own own() throws Exception {
                Optional<ProfileKeyPair> pair = client().getProfileKeyPairManager().prepareKeyPair().get(10, TimeUnit.SECONDS);
                if (pair.isEmpty()) {
                    return null;
                }
                ProfileKeyPair keys = pair.get();
                ProfilePublicKey.Data data = keys.publicKey().data();
                // the private key stays here, in the game: it signs the identity statement and nothing else
                return new Own(data.expiresAt().toEpochMilli(), data.key().getEncoded(), data.keySignature(),
                        (player, voiceKey, expiresAtMillis) -> {
                            Signature signature = Signature.getInstance("SHA256withRSA");
                            signature.initSign(keys.privateKey());
                            signature.update(ProfileKeys.identityStatement(player, voiceKey, expiresAtMillis));
                            return signature.sign();
                        });
            }

            @Override
            public boolean verify(UUID player, long expiresAtMillis, byte[] publicKey, byte[] mojangSignature) {
                try {
                    PublicKey key = KeyFactory.getInstance("RSA").generatePublic(new X509EncodedKeySpec(publicKey));
                    ProfilePublicKey.createValidated(mojangKeys(), player,
                            new ProfilePublicKey.Data(Instant.ofEpochMilli(expiresAtMillis), key, mojangSignature));
                    return true;
                } catch (Exception e) {
                    return false;
                }
            }

            @Override
            public String missingKeyHint() {
                return FabricLoader.getInstance().isModLoaded("nochatreports")
                        ? "No Chat Reports is installed and keeps the game from having a chat key: remove it, or allow "
                        + "chat signing for 2b2t in its settings, then rejoin"
                        : null;
            }
        };
    }

    private static SignatureValidator mojangKeys() throws ReflectiveOperationException {
        SignatureValidator cached = mojangKeys;
        if (cached == null) {
            cached = findMojangKeys(client());
            mojangKeys = cached;
        }
        return cached;
    }

    // Mojang's validator for chat keys: Minecraft.getProfileKeySignatureValidator() up to 1.21.8,
    // services().profileKeySignatureValidator() after. Found by type, since 1.21.x runs with obfuscated names.
    static SignatureValidator findMojangKeys(Object minecraft) throws ReflectiveOperationException {
        for (Method m : minecraft.getClass().getMethods()) {
            if (m.getParameterCount() == 0 && !Modifier.isStatic(m.getModifiers())
                    && m.getReturnType() == SignatureValidator.class && m.invoke(minecraft) instanceof SignatureValidator v) {
                return v;
            }
        }
        for (Method m : minecraft.getClass().getMethods()) {
            if (m.getParameterCount() != 0 || Modifier.isStatic(m.getModifiers()) || m.getReturnType() != Services.class) {
                continue;
            }
            Method validator = servicesValidator();
            Object services = m.invoke(minecraft);
            if (validator != null && services != null && validator.invoke(services) instanceof SignatureValidator v) {
                return v;
            }
        }
        throw new NoSuchMethodException("no Mojang signature validator on " + minecraft.getClass().getName());
    }

    // the one no-argument method of Services that returns a SignatureValidator, or null if that isn't exactly one
    static Method servicesValidator() {
        Method found = null;
        for (Method m : Services.class.getMethods()) {
            if (m.getParameterCount() == 0 && !Modifier.isStatic(m.getModifiers()) && m.getReturnType() == SignatureValidator.class) {
                if (found != null) {
                    return null;
                }
                found = m;
            }
        }
        return found;
    }

    static String username() {
        return client().getUser().getName();
    }

    static UUID profileId() {
        return client().getUser().getProfileId();
    }

    static LocalPlayer player() {
        return client().player;
    }

    static List<ControlPayload.Seen> visiblePlayers(int cap) {
        Minecraft minecraft = client();
        LocalPlayer self = minecraft.player;
        ClientLevel level = minecraft.level;
        if (self == null || level == null) {
            return null;
        }
        List<ControlPayload.Seen> seen = new ArrayList<>();
        for (AbstractClientPlayer other : level.players()) {
            if (other == self) {
                continue;
            }
            float distance = self.distanceTo(other);
            if (Float.isFinite(distance)) {
                seen.add(new ControlPayload.Seen(other.getUUID(), distance));
            }
        }
        seen.sort(Comparator.comparingDouble(ControlPayload.Seen::distance));
        return seen.size() > cap ? List.copyOf(seen.subList(0, cap)) : seen;
    }

    // a loaded player's name, for the debug readout
    static String playerName(UUID id) {
        ClientLevel level = client().level;
        Player player = level == null ? null : level.getPlayerByUUID(id);
        return player == null ? null : player.getName().getString();
    }

    static void onMainThread(Runnable task) {
        client().execute(task);
    }

    static void chat(String text) {
        onMainThread(() -> {
            if (player() != null) {
                ChatUtils.sendModMessage(Component.literal(vcrelay.shim.SafeText.forChat(text)));
            }
        });
    }
}
