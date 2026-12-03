package me.padej.control

import net.minecraft.client.NarratorStatus
import net.minecraft.client.Options
import net.minecraft.client.gui.GuiGraphicsExtractor
import net.minecraft.client.gui.Font
import net.minecraft.client.gui.components.Button
import net.minecraft.client.gui.components.Checkbox
import net.minecraft.client.gui.components.EditBox
import net.minecraft.client.gui.components.Tooltip
import net.minecraft.client.gui.screens.ConfirmScreen
import net.minecraft.client.gui.screens.Screen
import net.minecraft.client.input.PreeditEvent
import net.minecraft.network.chat.Component
import net.minecraft.network.chat.MutableComponent
import net.minecraft.network.chat.Style
import net.minecraft.util.FormattedCharSequence
import java.util.UUID

internal data class ControlPeer(val id: UUID, val name: String)

internal data class ControlScreenState(
    val status: Component,
    val sessionPing: Component?,
    val players: List<ControlPeer>,
    val canInvite: Boolean,
    val incoming: Boolean,
    val canStop: Boolean,
    val connectingToRelay: Boolean,
)

internal enum class RelayConnectionPhase { IDLE, CONNECTING, CONFIRMATION, CONNECTED, FAILED }

internal data class RelayConnectionStatus(val phase: RelayConnectionPhase, val message: Component)

private val relayActivityFrames = listOf("oOo", "ooO", "Ooo")
private const val RELAY_ACTIVITY_FRAME_NANOS = 200_000_000L
private const val CONNECTED_RELAY_COLOR = 0x9fdf9f

private fun relayButtonLabel(key: String, connecting: Boolean, options: Options): Component {
    val label = Component.translatable(key)
    if (connecting && options.screenEffectScale().get() > 0.0 && options.narrator().get() == NarratorStatus.OFF) {
        val frame = Math.floorMod(System.nanoTime() / RELAY_ACTIVITY_FRAME_NANOS, relayActivityFrames.size)
        label.append(" ").append(relayActivityFrames[frame])
    }
    return label
}

internal class ControlScreen(private val parent: Screen?) : Screen(Component.translatable("control.screen.title")) {
    private var filter = ""
    private var page = 0
    private var panelWidth = 0
    private var panelX = 0
    private var status: Component = Component.empty()
    private var sessionPing: Component? = null
    private val playerButtons = ArrayList<Button>()
    private var visiblePlayers = emptyList<ControlPeer>()
    private lateinit var previous: Button
    private lateinit var next: Button
    private lateinit var accept: Button
    private lateinit var decline: Button
    private lateinit var stop: Button
    private lateinit var relays: Button

    override fun isPauseScreen() = false

    override fun onClose() = minecraft.gui.setScreen(parent)

    override fun init() {
        panelWidth = minOf(width - 20, 320)
        panelX = (width - panelWidth) / 2
        playerButtons.clear()
        val search = EditBox(font, panelX, 54, panelWidth, 20, Component.translatable("control.screen.search"))
        search.value = filter
        search.setHint(Component.translatable("control.screen.search"))
        search.setResponder {
            filter = it
            page = 0
            updateButtons()
        }
        addRenderableWidget(search)

        val count = ((height - 155) / 22).coerceIn(1, 7)
        repeat(count) { index ->
            playerButtons += button(Component.empty(), panelX, 80 + 22 * index, panelWidth) {
                visiblePlayers.getOrNull(index)?.let(ControlClient::invite)
                updateButtons()
            }
        }
        val navigationY = 81 + 22 * count
        previous = button(Component.literal("<"), panelX, navigationY, 36) {
            page--
            updateButtons()
        }
        next = button(Component.literal(">"), panelX + panelWidth - 36, navigationY, 36) {
            page++
            updateButtons()
        }
        val actionY = navigationY + 25
        val actionWidth = (panelWidth - 8) / 3
        accept = button(Component.translatable("control.screen.accept"), panelX, actionY, actionWidth) {
            if (ControlClient.answer(true)) minecraft.gui.setScreen(null)
        }
        decline = button(Component.translatable("control.screen.decline"), panelX + actionWidth + 4,
            actionY, actionWidth) { ControlClient.answer(false) }
        stop = button(Component.translatable("control.screen.stop"), panelX + (actionWidth + 4) * 2,
            actionY, actionWidth) { ControlClient.stopFromScreen() }
        val half = (panelWidth - 4) / 2
        relays = button(Component.translatable("control.relays.title"), panelX, actionY + 24, half) {
            minecraft.gui.setScreen(RelayListScreen(this))
        }
        button(Component.translatable("gui.done"), panelX + half + 4, actionY + 24, half) { onClose() }
        updateButtons()
    }

    override fun tick() = updateButtons()

    private fun updateButtons() {
        val state = ControlClient.screenState()
        status = state.status
        sessionPing = state.sessionPing
        val players = state.players.filter { it.name.contains(filter.trim(), ignoreCase = true) }
        val count = playerButtons.size
        val lastPage = ((players.size - 1) / count).coerceAtLeast(0)
        page = page.coerceIn(0, lastPage)
        visiblePlayers = players.drop(page * count).take(count)
        playerButtons.forEachIndexed { index, button ->
            val player = visiblePlayers.getOrNull(index)
            button.visible = player != null
            button.active = player != null && state.canInvite
            if (player != null) {
                val name = if (state.players.count { it.name.equals(player.name, ignoreCase = true) } > 1) {
                    "${player.name} (${player.id.toString().take(8)})"
                } else player.name
                button.message = Component.translatable("control.screen.invite", name)
            }
        }
        previous.visible = lastPage > 0
        next.visible = lastPage > 0
        previous.active = page > 0
        next.active = page < lastPage
        accept.active = state.incoming
        decline.active = state.incoming
        stop.active = state.canStop
        relays.message = relayButtonLabel("control.relays.title", state.connectingToRelay, minecraft.options)
    }

    override fun extractRenderState(graphics: GuiGraphicsExtractor, mouseX: Int, mouseY: Int, delta: Float) {
        super.extractRenderState(graphics, mouseX, mouseY, delta)
        graphics.centeredText(font, title, width / 2, 19, -1)
        val ping = sessionPing
        graphics.centeredText(font, font.plainSubstrByWidth(status.string, panelWidth), width / 2,
            if (ping == null) 36 else 33, 0xffd0d0d0.toInt())
        if (ping != null) graphics.centeredText(font, ping, width / 2, 43, 0xffd0d0d0.toInt())
    }

    private fun button(label: Component, x: Int, y: Int, width: Int, action: () -> Unit): Button =
        addRenderableWidget(Button.builder(label) { action() }.bounds(x, y, width, 20).build())
}

private fun RelayEntry.displayName(): Component = when {
    name.isNotEmpty() -> Component.literal(name)
    id == DEFAULT_RELAY -> Component.translatable("control.relays.default")
    else -> Component.literal(url.rawAuthority)
}

internal class RelayListScreen(private val parent: ControlScreen) : Screen(Component.translatable("control.relays.title")) {
    private var selection = ControlClient.activeRelay()
    private var page = 0
    private var listLeft = 0
    private var listWidth = 0
    private var rows = emptyList<Button>()
    private lateinit var previous: Button
    private lateinit var next: Button
    private lateinit var connect: Button
    private lateinit var edit: Button
    private lateinit var delete: Button
    private var error = false
    private var connection = RelayConnectionStatus(RelayConnectionPhase.IDLE, Component.empty())

    override fun isPauseScreen() = false
    override fun onClose() = minecraft.gui.setScreen(parent)

    override fun init() {
        listWidth = minOf(width - 20, 320)
        listLeft = (width - listWidth) / 2
        val rowTop = 55
        val count = ((height - 156) / 24).coerceIn(1, 8)
        rows = List(count) { index ->
            button("", listLeft, rowTop + index * 24, listWidth) {
                val selected = ControlClient.savedRelays().getOrNull(page * count + index) ?: return@button
                selection = selected.id
                error = false
                updateButtons()
            }
        }
        val navY = rowTop + 1 + count * 24
        previous = button("<", listLeft, navY, 36) { page--; updateButtons() }
        next = button(">", listLeft + listWidth - 36, navY, 36) { page++; updateButtons() }
        val half = (listWidth - 4) / 2
        val third = (listWidth - 8) / 3
        val y = navY + 25
        connect = button("control.relays.connect", listLeft, y, half) {
            val id = selection ?: return@button
            error = !ControlClient.selectRelay(id)
            updateButtons()
        }
        button("control.relays.add", listLeft + half + 4, y, half) {
            minecraft.gui.setScreen(ControlSettingsScreen(this, null))
        }
        edit = button("control.relays.edit", listLeft, y + 24, third) {
            val selected = selectedRelay() ?: return@button
            minecraft.gui.setScreen(ControlSettingsScreen(this, selected))
        }
        delete = button("control.relays.delete", listLeft + third + 4, y + 24, third) {
            val selected = selectedRelay() ?: return@button
            minecraft.gui.setScreen(ConfirmScreen({ confirmed ->
                if (confirmed) {
                    error = !ControlClient.deleteRelay(selected.id)
                    if (!error) selection = null
                }
                minecraft.gui.setScreen(this)
            }, Component.translatable("control.relays.delete_title"), selected.displayName()))
        }
        button("gui.done", listLeft + 2 * (third + 4), y + 24, third) { onClose() }
        button("control.lan.title", listLeft, y + 48, listWidth) {
            minecraft.gui.setScreen(LanRelayScreen(this))
        }
        updateButtons()
    }

    override fun tick() = updateButtons()

    private fun updateButtons() {
        val relays = ControlClient.savedRelays()
        val active = ControlClient.activeRelay()
        val connected = ControlClient.relayConnectionStatus(active).phase == RelayConnectionPhase.CONNECTED
        val ping = ControlClient.relayPingMillis()
        val lastPage = ((relays.size - 1) / rows.size).coerceAtLeast(0)
        page = page.coerceIn(0, lastPage)
        rows.forEachIndexed { index, row ->
            val relay = relays.getOrNull(page * rows.size + index)
            row.visible = relay != null
            if (relay != null) {
                val name = relay.displayName()
                row.message = when {
                    connected && relay.id == active -> {
                        val label = if (ping == null) Component.translatable("control.relays.active_connected", name)
                            else Component.translatable("control.relays.active_connected_ping", name, ping)
                        label.withColor(CONNECTED_RELAY_COLOR)
                    }
                    relay.id == selection -> Component.translatable("control.relays.active", name).withColor(0x9dd9ff)
                    else -> name
                }
            }
        }
        previous.active = page > 0
        next.active = page < lastPage
        val selected = selectedRelay()
        val selectionStatus = ControlClient.relayConnectionStatus(selected?.id)
        val outcome = when {
            error -> RelayConnectionStatus(RelayConnectionPhase.FAILED, Component.translatable("control.config.invalid"))
            relays.isEmpty() -> RelayConnectionStatus(RelayConnectionPhase.IDLE, Component.translatable("control.relays.empty"))
            else -> selectionStatus
        }
        if (connection != outcome) {
            connection = outcome
            connect.setTooltip(if (connection.phase == RelayConnectionPhase.FAILED) Tooltip.create(connection.message) else null)
        }
        val buttonKey = when (connection.phase) {
            RelayConnectionPhase.IDLE, RelayConnectionPhase.CONFIRMATION -> "control.relays.connect"
            RelayConnectionPhase.CONNECTING -> "control.relays.connecting"
            RelayConnectionPhase.CONNECTED -> "control.relays.connected"
            RelayConnectionPhase.FAILED -> "control.relays.retry"
        }
        connect.message = relayButtonLabel(buttonKey, connection.phase == RelayConnectionPhase.CONNECTING, minecraft.options)
        connect.active = selected != null && (connection.phase == RelayConnectionPhase.IDLE ||
            connection.phase == RelayConnectionPhase.FAILED)
        edit.active = selected != null
        delete.active = selected != null
    }

    private fun selectedRelay() = ControlClient.savedRelays().firstOrNull { it.id == selection }

    override fun extractRenderState(graphics: GuiGraphicsExtractor, mouseX: Int, mouseY: Int, delta: Float) {
        super.extractRenderState(graphics, mouseX, mouseY, delta)
        graphics.centeredText(font, title, width / 2, 17, -1)
        val color = when (connection.phase) {
            RelayConnectionPhase.CONNECTED -> 0xff000000.toInt() or CONNECTED_RELAY_COLOR
            RelayConnectionPhase.FAILED -> 0xffff8379.toInt()
            else -> 0xffd0d0d0.toInt()
        }
        font.split(connection.message, listWidth).take(2).forEachIndexed { index, line ->
            graphics.centeredText(font, line, width / 2, 32 + index * 10, color)
        }
    }

    private fun button(label: String, x: Int, y: Int, width: Int, action: () -> Unit): Button {
        val text = if ('.' in label) Component.translatable(label) else Component.literal(label)
        return addRenderableWidget(Button.builder(text) { action() }.bounds(x, y, width, 20).build())
    }
}

internal class ControlSettingsScreen(private val parent: RelayListScreen, private val entry: RelayEntry?) :
    Screen(Component.translatable(if (entry == null) "control.relays.add" else "control.relays.edit")) {
    private var name = entry?.name.orEmpty()
    private var host = entry?.host.orEmpty()
    private var portText = entry?.port?.toString().orEmpty()
    private var reveal = false
    private var error = false
    private var left = 0
    private var panelWidth = 0
    private var top = 0

    override fun isPauseScreen() = false

    override fun init() {
        panelWidth = minOf(width - 20, 320)
        left = (width - panelWidth) / 2
        top = ((height - 146) / 2).coerceAtLeast(4)
        val nameField = addRenderableWidget(EditBox(font, left, top + 27, panelWidth, 20,
            Component.translatable("control.relays.name")).apply {
            setMaxLength(40)
            value = name
            setResponder { name = it; error = false }
        })
        val hostWidth = panelWidth - PORT_WIDTH - 6
        addRenderableWidget(MaskedRelayField(font, left, top + 61, hostWidth, "control.config.host", 2048, host,
            { reveal }) { host = it; error = false })
        addRenderableWidget(MaskedRelayField(font, left + hostWidth + 6, top + 61, PORT_WIDTH, "control.config.port", 5,
            portText, { reveal }) { portText = it; error = false })
        addRenderableWidget(Checkbox.builder(Component.translatable("control.config.reveal"), font)
            .pos(left, top + 86).selected(reveal).onValueChange { _, selected -> reveal = selected }.build())
        val half = (panelWidth - 4) / 2
        addRenderableWidget(Button.builder(Component.translatable("control.config.save")) {
            val port = portText.trim().toIntOrNull()
            error = (portText.isNotBlank() && port == null) || !ControlClient.saveRelay(entry?.id, name, host, port)
            if (!error) onClose()
        }.bounds(left, top + 124, half, 20).build())
        addRenderableWidget(Button.builder(Component.translatable("gui.cancel")) { onClose() }
            .bounds(left + half + 4, top + 124, half, 20).build())
        setInitialFocus(nameField)
    }

    override fun onClose() = minecraft.gui.setScreen(parent)

    override fun extractRenderState(graphics: GuiGraphicsExtractor, mouseX: Int, mouseY: Int, delta: Float) {
        super.extractRenderState(graphics, mouseX, mouseY, delta)
        graphics.centeredText(font, title, width / 2, top, -1)
        val labelColor = 0xffd0d0d0.toInt()
        graphics.text(font, Component.translatable("control.relays.name"), left, top + 16, labelColor)
        graphics.text(font, Component.translatable("control.config.host"), left, top + 50, labelColor)
        graphics.text(font, Component.translatable("control.config.port"), left + panelWidth - PORT_WIDTH, top + 50, labelColor)
        if (error) {
            val message = Component.translatable("control.config.invalid")
            graphics.text(font, font.plainSubstrByWidth(message.string, panelWidth), left, top + 110, 0xffff8379.toInt())
        }
    }

    private companion object {
        const val PORT_WIDTH = 64
    }
}

internal class MaskedRelayField(
    font: Font, x: Int, y: Int, width: Int, label: String, length: Int, initial: String,
    private val revealed: () -> Boolean, changed: (String) -> Unit,
) : EditBox(font, x, y, width, 20, Component.translatable(label)) {
    init {
        setMaxLength(length)
        value = initial
        addFormatter { text, _ ->
            FormattedCharSequence.forward(if (revealed()) text else "*".repeat(text.length), Style.EMPTY)
        }
        setResponder(changed)
    }

    override fun createNarrationMessage(): MutableComponent =
        if (revealed()) super.createNarrationMessage() else message.copy()

    override fun preeditUpdated(event: PreeditEvent?): Boolean =
        if (revealed()) super.preeditUpdated(event) else canConsumeInput()

    override fun extractWidgetRenderState(graphics: GuiGraphicsExtractor, mouseX: Int, mouseY: Int, delta: Float) {
        if (!revealed()) graphics.enableScissor(x, y, x + width, y + height)
        try {
            super.extractWidgetRenderState(graphics, mouseX, mouseY, delta)
        } finally {
            if (!revealed()) graphics.disableScissor()
        }
    }
}
