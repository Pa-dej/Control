package me.padej.control.mixin;

import me.padej.control.ControlClient;
import me.padej.control.RemotePose;
import net.minecraft.client.Camera;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyArgs;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.invoke.arg.Args;

@Mixin(Camera.class)
abstract class CameraMixin {
    @Shadow private Entity entity;
    @Shadow private float eyeHeightOld;
    @Shadow private float eyeHeight;
    @Unique private RemotePose control$pose;

    @Inject(method = "alignWithEntity", at = @At("HEAD"))
    private void control$sampleFrame(float partialTicks, CallbackInfo ci) {
        control$pose = ControlClient.sampleRemotePose(entity, partialTicks);
    }

    @ModifyArgs(method = "alignWithEntity", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/client/Camera;setRotation(FF)V", ordinal = 1))
    private void control$viewAngles(Args args) {
        if (control$pose != null) {
            args.set(0, control$pose.getYaw());
            args.set(1, control$pose.getPitch());
        }
    }

    @ModifyArgs(method = "alignWithEntity", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/client/Camera;setPosition(DDD)V"))
    private void control$viewPosition(Args args, float partialTicks) {
        if (control$pose != null) {
            Vec3 position = control$pose.getPosition();
            args.set(0, position.x);
            args.set(1, position.y + Mth.lerp(partialTicks, eyeHeightOld, eyeHeight));
            args.set(2, position.z);
        }
    }
}
