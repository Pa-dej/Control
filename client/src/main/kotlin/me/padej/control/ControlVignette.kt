package me.padej.control

import com.mojang.blaze3d.PrimitiveTopology
import com.mojang.blaze3d.pipeline.BlendFunction
import com.mojang.blaze3d.pipeline.ColorTargetState
import com.mojang.blaze3d.pipeline.RenderPipeline
import com.mojang.blaze3d.vertex.DefaultVertexFormat
import com.mojang.blaze3d.vertex.VertexConsumer
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry
import net.fabricmc.fabric.api.client.rendering.v1.hud.VanillaHudElements
import net.minecraft.client.Minecraft
import net.minecraft.client.gui.GuiGraphicsExtractor
import net.minecraft.client.gui.navigation.ScreenRectangle
import net.minecraft.client.gui.render.TextureSetup
import net.minecraft.client.player.LocalPlayer
import net.minecraft.client.renderer.BindGroupLayouts
import net.minecraft.client.renderer.RenderPipelines
import net.minecraft.client.renderer.state.gui.GuiElementRenderState
import net.minecraft.resources.Identifier
import net.minecraft.util.ARGB
import org.joml.Matrix3x2f
import java.util.Optional
import java.util.UUID
import kotlin.math.roundToInt

internal object ControlVignette {
    data class Appearance(val sessionId: UUID, val snapshot: Long, val controllerId: UUID)

    private val elementId = Identifier.fromNamespaceAndPath("control", "control_vignette")
    private val renderPipeline = RenderPipelines.register(RenderPipeline.builder()
        .withLocation(Identifier.fromNamespaceAndPath("control", "pipeline/control_vignette"))
        .withVertexShader(Identifier.withDefaultNamespace("core/position_tex_color"))
        .withFragmentShader(Identifier.fromNamespaceAndPath("control", "core/control_vignette"))
        .withBindGroupLayout(BindGroupLayouts.DYNAMIC_TRANSFORMS)
        .withBindGroupLayout(BindGroupLayouts.PROJECTION)
        .withBindGroupLayout(BindGroupLayouts.GLOBALS)
        .withVertexBinding(0, DefaultVertexFormat.POSITION_TEX_COLOR)
        .withPrimitiveTopology(PrimitiveTopology.QUADS)
        .withColorTargetState(ColorTargetState(BlendFunction.TRANSLUCENT_PREMULTIPLIED_ALPHA))
        .withDepthStencilState(Optional.empty())
        .withCull(false)
        .build())

    private const val ENTER_NANOS = 250_000_000L
    private const val EXIT_NANOS = 180_000_000L
    private var appearance: Appearance? = null
    private var fadeFrom = 0f
    private var fadeStarted = 0L
    private var waveStarted = 0L
    private var tint = -1
    private var currentAppearance: () -> Appearance? = { null }

    fun register(appearanceSupplier: () -> Appearance?) {
        currentAppearance = appearanceSupplier
        HudElementRegistry.attachElementAfter(VanillaHudElements.MISC_OVERLAYS, elementId) { graphics, _ ->
            if (Minecraft.getInstance().gui.screen() == null) render(graphics)
        }
    }

    @JvmStatic
    fun renderOnScreen(graphics: GuiGraphicsExtractor) {
        if (render(graphics)) graphics.nextStratum()
    }

    private fun render(graphics: GuiGraphicsExtractor): Boolean {
        val minecraft = Minecraft.getInstance()
        val player = minecraft.player
        if (player == null) {
            appearance = null
            fadeFrom = 0f
            return false
        }
        if (minecraft.gui.hud.isHidden || graphics.guiWidth() <= 0 || graphics.guiHeight() <= 0) return false
        val next = currentAppearance()
        val now = System.nanoTime()
        if (next != appearance) {
            // A new activation may arrive before the HUD has rendered the inactive state.
            fadeFrom = if (next != null && appearance != null) 0f else opacityAt(now)
            fadeStarted = now
            appearance = next
            if (next != null && fadeFrom == 0f) waveStarted = now
        }
        if (next != null) tint = markerColor(player, next.controllerId)
        val opacity = opacityAt(now)
        if (opacity <= 0f) return false

        val time = ((now - waveStarted) / 1_000_000_000.0).toFloat()
        val motion = (minecraft.options.screenEffectScale().get().coerceIn(0.0, 1.0) * 255).roundToInt()
        graphics.guiRenderState.addGuiElement(ShaderQuad(Matrix3x2f(graphics.pose()), graphics.guiWidth(),
            graphics.guiHeight(), time, opacity, ARGB.color(motion, tint)))
        return true
    }

    private fun markerColor(player: LocalPlayer, id: UUID): Int {
        var color: Int? = null
        player.connection.waypointManager.forEachWaypoint(player) { waypoint ->
            if (waypoint.id().left().orElse(null) == id) color = waypoint.icon().color.orElse(null)
        }
        return color ?: ARGB.setBrightness(ARGB.color(255, id.hashCode()), 0.9f)
    }

    private fun opacityAt(now: Long): Float {
        val entering = appearance != null
        val target = if (entering) 1f else 0f
        val duration = if (entering) ENTER_NANOS else EXIT_NANOS
        val progress = ((now - fadeStarted).toDouble() / duration).toFloat()
        if (progress >= 1f || fadeFrom == target) return target
        if (progress <= 0f) return fadeFrom
        // Invert the x axis of cubic-bezier(0.23, 1, 0.32, 1) to sample its opacity.
        var low = 0f
        var high = 1f
        repeat(12) {
            val t = (low + high) * 0.5f
            val rest = 1f - t
            val x = t * (3f * rest * (rest * 0.23f + t * 0.32f) + t * t)
            if (x < progress) low = t else high = t
        }
        val rest = 1f - (low + high) * 0.5f
        return fadeFrom + (target - fadeFrom) * (1f - rest * rest * rest)
    }

    private class ShaderQuad(
        private val pose: Matrix3x2f,
        private val width: Int,
        private val height: Int,
        private val time: Float,
        private val opacity: Float,
        private val color: Int,
    ) : GuiElementRenderState {
        private val screenBounds = ScreenRectangle(0, 0, width, height).transformMaxBounds(pose)

        override fun pipeline() = renderPipeline
        override fun textureSetup() = TextureSetup.noTexture()
        override fun scissorArea(): ScreenRectangle? = null
        override fun bounds() = screenBounds

        override fun buildVertices(vertices: VertexConsumer) {
            vertex(vertices, 0f, 0f)
            vertex(vertices, 0f, height.toFloat())
            vertex(vertices, width.toFloat(), height.toFloat())
            vertex(vertices, width.toFloat(), 0f)
        }

        private fun vertex(vertices: VertexConsumer, x: Float, y: Float) {
            // The fragment shader derives coordinates from the framebuffer and uses UV0 for time and fade.
            vertices.addVertexWith2DPose(pose, x, y).setUv(time, opacity).setColor(color)
        }
    }
}
