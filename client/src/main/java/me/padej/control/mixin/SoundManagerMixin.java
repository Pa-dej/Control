package me.padej.control.mixin;

import me.padej.control.ControlClient;
import net.minecraft.client.sounds.SoundEngine;
import net.minecraft.client.sounds.SoundManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(SoundManager.class)
abstract class SoundManagerMixin {
    @Inject(method = "play", at = @At("HEAD"), cancellable = true)
    private void control$muteBackgroundSound(CallbackInfoReturnable<SoundEngine.PlayResult> ci) {
        if (ControlClient.tickingOriginalWorld()) {
            ci.setReturnValue(SoundEngine.PlayResult.NOT_STARTED);
        }
    }

    @Inject(method = {"playDelayed", "queueTickingSound",
        "stop(Lnet/minecraft/resources/Identifier;Lnet/minecraft/sounds/SoundSource;)V",
        "stop(Lnet/minecraft/client/resources/sounds/SoundInstance;)V"},
        at = @At("HEAD"), cancellable = true)
    private void control$isolateBackgroundAudio(CallbackInfo ci) {
        if (ControlClient.tickingOriginalWorld()) {
            ci.cancel();
        }
    }
}
