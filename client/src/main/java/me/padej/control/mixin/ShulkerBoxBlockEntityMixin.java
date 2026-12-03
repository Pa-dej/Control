package me.padej.control.mixin;

import me.padej.control.ControlClient;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.MoverType;
import net.minecraft.world.level.block.entity.ShulkerBoxBlockEntity;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

@Mixin(ShulkerBoxBlockEntity.class)
abstract class ShulkerBoxBlockEntityMixin {
    @Redirect(method = "moveCollidedEntities", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/world/entity/Entity;move(Lnet/minecraft/world/entity/MoverType;Lnet/minecraft/world/phys/Vec3;)V"))
    private void control$moveFromLid(Entity entity, MoverType type, Vec3 movement) {
        if (!ControlClient.delegatesShulkerPush(entity)) {
            entity.move(type, movement);
        }
    }
}
