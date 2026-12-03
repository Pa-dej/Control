package me.padej.control.mixin;

import me.padej.control.ControlVignette;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.screens.Screen;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(Screen.class)
abstract class ScreenMixin {
    @Inject(method = "extractRenderStateWithTooltipAndSubtitles", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/client/gui/GuiGraphicsExtractor;nextStratum()V", ordinal = 1, shift = At.Shift.AFTER))
    private void control$overlayAboveBackground(GuiGraphicsExtractor graphics, int mouseX, int mouseY,
                                               float delta, CallbackInfo ci) {
        if (Minecraft.getInstance().gui.screen() == (Object) this) {
            ControlVignette.renderOnScreen(graphics);
        }
    }
}
