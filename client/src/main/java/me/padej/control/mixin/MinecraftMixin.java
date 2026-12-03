package me.padej.control.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.injector.v2.WrapWithCondition;
import me.padej.control.ControlClient;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Gui;
import net.minecraft.client.gui.components.spectator.SpectatorGui;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.client.multiplayer.MultiPlayerGameMode;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.protocol.Packet;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(Minecraft.class)
abstract class MinecraftMixin {
    @Redirect(method = "runTick", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/gui/Gui;isPausing()Z"))
    private boolean control$keepIntegratedWorldRunning(Gui gui) {
        return !ControlClient.keepWorldRunning() && gui.isPausing();
    }

    @Inject(method = "runTick", at = @At(value = "INVOKE", target =
        "Lnet/minecraft/network/PacketProcessor;processQueuedPackets()V", shift = At.Shift.AFTER))
    private void control$receiveRelayPackets(boolean advanceGameTime, CallbackInfo ci) {
        ControlClient.drainRelay();
    }

    @Inject(method = "disconnect(Lnet/minecraft/client/gui/screens/Screen;ZZ)V", at = @At("HEAD"))
    private void control$disconnect(Screen screen, boolean keepResourcePacks, boolean stopSound, CallbackInfo ci) {
        ControlClient.leavingMinecraft();
    }

    @WrapWithCondition(method = "handleKeybinds", at = @At(value = "INVOKE", target =
        "Lnet/minecraft/world/entity/player/Inventory;setSelectedSlot(I)V"))
    private boolean control$selectSlot(Inventory inventory, int slot) {
        return !ControlClient.gameplayActionsLocked();
    }

    @WrapWithCondition(method = "handleKeybinds", at = @At(value = "INVOKE", target =
        "Lnet/minecraft/client/gui/screens/inventory/CreativeModeInventoryScreen;handleHotbarLoadOrSave(Lnet/minecraft/client/Minecraft;IZZ)V"))
    private boolean control$creativeHotbar(Minecraft minecraft, int slot, boolean load, boolean save) {
        return !ControlClient.gameplayActionsLocked();
    }

    @WrapWithCondition(method = "handleKeybinds", at = @At(value = "INVOKE", target =
        "Lnet/minecraft/client/gui/components/spectator/SpectatorGui;onHotbarSelected(I)V"))
    private boolean control$spectatorSlot(SpectatorGui gui, int slot) {
        return !ControlClient.gameplayActionsLocked();
    }

    @WrapWithCondition(method = "handleKeybinds", at = @At(value = "INVOKE", target =
        "Lnet/minecraft/client/gui/components/spectator/SpectatorGui;onHotbarActionKeyPressed()V"))
    private boolean control$spectatorAction(SpectatorGui gui) {
        return !ControlClient.gameplayActionsLocked();
    }

    @WrapWithCondition(method = "handleKeybinds", at = @At(value = "INVOKE", target =
        "Lnet/minecraft/client/gui/Gui;setScreen(Lnet/minecraft/client/gui/screens/Screen;)V"))
    private boolean control$openInventory(Gui gui, Screen screen) {
        return !ControlClient.gameplayActionsLocked();
    }

    @WrapWithCondition(method = "handleKeybinds", at = @At(value = "INVOKE", target =
        "Lnet/minecraft/client/player/LocalPlayer;sendOpenInventory()V"))
    private boolean control$openMountInventory(LocalPlayer player) {
        return !ControlClient.gameplayActionsLocked();
    }

    @WrapWithCondition(method = "handleKeybinds", at = @At(value = "INVOKE", target =
        "Lnet/minecraft/client/multiplayer/ClientPacketListener;send(Lnet/minecraft/network/protocol/Packet;)V"))
    private boolean control$swapOffhand(ClientPacketListener listener, Packet<?> packet) {
        return !ControlClient.gameplayActionsLocked();
    }

    @WrapOperation(method = "handleKeybinds", at = @At(value = "INVOKE", target =
        "Lnet/minecraft/client/player/LocalPlayer;drop(Z)Z"))
    private boolean control$drop(LocalPlayer player, boolean entireStack, Operation<Boolean> original) {
        return !ControlClient.gameplayActionsLocked() && original.call(player, entireStack);
    }

    @WrapOperation(method = "handleKeybinds", at = @At(value = "INVOKE", target =
        "Lnet/minecraft/client/Minecraft;startAttack()Z"))
    private boolean control$startAttack(Minecraft minecraft, Operation<Boolean> original) {
        return !ControlClient.gameplayActionsLocked() && original.call(minecraft);
    }

    @WrapWithCondition(method = "handleKeybinds", at = @At(value = "INVOKE", target =
        "Lnet/minecraft/client/Minecraft;continueAttack(Z)V"))
    private boolean control$continueAttack(Minecraft minecraft, boolean held) {
        return !ControlClient.gameplayActionsLocked();
    }

    @WrapWithCondition(method = "handleKeybinds", at = {
        @At(value = "INVOKE", target = "Lnet/minecraft/client/Minecraft;startUseItem()V"),
        @At(value = "INVOKE", target = "Lnet/minecraft/client/Minecraft;pickBlockOrEntity()V")
    })
    private boolean control$useOrPickItem(Minecraft minecraft) {
        return !ControlClient.gameplayActionsLocked();
    }

    @WrapWithCondition(method = "handleKeybinds", at = @At(value = "INVOKE", target =
        "Lnet/minecraft/client/multiplayer/MultiPlayerGameMode;releaseUsingItem(Lnet/minecraft/world/entity/player/Player;)V"))
    private boolean control$releaseItem(MultiPlayerGameMode gameMode, Player player) {
        return !ControlClient.gameplayActionsLocked();
    }
}
