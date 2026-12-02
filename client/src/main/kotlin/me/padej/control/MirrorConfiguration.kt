package me.padej.control

import io.netty.buffer.ByteBufUtil
import io.netty.buffer.Unpooled
import net.minecraft.client.multiplayer.ClientPacketListener
import net.minecraft.client.multiplayer.ClientRegistryLayer
import net.minecraft.core.Registry
import net.minecraft.core.RegistryAccess
import net.minecraft.core.RegistrySynchronization
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.nbt.NbtOps
import net.minecraft.network.protocol.Packet
import net.minecraft.network.protocol.common.ClientboundUpdateTagsPacket
import net.minecraft.network.protocol.configuration.ClientConfigurationPacketListener
import net.minecraft.network.protocol.configuration.ClientboundFinishConfigurationPacket
import net.minecraft.network.protocol.configuration.ClientboundRegistryDataPacket
import net.minecraft.network.protocol.configuration.ClientboundUpdateEnabledFeaturesPacket
import net.minecraft.network.protocol.configuration.ConfigurationProtocols
import net.minecraft.resources.RegistryOps
import net.minecraft.resources.RegistryDataLoader
import net.minecraft.resources.ResourceKey
import net.minecraft.server.RegistryLayer
import net.minecraft.server.packs.resources.ResourceProvider
import net.minecraft.tags.TagNetworkSerialization
import net.minecraft.tags.TagLoader
import net.minecraft.util.Util
import net.minecraft.world.flag.FeatureFlags
import net.minecraft.world.flag.FeatureFlagSet

internal class MirrorConfiguration(private val hasBackgroundWorld: Boolean) {
    private val elements = LinkedHashMap<ResourceKey<out Registry<*>>, List<RegistrySynchronization.PackedRegistryEntry>>()
    private val tags = LinkedHashMap<ResourceKey<out Registry<*>>, TagNetworkSerialization.NetworkPayload>()
    private var features: FeatureFlagSet? = null

    fun receive(payload: ByteArray): Boolean {
        val buf = Unpooled.wrappedBuffer(payload)
        val packet = try {
            codec.decode(buf).also { check(!buf.isReadable) { "Trailing Minecraft configuration data" } }
        } finally {
            buf.release()
        }
        when (packet) {
            is ClientboundRegistryDataPacket -> elements.merge(packet.registry(), packet.entries(), List<RegistrySynchronization.PackedRegistryEntry>::plus)
            is ClientboundUpdateTagsPacket -> tags.putAll(packet.tags)
            is ClientboundUpdateEnabledFeaturesPacket -> features = FeatureFlags.REGISTRY.fromNames(packet.features())
            is ClientboundFinishConfigurationPacket -> return true
            else -> error("Unsupported mirror configuration packet")
        }
        return false
    }

    fun registries(): RegistryAccess.Frozen {
        val layers = ClientRegistryLayer.createRegistryAccess()
        val static = layers.getAccessForLoading(ClientRegistryLayer.REMOTE)
        // Dynamic entries may reference the target's static tags while decoding.
        // Resolve those tags without overwriting the background world's global tags.
        val pendingTags = static.registries().mapMulti<Registry.PendingTags<*>> { entry, pending ->
            tags[entry.key()]?.let { pending.accept(prepareTags(entry.value(), it)) }
        }.toList()
        val networked = elements.mapValues { (key, entries) ->
            RegistryDataLoader.NetworkedRegistryData(entries, tags[key] ?: TagNetworkSerialization.NetworkPayload.EMPTY)
        }
        val remote = RegistryDataLoader.load(networked, ResourceProvider.EMPTY,
            TagLoader.buildUpdatedLookups(static, pendingTags), RegistryDataLoader.SYNCHRONIZED_REGISTRIES,
            Util.backgroundExecutor()).join()
        if (!hasBackgroundWorld) pendingTags.forEach { it.apply() }
        val registries = layers.replaceFrom(ClientRegistryLayer.REMOTE, remote).compositeAccess()
        // A client still on the title screen has not bound the default item components.
        // Match vanilla's configuration step and keep shared definitions intact in a background world.
        BuiltInRegistries.DATA_COMPONENT_INITIALIZERS.build(registries).forEach {
            if (!hasBackgroundWorld || RegistrySynchronization.isNetworkable(it.key())) it.apply()
        }
        return registries
    }

    private fun <T : Any> prepareTags(registry: Registry<T>, payload: TagNetworkSerialization.NetworkPayload) =
        registry.prepareTagReload(payload.resolve(registry))

    fun enabledFeatures() = checkNotNull(features) { "Missing Minecraft feature flags" }

    companion object {
        private val codec = ConfigurationProtocols.CLIENTBOUND.codec()

        fun send(source: ClientPacketListener, send: (ByteArray) -> Unit) {
            fun packet(packet: Packet<in ClientConfigurationPacketListener>) {
                val buf = Unpooled.buffer(256, MAX_WIRE_SIZE - WIRE_HEADER_SIZE)
                try {
                    codec.encode(buf, packet)
                    send(ByteBufUtil.getBytes(buf))
                } finally {
                    buf.release()
                }
            }

            val registries = source.registryAccess()
            val layers = RegistryLayer.createRegistryAccess().replaceFrom(RegistryLayer.WORLDGEN,
                RegistryAccess.ImmutableRegistryAccess(
                    registries.registries().filter { RegistrySynchronization.isNetworkable(it.key()) }).freeze())
            RegistrySynchronization.packRegistries(RegistryOps.create(NbtOps.INSTANCE, registries), registries,
                emptySet()) { key, entries -> packet(ClientboundRegistryDataPacket(key, entries)) }
            packet(ClientboundUpdateTagsPacket(TagNetworkSerialization.serializeTagsToNetwork(layers)))
            packet(ClientboundUpdateEnabledFeaturesPacket(FeatureFlags.REGISTRY.toNames(source.enabledFeatures())))
            packet(ClientboundFinishConfigurationPacket.INSTANCE)
        }
    }
}
