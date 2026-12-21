package vcrelay.shim.mixin;

import net.minecraft.client.multiplayer.ClientPacketListener;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import vcrelay.shim.fabric.SvcBridge;

// "/vcbridge ..." is the bridge's own command: answered on this PC and never sent to the server. Optional: if a game
// version ever renames sendCommand, the command is just missing instead of the game failing to start.
@Mixin(ClientPacketListener.class)
public abstract class ClientCommandMixin {
    @Inject(method = "sendCommand", at = @At("HEAD"), cancellable = true, require = 0)
    private void vcrelay$sendCommand(String command, CallbackInfo ci) {
        if (SvcBridge.handleCommand(command)) {
            ci.cancel();
        }
    }
}
