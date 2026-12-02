package me.padej.control.mixin;

import me.padej.control.ControlClient;
import net.minecraft.client.MouseHandler;
import net.minecraft.client.input.MouseButtonInfo;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(MouseHandler.class)
abstract class MouseHandlerMixin {
    @Inject(method = {"turnPlayer", "onScroll"}, at = @At("HEAD"), cancellable = true)
    private void control$mouse(CallbackInfo ci) {
        if (ControlClient.targetLocked()) {
            ci.cancel();
        }
    }

    @Inject(method = "onButton", at = @At("HEAD"), cancellable = true)
    private void control$containerButton(long window, MouseButtonInfo info, int action, CallbackInfo ci) {
        if (ControlClient.controlMouseButton(window, action, info.button()) || ControlClient.targetContainerLocked()) {
            ci.cancel();
        }
    }
}
