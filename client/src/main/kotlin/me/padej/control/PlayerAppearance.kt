package me.padej.control

import net.minecraft.server.level.ClientInformation
import net.minecraft.world.entity.Avatar
import net.minecraft.world.entity.HumanoidArm

internal data class PlayerAppearance(val layers: Int, val arm: HumanoidArm) {
    constructor(player: Avatar) : this(
        player.entityData.get(Avatar.DATA_PLAYER_MODE_CUSTOMISATION).toInt() and 0x7f, player.mainArm,
    )

    fun applyTo(player: Avatar) {
        player.entityData.set(Avatar.DATA_PLAYER_MODE_CUSTOMISATION, layers.toByte())
        player.mainArm = arm
    }

    fun applyTo(settings: ClientInformation) = ClientInformation(
        settings.language(), settings.viewDistance(), settings.chatVisibility(), settings.chatColors(),
        layers, arm, settings.textFilteringEnabled(), settings.allowsListing(), settings.particleStatus(),
    )
}
