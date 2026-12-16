package vcrelay.shim.mixin;

import de.maxhenkel.voicechat.net.ClientServerChannel;
import de.maxhenkel.voicechat.net.Packet;
import net.minecraft.client.player.LocalPlayer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import vcrelay.shim.fabric.SvcBridge;

@Mixin(value = ClientServerChannel.class, remap = false)
public abstract class ClientServerChannelMixin {
    @Inject(method = "onClientPacket", at = @At("HEAD"), cancellable = true, remap = false)
    private void vcrelay$onClientPacket(LocalPlayer player, Packet<?> packet, CallbackInfo ci) {
        if (SvcBridge.blockFromServer()) {
            ci.cancel();
        }
    }
}
