package me.padej.control.mixin;

import me.padej.control.ControlClient;
import net.minecraft.client.OptionInstance;
import net.minecraft.client.Options;
import net.minecraft.client.gui.screens.options.SkinCustomizationScreen;
import net.minecraft.world.entity.HumanoidArm;
import net.minecraft.world.entity.player.PlayerModelPart;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

@Mixin(SkinCustomizationScreen.class)
abstract class SkinCustomizationScreenMixin {
    @Redirect(method = "addOptions", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/client/Options;isModelPartEnabled(Lnet/minecraft/world/entity/player/PlayerModelPart;)Z"))
    private boolean control$showModelPart(Options options, PlayerModelPart part) {
        Boolean enabled = ControlClient.mirrorModelPart(part);
        return enabled == null ? options.isModelPartEnabled(part) : enabled;
    }

    @Redirect(method = "lambda$addOptions$0", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/client/Options;setModelPart(Lnet/minecraft/world/entity/player/PlayerModelPart;Z)V"))
    private void control$setModelPart(Options options, PlayerModelPart part, boolean enabled) {
        if (!ControlClient.setMirrorModelPart(part, enabled)) {
            options.setModelPart(part, enabled);
        }
    }

    @Redirect(method = "addOptions", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/client/Options;mainHand()Lnet/minecraft/client/OptionInstance;"))
    private OptionInstance<HumanoidArm> control$mainHand(Options options) {
        OptionInstance<HumanoidArm> original = options.mainHand();
        HumanoidArm arm = ControlClient.mirrorMainArm();
        if (arm == null) return original;
        return new OptionInstance<>("options.mainHand", OptionInstance.noTooltip(), (label, value) -> value.caption(),
            original.values(), arm, ControlClient::setMirrorMainArm);
    }
}
