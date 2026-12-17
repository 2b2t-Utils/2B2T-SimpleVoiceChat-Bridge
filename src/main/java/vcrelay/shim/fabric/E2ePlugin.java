package vcrelay.shim.fabric;

import de.maxhenkel.voicechat.api.ClientVoicechatSocket;
import de.maxhenkel.voicechat.api.VoicechatPlugin;
import de.maxhenkel.voicechat.api.events.ClientVoicechatInitializationEvent;
import de.maxhenkel.voicechat.api.events.EventRegistration;
import de.maxhenkel.voicechat.plugins.impl.ClientVoicechatSocketImpl;

// SVC asks plugins for a UDP socket for every voice connection. Through the relay it gets one that seals and opens.
public final class E2ePlugin implements VoicechatPlugin {
    @Override
    public String getPluginId() {
        return "vcrelay-bridge";
    }

    @Override
    public void registerEvents(EventRegistration registration) {
        registration.registerEvent(ClientVoicechatInitializationEvent.class, E2ePlugin::onConnecting);
    }

    private static void onConnecting(ClientVoicechatInitializationEvent event) {
        if (!SvcBridge.tunnelling()) {
            return; // the Minecraft server's own voice chat: left alone
        }
        ClientVoicechatSocket inner = event.getSocketImplementation();
        event.setSocketImplementation(new E2eSocket(inner != null ? inner : new ClientVoicechatSocketImpl()));
    }
}
