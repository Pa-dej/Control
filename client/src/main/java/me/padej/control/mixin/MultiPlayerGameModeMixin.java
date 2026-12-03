package me.padej.control.mixin;

import me.padej.control.ControlClient;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.multiplayer.MultiPlayerGameMode;
import net.minecraft.core.BlockPos;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(MultiPlayerGameMode.class)
abstract class MultiPlayerGameModeMixin {
    @Inject(method = "startPrediction", at = @At("HEAD"), cancellable = true)
    private void control$skipMiningPreviewPrediction(CallbackInfo ci) {
        if (ControlClient.skipMiningPreviewPrediction()) {
            ci.cancel();
        }
    }

    @Inject(method = {"handleContainerInput", "handleInventoryButtonClick", "handlePlaceRecipe"},
        at = @At("HEAD"), cancellable = true)
    private void control$lockLocalContainer(CallbackInfo ci) {
        if (ControlClient.gameplayActionsLocked()) {
            ci.cancel();
        }
    }

    @Redirect(method = {"lambda$startDestroyBlock$1", "continueDestroyBlock", "stopDestroyBlock"},
        at = @At(value = "INVOKE", target = "Lnet/minecraft/client/multiplayer/ClientLevel;destroyBlockProgress(ILnet/minecraft/core/BlockPos;I)V"))
    private void control$preferServerBreakProgress(ClientLevel level, int id, BlockPos pos, int progress) {
        if (ControlClient.showPredictedMiningProgress(pos)) {
            level.destroyBlockProgress(id, pos, progress);
        }
    }
}
