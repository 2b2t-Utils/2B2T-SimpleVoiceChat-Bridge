package vcrelay.shim.fabric;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.api.ModContainer;
import vcrelay.shim.ShimConfig;

import java.io.IOException;
import java.nio.file.Path;

public final class ShimClient implements ClientModInitializer {
    @Override
    public void onInitializeClient() {
        FabricLoader loader = FabricLoader.getInstance();
        Path file = loader.getConfigDir().resolve(ShimConfig.FILE_NAME);
        ShimConfig config;
        try {
            config = ShimConfig.load(file);
        } catch (IOException | RuntimeException e) {
            config = ShimConfig.off("could not read " + file + ": " + e);
        }
        String version = "vcrelay-shim/" + versionOf(loader, "vcrelay-shim") + " svc/" + versionOf(loader, "voicechat");
        SvcBridge.init(config, version);
        if (config.usable()) {
            SvcBridge.LOG.info("{} ready: relay {}, servers {}", version, config.relayUrl, config.servers);
        } else {
            SvcBridge.LOG.warn("{} is OFF: {} ({})", version, config.problem(), file);
        }

        ClientPlayConnectionEvents.INIT.register((handler, client) -> SvcBridge.onSessionStart());
        ClientPlayConnectionEvents.JOIN.register((handler, sender, client) -> SvcBridge.onJoin());
        ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> SvcBridge.onDisconnect());
        ClientTickEvents.END_CLIENT_TICK.register(client -> SvcBridge.onTick());
    }

    private static String versionOf(FabricLoader loader, String modId) {
        return loader.getModContainer(modId)
                .map(ModContainer::getMetadata)
                .map(metadata -> metadata.getVersion().getFriendlyString())
                .orElse("?");
    }
}
