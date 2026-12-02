package me.padej.control.mixin;

import me.padej.control.ControlClient;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.network.PacketListener;
import net.minecraft.network.protocol.Packet;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

@Mixin(targets = "net.minecraft.network.PacketProcessor$ListenerAndPacket")
abstract class PacketProcessorMixin {
    @Redirect(method = "handle", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/network/protocol/Packet;handle(Lnet/minecraft/network/PacketListener;)V"))
    private void control$dispatch(Packet<PacketListener> packet, PacketListener listener) {
        if (listener instanceof ClientPacketListener client) {
            ControlClient.processPacket(client, packet, () -> packet.handle(listener));
        } else {
            packet.handle(listener);
        }
    }
}
