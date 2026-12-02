package me.padej.control.mixin;

import me.padej.control.ControlClient;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.world.entity.LivingEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

@Mixin(LivingEntity.class)
abstract class LivingEntityMixin {
    @Shadow protected abstract void playBlockFallSound();

    @Redirect(method = "calculateEntityAnimation", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/util/Mth;length(DDD)D"))
    private double control$walkDistance(double x, double y, double z) {
        return ControlClient.walkDistance((LivingEntity) (Object) this, x, y, z);
    }

    @Redirect(method = "causeFallDamage", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/world/entity/LivingEntity;playSound(Lnet/minecraft/sounds/SoundEvent;FF)V"))
    private void control$waitForFallDamage(LivingEntity entity, SoundEvent sound, float volume, float pitch) {
        if (!ControlClient.serverFallFeedback(entity)) {
            entity.playSound(sound, volume, pitch);
        }
    }

    @Redirect(method = "causeFallDamage", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/world/entity/LivingEntity;playBlockFallSound()V"))
    private void control$waitForHardLanding(LivingEntity entity) {
        if (!ControlClient.serverFallFeedback(entity)) {
            playBlockFallSound();
        }
    }
}
