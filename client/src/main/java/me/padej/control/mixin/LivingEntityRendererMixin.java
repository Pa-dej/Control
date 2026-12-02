package me.padej.control.mixin;

import me.padej.control.ControlClient;
import me.padej.control.RemotePose;
import net.minecraft.client.renderer.entity.LivingEntityRenderer;
import net.minecraft.client.renderer.entity.state.LivingEntityRenderState;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(LivingEntityRenderer.class)
abstract class LivingEntityRendererMixin {
    @Inject(method = "extractRenderState(Lnet/minecraft/world/entity/LivingEntity;Lnet/minecraft/client/renderer/entity/state/LivingEntityRenderState;F)V",
        at = @At("TAIL"))
    private void control$renderRemotePose(LivingEntity entity, LivingEntityRenderState state, float partialTicks, CallbackInfo ci) {
        RemotePose pose = ControlClient.renderedRemotePose(entity, partialTicks);
        if (pose != null) {
            Vec3 position = pose.getPosition();
            state.x = position.x;
            state.y = position.y;
            state.z = position.z;
            state.bodyRot = pose.getBodyYaw();
            float headYaw = Mth.wrapDegrees(pose.getYaw() - pose.getBodyYaw());
            state.yRot = state.isUpsideDown ? -headYaw : headYaw;
            state.xRot = state.isUpsideDown ? -pose.getPitch() : pose.getPitch();
        }
    }
}
