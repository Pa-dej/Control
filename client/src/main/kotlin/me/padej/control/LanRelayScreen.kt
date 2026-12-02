package me.padej.control

import net.minecraft.client.gui.GuiGraphicsExtractor
import net.minecraft.client.gui.components.Button
import net.minecraft.client.gui.components.Checkbox
import net.minecraft.client.gui.components.EditBox
import net.minecraft.client.gui.components.Tooltip
import net.minecraft.client.gui.screens.Screen
import net.minecraft.network.chat.Component

internal class LanRelayScreen(private val parent: RelayListScreen) : Screen(Component.translatable("control.lan.title")) {
    private val interfaces = lanInterfaces()
    private var index = interfaces.indexOfFirst { it.address == ControlClient.localLanRelay()?.host }.coerceAtLeast(0)
    private var portText = ControlClient.localLanRelay()?.port?.toString() ?: "0"
    private var passwordText = ""
    private var instant = ControlClient.localLanRelay()?.instant ?: false
    private var invalidSettings = false
    private var notice: String? = null
    private var top = 0
    private var left = 0
    private var panelWidth = 0
    private lateinit var adapter: Button
    private lateinit var port: EditBox
    private lateinit var password: EditBox
    private lateinit var mode: Checkbox
    private lateinit var start: Button
    private lateinit var stop: Button
    private lateinit var copyAddress: Button

    override fun isPauseScreen() = false
    override fun onClose() = minecraft.gui.setScreen(parent)

    override fun init() {
        panelWidth = minOf(width - 20, 320)
        left = (width - panelWidth) / 2
        top = ((height - 212) / 2).coerceAtLeast(4)
        val half = (panelWidth - 4) / 2
        val right = left + half + 4
        adapter = button("control.lan.interface", left, top + 30, panelWidth) {
            index = (index + 1) % interfaces.size
            updateButtons()
        }
        port = addRenderableWidget(EditBox(font, left, top + 63, half, 20, Component.translatable("control.config.port")).apply {
            setMaxLength(5)
            value = portText
            setResponder { portText = it; invalidSettings = false }
        })
        start = button("control.lan.start", right, top + 63, half) {
            val number = portText.trim().toIntOrNull()
            invalidSettings = number == null || !ControlClient.startLanRelay(interfaces[index].address, number, instant, passwordText)
            notice = null
            updateButtons()
        }
        password = addRenderableWidget(MaskedRelayField(font, left, top + 100, panelWidth,
            "control.config.password", 256, passwordText, { false }) { passwordText = it; invalidSettings = false })
        mode = addRenderableWidget(Checkbox.builder(Component.translatable("control.relays.instant"), font)
            .pos(left, top + 125).selected(instant).onValueChange { _, selected -> instant = selected }.build().apply {
                setTooltip(Tooltip.create(Component.translatable("control.relays.instant_hint")))
            })
        copyAddress = button("control.lan.copy_address", left, top + 164, half) {
            ControlClient.localLanRelay()?.let { relay ->
                relay.port?.let { copy("ws://${relay.host}:$it$STANDARD_RELAY_PATH", "control.lan.copied_address") }
            }
        }
        stop = button("control.lan.stop", right, top + 164, half) {
            ControlClient.stopLanRelay()
            notice = null
            updateButtons()
        }
        button("gui.done", left, top + 188, panelWidth) { onClose() }
        updateButtons()
    }

    override fun tick() = updateButtons()

    private fun updateButtons() {
        val relay = ControlClient.localLanRelay()
        val live = relay?.live == true
        val address = interfaces[index]
        adapter.message = if (address.name.isEmpty()) Component.translatable("control.lan.loopback")
            else Component.literal("${address.name} · ${address.address}")
        adapter.active = !live && interfaces.size > 1
        port.setEditable(!live)
        password.setEditable(!live)
        mode.active = !live
        start.active = !live
        stop.active = live
        copyAddress.active = relay?.port != null
    }

    override fun extractRenderState(graphics: GuiGraphicsExtractor, mouseX: Int, mouseY: Int, delta: Float) {
        super.extractRenderState(graphics, mouseX, mouseY, delta)
        graphics.centeredText(font, title, width / 2, top, -1)
        graphics.text(font, Component.translatable("control.lan.interface"), left, top + 18, -1)
        graphics.text(font, Component.translatable("control.lan.port"), left, top + 52, -1)
        graphics.text(font, Component.translatable("control.config.password"), left, top + 89, -1)
        val relay = ControlClient.localLanRelay()
        val status = when {
            invalidSettings -> Component.translatable("control.lan.invalid_settings")
            notice != null -> Component.translatable(checkNotNull(notice))
            relay?.status == "control.lan.running" -> Component.translatable("control.lan.running", "${relay.host}:${relay.port}")
            relay != null -> Component.translatable(relay.status)
            else -> Component.translatable("control.lan.hint")
        }
        graphics.centeredText(font, font.plainSubstrByWidth(status.string, panelWidth), width / 2, top + 148, -1)
    }

    private fun copy(text: String, message: String) {
        minecraft.keyboardHandler.clipboard = text
        notice = message
    }

    private fun button(key: String, x: Int, y: Int, width: Int, action: () -> Unit): Button =
        addRenderableWidget(Button.builder(Component.translatable(key)) { action() }.bounds(x, y, width, 20).build())
}
