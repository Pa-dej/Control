package me.padej.control.mixin;

import me.padej.control.ControlClient;
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import net.fabricmc.fabric.impl.command.client.ClientCommandInternals;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(value = ClientCommandInternals.class, remap = false)
abstract class ClientCommandInternalsMixin {
    @Inject(method = "executeCommand", at = @At("HEAD"), cancellable = true)
    private static void control$sendDelegatedCommandToServer(String command, FabricClientCommandSource source,
                                                            FabricClientCommandSource restrictedSource, CallbackInfoReturnable<Boolean> ci) {
        if (ControlClient.isDelegatedCommand()) {
            ci.setReturnValue(false);
        }
    }
}
