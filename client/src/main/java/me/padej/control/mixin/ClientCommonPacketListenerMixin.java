package me.padej.control.mixin;

import me.padej.control.ControlClient;
import net.minecraft.client.multiplayer.ClientCommonPacketListenerImpl;
import net.minecraft.network.Connection;
import net.minecraft.network.DisconnectionDetails;
import net.minecraft.network.protocol.common.ClientboundResourcePackPopPacket;
import net.minecraft.network.protocol.common.ClientboundResourcePackPushPacket;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ClientCommonPacketListenerImpl.class)
abstract class ClientCommonPacketListenerMixin {
    @Shadow @Final protected Connection connection;

    @Inject(method = "handleResourcePackPush", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/network/protocol/PacketUtils;ensureRunningOnSameThread(Lnet/minecraft/network/protocol/Packet;Lnet/minecraft/network/PacketListener;Lnet/minecraft/network/PacketProcessor;)V",
        shift = At.Shift.AFTER))
    private void control$resourcePackPush(ClientboundResourcePackPushPacket packet, CallbackInfo ci) {
        ControlClient.observeResourcePack(connection, packet);
    }

    @Inject(method = "handleResourcePackPop", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/network/protocol/PacketUtils;ensureRunningOnSameThread(Lnet/minecraft/network/protocol/Packet;Lnet/minecraft/network/PacketListener;Lnet/minecraft/network/PacketProcessor;)V",
        shift = At.Shift.AFTER), cancellable = true)
    private void control$resourcePackPop(ClientboundResourcePackPopPacket packet, CallbackInfo ci) {
        if (ControlClient.observeResourcePack(connection, packet)) {
            ci.cancel();
        }
    }

    @Inject(method = "onDisconnect", at = @At("HEAD"), cancellable = true)
    private void control$disconnect(DisconnectionDetails details, CallbackInfo ci) {
        if (ControlClient.mirrorDisconnected(this, details.reason())) {
            ci.cancel();
        }
    }
}
