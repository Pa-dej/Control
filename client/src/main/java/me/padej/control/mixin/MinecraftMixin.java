package me.padej.control.mixin;

import me.padej.control.ControlClient;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Gui;
import net.minecraft.client.gui.screens.Screen;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(Minecraft.class)
abstract class MinecraftMixin {
    @Redirect(method = "runTick", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/gui/Gui;isPausing()Z"))
    private boolean control$keepIntegratedWorldRunning(Gui gui) {
        return !ControlClient.keepWorldRunning() && gui.isPausing();
    }

    @Inject(method = "runTick", at = @At(value = "INVOKE", target =
        "Lnet/minecraft/network/PacketProcessor;processQueuedPackets()V", shift = At.Shift.AFTER))
    private void control$receiveRelayPackets(boolean advanceGameTime, CallbackInfo ci) {
        ControlClient.drainRelay();
    }

    @Inject(method = "disconnect(Lnet/minecraft/client/gui/screens/Screen;ZZ)V", at = @At("HEAD"))
    private void control$disconnect(Screen screen, boolean keepResourcePacks, boolean stopSound, CallbackInfo ci) {
        ControlClient.leavingMinecraft();
    }

    @Inject(method = "handleKeybinds", at = @At("HEAD"), cancellable = true)
    private void control$keys(CallbackInfo ci) {
        if (ControlClient.handleLockedKeys()) {
            ci.cancel();
        }
    }
}
