package me.padej.control.mixin;

import me.padej.control.ControlClient;
import net.minecraft.client.gui.components.ChatComponent;
import net.minecraft.client.multiplayer.chat.GuiMessageTag;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MessageSignature;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ChatComponent.class)
abstract class ChatComponentMixin {
    @Inject(method = "addPlayerMessage", at = @At("HEAD"), cancellable = true)
    private void control$showControlledChat(Component message, MessageSignature signature, GuiMessageTag tag, CallbackInfo ci) {
        if (ControlClient.tickingOriginalWorld()) {
            ci.cancel();
        } else {
            ControlClient.relayChatLine(message);
        }
    }

    @Inject(method = "addServerSystemMessage", at = @At("HEAD"), cancellable = true)
    private void control$showControlledSystemChat(Component message, CallbackInfo ci) {
        if (ControlClient.tickingOriginalWorld()) {
            ci.cancel();
        } else {
            ControlClient.relayChatLine(message);
        }
    }
}
