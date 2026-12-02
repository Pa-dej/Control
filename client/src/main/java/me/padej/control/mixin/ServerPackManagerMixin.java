package me.padej.control.mixin;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.llamalad7.mixinextras.sugar.Local;
import java.util.UUID;
import me.padej.control.ControlClient;
import net.minecraft.client.resources.server.ServerPackManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(ServerPackManager.class)
abstract class ServerPackManagerMixin {
    @ModifyExpressionValue(method = {"pushPack", "pushNewPack"}, at = @At(value = "FIELD",
        target = "Lnet/minecraft/client/resources/server/ServerPackManager;packPromptStatus:Lnet/minecraft/client/resources/server/ServerPackManager$PackPromptStatus;"))
    private ServerPackManager.PackPromptStatus control$mirrorPackConsent(
            ServerPackManager.PackPromptStatus status, @Local(argsOnly = true) UUID id) {
        return ControlClient.isMirrorResourcePack(id) ? ServerPackManager.PackPromptStatus.ALLOWED : status;
    }
}
