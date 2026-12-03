package me.padej.control.mixin;

import me.padej.control.ControlClient;
import net.minecraft.client.gui.Gui;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.particle.ParticleEngine;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.particles.ParticleOptions;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(LocalPlayer.class)
abstract class LocalPlayerMixin {
    @Inject(method = "tick", at = @At("HEAD"), cancellable = true)
    private void control$tickRemoteMotion(CallbackInfo ci) {
        LocalPlayer player = (LocalPlayer) (Object) this;
        if (ControlClient.pauseMirrorPlayerTick(player)) {
            ci.cancel();
        } else {
            ControlClient.tickRemoteMotion(player);
        }
    }

    @Redirect(method = "aiStep", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/client/player/LocalPlayer;setSprinting(Z)V"))
    private void control$keepRemoteSprint(LocalPlayer player, boolean sprinting) {
        if (!ControlClient.targetLocked()) {
            player.setSprinting(sprinting);
        }
    }

    @Inject(method = "isShiftKeyDown", at = @At("HEAD"), cancellable = true)
    private void control$remoteSneaking(CallbackInfoReturnable<Boolean> cir) {
        Boolean sneaking = ControlClient.remoteSneaking((LocalPlayer) (Object) this);
        if (sneaking != null) cir.setReturnValue(sneaking);
    }

    @Redirect(method = {"crit", "magicCrit"}, at = @At(value = "INVOKE",
        target = "Lnet/minecraft/client/particle/ParticleEngine;createTrackingEmitter(Lnet/minecraft/world/entity/Entity;Lnet/minecraft/core/particles/ParticleOptions;)V"))
    private void control$predictHitOnce(ParticleEngine engine, Entity entity, ParticleOptions particle) {
        if (!ControlClient.deferPredictedHit(entity, particle)) {
            engine.createTrackingEmitter(entity, particle);
        }
    }

    @Redirect(method = "clientSideCloseContainer", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/client/gui/Gui;setScreen(Lnet/minecraft/client/gui/screens/Screen;)V"))
    private void control$closeForegroundMenu(Gui gui, Screen screen) {
        if (!ControlClient.tickingOriginalWorld()) {
            gui.setScreen(screen);
        }
    }

    @Inject(method = "sendPosition", at = @At("HEAD"), cancellable = true)
    private void control$position(CallbackInfo ci) {
        if (ControlClient.targetLocked()) {
            ci.cancel();
        }
    }
}
