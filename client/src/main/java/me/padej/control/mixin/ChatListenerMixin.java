package me.padej.control.mixin;

import java.util.function.BooleanSupplier;
import me.padej.control.ControlClient;
import net.minecraft.client.multiplayer.chat.ChatListener;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MessageSignature;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ChatListener.class)
abstract class ChatListenerMixin {
    @Inject(method = "handleMessage", at = @At("HEAD"), cancellable = true)
    private void control$processBackgroundChat(MessageSignature signature, BooleanSupplier handler, CallbackInfo ci) {
        if (ControlClient.tickingOriginalWorld()) {
            handler.getAsBoolean();
            ci.cancel();
        }
    }

    @Inject(method = "handleOverlay", at = @At("HEAD"), cancellable = true)
    private void control$hideBackgroundOverlay(Component message, CallbackInfo ci) {
        if (ControlClient.tickingOriginalWorld()) {
            ci.cancel();
        }
    }
}
