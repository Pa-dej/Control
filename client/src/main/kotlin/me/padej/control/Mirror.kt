package me.padej.control

import com.mojang.authlib.GameProfile
import io.netty.bootstrap.Bootstrap
import io.netty.bootstrap.ServerBootstrap
import io.netty.channel.Channel
import io.netty.channel.ChannelInboundHandlerAdapter
import io.netty.channel.ChannelInitializer
import io.netty.channel.local.LocalAddress
import me.padej.control.mixin.OptionsAccess
import net.fabricmc.fabric.impl.networking.ChannelInfoHolder
import net.minecraft.client.Minecraft
import net.minecraft.client.KeyMapping
import net.minecraft.client.gui.screens.TitleScreen
import net.minecraft.client.gui.components.LerpingBossEvent
import net.minecraft.client.multiplayer.ClientLevel
import net.minecraft.client.multiplayer.ClientPacketListener
import net.minecraft.client.multiplayer.CommonListenerCookie
import net.minecraft.client.multiplayer.LevelLoadTracker
import net.minecraft.client.multiplayer.MultiPlayerGameMode
import net.minecraft.client.player.LocalPlayer
import net.minecraft.core.SectionPos
import net.minecraft.core.RegistryAccess
import net.minecraft.core.particles.ParticleOptions
import net.minecraft.network.Connection
import net.minecraft.network.ConnectionProtocol
import net.minecraft.network.chat.Component
import net.minecraft.network.protocol.Packet
import net.minecraft.network.protocol.PacketFlow
import net.minecraft.network.protocol.common.ClientboundPingPacket
import net.minecraft.network.protocol.common.ServerboundPongPacket
import net.minecraft.network.protocol.game.ClientGamePacketListener
import net.minecraft.network.protocol.game.ClientboundBossEventPacket
import net.minecraft.network.protocol.game.ClientboundLoginPacket
import net.minecraft.network.protocol.game.ClientboundMoveVehiclePacket
import net.minecraft.network.protocol.game.ClientboundPlayerRotationPacket
import net.minecraft.network.protocol.game.ClientboundTeleportEntityPacket
import net.minecraft.network.protocol.game.ServerboundClientTickEndPacket
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket
import net.minecraft.network.protocol.game.ServerboundMoveVehiclePacket
import net.minecraft.resources.Identifier
import net.minecraft.server.ServerLinks
import net.minecraft.server.network.EventLoopGroupHolder
import net.minecraft.world.entity.Entity
import net.minecraft.world.flag.FeatureFlagSet
import java.util.UUID

internal class Mirror(
    private val minecraft: Minecraft,
    val original: ClientPacketListener?,
    targetProfile: GameProfile,
    registries: RegistryAccess.Frozen,
    features: FeatureFlagSet,
    channels: List<Identifier>,
) {
    val packets: MinecraftPackets
    private val host: Channel
    val wire: Connection
    val listener: ClientPacketListener
    private var originalView: ClientView? = null
    private val hitEffects = ArrayDeque<HitEffect>()
    var isViewing = false
        private set
    var usingOriginalView = false
        private set
    private var handlingPacket: Packet<*>? = null

    private class HitEffect(val entity: Entity, val particle: ParticleOptions, val predictedAt: Long) {
        var displayed = false
    }

    init {
        val cookie = CommonListenerCookie(LevelLoadTracker(), targetProfile,
            minecraft.telemetryManager.createWorldSessionManager(false, null, null, UUID.randomUUID()),
            registries, features, null, null, null,
            emptyMap(), null, emptyMap(), ServerLinks.EMPTY, emptyMap(), false)
        val loop = EventLoopGroupHolder.local()
        host = ServerBootstrap().group(loop.eventLoopGroup()).channel(loop.serverChannelCls())
            .childHandler(object : ChannelInitializer<Channel>() {
                override fun initChannel(channel: Channel) {
                    channel.pipeline().addLast(ChannelInboundHandlerAdapter())
                }
            }).bind(LocalAddress.ANY).syncUninterruptibly().channel()
        var localChannel: Channel? = null
        try {
            val connection = Connection(PacketFlow.CLIENTBOUND)
            val connected = Bootstrap().group(loop.eventLoopGroup()).channel(loop.channelCls())
                .handler(object : ChannelInitializer<Channel>() {
                    override fun initChannel(channel: Channel) {
                        Connection.configureInMemoryPipeline(channel.pipeline(), PacketFlow.CLIENTBOUND)
                        connection.configurePacketHandler(channel.pipeline())
                    }
                }).connect(host.localAddress())
            val client = connected.channel()
            localChannel = client
            connected.syncUninterruptibly()
            // LocalChannel can complete the connect future before dispatching channelActive.
            client.eventLoop().submit { check(connection.isConnected) { "Mirror channel is not active" } }.syncUninterruptibly()
            wire = connection
            (wire as ChannelInfoHolder).fabric_getPendingChannelsNames(ConnectionProtocol.PLAY)
                .addAll(channels)
            listener = ClientPacketListener(minecraft, wire, cookie)
            packets = MinecraftPackets(registries) {
                minecraft.player?.let { it.connection === listener && it.hasInfiniteMaterials() } == true
            }
            wire.setupInboundProtocol(packets.clientbound, listener)
            wire.setupOutboundProtocol(packets.serverbound)
        } catch (error: Exception) {
            localChannel?.close()
            host.close()
            throw error
        }
    }

    fun receive(packet: Packet<*>, previous: Mirror? = null) {
        if (packet is ClientboundLoginPacket) {
            check(!isViewing) { "Duplicate mirror login" }
            check(minecraft.connection === (previous?.listener ?: original) && original?.connection?.isConnected != false) {
                "Original Minecraft connection changed"
            }
            originalView = if (previous != null) {
                previous.originalView.also {
                    previous.originalView = null
                    previous.close(showWorld = false)
                }
            } else original?.let { ClientView.capture(minecraft) }
            isViewing = true
            minecraft.gui.hud.bossOverlay.events = LinkedHashMap()
            // The vanilla login handler creates the mirror's player when this slot is empty.
            minecraft.player = null
            KeyMapping.releaseAll()
        } else {
            check(isViewing) { "Missing mirror login" }
        }
        if (packet is ClientboundBossEventPacket &&
            packet.operation.type != ClientboundBossEventPacket.OperationType.ADD &&
            packet.operation.type != ClientboundBossEventPacket.OperationType.REMOVE &&
            packet.id !in minecraft.gui.hud.bossOverlay.events) return
        handlingPacket = packet
        try {
            @Suppress("UNCHECKED_CAST")
            (packet as Packet<in ClientGamePacketListener>).handle(listener)
        } finally {
            handlingPacket = null
        }
    }

    fun isServerPingReply(reply: ServerboundPongPacket): Boolean =
        (handlingPacket as? ClientboundPingPacket)?.id == reply.id

    fun isCorrectionReply(reply: Packet<*>): Boolean = when (handlingPacket) {
        is ClientboundMoveVehiclePacket -> reply is ServerboundMoveVehiclePacket
        is ClientboundPlayerRotationPacket -> reply is ServerboundMovePlayerPacket.Rot
        is ClientboundTeleportEntityPacket -> reply is ServerboundMoveVehiclePacket || reply is ServerboundMovePlayerPacket.PosRot
        else -> false
    }

    fun predictHit(entity: Entity, particle: ParticleOptions) {
        if (hitEffects.size == 32) hitEffects.removeFirst()
        hitEffects.addLast(HitEffect(entity, particle, System.nanoTime()))
    }

    fun showServerHit(entity: Entity, particle: ParticleOptions): Boolean {
        val now = System.nanoTime()
        expireHitEffects(now)
        val effect = hitEffects.firstOrNull { it.entity === entity && it.particle == particle } ?: return true
        hitEffects.remove(effect)
        return !effect.displayed
    }

    fun showUnconfirmedHits(now: Long) {
        expireHitEffects(now)
        for (effect in hitEffects) {
            if (!effect.displayed && now - effect.predictedAt >= HIT_FALLBACK_DELAY &&
                !effect.entity.isRemoved && effect.entity.level() === minecraft.level) {
                effect.displayed = true
                minecraft.particleEngine.createTrackingEmitter(effect.entity, effect.particle)
            }
        }
    }

    private fun expireHitEffects(now: Long) {
        while (hitEffects.firstOrNull()?.let { now - it.predictedAt >= HIT_CONFIRMATION_WINDOW } == true) {
            hitEffects.removeFirst()
        }
    }

    fun tickOriginal() {
        val source = original ?: return
        withOriginalView {
            val level = checkNotNull(minecraft.level)
            level.tickRateManager().tick()
            minecraft.gameMode?.tick()
            if (usingOriginalView && minecraft.level === level) {
                level.tickEntities()
                level.tickBlockEntities()
                level.tick { true }
                level.update()
                source.send(ServerboundClientTickEndPacket.INSTANCE)
            }
        }
    }

    fun withOriginalView(action: () -> Unit) {
        val background = originalView ?: return action()
        if (usingOriginalView) return action()
        val foreground = ClientView.capture(minecraft)
        usingOriginalView = true
        background.apply(minecraft, switchRenderer = false)
        try {
            action()
        } finally {
            if (originalView === background) {
                background.camera = minecraft.cameraEntity
                background.serverRenderDistance = serverRenderDistance(minecraft)
                foreground.apply(minecraft, switchRenderer = false)
            }
            usingOriginalView = false
        }
    }

    fun close(showWorld: Boolean) {
        val background = originalView
        val wasViewing = isViewing
        isViewing = false
        originalView = null
        wire.disconnect(Component.literal("Control stopped"))
        host.close()
        hitEffects.clear()
        if (background == null && wasViewing && showWorld) {
            minecraft.disconnect(TitleScreen(), false)
            KeyMapping.releaseAll()
            return
        }
        listener.close()
        if (background != null) {
            background.apply(minecraft, switchRenderer = true)
            restoreChunkVisibility(background.level)
            KeyMapping.releaseAll()
            if (showWorld) minecraft.gui.setScreen(null)
        }
    }

    private companion object {
        const val HIT_FALLBACK_DELAY = 125_000_000L
        const val HIT_CONFIRMATION_WINDOW = 550_000_000L
    }

    private fun restoreChunkVisibility(level: ClientLevel) {
        val cache = level.chunkSource
        val loaded = cache.addedLoadedChunks()
        val empty = cache.addedEmptySections()
        // A new occlusion graph needs the whole cache on its first frame.
        loaded.clear()
        empty.clear()
        cache.removedLoadedChunks().clear()
        cache.removedEmptySections().clear()
        val chunks = cache.storage.chunks
        for (index in 0 until chunks.length()) {
            val chunk = chunks.get(index) ?: continue
            val pos = chunk.pos
            if (!cache.hasChunk(pos.x, pos.z)) continue
            loaded.add(pos.pack())
            chunk.sections.forEachIndexed { section, blocks ->
                if (blocks.hasOnlyAir()) {
                    empty.add(SectionPos.asLong(pos.x, chunk.getSectionYFromSectionIndex(section), pos.z))
                }
            }
        }
    }

    private class ClientView(
        val level: ClientLevel,
        val player: LocalPlayer,
        val gameMode: MultiPlayerGameMode?,
        var camera: Entity?,
        var serverRenderDistance: Int,
        val bossEvents: MutableMap<UUID, LerpingBossEvent>,
    ) {
        fun apply(minecraft: Minecraft, switchRenderer: Boolean) {
            minecraft.player = player
            minecraft.gameMode = gameMode
            minecraft.options.setServerRenderDistance(serverRenderDistance)
            minecraft.gui.hud.bossOverlay.events = bossEvents
            if (switchRenderer) {
                minecraft.setLevel(level)
                minecraft.setCameraEntity(camera)
            } else {
                minecraft.level = level
                minecraft.gameRenderer.mainCamera().setEntity(camera ?: player)
            }
        }

        companion object {
            fun capture(minecraft: Minecraft) = ClientView(checkNotNull(minecraft.level), checkNotNull(minecraft.player),
                minecraft.gameMode, minecraft.cameraEntity, serverRenderDistance(minecraft), minecraft.gui.hud.bossOverlay.events)
        }
    }
}

private fun serverRenderDistance(minecraft: Minecraft): Int =
    (minecraft.options as OptionsAccess).controlServerRenderDistance()
