package me.padej.control.mixin;

import me.padej.control.ControlClient;
import net.minecraft.client.renderer.extract.LevelExtractor;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(LevelExtractor.class)
abstract class LevelExtractorMixin {
    @Inject(method = "setSectionDirty(IIIZ)V", at = @At("HEAD"), cancellable = true)
    private void control$skipBackgroundSection(int x, int y, int z, boolean playerChanged, CallbackInfo ci) {
        if (ControlClient.tickingOriginalWorld()) {
            ci.cancel();
        }
    }
}
