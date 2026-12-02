package me.padej.control.mixin;

import me.padej.control.ControlClient;
import net.minecraft.world.entity.vehicle.boat.AbstractBoat;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

@Mixin(AbstractBoat.class)
abstract class AbstractBoatMixin {
    @Redirect(method = "tick", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/world/entity/vehicle/boat/AbstractBoat;isLocalInstanceAuthoritative()Z"))
    private boolean control$simulateLocalBoat(AbstractBoat boat) {
        return boat.isLocalInstanceAuthoritative() &&
            (!boat.level().isClientSide() || !ControlClient.followsRemoteBoat(boat));
    }
}
