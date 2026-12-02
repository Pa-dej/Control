package me.padej.control

import net.minecraft.client.gui.GuiGraphicsExtractor
import net.minecraft.client.gui.components.Button
import net.minecraft.client.gui.components.Checkbox
import net.minecraft.client.gui.screens.Screen
import net.minecraft.network.chat.Component

internal abstract class RelayAdmissionScreen(private val parent: Screen?, title: String) :
    Screen(Component.translatable(title)) {
    override fun isPauseScreen() = false

    fun dismiss() {
        if (minecraft.gui.screen() === this) minecraft.gui.setScreen(parent)
    }

    protected fun button(key: String, x: Int, y: Int, width: Int, action: () -> Unit): Button =
        addRenderableWidget(Button.builder(Component.translatable(key)) { action() }.bounds(x, y, width, 20).build())
}

internal class RelayWarningScreen(
    parent: Screen?, private val proceed: () -> Unit, private val cancel: () -> Unit,
) : RelayAdmissionScreen(parent, "control.admission.instant_title") {
    private var panelWidth = 0

    override fun init() {
        panelWidth = minOf(width - 20, 320)
        val half = (panelWidth - 4) / 2
        val left = (width - panelWidth) / 2
        val y = height / 2 + 24
        button("control.admission.continue", left, y, half) { dismiss(); proceed() }
        button("gui.cancel", left + half + 4, y, half, ::onClose)
    }

    override fun onClose() {
        dismiss()
        cancel()
    }

    override fun extractRenderState(graphics: GuiGraphicsExtractor, mouseX: Int, mouseY: Int, delta: Float) {
        super.extractRenderState(graphics, mouseX, mouseY, delta)
        val top = height / 2 - 48
        graphics.centeredText(font, title, width / 2, top, -1)
        font.split(Component.translatable("control.admission.instant_body"), panelWidth).forEachIndexed { index, line ->
            graphics.centeredText(font, line, width / 2, top + 20 + index * 10, -1)
        }
    }
}

internal class RelayPasswordScreen(
    parent: Screen?, private val invalid: Boolean, private val submit: (String, Boolean) -> Unit,
    private val cancel: () -> Unit,
) : RelayAdmissionScreen(parent, "control.admission.password_title") {
    private var password = ""
    private var shown = false
    private var remember = false
    private var tried = false
    private var panelWidth = 0

    override fun init() {
        panelWidth = minOf(width - 20, 320)
        val half = (panelWidth - 4) / 2
        val left = (width - panelWidth) / 2
        val right = left + half + 4
        val top = height / 2 - 55
        val field = addRenderableWidget(MaskedRelayField(font, left, top + 31, panelWidth,
            "control.admission.password_title", 256, password, { shown }) { password = it; tried = true })
        setInitialFocus(field)
        addRenderableWidget(Checkbox.builder(Component.translatable("control.admission.show"), font)
            .pos(left, top + 57).selected(shown).onValueChange { _, value -> shown = value }.build())
        addRenderableWidget(Checkbox.builder(Component.translatable("control.admission.remember"), font)
            .pos(right, top + 57).selected(remember).onValueChange { _, value -> remember = value }.build())
        button("control.admission.continue", left, top + 83, half) {
            if (password.isEmpty() || !relayPasswordValid(password)) {
                tried = true
                return@button
            }
            dismiss()
            submit(password, remember)
        }
        button("gui.cancel", right, top + 83, half, ::onClose)
    }

    override fun onClose() {
        dismiss()
        cancel()
    }

    override fun extractRenderState(graphics: GuiGraphicsExtractor, mouseX: Int, mouseY: Int, delta: Float) {
        super.extractRenderState(graphics, mouseX, mouseY, delta)
        val top = height / 2 - 55
        graphics.centeredText(font, title, width / 2, top, -1)
        val error = when {
            invalid && !tried -> "control.admission.password_invalid"
            tried && (password.isEmpty() || !relayPasswordValid(password)) -> "control.admission.password_required"
            else -> null
        }
        if (error != null) graphics.centeredText(font, Component.translatable(error), width / 2, top + 15, 0xffff8379.toInt())
    }
}
