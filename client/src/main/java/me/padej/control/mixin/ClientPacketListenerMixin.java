package me.padej.control.mixin;

import me.padej.control.ControlClient;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.client.particle.ParticleEngine;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.core.particles.ParticleOptions;
import net.minecraft.network.PacketListener;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundBlockDestructionPacket;
import net.minecraft.network.protocol.game.ClientboundTrackedWaypointPacket;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.waypoints.TrackedWaypointManager;
import java.util.UUID;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ClientPacketListener.class)
abstract class ClientPacketListenerMixin {
    @Redirect(method = "handleBundlePacket", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/network/protocol/Packet;handle(Lnet/minecraft/network/PacketListener;)V"))
    private void control$processBundledPacket(Packet<PacketListener> packet, PacketListener listener) {
        ControlClient.processBundledPacket((ClientPacketListener) listener, packet, () -> packet.handle(listener));
    }

    @Redirect(method = "handleLogin", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/client/server/IntegratedServer;setUUID(Ljava/util/UUID;)V"))
    private void control$preserveIntegratedOwner(IntegratedServer server, UUID player) {
        if (!ControlClient.viewingMirror()) server.setUUID(player);
    }

    @Redirect(method = "handleAnimate", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/client/particle/ParticleEngine;createTrackingEmitter(Lnet/minecraft/world/entity/Entity;Lnet/minecraft/core/particles/ParticleOptions;)V"))
    private void control$showServerHitOnce(ParticleEngine engine, Entity entity, ParticleOptions particle) {
        if (ControlClient.showServerHit((ClientPacketListener) (Object) this, entity, particle)) {
            engine.createTrackingEmitter(entity, particle);
        }
    }

    @Inject(method = "handleBlockDestruction", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/client/multiplayer/ClientLevel;destroyBlockProgress(ILnet/minecraft/core/BlockPos;I)V"))
    private void control$applyServerBreakProgress(ClientboundBlockDestructionPacket packet, CallbackInfo ci) {
        ControlClient.applyServerMiningProgress((ClientPacketListener) (Object) this, packet);
    }

    @Redirect(method = "handleWaypoint", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/network/protocol/game/ClientboundTrackedWaypointPacket;apply(Lnet/minecraft/world/waypoints/TrackedWaypointManager;)V"))
    private void control$applyWaypoint(ClientboundTrackedWaypointPacket packet, TrackedWaypointManager manager) {
        if ((ControlClient.viewingMirror() || ControlClient.targetLocked())
                && packet.operation() == ClientboundTrackedWaypointPacket.Operation.UPDATE
                && manager instanceof ClientWaypointManagerAccess access
                && !access.controlWaypoints().containsKey(packet.waypoint().id())) {
            manager.trackWaypoint(packet.waypoint());
        } else {
            packet.apply(manager);
        }
    }

    @Inject(method = "sendCommand", at = @At("HEAD"), cancellable = true)
    private void control$command(String command, CallbackInfo ci) {
        if (ControlClient.mirrorCommand((ClientPacketListener) (Object) this, command)) {
            ci.cancel();
        }
    }
}
