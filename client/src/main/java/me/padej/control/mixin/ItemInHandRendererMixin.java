package me.padej.control.mixin;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.math.Axis;
import me.padej.control.ControlClient;
import me.padej.control.RemoteHandPose;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.renderer.ItemInHandRenderer;
import net.minecraft.client.renderer.SubmitNodeCollector;
import org.joml.Quaternionf;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ItemInHandRenderer.class)
abstract class ItemInHandRendererMixin {
    @Unique private RemoteHandPose control$hands;

    @Inject(method = "submitHandsWithItems", at = @At("HEAD"))
    private void control$useCameraFrame(float partialTicks, PoseStack stack, SubmitNodeCollector collector,
                                       LocalPlayer player, int light, CallbackInfo ci) {
        control$hands = ControlClient.renderedRemoteHands(player);
    }

    @Redirect(method = "submitHandsWithItems", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/client/player/LocalPlayer;getXRot(F)F"))
    private float control$useCameraPitch(LocalPlayer player, float partialTicks) {
        return control$hands == null ? player.getXRot(partialTicks) : control$hands.getPitch();
    }

    @Redirect(method = "submitHandsWithItems", at = @At(value = "INVOKE",
        target = "Lcom/mojang/math/Axis;rotationDegrees(F)Lorg/joml/Quaternionf;"))
    private Quaternionf control$useFrameSway(Axis axis, float angle) {
        if (control$hands != null) {
            if (axis == Axis.XP) {
                angle = control$hands.getPitchSway();
            } else if (axis == Axis.YP) {
                angle = control$hands.getYawSway();
            }
        }
        return axis.rotationDegrees(angle);
    }
}
