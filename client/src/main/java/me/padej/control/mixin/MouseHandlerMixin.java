package me.padej.control.mixin;

import com.llamalad7.mixinextras.injector.v2.WrapWithCondition;
import me.padej.control.ControlClient;
import net.minecraft.client.MouseHandler;
import net.minecraft.client.input.MouseButtonInfo;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.world.entity.player.Abilities;
import net.minecraft.world.entity.player.Inventory;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(MouseHandler.class)
abstract class MouseHandlerMixin {
    @WrapWithCondition(method = "turnPlayer", at = @At(value = "INVOKE", target =
        "Lnet/minecraft/client/player/LocalPlayer;turn(DD)V"))
    private boolean control$turnPlayer(LocalPlayer player, double yaw, double pitch) {
        return !ControlClient.gameplayActionsLocked();
    }

    @WrapWithCondition(method = "onScroll", at = @At(value = "INVOKE", target =
        "Lnet/minecraft/world/entity/player/Inventory;setSelectedSlot(I)V"))
    private boolean control$scrollHotbar(Inventory inventory, int slot) {
        return !ControlClient.gameplayActionsLocked();
    }

    @WrapWithCondition(method = "onScroll", at = @At(value = "INVOKE", target =
        "Lnet/minecraft/world/entity/player/Abilities;setFlyingSpeed(F)V"))
    private boolean control$scrollFlyingSpeed(Abilities abilities, float speed) {
        return !ControlClient.gameplayActionsLocked();
    }

    @Inject(method = "onButton", at = @At("RETURN"))
    private void control$shortcuts(long window, MouseButtonInfo info, int action, CallbackInfo ci) {
        ControlClient.controlMouseButton(window, action, info.button());
    }
}
