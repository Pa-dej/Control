package me.padej.control.mixin;

import me.padej.control.ControlClient;
import net.minecraft.client.KeyboardHandler;
import net.minecraft.client.input.KeyEvent;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(KeyboardHandler.class)
abstract class KeyboardHandlerMixin {
    @Inject(method = "keyPress", at = @At("RETURN"))
    private void control$shortcuts(long window, int action, KeyEvent event, CallbackInfo ci) {
        ControlClient.controlKey(window, action, event);
    }
}
