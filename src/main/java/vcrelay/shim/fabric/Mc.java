package vcrelay.shim.fabric;

import de.maxhenkel.voicechat.voice.client.ChatUtils;
import net.minecraft.client.Minecraft;
import net.minecraft.client.User;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.player.AbstractClientPlayer;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.chat.Component;
import vcrelay.codec.ControlPayload;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;

final class Mc {
    private static volatile SessionAccess session;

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
