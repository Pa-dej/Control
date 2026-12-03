package me.padej.control.mixin;

import me.padej.control.ControlClient;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(AbstractContainerScreen.class)
abstract class AbstractContainerScreenMixin {
    @Inject(method = "onClose", at = @At("HEAD"), cancellable = true)
    private void control$lockContainerClose(CallbackInfo ci) {
        if (ControlClient.targetLocked()) {
            ci.cancel();
        }
    }
}
