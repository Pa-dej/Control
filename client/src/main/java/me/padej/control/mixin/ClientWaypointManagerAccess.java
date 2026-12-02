package me.padej.control.mixin;

import com.mojang.datafixers.util.Either;
import java.util.Map;
import java.util.UUID;
import net.minecraft.client.waypoints.ClientWaypointManager;
import net.minecraft.world.waypoints.TrackedWaypoint;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(ClientWaypointManager.class)
public interface ClientWaypointManagerAccess {
    @Accessor("waypoints")
    Map<Either<UUID, String>, TrackedWaypoint> controlWaypoints();
}
