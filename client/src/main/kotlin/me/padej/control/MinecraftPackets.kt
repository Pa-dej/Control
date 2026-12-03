package me.padej.control

import com.mojang.datafixers.util.Pair
import io.netty.buffer.ByteBufUtil
import io.netty.buffer.Unpooled
import net.fabricmc.fabric.impl.networking.PayloadTypeRegistryImpl
import net.minecraft.client.Minecraft
import net.minecraft.client.multiplayer.PlayerInfo
import net.minecraft.client.player.AbstractClientPlayer
import net.minecraft.core.RegistryAccess
import net.minecraft.network.ProtocolInfo
import net.minecraft.network.RegistryFriendlyByteBuf
import net.minecraft.network.VarInt
import net.minecraft.network.protocol.Packet
import net.minecraft.network.protocol.PacketType
import net.minecraft.network.protocol.common.*
import net.minecraft.network.protocol.common.custom.CustomPacketPayload
import net.minecraft.network.protocol.common.custom.DiscardedPayload
import net.minecraft.network.protocol.cookie.ClientboundCookieRequestPacket
import net.minecraft.network.protocol.game.*
import net.minecraft.network.protocol.ping.ClientboundPongResponsePacket
import net.minecraft.resources.Identifier
import net.minecraft.world.entity.EquipmentSlot
import net.minecraft.world.entity.LivingEntity
import net.minecraft.world.entity.PositionMoveRotation
import net.minecraft.world.clock.ClockNetworkState
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.crafting.display.RecipeDisplayEntry
import net.minecraft.world.item.crafting.display.RecipeDisplayId
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.scores.DisplaySlot
import org.slf4j.LoggerFactory
import java.util.EnumSet
import java.util.Optional

internal class MinecraftPackets(registries: RegistryAccess, context: GameProtocols.Context) {
    private val decorator = RegistryFriendlyByteBuf.decorator(registries)
    val clientbound = GameProtocols.CLIENTBOUND_TEMPLATE.bind(decorator)
    val serverbound = GameProtocols.SERVERBOUND_TEMPLATE.bind(decorator, context)

    fun encode(packet: Packet<*>, toViewer: Boolean): ByteArray {
        val buf = Unpooled.buffer(256, MAX_WIRE_SIZE - WIRE_HEADER_SIZE)
        try {
            if (toViewer) {
                @Suppress("UNCHECKED_CAST")
                clientbound.codec().encode(buf, packet as Packet<in ClientGamePacketListener>)
            } else {
                @Suppress("UNCHECKED_CAST")
                serverbound.codec().encode(buf, packet as Packet<in ServerGamePacketListener>)
            }
            return ByteBufUtil.getBytes(buf)
        } finally {
            buf.release()
        }
    }

    fun decode(bytes: ByteArray, toViewer: Boolean): Packet<*>? {
        val buf = Unpooled.wrappedBuffer(bytes)
        var isCustom = false
        try {
            val type = VarInt.read(buf)
            buf.readerIndex(0)
            isCustom = type == if (toViewer) clientboundPayloadId else serverboundPayloadId
            val packet = if (toViewer) clientbound.codec().decode(buf) else serverbound.codec().decode(buf)
            check(!buf.isReadable) { "Trailing Minecraft packet data" }
            return packet
        } catch (error: Exception) {
            if (!isCustom) throw error
            packetLogger.warn("Skipping undecodable Minecraft custom payload", error)
            return null
        } finally {
            buf.release()
        }
    }
}

private fun playTypes(protocol: ProtocolInfo.DetailsProvider): Map<PacketType<*>, Int> =
    buildMap { protocol.details().listPackets { type, id -> put(type, id) } }

private val clientboundPlayTypes = playTypes(GameProtocols.CLIENTBOUND_TEMPLATE)
private val serverboundPlayTypes = playTypes(GameProtocols.SERVERBOUND_TEMPLATE)
private val clientboundPayloadId = clientboundPlayTypes.getValue(CommonPacketTypes.CLIENTBOUND_CUSTOM_PAYLOAD)
private val serverboundPayloadId = serverboundPlayTypes.getValue(CommonPacketTypes.SERVERBOUND_CUSTOM_PAYLOAD)
private val packetLogger = LoggerFactory.getLogger("control")

internal fun Packet<*>.customPayload(): CustomPacketPayload? = when (this) {
    is ClientboundCustomPayloadPacket -> payload()
    is ServerboundCustomPayloadPacket -> payload()
    else -> null
}

internal fun canMirror(packet: Packet<*>, channels: ModChannels): Boolean = when (packet) {
    is ClientboundCustomPayloadPacket -> channels.allows(packet.payload(), toViewer = true)
    // These packets belong to the real connection, its UI, or a Minecraft protocol transition.
    is ClientboundKeepAlivePacket, is ClientboundPingPacket, is ClientboundPongResponsePacket,
    is ClientboundCookieRequestPacket, is ClientboundStoreCookiePacket,
    is ClientboundServerLinksPacket, is ClientboundCustomReportDetailsPacket,
    is ClientboundTransferPacket, is ClientboundDisconnectPacket, is ClientboundStartConfigurationPacket,
    is ClientboundServerDataPacket, is ClientboundRespawnPacket,
    is ClientboundClearDialogPacket, is ClientboundShowDialogPacket, is ClientboundUpdateTagsPacket,
    is ClientboundChunkBatchStartPacket, is ClientboundChunkBatchFinishedPacket,
    is ClientboundPlayerChatPacket, is ClientboundDeleteChatPacket, is ClientboundDisguisedChatPacket,
    is ClientboundOpenSignEditorPacket,
    is ClientboundBundleDelimiterPacket,
    is ClientboundBundlePacket -> false
    else -> packet.type() in clientboundPlayTypes
}

internal fun canControl(packet: Packet<*>, channels: ModChannels): Boolean = when (packet) {
    is ServerboundCustomPayloadPacket -> channels.allows(packet.payload(), toViewer = false)
    // Alex's real client owns acknowledgements and chat session state.
    is ServerboundKeepAlivePacket, is ServerboundPongPacket,
    is ServerboundResourcePackPacket, is ServerboundConfigurationAcknowledgedPacket,
    is ServerboundPlayerLoadedPacket, is ServerboundChunkBatchReceivedPacket,
    is ServerboundClientCommandPacket, is ServerboundChatAckPacket,
    is ServerboundChatSessionUpdatePacket, is ServerboundCustomClickActionPacket -> false
    else -> packet.type() in serverboundPlayTypes
}

internal class ModChannels(private val namespaces: Set<String> = emptySet()) {
    fun allows(payload: CustomPacketPayload, toViewer: Boolean): Boolean {
        val id = payload.type().id()
        if (payload is DiscardedPayload || !allows(id)) return false
        val registry = if (toViewer) PayloadTypeRegistryImpl.CLIENTBOUND_PLAY else PayloadTypeRegistryImpl.SERVERBOUND_PLAY
        return registry.get(id) != null
    }

    fun allows(id: Identifier): Boolean = id.namespace in namespaces &&
        id.namespace !in RESERVED_NAMESPACES

    private companion object {
        val RESERVED_NAMESPACES = setOf("minecraft", "fabric", "fabric-networking-api-v1", "control", "voicechat")
    }
}

internal class WorldSnapshot {
    private var login: ClientboundLoginPacket? = null
    private var spawnInfo: CommonPlayerSpawnInfo? = null
    private var center: ChunkPos? = null
    private var radius: Int? = null
    private var recipes: ClientboundUpdateRecipesPacket? = null
    private var recipeSettings: ClientboundRecipeBookSettingsPacket? = null
    private var commands: ClientboundCommandsPacket? = null
    private val recipeBook = LinkedHashMap<RecipeDisplayId, RecipeDisplayEntry>()
    private val spawnData = HashMap<Int, Int>()

    fun remember(packet: Packet<*>) {
        when (packet) {
            is ClientboundLoginPacket -> {
                login = packet
                spawnInfo = packet.commonPlayerSpawnInfo()
                center = null
                radius = null
                recipes = null
                recipeSettings = null
                commands = null
                recipeBook.clear()
                spawnData.clear()
            }
            is ClientboundRespawnPacket -> {
                val nextSpawn = packet.commonPlayerSpawnInfo()
                if (spawnInfo?.dimension() != nextSpawn.dimension()) {
                    center = null
                    spawnData.clear()
                }
                spawnInfo = nextSpawn
            }
            is ClientboundSetChunkCacheCenterPacket -> center = ChunkPos(packet.x, packet.z)
            is ClientboundSetChunkCacheRadiusPacket -> radius = packet.radius
            is ClientboundUpdateRecipesPacket -> recipes = packet
            is ClientboundRecipeBookSettingsPacket -> recipeSettings = packet
            is ClientboundCommandsPacket -> commands = packet
            is ClientboundRecipeBookAddPacket -> {
                if (packet.replace()) recipeBook.clear()
                packet.entries().forEach { recipeBook[it.contents().id()] = it.contents() }
            }
            is ClientboundRecipeBookRemovePacket -> packet.recipes().forEach(recipeBook::remove)
            is ClientboundAddEntityPacket -> spawnData[packet.id] = packet.data
            is ClientboundRemoveEntitiesPacket -> packet.entityIds.forEach { spawnData.remove(it) }
        }
    }

    fun send(minecraft: Minecraft, send: (Packet<*>) -> Unit): LinkedHashSet<ChunkPos> {
        val login = checkNotNull(login) { "Missing Minecraft join packet" }
        val spawnInfo = checkNotNull(spawnInfo)
        val player = checkNotNull(minecraft.player)
        val level = checkNotNull(minecraft.level)
        val gameMode = checkNotNull(minecraft.gameMode)
        check(spawnInfo.dimension() == level.dimension()) { "Minecraft dimension is still loading" }
        check(player.containerMenu === player.inventoryMenu && !player.isSleeping) {
            "Close the container and stand up before sharing control"
        }
        val center = center ?: player.chunkPosition()
        val radius = radius ?: login.chunkRadius()
        send(ClientboundLoginPacket(player.id, login.hardcore(), login.levels(), login.maxPlayers(), radius,
            login.simulationDistance(), login.reducedDebugInfo(), login.showDeathScreen(), login.doLimitedCrafting(),
            CommonPlayerSpawnInfo(spawnInfo.dimensionType(), spawnInfo.dimension(), spawnInfo.seed(),
                gameMode.playerMode, gameMode.previousPlayerMode, spawnInfo.isDebug, spawnInfo.isFlat,
                player.lastDeathLocation, spawnInfo.portalCooldown(), spawnInfo.seaLevel()), false, false))
        send(ClientboundPlayerPositionPacket.of(0, PositionMoveRotation.of(player), emptySet()))
        send(ClientboundPlayerAbilitiesPacket(player.abilities))
        send(ClientboundSetChunkCacheCenterPacket(center.x, center.z))
        send(ClientboundGameEventPacket(ClientboundGameEventPacket.LEVEL_CHUNKS_LOAD_START, 0f))
        send(ClientboundSetHealthPacket(player.health, player.foodData.foodLevel, player.foodData.saturationLevel))
        send(ClientboundSetHeldSlotPacket(player.inventory.selectedSlot))
        commands?.let(send)
        val menu = player.inventoryMenu
        send(ClientboundContainerSetContentPacket(0, menu.stateId, menu.items.map(ItemStack::copy), menu.carried.copy()))
        recipes?.let(send)
        recipeSettings?.let(send)
        if (recipeBook.isNotEmpty()) {
            send(ClientboundRecipeBookAddPacket(recipeBook.values.map {
                ClientboundRecipeBookAddPacket.Entry(it, false, false)
            }, true))
        }
        val clocks = level.clockManager().clocks.mapValues { (_, clock) ->
            ClockNetworkState(clock.totalTicks, clock.partialTick, clock.rate)
        }
        send(ClientboundSetTimePacket(level.gameTime, clocks))
        val scoreboard = player.connection.scoreboard()
        for (team in scoreboard.playerTeams) {
            send(ClientboundSetPlayerTeamPacket.createAddOrModifyPacket(team, true))
        }
        for (objective in scoreboard.objectives) {
            send(ClientboundSetObjectivePacket(objective, ClientboundSetObjectivePacket.METHOD_ADD))
            for (score in scoreboard.listPlayerScores(objective)) {
                send(ClientboundSetScorePacket(score.owner(), objective.name, score.value(),
                    Optional.ofNullable(score.display()), Optional.ofNullable(score.numberFormatOverride())))
            }
        }
        for (slot in DisplaySlot.entries) {
            scoreboard.getDisplayObjective(slot)?.let { send(ClientboundSetDisplayObjectivePacket(slot, it)) }
        }
        player.connection.waypointManager.forEachWaypoint(player) { waypoint ->
            send(ClientboundTrackedWaypointPacket(ClientboundTrackedWaypointPacket.Operation.TRACK, waypoint))
        }
        level.destructionProgress().values.forEach { entries ->
            entries.forEach { progress ->
                send(ClientboundBlockDestructionPacket(progress.id, progress.pos, progress.progress))
            }
        }
        val entities = level.entitiesForRendering().filter { it !== player && !it.isRemoved }
        val listed = player.connection.listedOnlinePlayers.toHashSet()
        val profiles = player.connection.onlinePlayers.associateByTo(LinkedHashMap()) { it.profile.id() }
        profiles.getOrPut(player.uuid) { PlayerInfo(player.gameProfile, false) }
        // A server can remove a player from the tab list while their entity is still present.
        entities.filterIsInstance<AbstractClientPlayer>().forEach { entity ->
            profiles.getOrPut(entity.uuid) { PlayerInfo(entity.gameProfile, false) }
        }
        val actions = EnumSet.allOf(ClientboundPlayerInfoUpdatePacket.Action::class.java)
        actions.remove(ClientboundPlayerInfoUpdatePacket.Action.INITIALIZE_CHAT)
        val info = ClientboundPlayerInfoUpdatePacket(actions, emptyList())
        info.entries = profiles.values.map {
            ClientboundPlayerInfoUpdatePacket.Entry(it.profile.id(), it.profile, it in listed, it.latency,
                if (it.profile.id() == player.uuid) gameMode.playerMode else it.gameMode,
                it.tabListDisplayName, it.showHat(), it.tabListOrder, null)
        }
        send(info)
        // This player is created by the login packet, so it is absent from the entity spawn loop.
        player.entityData.nonDefaultValues?.let { send(ClientboundSetEntityDataPacket(player.id, it)) }
        minecraft.gui.hud.bossOverlay.events.values.forEach { send(ClientboundBossEventPacket.createAddPacket(it)) }
        for (entity in entities) {
            send(ClientboundAddEntityPacket(entity.id, entity.uuid, entity.x, entity.y, entity.z, entity.xRot,
                entity.yRot, entity.type, spawnData[entity.id] ?: 0, entity.deltaMovement, entity.yHeadRot.toDouble()))
            entity.entityData.nonDefaultValues?.let { send(ClientboundSetEntityDataPacket(entity.id, it)) }
            if (entity is LivingEntity) {
                val equipment = EquipmentSlot.entries.mapNotNull { slot ->
                    val item = entity.getItemBySlot(slot)
                    if (item.isEmpty) null else Pair.of(slot, item.copy())
                }
                if (equipment.isNotEmpty()) send(ClientboundSetEquipmentPacket(entity.id, equipment))
            }
        }
        for (entity in entities) {
            if (entity.isVehicle) send(ClientboundSetPassengersPacket(entity))
        }
        if (player.isVehicle) send(ClientboundSetPassengersPacket(player))
        minecraft.cameraEntity?.takeIf { it !== player && it in entities }?.let { send(ClientboundSetCameraPacket(it)) }
        val cache = level.chunkSource
        val chunks = cache.storage.chunks
        return (0 until chunks.length()).mapNotNull { chunks.get(it)?.pos }
            .filter { cache.hasChunk(it.x, it.z) }
            .sortedBy { maxOf(kotlin.math.abs(it.x - center.x), kotlin.math.abs(it.z - center.z)) }
            .toCollection(LinkedHashSet())
    }
}
