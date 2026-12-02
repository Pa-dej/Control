package me.padej.control

import net.minecraft.client.multiplayer.ClientLevel
import net.minecraft.client.player.LocalPlayer
import net.minecraft.client.player.RemotePlayer
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket
import net.minecraft.util.Mth
import net.minecraft.world.entity.player.Input
import net.minecraft.world.phys.Vec3
import kotlin.math.pow

data class RemotePose(val position: Vec3, val yaw: Float, val pitch: Float, val bodyYaw: Float = yaw)
data class RemoteHandPose(val pitch: Float, val pitchSway: Float, val yawSway: Float)

internal class RemoteMotion(val player: LocalPlayer, val level: ClientLevel) {
    private var latest = readPose()
    // Keep vanilla presentation separate from the immediate pose used for input and server corrections.
    private val visual = PresentationPlayer(player, level).apply { reset(latest) }
    var input = Input.EMPTY
    private var onGround = player.onGround()
    private var horizontalCollision = player.horizontalCollision
    private var hasMovement = false
    private var handFrameTime: Long? = null
    private var handYaw = 0f
    private var handPitch = 0f
    var renderedHands: RemoteHandPose? = null
        private set

    fun receive(packet: ServerboundMovePlayerPacket) {
        val previous = if (hasMovement) latest else readPose()
        val position = Vec3(packet.getX(previous.position.x), packet.getY(previous.position.y), packet.getZ(previous.position.z))
        val yaw = packet.getYRot(previous.yaw)
        val pitch = packet.getXRot(previous.pitch)
        check(position.x.isFinite() && position.y.isFinite() && position.z.isFinite() && yaw.isFinite() && pitch.isFinite())
        if (player.isPassenger) {
            player.yRot = yaw
            player.xRot = pitch
            player.yHeadRot = yaw
            return
        }
        latest = RemotePose(position, yaw, pitch)
        onGround = packet.isOnGround
        horizontalCollision = packet.horizontalCollision()
        if (packet.hasPosition() || packet.hasRotation()) {
            if (!hasMovement) visual.reset(previous)
            hasMovement = true
            visual.moveOrInterpolateTo(position, yaw, pitch)
            if (packet.hasPosition()) player.setPos(position)
            if (packet.hasRotation()) {
                player.yRot = yaw
                player.xRot = pitch
                player.yHeadRot = yaw
            }
        }
        applyCollisionFlags()
    }

    fun tick() {
        if (hasMovement) visual.advance(player.attackAnim > 0f)
    }

    fun walkDistance(): Double = visual.walkDistance

    fun renderPose(partialTicks: Float): RemotePose? =
        if (hasMovement && !player.isPassenger) visual.pose(partialTicks) else null

    fun sampleFrame(partialTicks: Float, now: Long): RemotePose? =
        renderPose(partialTicks)?.also { updateHands(it, now) }

    private fun updateHands(pose: RemotePose, now: Long) {
        val previousFrame = handFrameTime
        if (previousFrame == null) {
            handYaw = pose.yaw
            handPitch = pose.pitch
        } else {
            // Match the vanilla half-step each tick while following the camera's per-frame rotation.
            val blend = (1.0 - 0.5.pow((now - previousFrame) / HAND_SWAY_HALF_LIFE)).toFloat()
            handYaw += Mth.wrapDegrees(pose.yaw - handYaw) * blend
            handPitch = Mth.lerp(blend, handPitch, pose.pitch)
        }
        handFrameTime = now
        renderedHands = RemoteHandPose(pose.pitch, (pose.pitch - handPitch) * 0.1f,
            Mth.wrapDegrees(pose.yaw - handYaw) * 0.1f)
    }

    fun snapToLatest() {
        if (!hasMovement || player.isPassenger) return
        player.snapTo(latest.position, latest.yaw, latest.pitch)
        player.yHeadRot = latest.yaw
        applyCollisionFlags()
        resetHandSway()
    }

    fun resetAfterCorrection() {
        val corrected = readPose()
        if (corrected.position != latest.position) player.walkAnimation.stop()
        latest = corrected
        visual.reset(latest)
        hasMovement = false
        resetHandSway()
    }

    private fun resetHandSway() {
        handFrameTime = null
        renderedHands = null
        player.yBob = player.yRot
        player.yBobO = player.yRot
        player.xBob = player.xRot
        player.xBobO = player.xRot
    }

    private fun readPose() = RemotePose(player.position(), player.yRot, player.xRot)

    private fun applyCollisionFlags() {
        player.setOnGround(onGround)
        if (onGround) player.resetFallDistance()
        player.horizontalCollision = horizontalCollision
    }

    private class PresentationPlayer(player: LocalPlayer, level: ClientLevel) : RemotePlayer(level, player.gameProfile) {
        var walkDistance = 0.0
            private set

        fun reset(pose: RemotePose) {
            interpolation.cancel()
            snapTo(pose.position, pose.yaw, pose.pitch)
            yBodyRot = pose.bodyYaw
            yBodyRotO = yBodyRot
            walkDistance = 0.0
        }

        fun advance(attacking: Boolean) {
            val previousPosition = position()
            setOldPosAndRot()
            yBodyRotO = yBodyRot
            interpolation.interpolate()
            val step = position().subtract(previousPosition)
            walkDistance = step.horizontalDistance()

            // LivingEntity.tick steers the body toward movement and reverses the heading when walking backwards.
            var facing = yBodyRot
            if (step.horizontalDistanceSqr() > 0.0025) {
                facing = Math.toDegrees(Mth.atan2(step.z, step.x)).toFloat() - 90f
                val angle = kotlin.math.abs(Mth.wrapDegrees(yRot) - facing)
                if (angle > 95f && angle < 265f) facing -= 180f
            }
            tickHeadTurn(if (attacking) yRot else facing)
        }

        fun pose(partialTicks: Float) = RemotePose(
            getPosition(partialTicks),
            Mth.rotLerp(partialTicks, yRotO, yRot),
            getXRot(partialTicks),
            Mth.rotLerp(partialTicks, yBodyRotO, yBodyRot),
        )
    }

    private companion object {
        const val HAND_SWAY_HALF_LIFE = 50_000_000.0
    }
}
