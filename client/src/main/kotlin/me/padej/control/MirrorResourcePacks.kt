package me.padej.control

import net.minecraft.client.Minecraft
import net.minecraft.client.gui.screens.ConfirmScreen
import net.minecraft.network.chat.Component
import net.minecraft.network.protocol.common.ClientboundResourcePackPushPacket
import java.net.URI
import java.util.UUID

internal class MirrorResourcePacks(private val minecraft: Minecraft) {
    private data class Entry(val packet: ClientboundResourcePackPushPacket, var localId: UUID? = null, var asked: Boolean = false)

    private val entries = LinkedHashMap<UUID, Entry>()
    private var prompt: ConfirmScreen? = null

    fun replace(packs: Collection<ClientboundResourcePackPushPacket>) {
        val current = packs.associateBy { it.id() }
        entries.keys.toList().filter { it !in current }.forEach(::pop)
        packs.forEach(::push)
    }

    fun push(packet: ClientboundResourcePackPushPacket) {
        val previous = entries[packet.id()]
        if (previous?.packet == packet) return
        pop(packet.id())
        entries[packet.id()] = Entry(packet)
    }

    fun pop(id: UUID?) {
        if (id == null) {
            entries.keys.toList().forEach(::pop)
        } else {
            entries.remove(id)?.localId?.let(minecraft.downloadedPackSource::popPack)
        }
    }

    fun tick() {
        if (minecraft.gui.screen() != null || minecraft.gui.overlay() != null) return
        val entry = entries.values.firstOrNull { !it.asked } ?: return
        entry.asked = true
        val pack = entry.packet
        val uri = runCatching { URI(pack.url()) }.getOrNull() ?: return
        if (uri.host == null || uri.userInfo != null || uri.scheme?.lowercase() !in setOf("http", "https")) return
        val url = runCatching { uri.toURL() }.getOrNull() ?: return
        val title = Component.translatable("control.pack.title")
        val message = Component.translatable("control.pack.prompt", uri.host)
        pack.prompt().ifPresent { message.append("\n\n").append(it) }
        prompt = ConfirmScreen({ accepted ->
            if (minecraft.gui.screen() === prompt) minecraft.gui.setScreen(null)
            prompt = null
            if (accepted && entries[pack.id()] === entry) {
                val localId = UUID(localPrefix, UUID.randomUUID().leastSignificantBits)
                entry.localId = localId
                minecraft.downloadedPackSource.pushPack(localId, url, pack.hash())
            }
        }, title, message)
        minecraft.gui.setScreen(prompt)
    }

    fun close() {
        if (prompt != null && minecraft.gui.screen() === prompt) minecraft.gui.setScreen(null)
        prompt = null
        pop(null)
    }

    companion object {
        // The global download manager can emit feedback after the mirror has closed.
        private val localPrefix = UUID.randomUUID().mostSignificantBits

        fun owns(id: UUID): Boolean = id.mostSignificantBits == localPrefix
    }
}
