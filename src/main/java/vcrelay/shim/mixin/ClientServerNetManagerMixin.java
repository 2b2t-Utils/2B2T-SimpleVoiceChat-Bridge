package vcrelay.shim.mixin;

import de.maxhenkel.voicechat.net.ClientServerNetManager;
import de.maxhenkel.voicechat.net.Packet;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import vcrelay.shim.fabric.SvcBridge;

@Mixin(value = ClientServerNetManager.class, remap = false)
public abstract class ClientServerNetManagerMixin {
    @Inject(method = "sendToServer", at = @At("HEAD"), cancellable = true, remap = false)
    private static void vcrelay$sendToServer(Packet<?> packet, CallbackInfo ci) {
        if (SvcBridge.interceptOutgoing(packet)) {
            ci.cancel();
        }
    }
}
