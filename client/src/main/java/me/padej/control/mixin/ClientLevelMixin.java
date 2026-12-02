package me.padej.control.mixin;

import me.padej.control.ControlClient;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.multiplayer.prediction.BlockStatePredictionHandler;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

@Mixin(ClientLevel.class)
abstract class ClientLevelMixin {
    @Redirect(method = "setServerVerifiedBlockState", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/client/multiplayer/prediction/BlockStatePredictionHandler;updateKnownServerState(Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/state/BlockState;)Z"))
    private boolean control$applyServerBlockImmediately(BlockStatePredictionHandler prediction, BlockPos pos, BlockState state) {
        boolean pending = prediction.updateKnownServerState(pos, state);
        return pending && !ControlClient.viewingMirror() && !ControlClient.targetLocked();
    }
}
