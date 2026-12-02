package me.padej.control.mixin;

import me.padej.control.ControlClient;
import net.minecraft.client.KeyboardHandler;
import net.minecraft.client.input.CharacterEvent;
import net.minecraft.client.input.KeyEvent;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(KeyboardHandler.class)
abstract class KeyboardHandlerMixin {
    @Inject(method = "keyPress", at = @At("HEAD"), cancellable = true)
    private void control$containerKey(long window, int action, KeyEvent event, CallbackInfo ci) {
        if (ControlClient.controlKey(window, action, event) || ControlClient.targetContainerLocked()) {
            ci.cancel();
        }
    }

    @Inject(method = "charTyped", at = @At("HEAD"), cancellable = true)
    private void control$containerText(long window, CharacterEvent event, CallbackInfo ci) {
        if (ControlClient.targetContainerLocked()) {
            ci.cancel();
        }
    }
}
