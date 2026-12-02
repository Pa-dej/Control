package me.padej.control.mixin;

import me.padej.control.ControlClient;
import net.minecraft.client.particle.ParticleEngine;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ParticleEngine.class)
abstract class ParticleEngineMixin {
    @Inject(method = {"add", "createTrackingEmitter"}, at = @At("HEAD"), cancellable = true)
    private void control$hideBackgroundParticles(CallbackInfo ci) {
        if (ControlClient.tickingOriginalWorld()) {
            ci.cancel();
        }
    }
}
