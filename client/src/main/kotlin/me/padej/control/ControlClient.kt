package me.padej.control

import com.mojang.blaze3d.platform.InputConstants
import com.mojang.brigadier.arguments.StringArgumentType
import com.google.gson.JsonObject
import com.google.gson.JsonArray
import com.mojang.authlib.GameProfile
import net.fabricmc.api.ClientModInitializer
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback
import net.fabricmc.fabric.api.client.command.v2.ClientCommands.argument
import net.fabricmc.fabric.api.client.command.v2.ClientCommands.literal
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking
import net.fabricmc.fabric.impl.networking.client.ClientNetworkingImpl
import net.fabricmc.loader.api.FabricLoader
import net.minecraft.client.Minecraft
import net.minecraft.client.KeyMapping
import net.minecraft.client.gui.screens.options.controls.KeyBindsScreen
import net.minecraft.client.input.KeyEvent
import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.core.particles.ParticleOptions
import net.minecraft.client.multiplayer.ClientPacketListener
import net.minecraft.client.multiplayer.prediction.BlockStatePredictionHandler
import net.minecraft.client.player.LocalPlayer
import net.minecraft.network.Connection
import net.minecraft.network.SkipPacketDecoderException
import net.minecraft.network.SkipPacketEncoderException
import net.minecraft.network.chat.Component
import net.minecraft.network.chat.LastSeenMessages
import net.minecraft.network.protocol.Packet
import net.minecraft.network.protocol.common.ServerboundClientInformationPacket
import net.minecraft.network.protocol.common.ClientboundShowDialogPacket
import net.minecraft.network.protocol.common.ClientboundKeepAlivePacket
import net.minecraft.network.protocol.common.ClientboundPingPacket
import net.minecraft.network.protocol.common.ClientboundResourcePackPushPacket
import net.minecraft.network.protocol.common.ClientboundResourcePackPopPacket
import net.minecraft.network.protocol.common.ServerboundCustomPayloadPacket
import net.minecraft.network.protocol.common.ServerboundKeepAlivePacket
import net.minecraft.network.protocol.common.ServerboundPongPacket
import net.minecraft.network.protocol.common.ServerboundResourcePackPacket
import net.minecraft.network.protocol.game.*
import net.minecraft.resources.Identifier
import net.minecraft.util.Mth
import net.minecraft.world.entity.Entity
import net.minecraft.world.entity.HumanoidArm
import net.minecraft.world.entity.PositionMoveRotation
import net.minecraft.world.entity.Relative
import net.minecraft.world.entity.player.Input
import net.minecraft.world.entity.player.Inventory
import net.minecraft.world.entity.player.PlayerModelPart
import net.minecraft.world.entity.vehicle.boat.AbstractBoat
import net.minecraft.world.level.ChunkPos
import me.padej.control.mixin.ClientLevelAccess
import org.lwjgl.glfw.GLFW
import org.slf4j.LoggerFactory
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.StandardOpenOption.APPEND
import java.nio.file.StandardOpenOption.CREATE
import java.time.Instant
import java.util.BitSet
import java.util.EnumSet
import java.util.UUID
import java.util.WeakHashMap
import java.util.concurrent.CompletableFuture

private const val RELAY_TOKEN_REJECTED = "Control authentication failed for this Minecraft profile."
private const val MAX_PENDING_MOVEMENT_PACKETS = 256
private const val MAX_PENDING_MOVEMENT_BYTES = 4 * MAX_WIRE_SIZE
private const val MAX_PENDING_SERVER_PINGS = 256
private const val SERVER_PING_TIMEOUT = 10_000_000_000L
private const val MOVEMENT_TICK_NANOS = 50_000_000L
private const val MAX_TICK_SCHEDULING_DELAY = 35_000_000L
private const val MAX_INPUT_QUEUE_AGE = 750_000_000L
private const val RESPAWN_RETRY_NANOS = 1_000_000_000L
private const val SESSION_PROBE_INTERVAL = 500_000_000L
private const val SESSION_LINK_STALL = 1_500_000_000L
private const val SESSION_RECOVERY_TIMEOUT = 30_000_000_000L

object ControlClient : ClientModInitializer {
    private val logger = LoggerFactory.getLogger("control")
    private val minecraft get() = Minecraft.getInstance()
    private val relayProfile get() = minecraft.user.let { GameProfile(it.profileId, it.name) }
    private val config by lazy { ControlConfig(FabricLoader.getInstance().configDir.resolve("control.properties")) }
    private val logoutLog by lazy {
        val loader = FabricLoader.getInstance()
        loader.gameDir.resolve("logs/logouts.log").takeIf { "--debug" in loader.getLaunchArguments(true) }
    }
    private var loggedLogoutId: UUID? = null
    private var appliedConfig: RelayConfig? = null
    private var nextConfigCheck = 0L
    private var relayNotice: Component? = null
    private var connectionFailure: Component? = null
    private lateinit var stopKey: KeyMapping
    private lateinit var openKey: KeyMapping
    private var openScreenRequested = false
    private var sneakPresses = 0
    private var firstSneakPress = 0L
    private var socket: RelaySocket? = null
    private var discovery: CompletableFuture<RelayInfo>? = null
    private var relayInfo: RelayInfo? = null
    private var admissionScreen: RelayAdmissionScreen? = null
    private var admissionCancelled = false
    private var approvedForConnection = false
    private var relayLogin: RelayLogin? = null
    private val rejectedRelayTokens = HashSet<String>()
    private val instantRelay get() = relayInfo?.instant == true
    private var lanRelay: LanRelay? = null
    private var original: ClientPacketListener? = null
    private var worldSnapshot = WorldSnapshot()
    private val serverPacks = WeakHashMap<Connection, LinkedHashMap<UUID, ClientboundResourcePackPushPacket>>()
    private var authenticated = false
    private var announcedAvailability = false
    private val availablePlayers = LinkedHashMap<UUID, ControlPeer>()
    private var retryAt = 0L
    private var pending: Request? = null
    private var sendingInvite = false
    @Volatile private var session: Session? = null
    private var modChannels = ModChannels()
    private var sendingRemote = false
    private var dispatchingTargetPacket = false
    private var replayingMining = false
    private var previewingMining = false
    private var delegatedCommand = false
    // Vanilla uses -1 as the sentinel for an inactive suggestion request.
    private var nextSuggestionId = -2

    private data class Request(val id: UUID, val incoming: Boolean, val peer: String, var approved: Boolean = false)
    private data class RelayLogin(val token: String, val password: String, val rememberPassword: Boolean)

    private data class LogoutCause(val source: String, val reason: String, val detail: String? = null,
                                   val failure: Throwable? = null, val closeStatus: Int? = null)

    private enum class EndReason(val wire: String) {
        STOPPED("Control stopped"),
        MINECRAFT_CLOSED("Minecraft connection closed"),
        MIRROR_CLOSED("Mirror connection closed"),
        MINECRAFT_CHANGED("Minecraft connection changed"),
        WORLD_LOAD_TIMEOUT("Minecraft world loading timed out"),
        TELEPORT_TIMEOUT("Teleport synchronization timed out"),
        TARGET_DIED("The controlled player died"),
        TARGET_WORLD_CHANGED("The controlled player's world changed"),
        CONFIG_CHANGED("Control configuration changed"),
        CLIENT_ERROR("Minecraft client error"),
        ORIGINAL_WORLD("The original Minecraft world needs your attention"),
        TARGET_LEFT("The controlled player left their Minecraft world"),
        SESSION_TIMEOUT("Session timed out"),
        REQUEST_DECLINED("Request declined"),
        PEER_QUEUE_FULL("Peer queue is full");

        fun message() = Component.translatable("control.session.${name.lowercase()}")
    }

    private class Session(
        val id: UUID,
        val peer: String,
        val targetConnection: Connection? = null,
        val controllerId: UUID? = null,
    ) {
        var targetPackets: MinecraftPackets? = null
        var motion: RemoteMotion? = null
        var appearance: PlayerAppearance? = null
        var mirror: Mirror? = null
        var nextMirror: Mirror? = null
        var bootstrap: Bootstrap? = null
        val packets get() = checkNotNull(targetPackets ?: (nextMirror ?: mirror)?.packets) { "Mirror is still configuring" }
        val targetLevel get() = motion?.level
        @Volatile var active = false
        var snapshot = 0L
        var transitionAt: Long? = null
        var snapshotEnded = false
        var readySent = false
        var awaitingRespawn = false
        var lastRespawnRequestAt: Long? = null
        var tx = 0L
        var rx = 0L
        var teleport: MirrorTeleport? = null
        var remoteTickEnds = false
        var nextRemoteTickAt: Long? = null
        var lastRemoteTickAt = 0L
        var networkPauseAt: Long? = null
        var peerTrafficResumed = false
        val pendingMovement = ArrayList<Packet<*>>()
        var pendingMovementBytes = 0
        val predictions = LinkedHashMap<Int, Int>()
        val pendingChunks = LinkedHashSet<ChunkPos>()
        var suggestions: Pair<Int, Int>? = null
        val mining = MiningFeedback()
        val packs = if (targetConnection == null) MirrorResourcePacks(minecraft) else null
        val snapshotPacks = LinkedHashMap<UUID, ClientboundResourcePackPushPacket>()
        var pingId = 0L
        var lastProbeReplyId = 0L
        val sentProbes = LinkedHashMap<Long, Long>()
        var pingSentAt = 0L
        var pingReceivedAt = 0L
        var sessionPing: Long? = null
        var remoteServerPings = false
        var nextServerPing = 0
        val serverPings = ArrayDeque<ServerPing>()

        fun clearPendingMovement() {
            pendingMovement.clear()
            pendingMovementBytes = 0
        }
    }

    private class ServerPing(val ticket: Int, val reply: ServerboundPongPacket, val queuedAt: Long) {
        val corrections = ArrayList<Packet<*>>()
    }

    private class MirrorTeleport(val id: Int, val startedAt: Long) {
        private var acknowledged = false

        fun receivedResponse(packet: Packet<*>): Boolean = when (packet) {
            is ServerboundAcceptTeleportationPacket -> {
                if (packet.id == id) acknowledged = true
                false
            }
            is ServerboundMovePlayerPacket.PosRot -> acknowledged && !packet.isOnGround && !packet.horizontalCollision()
            else -> false
        }
    }

    private class Bootstrap(val profile: GameProfile, val channels: List<Identifier>, hasBackgroundWorld: Boolean) {
        val configuration = MirrorConfiguration(hasBackgroundWorld)
    }

    private class MiningFeedback {
        var pos: BlockPos? = null
        var face = Direction.DOWN
        var isHeld = false
        var serverProgress = false

        fun update(packet: ServerboundPlayerActionPacket) {
            when (packet.action) {
                ServerboundPlayerActionPacket.Action.START_DESTROY_BLOCK -> {
                    pos = packet.pos
                    face = packet.direction
                    isHeld = true
                    serverProgress = false
                }
                ServerboundPlayerActionPacket.Action.ABORT_DESTROY_BLOCK,
                ServerboundPlayerActionPacket.Action.STOP_DESTROY_BLOCK -> isHeld = false
                else -> Unit
            }
        }

        fun reset() {
            pos = null
            isHeld = false
            serverProgress = false
        }
    }

    override fun onInitializeClient() {
        config.reload(null)
        val category = KeyMapping.Category.register(Identifier.fromNamespaceAndPath("control", "bindings"))
        openKey = KeyMappingHelper.registerKeyMapping(KeyMapping("key.control.open", InputConstants.KEY_F7, category))
        stopKey = KeyMappingHelper.registerKeyMapping(KeyMapping("key.control.stop", InputConstants.KEY_F8, category))
        ClientCommandRegistrationCallback.EVENT.register { dispatcher, _ ->
            dispatcher.register(literal("control").requires { it.attended() }
                .executes { openScreenRequested = true; 1 }
                .then(literal("apply").requires { it.attended() }.executes { answer(true); 1 })
                .then(literal("deny").requires { it.attended() }.executes { answer(false); 1 })
                .then(literal("stop").requires { it.attended() }.executes { stop(source = "stop_command"); 1 })
                .then(argument("player", StringArgumentType.word()).requires { it.attended() }.executes {
                    invite(StringArgumentType.getString(it, "player")); 1
                }))
        }
        ClientTickEvents.END_CLIENT_TICK.register { tick() }
        ClientLifecycleEvents.CLIENT_STOPPING.register {
            recordLogout(LogoutCause("minecraft_shutdown", "Minecraft closed"))
            lanRelay?.stop()
        }
        ControlVignette.register {
            session?.takeIf { it.active && it.motion != null }?.let { current ->
                current.controllerId?.let { ControlVignette.Appearance(current.id, current.snapshot, it) }
            }
        }
    }

    private fun tick() {
        val now = System.nanoTime()
        if (openScreenRequested) {
            openScreenRequested = false
            openControlScreen()
        }
        val current = minecraft.connection
        val running = session
        val mirror = running?.mirror
        if (mirror != null) {
            val background = mirror.original
            if (background != null && !background.connection.isConnected) {
                stop(EndReason.MINECRAFT_CLOSED, showWorld = false)
                if (minecraft.connection === background) background.connection.handleDisconnection()
                return
            }
            if (mirror.isViewing && current !== mirror.listener) {
                stop(EndReason.MIRROR_CLOSED)
                return
            }
            if (mirror.isViewing) safely { mirror.tickOriginal() }
            if (session === running && mirror.isViewing) mirror.showUnconfirmedHits(now)
            if (session === running && running.active && mirror.isViewing) {
                running.packs?.tick()
                safely { tickMirrorLink(running, now) }
            }
            if (session === running && running.snapshotEnded && !running.readySent && mirror.listener.hasClientLoaded() &&
                minecraft.gui.screen() !is net.minecraft.client.gui.screens.LevelLoadingScreen
            ) {
                running.readySent = true
                send("ready", "id" to running.id, "snapshot" to running.snapshot)
            }
        } else if (current !== original) {
            val reconfiguring = running?.targetConnection?.let {
                running.transitionAt != null && it.isConnected && (current == null || current.connection === it)
            } == true
            if (!reconfiguring && (running != null || pending?.incoming == true)) {
                stop(EndReason.MINECRAFT_CHANGED, showWorld = false)
            }
            original = current
            nextSuggestionId = -2
            if (current == null && !reconfiguring) worldSnapshot = WorldSnapshot()
        }

        if (session === running && running?.targetConnection != null) {
            safely { tickTarget(running, now) }
        }
        if (session === running && running?.networkPauseAt?.let { now - it >= SESSION_RECOVERY_TIMEOUT } == true) {
            stop(EndReason.SESSION_TIMEOUT, source = "network_recovery", debugDetail = "The mirror did not reload after a network stall")
        }

        lanRelay?.checkStartup()
        refreshConfig(now)
        if (admissionScreen?.let { minecraft.gui.screen() !== it } == true) cancelAdmission()
        if (authenticated) announceAvailability(session?.let { it.targetConnection != null } ?: canReceiveControl())
        if (socket == null && now >= retryAt) connect(now)
    }

    private fun tickMirrorLink(current: Session, now: Long) {
        if (!current.awaitingRespawn && current.lastProbeReplyId > 0L && current.networkPauseAt == null &&
            now - current.pingReceivedAt >= SESSION_LINK_STALL) {
            current.sessionPing = null
            pauseForNetwork(current, now, "No reply to the session probe")
        }
        if (now - current.pingSentAt >= SESSION_PROBE_INTERVAL) {
            current.pingSentAt = now
            if (current.sentProbes.size == 8) current.sentProbes.remove(current.sentProbes.keys.first())
            val id = ++current.pingId
            current.sentProbes[id] = now
            // Probes continue during a pause so the target can see when traffic resumes.
            outgoing(current, ServerboundKeepAlivePacket(id), false)
        }
    }

    private fun tickTarget(current: Session, now: Long) {
        if (current.targetConnection?.isConnected != true) {
            stop(EndReason.MINECRAFT_CLOSED)
            return
        }
        val transitionAt = current.transitionAt
        if (transitionAt != null) {
            if ((current.networkPauseAt == null || current.peerTrafficResumed) && canReceiveControl()) {
                sendSnapshot(current, checkNotNull(original))
            } else if (now - transitionAt > 40_000_000_000L) {
                stop(EndReason.WORLD_LOAD_TIMEOUT)
            }
            return
        }
        if (minecraft.level !== current.targetLevel || minecraft.player == null) {
            stop(EndReason.TARGET_WORLD_CHANGED)
            return
        }
        if (minecraft.player?.isAlive == false) awaitTargetRespawn(current, checkNotNull(original))
        if (current.awaitingRespawn) {
            sendSnapshotChunks(current)
            return
        }
        if (current.active && now - current.lastRemoteTickAt >= SESSION_LINK_STALL) {
            recoverTargetLink(current, now, "No input ticks received from the viewer")
            return
        }
        if (current.teleport?.let { now - it.startedAt > 10_000_000_000L } == true) {
            stop(EndReason.TELEPORT_TIMEOUT)
            return
        }
        if (current.serverPings.firstOrNull()?.let { now - it.queuedAt > SERVER_PING_TIMEOUT } == true) {
            stop(EndReason.SESSION_TIMEOUT)
            return
        }
        tickMining(current)
        sendSnapshotChunks(current)
    }

    @JvmStatic
    fun drainRelay() {
        val relay = socket ?: return
        if (relay.isClosed) {
            val rejected = relayLogin?.takeIf { !authenticated && relay.closeReason == RELAY_TOKEN_REJECTED }
            socket = null
            relayLogin = null
            if (rejected != null && recoverRelayLogin(rejected)) return

            val failureKey = if (authenticated) "control.relays.connection_lost" else "control.relays.connection_failed"
            connectionFailure = Component.translatable(failureKey, relayFailureDetail(relay.closeReason))
            authenticated = false
            availablePlayers.clear()
            retryAt = if (rejected != null) Long.MAX_VALUE else System.nanoTime() + 5_000_000_000L
            relayNotice = null
            logger.info("{}", relay.closeReason)
            finish(relayFailureDetail(relay.closeReason), LogoutCause("relay_socket", relay.closeReason,
                failure = relay.closeFailure, closeStatus = relay.closeStatus))
            if (relay.closeStatus == INVALID_PASSWORD_CLOSE && relayInfo?.passwordRequired == true) {
                if (appliedConfig?.password?.isNotEmpty() == true) saveAdmission(password = "")
                promptPassword(invalid = true)
            }
            return
        }
        val deadline = System.nanoTime() + 4_000_000L
        repeat(256) {
            if (relay !== socket || relay.isClosed) return
            safely {
                val nextTickAt = session?.takeIf { it.active }?.nextRemoteTickAt
                when (val message = relay.next(nextTickAt == null || System.nanoTime() >= nextTickAt) ?: return) {
                    is RelaySocket.Incoming.Control -> receive(message.message)
                    is RelaySocket.Incoming.Minecraft -> receive(message)
                }
            }
            if (System.nanoTime() >= deadline) return
        }
    }

    private fun connect(now: Long) {
        if (!minecraft.isGameLoadFinished || discovery != null || admissionScreen != null || admissionCancelled) return
        val settings = appliedConfig?.takeIf { it.profileId == relayProfile.id() && it.token != null } ?: return
        retryAt = now + 5_000_000_000L
        val check = RelaySocket.discover(settings.url)
        discovery = check
        check.whenComplete { info, error ->
            minecraft.execute {
                if (discovery !== check) return@execute
                discovery = null
                if (error != null) {
                    val detail = relayNetworkFailure(error)
                    val notice = Component.translatable("control.admission.discovery_failed", relayFailureDetail(detail))
                    if (connectionFailure != notice) logger.info("Relay discovery failed: {}", detail)
                    connectionFailure = notice
                    return@execute
                }
                relayInfo = info
                if (info.instant && !settings.instantApproved && !approvedForConnection) {
                    val screen = RelayWarningScreen(minecraft.gui.screen(), {
                        admissionScreen = null
                        approvedForConnection = true
                        connectionFailure = null
                        saveAdmission(approveInstant = true)
                        continueAdmission()
                    }, ::cancelAdmission)
                    admissionScreen = screen
                    minecraft.gui.setScreen(screen)
                } else {
                    continueAdmission()
                }
            }
        }
    }

    private fun cancelAdmission() {
        admissionScreen = null
        admissionCancelled = true
    }

    private fun continueAdmission() {
        val info = relayInfo ?: return
        val password = appliedConfig?.password.orEmpty()
        if (info.passwordRequired && password.isEmpty()) promptPassword()
        else openRelay(if (info.passwordRequired) password else "")
    }

    private fun promptPassword(invalid: Boolean = false) {
        val screen = RelayPasswordScreen(minecraft.gui.screen(), invalid, { password, remember ->
            admissionScreen = null
            connectionFailure = null
            openRelay(password, rememberPassword = remember)
        }, ::cancelAdmission)
        admissionScreen = screen
        minecraft.gui.setScreen(screen)
    }

    private fun saveAdmission(approveInstant: Boolean = false, password: String? = null, verifiedToken: String? = null) {
        val settings = appliedConfig ?: return
        runCatching {
            if (config.saveAdmission(settings, relayProfile, approveInstant, password, verifiedToken)) {
                appliedConfig = config.settings
            }
        }.onFailure { logger.warn("Could not save relay connection preferences", it) }
    }

    private fun recoverRelayLogin(rejected: RelayLogin): Boolean {
        rejectedRelayTokens.add(rejected.token)
        val settings = appliedConfig ?: return false
        val alternatives = runCatching { config.recoveryTokens(settings) }
            .onFailure { logger.warn("Could not load saved relay credentials", it) }.getOrNull() ?: return false
        val next = alternatives.firstOrNull { it !in rejectedRelayTokens } ?: return false
        connectionFailure = null
        return openRelay(rejected.password, rejected.rememberPassword, next)
    }

    private fun openRelay(password: String, rememberPassword: Boolean = false, replacementToken: String? = null): Boolean {
        val profile = relayProfile
        val settings = appliedConfig?.takeIf { it.profileId == profile.id() } ?: return false
        val token = replacementToken ?: settings.token ?: return false
        relayNotice = null
        try {
            val relay = RelaySocket()
            socket = relay
            relayLogin = RelayLogin(token, password, rememberPassword)
            val hello = controlMessage("hello", "version" to RELAY_VERSION, "player" to profile.id(),
                "name" to profile.name(), "token" to token, "instant" to instantRelay)
            if (password.isNotEmpty()) hello.addProperty("password", password)
            relay.open(settings.url, hello)
        } catch (error: Exception) {
            socket?.close("Relay connection failed: ${relayNetworkFailure(error)}")
            logger.warn("Invalid Control configuration: {}", error.javaClass.simpleName)
        }
        return socket != null
    }

    private fun canReceiveControl(): Boolean =
        original?.takeIf { it === minecraft.connection }?.hasClientLoaded() == true &&
            minecraft.level != null && minecraft.gameMode != null &&
            minecraft.player?.let { it.isAlive && !it.isSleeping && it.containerMenu === it.inventoryMenu } == true

    private fun announceAvailability(available: Boolean) {
        if (available != announcedAvailability) {
            announcedAvailability = available
            send("presence", "available" to available)
        }
    }

    private fun refreshConfig(now: Long, force: Boolean = false) {
        if (!force && now < nextConfigCheck) return
        nextConfigCheck = now + 750_000_000L
        config.reload(relayProfile)
        val settings = lanRelay?.settings(config.modNamespaces) ?: config.settings
        if (appliedConfig == settings) return
        val previousProbe = discovery
        discovery = null
        previousProbe?.cancel(true)
        admissionScreen?.dismiss()
        admissionScreen = null
        admissionCancelled = false
        approvedForConnection = false
        relayLogin = null
        rejectedRelayTokens.clear()
        relayInfo = null
        appliedConfig = settings
        modChannels = ModChannels(settings?.modNamespaces.orEmpty())
        if (session != null || pending != null) stop(EndReason.CONFIG_CHANGED)
        socket?.close()
        socket = null
        authenticated = false
        availablePlayers.clear()
        sendingInvite = false
        relayNotice = null
        connectionFailure = null
        retryAt = 0L
    }

    private inline fun safely(action: () -> Unit) {
        try {
            action()
        } catch (error: Exception) {
            logger.warn("Control session failed", error)
            if (session != null || pending != null) {
                stop(EndReason.CLIENT_ERROR, detail = error.message ?: error.javaClass.simpleName, failure = error)
            }
            else socket?.close()
        }
    }

    internal fun invite(name: String) {
        if (!authenticated) return notify("Relay unavailable. Check config/control.properties.")
        if (name.equals(relayProfile.name(), ignoreCase = true)) return notify("Choose another player to control.")
        val matches = availablePlayers.values.filter { it.name.equals(name, ignoreCase = true) }
        val peer = matches.singleOrNull() ?: return notify(if (matches.isEmpty()) {
            "Player $name is unavailable for control."
        } else "Choose the player on the Control screen.")
        invite(peer)
    }

    internal fun invite(peer: ControlPeer) {
        if (!authenticated) return notify("Relay unavailable. Check config/control.properties.")
        if (pending != null || session != null || sendingInvite) return notify("A Control request or session is already open.")
        sendingInvite = true
        relayNotice = null
        send("invite", "target" to peer.id)
    }

    internal fun answer(accept: Boolean): Boolean {
        val request = pending?.takeIf { it.incoming && !instantRelay }
        if (request == null) {
            notify("No incoming request awaiting confirmation.")
            return false
        }
        if (accept && !canReceiveControl()) {
            notify("Load a Minecraft world before accepting control.")
            return false
        }
        request.approved = accept
        send("answer", "id" to request.id, "accept" to accept)
        return true
    }

    private fun send(type: String, vararg fields: Pair<String, Any>) {
        socket?.send(controlMessage(type, *fields))
    }

    private fun receive(message: JsonObject) {
        fun id() = UUID.fromString(message.get("id").asString)
        val type = message.get("type").asString
        if (!authenticated && type != "hello" && type != "error") return
        when (type) {
            "hello" -> {
                val info = relayInfo ?: return
                val instant = message.get("instant")?.asBoolean ?: false
                if (message.get("version").asInt != RELAY_VERSION || instant != info.instant) {
                    socket?.close("Control relay version or mode does not match")
                    return
                }
                authenticated = true
                announcedAvailability = false
                relayNotice = null
                connectionFailure = null
                relayLogin?.let { login ->
                    saveAdmission(password = login.password.takeIf { login.rememberPassword }, verifiedToken = login.token)
                }
                relayLogin = null
                rejectedRelayTokens.clear()
            }
            "presence" -> {
                val player = UUID.fromString(message.get("player").asString)
                if (message.get("available").asBoolean) {
                    availablePlayers[player] = ControlPeer(player, message.get("name").asString)
                } else availablePlayers.remove(player)
            }
            "request" -> {
                if (pending != null || session != null) return
                val peer = message.get("from").asString
                pending = Request(id(), true, peer)
                if (!instantRelay) notify("$peer requests control. Open Control to accept or decline.")
            }
            "requested" -> {
                if (!sendingInvite || pending != null || session != null) return
                sendingInvite = false
                val peer = message.get("target").asString
                pending = Request(id(), false, peer)
                notify("Request sent to $peer.")
            }
            "starting" -> start(id(), message.get("role").asString, message.get("peer").asString,
                message.get("peer_id")?.asString?.let(UUID::fromString))
            "snapshot_profile" -> session?.takeIf { it.id == id() && it.targetConnection == null }?.let {
                val snapshot = message.get("snapshot")?.asLong ?: 0L
                check(snapshot > it.snapshot || snapshot == 0L && it.bootstrap == null && it.mirror == null &&
                    it.nextMirror == null) { "Duplicate mirror profile" }
                it.snapshot = snapshot
                it.active = false
                it.awaitingRespawn = false
                it.snapshotEnded = false
                it.readySent = false
                it.mining.reset()
                it.nextMirror?.close(showWorld = false)
                it.nextMirror = null
                KeyMapping.releaseAll()
                val profile = GameProfile(UUID.fromString(message.get("profile").asString), message.get("name").asString)
                val channels = message.getAsJsonArray("channels").mapNotNull { channel ->
                    Identifier.tryParse(channel.asString)?.takeIf(modChannels::allows)
                }
                it.bootstrap = Bootstrap(profile, channels, original != null)
                it.snapshotPacks.clear()
                it.sessionPing = null
                it.sentProbes.clear()
            }
            "snapshot_end" -> session?.takeIf { it.id == id() && it.mirror != null &&
                it.snapshot == (message.get("snapshot")?.asLong ?: 0L) }?.let {
                it.snapshotEnded = true
                it.packs?.replace(it.snapshotPacks.values)
                it.snapshotPacks.clear()
            }
            "started" -> session?.takeIf { it.id == id() && it.transitionAt == null &&
                it.snapshot == (message.get("snapshot")?.asLong ?: 0L) }?.let {
                it.active = true
                val now = System.nanoTime()
                it.lastRemoteTickAt = now
                it.pingReceivedAt = now
                if (it.networkPauseAt != null) {
                    it.networkPauseAt = null
                    minecraft.gui.chatListener().handleSystemMessage(Component.translatable("control.session.network_resumed"), false)
                }
                sneakPresses = 0
                if (it.snapshot == 0L) notify("Control active. Use /control stop or the Stop Control key to end the session.")
                logger.info("Control session {} active ({})", it.id, if (it.mirror == null) "target" else "controller")
            }
            "ended" -> if (session?.id == id() || pending?.id == id()) {
                val reason = message.get("reason").asString
                finish(EndReason.entries.firstOrNull { it.wire == reason }?.message() ?: Component.literal(reason),
                    LogoutCause("relay_session", reason))
            }
            "error" -> {
                if (pending == null && session == null) sendingInvite = false
                val reason = message.get("message").asString
                if (!authenticated && reason == RELAY_TOKEN_REJECTED && relayLogin != null) {
                    socket?.close(RELAY_TOKEN_REJECTED)
                    return
                }
                relayNotice = Component.literal(reason)
                notify(reason)
            }
        }
    }

    private fun start(id: UUID, role: String, peer: String, peerId: UUID?) {
        val request = pending?.takeIf { it.id == id } ?: return
        check(request.peer == peer) { "Control request peer changed" }
        when (role) {
            "target" -> {
                check(request.incoming)
                check(request.approved || instantRelay &&
                    (appliedConfig?.instantApproved == true || approvedForConnection)) { "Control was not accepted" }
                check(canReceiveControl()) { "The controlled player must be in a loaded world" }
                val source = checkNotNull(original)
                val current = Session(id, peer, source.connection, controllerId = peerId)
                session = current
                notify("Preparing Control for $peer.")
                sendSnapshot(current, source)
            }
            "controller" -> {
                check(!request.incoming)
                session = Session(id, peer)
                notify("Loading $peer's world.")
            }
            else -> error("Unexpected Control role")
        }
        pending = null
        sendingInvite = false
    }

    private fun sendSnapshot(current: Session, source: ClientPacketListener) {
        val player = checkNotNull(minecraft.player)
        if (current.transitionAt != null) {
            current.snapshot++
            current.transitionAt = null
        }
        current.awaitingRespawn = false
        current.lastRespawnRequestAt = null
        current.motion = RemoteMotion(player, checkNotNull(minecraft.level))
        current.targetPackets = MinecraftPackets(source.registryAccess()) { player.hasInfiniteMaterials() }
        current.appearance?.let { applyAppearance(current, it) }
        val profile = source.localGameProfile
        val channels = JsonArray()
        ClientNetworkingImpl.getAddon(source).sendableChannels.toTypedArray()
            .filter(modChannels::allows).forEach { channels.add(it.toString()) }
        socket?.send(controlMessage("snapshot_profile", "id" to current.id, "snapshot" to current.snapshot,
            "profile" to profile.id(), "name" to profile.name()).apply { add("channels", channels) })
        MirrorConfiguration.send(source) { payload ->
            socket?.send(current.id, ++current.tx, CONFIGURATION_FRAME, payload)
        }
        current.pendingChunks.addAll(worldSnapshot.send(minecraft) { outgoing(current, it, true) })
        serverPacks[source.connection]?.values?.forEach { outgoing(current, it, true) }
        send("snapshot_end", "id" to current.id, "snapshot" to current.snapshot)
    }

    private fun outgoing(session: Session, packet: Packet<*>, toViewer: Boolean) {
        val payload = try {
            session.packets.encode(packet, toViewer)
        } catch (_: SkipPacketEncoderException) {
            return
        } catch (error: Exception) {
            if (!skipCustomPayload(packet, error)) throw error
            return
        }
        socket?.send(session.id, ++session.tx, PLAY_FRAME, payload)
    }

    private fun sendSnapshotChunks(current: Session) {
        val relay = socket ?: return
        val cache = checkNotNull(current.targetLevel).chunkSource
        repeat(8) {
            if (!relay.canQueueSnapshotChunk()) return
            val pos = current.pendingChunks.firstOrNull() ?: return
            current.pendingChunks.remove(pos)
            val chunk = cache.getChunk(pos.x, pos.z, false) ?: return@repeat
            outgoing(current, ClientboundLevelChunkWithLightPacket(chunk, cache.lightEngine, null, null), true)
        }
    }

    private fun receive(message: RelaySocket.Incoming.Minecraft) {
        val current = session ?: return
        val buffer = ByteBuffer.wrap(message.packet)
        if (UUID(buffer.long, buffer.long) != current.id) return
        val sequence = buffer.long
        check(sequence == ++current.rx) { "Missing Control packet (expected ${current.rx}, received $sequence)" }
        val kind = buffer.get()
        if (current.targetConnection != null && !current.active) {
            current.networkPauseAt?.let { if (message.receivedAt - it > 0L) current.peerTrafficResumed = true }
            return
        }
        val queueAge = System.nanoTime() - message.receivedAt
        if (current.targetConnection != null && !current.awaitingRespawn && queueAge > MAX_INPUT_QUEUE_AGE) {
            recoverTargetLink(current, System.nanoTime(), "Control input waited ${queueAge / 1_000_000L} ms in the receive queue")
            return
        }
        val payload = ByteArray(buffer.remaining()).also { buffer.get(it) }
        if (kind == CONFIGURATION_FRAME) {
            val bootstrap = checkNotNull(current.bootstrap) { "Unexpected Minecraft configuration packet" }
            if (bootstrap.configuration.receive(payload)) {
                current.nextMirror = Mirror(minecraft, original, bootstrap.profile, bootstrap.configuration.registries(),
                    bootstrap.configuration.enabledFeatures(), bootstrap.channels)
                current.bootstrap = null
            }
            return
        }
        check(kind == PLAY_FRAME) { "Unknown Minecraft packet kind" }
        val toViewer = current.targetConnection == null
        val packet = try {
            current.packets.decode(payload, toViewer) ?: return
        } catch (_: SkipPacketDecoderException) {
            // The target may have changed game mode before this creative action arrived.
            return
        }
        try {
            if (toViewer) {
                if (packet is ClientboundKeepAlivePacket) {
                    val sentAt = current.sentProbes.remove(packet.id)
                    if (current.active && sentAt != null && packet.id > current.lastProbeReplyId) {
                        current.lastProbeReplyId = packet.id
                        current.pingReceivedAt = System.nanoTime()
                        current.sessionPing = current.pingReceivedAt - sentAt
                    }
                    return
                }
                if (packet is ClientboundPingPacket) {
                    if (current.active) checkNotNull(current.mirror).receive(packet)
                    return
                }
                if (!canMirror(packet, modChannels)) return
                val next = current.nextMirror
                if (next != null) {
                    check(packet is ClientboundLoginPacket) { "Missing mirror login" }
                    next.receive(packet, current.mirror)
                    current.mirror = next
                    current.nextMirror = null
                } else when (packet) {
                    is ClientboundResourcePackPushPacket -> if (current.snapshotEnded) current.packs?.push(packet)
                        else current.snapshotPacks[packet.id()] = packet
                    is ClientboundResourcePackPopPacket -> {
                        val id = packet.id().orElse(null)
                        if (current.snapshotEnded) current.packs?.pop(id)
                        else if (id == null) current.snapshotPacks.clear() else current.snapshotPacks.remove(id)
                    }
                    else -> {
                        if (isPlayerDeath(packet, minecraft.player)) {
                            current.awaitingRespawn = true
                            KeyMapping.releaseAll()
                        }
                        checkNotNull(current.mirror).receive(packet)
                    }
                }
            } else if (packet is ServerboundKeepAlivePacket) {
                current.remoteServerPings = true
                outgoing(current, ClientboundKeepAlivePacket(packet.id), true)
            } else if (packet is ServerboundPongPacket) {
                if (current.remoteServerPings) {
                    val waiting = current.serverPings.firstOrNull()
                    if (waiting?.ticket == packet.id) sendServerPingReply(current, checkNotNull(original))
                } else {
                    // Older viewers use these two packet types for their relay probe.
                    outgoing(current, ClientboundPingPacket(packet.id), true)
                }
            } else if (packet.isRespawnRequest()) {
                if (current.awaitingRespawn && acceptRespawnRequest(current)) {
                    sendToTarget(checkNotNull(original), packet)
                }
            } else if (!current.awaitingRespawn && canControl(packet, modChannels)) {
                receiveRemote(current, packet, payload.size)
            }
        } catch (error: Exception) {
            if (!skipCustomPayload(packet, error)) throw error
        }
    }

    private fun skipCustomPayload(packet: Packet<*>, error: Exception): Boolean {
        val payload = packet.customPayload() ?: return false
        logger.warn("Skipping Minecraft custom payload {}", payload.type().id(), error)
        return true
    }

    private fun applyAppearance(current: Session, appearance: PlayerAppearance) {
        val player = checkNotNull(current.motion).player
        current.appearance = appearance
        appearance.applyTo(player)
        sendToTarget(player.connection, ServerboundClientInformationPacket(appearance.applyTo(minecraft.options.buildPlayerInformation())))
    }

    private fun receiveRemote(current: Session, packet: Packet<*>, size: Int) {
        if (packet is ServerboundClientTickEndPacket) {
            current.lastRemoteTickAt = System.nanoTime()
            current.remoteTickEnds = true
            if (current.teleport != null) return
            val listener = checkNotNull(minecraft.connection)
            try {
                for (queued in current.pendingMovement) {
                    try {
                        applyRemote(current, queued)
                    } catch (error: Exception) {
                        if (!skipCustomPayload(queued, error)) throw error
                    }
                }
            } finally {
                current.clearPendingMovement()
                sendToTarget(listener, packet)
                // Preserve the tick cadence across render-frame jitter, with a bound on catch-up.
                val now = System.nanoTime()
                val scheduled = current.nextRemoteTickAt
                current.nextRemoteTickAt = if (scheduled == null || now - scheduled > MAX_TICK_SCHEDULING_DELAY) {
                    now + MOVEMENT_TICK_NANOS
                } else {
                    scheduled + MOVEMENT_TICK_NANOS
                }
            }
        } else if (current.teleport == null && (current.pendingMovement.isNotEmpty() ||
                packet is ServerboundMovePlayerPacket || packet is ServerboundMoveVehiclePacket)) {
            // A relay read can stop mid-tick. Keep movement and the remaining input together so
            // vanilla can process server packets (including pings) before the next movement tick.
            check(current.pendingMovement.size < MAX_PENDING_MOVEMENT_PACKETS &&
                current.pendingMovementBytes + size <= MAX_PENDING_MOVEMENT_BYTES) { "Incomplete Control movement tick exceeded its limit" }
            current.pendingMovement.add(packet)
            current.pendingMovementBytes += size
        } else {
            applyRemote(current, packet)
        }
    }

    private fun applyRemote(current: Session, packet: Packet<*>) {
        val player = checkNotNull(minecraft.player)
        when (packet) {
            is ServerboundClientInformationPacket -> {
                val settings = packet.information()
                applyAppearance(current, PlayerAppearance(settings.modelCustomisation() and 0x7f, settings.mainHand()))
                return
            }
            is ServerboundChatPacket -> {
                player.connection.sendChat(packet.message())
                return
            }
            is ServerboundChatCommandPacket -> {
                sendDelegatedCommand(player.connection, packet.command())
                return
            }
            is ServerboundChatCommandSignedPacket -> {
                sendDelegatedCommand(player.connection, packet.command())
                return
            }
            is ServerboundCommandSuggestionPacket -> {
                val id = nextSuggestionId--
                current.suggestions = id to packet.id
                player.connection.send(ServerboundCommandSuggestionPacket(id, packet.command))
                return
            }
        }
        val teleport = current.teleport
        if (teleport != null) {
            // The real client already sent vanilla's acknowledgement and position response.
            // Consume the mirror's response too, before accepting movement from its next tick.
            if (teleport.receivedResponse(packet)) current.teleport = null
            return
        }
        if (packet is ServerboundAcceptTeleportationPacket) return
        val vanilla = when (packet) {
            is ServerboundContainerClickPacket -> {
                val menu = player.containerMenu
                if (packet.containerId() != menu.containerId) return
                if (!player.isSpectator && menu.stateId == packet.stateId() &&
                    menu.isValidSlotIndex(packet.slotNum().toInt())) {
                    menu.clicked(packet.slotNum().toInt(), packet.buttonNum().toInt(), packet.containerInput(), player)
                }
                packet
            }
            is ServerboundContainerClosePacket -> {
                if (packet.containerId != player.containerMenu.containerId) return
                if (player.containerMenu !== player.inventoryMenu) player.clientSideCloseContainer()
                packet
            }
            is ServerboundMovePlayerPacket -> {
                if (player.isPassenger && packet.hasPosition()) return
                checkNotNull(current.motion).receive(packet)
                packet
            }
            is ServerboundMoveVehiclePacket -> {
                val vehicle = player.rootVehicle
                if (vehicle === player || !vehicle.isLocalInstanceAuthoritative) return
                val pos = packet.position()
                if (!pos.x.isFinite() || !pos.y.isFinite() || !pos.z.isFinite() ||
                    !packet.yRot().isFinite() || !packet.xRot().isFinite()) return
                vehicle.moveOrInterpolateTo(pos, packet.yRot(), packet.xRot())
                vehicle.setOnGround(packet.onGround())
                packet
            }
            is ServerboundPaddleBoatPacket -> {
                val boat = player.controlledVehicle as? AbstractBoat ?: return
                boat.setPaddleState(packet.left, packet.right)
                packet
            }
            is ServerboundPlayerInputPacket -> {
                checkNotNull(current.motion).input = packet.input()
                packet
            }
            is ServerboundPlayerAbilitiesPacket -> {
                val abilities = player.abilities
                abilities.flying = packet.isFlying && abilities.mayfly
                packet
            }
            is ServerboundSetCreativeModeSlotPacket -> {
                val slot = packet.slotNum().toInt()
                val item = packet.itemStack()
                if (player.hasInfiniteMaterials() && slot in 1..45 && player.inventoryMenu.isValidSlotIndex(slot) &&
                    item.isItemEnabled(player.level().enabledFeatures()) &&
                    (item.isEmpty || item.count <= item.maxStackSize)) {
                    player.inventoryMenu.getSlot(slot).setByPlayer(item.copy())
                }
                packet
            }
            is ServerboundSetCarriedItemPacket -> {
                check(Inventory.isHotbarSlot(packet.slot)) { "Invalid hotbar slot" }
                player.inventory.selectedSlot = packet.slot
                packet
            }
            is ServerboundPlayerCommandPacket -> {
                check(packet.id == player.id) { "Invalid player entity" }
                when (packet.action) {
                    ServerboundPlayerCommandPacket.Action.START_SPRINTING -> player.isSprinting = true
                    ServerboundPlayerCommandPacket.Action.STOP_SPRINTING -> player.isSprinting = false
                    else -> Unit
                }
                packet
            }
            is ServerboundPlayerActionPacket -> applyPlayerAction(current, packet)
            is ServerboundCustomPayloadPacket -> {
                if (!ClientPlayNetworking.canSend(packet.payload().type())) return
                packet
            }
            is ServerboundUseItemPacket -> ServerboundUseItemPacket(packet.hand,
                prediction(current, packet.sequence), packet.yRot, packet.xRot)
            is ServerboundUseItemOnPacket -> ServerboundUseItemOnPacket(packet.hand, packet.hitResult,
                prediction(current, packet.sequence))
            is ServerboundSwingPacket -> {
                player.swing(packet.hand, false)
                packet
            }
            else -> packet
        }
        sendToTarget(player.connection, vanilla)
    }

    private fun sendToTarget(listener: ClientPacketListener, packet: Packet<*>) {
        sendingRemote = true
        try {
            listener.send(packet)
        } finally {
            sendingRemote = false
        }
    }

    private fun sendServerPingReply(current: Session, listener: ClientPacketListener) {
        val waiting = current.serverPings.removeFirst()
        sendToTarget(listener, waiting.reply)
        waiting.corrections.forEach { sendToTarget(listener, it) }
    }

    private fun flushServerPingReplies(current: Session, listener: ClientPacketListener) {
        if (listener.connection.isConnected) {
            while (current.serverPings.isNotEmpty()) sendServerPingReply(current, listener)
        }
        current.serverPings.clear()
    }

    private fun deferServerPing(current: Session, reply: ServerboundPongPacket): Boolean {
        if (!current.active || current.awaitingRespawn || !current.remoteServerPings) return false
        if (current.serverPings.size == MAX_PENDING_SERVER_PINGS) {
            stop(EndReason.SESSION_TIMEOUT)
            return false
        }
        // Acknowledge the preceding world updates only once the client simulating movement sees them.
        val waiting = ServerPing(++current.nextServerPing, reply, System.nanoTime())
        current.serverPings.addLast(waiting)
        safely { outgoing(current, ClientboundPingPacket(waiting.ticket), true) }
        return true
    }

    private fun deferCorrection(current: Session, packet: Packet<*>): Boolean {
        val waiting = current.serverPings.lastOrNull() ?: return false
        waiting.corrections.add(packet)
        return true
    }

    private fun sendDelegatedCommand(listener: ClientPacketListener, command: String) {
        delegatedCommand = true
        try {
            listener.sendCommand(command)
        } finally {
            delegatedCommand = false
        }
    }

    private fun applyPlayerAction(current: Session, packet: ServerboundPlayerActionPacket): ServerboundPlayerActionPacket {
        val player = checkNotNull(current.motion).player
        val gameMode = checkNotNull(minecraft.gameMode)
        current.mining.update(packet)
        return when (packet.action) {
            ServerboundPlayerActionPacket.Action.DROP_ITEM, ServerboundPlayerActionPacket.Action.DROP_ALL_ITEMS -> {
                player.inventory.removeFromSelected(packet.action == ServerboundPlayerActionPacket.Action.DROP_ALL_ITEMS)
                packet
            }
            ServerboundPlayerActionPacket.Action.START_DESTROY_BLOCK,
            ServerboundPlayerActionPacket.Action.STOP_DESTROY_BLOCK -> {
                val sequence = prediction(current, packet.sequence) { handler ->
                    if (packet.action == ServerboundPlayerActionPacket.Action.START_DESTROY_BLOCK) {
                        val before = handler.currentSequence()
                        replayMining { gameMode.startDestroyBlock(packet.pos, packet.direction) }
                        // Vanilla has already opened a prediction if it started breaking the block.
                        handler.currentSequence().takeIf { it != before } ?: handler.startPredicting().use { it.currentSequence() }
                    } else {
                        handler.startPredicting().use {
                            replayMining {
                                gameMode.destroyBlock(packet.pos)
                                gameMode.stopDestroyBlock()
                            }
                            it.currentSequence()
                        }
                    }
                }
                ServerboundPlayerActionPacket(packet.action, packet.pos, packet.direction, sequence)
            }
            ServerboundPlayerActionPacket.Action.ABORT_DESTROY_BLOCK -> {
                replayMining { gameMode.stopDestroyBlock() }
                ServerboundPlayerActionPacket(packet.action, packet.pos, packet.direction)
            }
            else -> packet
        }
    }

    private fun tickMining(current: Session) {
        val gameMode = minecraft.gameMode ?: return
        val pos = current.mining.pos ?: return
        if (!current.mining.isHeld || !gameMode.isDestroying || current.teleport != null) return
        previewingMining = true
        try {
            replayMining {
                val level = checkNotNull(current.targetLevel)
                if (gameMode.continueDestroyBlock(pos, current.mining.face) && !level.getBlockState(pos).isAir) {
                    level.addBreakingBlockEffect(pos, current.mining.face)
                }
            }
        } finally {
            previewingMining = false
        }
    }

    @JvmStatic
    fun skipMiningPreviewPrediction(): Boolean = previewingMining

    private inline fun replayMining(action: () -> Unit) {
        replayingMining = true
        try {
            action()
        } finally {
            replayingMining = false
        }
    }

    private inline fun prediction(current: Session, remote: Int,
                                  allocate: (BlockStatePredictionHandler) -> Int = { handler ->
                                      handler.startPredicting().use { it.currentSequence() }
                                  }): Int {
        if (remote == 0) return 0
        check(remote > 0) { "Invalid block prediction sequence" }
        check(current.predictions.size < 128)
        val level = checkNotNull(current.targetLevel) as ClientLevelAccess
        val local = allocate(level.controlPrediction())
        current.predictions[local] = remote
        return local
    }

    private fun isPlayerDeath(packet: Packet<*>, player: LocalPlayer?): Boolean = when (packet) {
        is ClientboundPlayerCombatKillPacket -> packet.playerId() == player?.id
        is ClientboundSetHealthPacket -> packet.health <= 0f
        else -> false
    }

    private fun Packet<*>.isRespawnRequest(): Boolean = this is ServerboundClientCommandPacket &&
        action == ServerboundClientCommandPacket.Action.PERFORM_RESPAWN

    private fun acceptRespawnRequest(current: Session): Boolean {
        val now = System.nanoTime()
        if (current.lastRespawnRequestAt?.let { now - it < RESPAWN_RETRY_NANOS } == true) return false
        current.lastRespawnRequestAt = now
        return true
    }

    private fun awaitTargetRespawn(current: Session, listener: ClientPacketListener) {
        if (current.awaitingRespawn) return
        current.awaitingRespawn = true
        current.teleport = null
        current.nextRemoteTickAt = null
        current.clearPendingMovement()
        flushServerPingReplies(current, listener)
        current.motion?.input = Input.EMPTY
        if (current.mining.isHeld) replayMining { minecraft.gameMode?.stopDestroyBlock() }
        current.mining.reset()
    }

    private fun pauseForNetwork(current: Session, now: Long, detail: String) {
        current.networkPauseAt = now
        if (current.targetConnection == null) KeyMapping.releaseAll()
        logger.info("Control session {} paused: {}", current.id, detail)
        minecraft.gui.chatListener().handleSystemMessage(Component.translatable("control.session.network_paused"), false)
    }

    private fun recoverTargetLink(current: Session, now: Long, detail: String) {
        val listener = checkNotNull(original)
        pauseForNetwork(current, now, detail)
        current.peerTrafficResumed = false
        flushServerPingReplies(current, listener)
        releaseTargetInput(current)
        val player = checkNotNull(minecraft.player)
        if (player.containerMenu !== player.inventoryMenu) {
            sendToTarget(listener, ServerboundContainerClosePacket(player.containerMenu.containerId))
            player.clientSideCloseContainer()
        }
        prepareTargetSnapshot(current, now)
    }

    private fun prepareTargetSnapshot(current: Session, now: Long) {
        current.transitionAt = now
        current.active = false
        current.motion = null
        current.targetPackets = null
        current.teleport = null
        current.remoteTickEnds = false
        current.nextRemoteTickAt = null
        current.clearPendingMovement()
        current.predictions.clear()
        current.pendingChunks.clear()
        current.suggestions = null
        current.mining.reset()
    }

    @JvmStatic
    fun processPacket(listener: ClientPacketListener, packet: Packet<*>, dispatch: Runnable) {
        val running = session
        val targetPacket = running != null && running.targetConnection === listener.connection
        if (targetPacket && packet is ClientboundBundlePacket) {
            dispatch.run()
            return
        }
        if (running != null && running.targetConnection === listener.connection && changesTargetWorld(packet)) {
            flushServerPingReplies(running, listener)
            prepareTargetSnapshot(running, System.nanoTime())
        }
        if (running != null && targetPacket && running.motion != null && isPlayerDeath(packet, minecraft.player)) {
            awaitTargetRespawn(running, listener)
        }
        if (listener === original && packet is ClientboundCommandSuggestionsPacket &&
            packet.id() in (nextSuggestionId + 1)..-2) {
            val current = session
            val request = current?.suggestions
            if (current != null && request?.first == packet.id()) {
                current.suggestions = null
                safely {
                    outgoing(current, ClientboundCommandSuggestionsPacket(request.second,
                        packet.start(), packet.length(), packet.suggestions()), true)
                }
            }
            return
        }
        val mirror = session?.mirror
        if (mirror?.isViewing == true && listener === mirror.original) {
            if (changesOriginalView(packet)) {
                stop(EndReason.ORIGINAL_WORLD, source = "background_world_packet", debugDetail = packet.type().id().toString())
            } else {
                mirror.withOriginalView {
                    dispatch.run()
                    observedPacket(listener, packet)
                }
                return
            }
        }
        val correction = session?.motion?.takeIf {
            listener === original && it.player === minecraft.player && correctsPlayerPose(packet)
        }
        correction?.snapToLatest()
        val wasDispatchingTargetPacket = dispatchingTargetPacket
        try {
            dispatchingTargetPacket = targetPacket && (packet is ClientboundPlayerPositionPacket ||
                packet is ClientboundPlayerRotationPacket || packet is ClientboundMoveVehiclePacket ||
                packet is ClientboundTeleportEntityPacket)
            dispatch.run()
        } finally {
            dispatchingTargetPacket = wasDispatchingTargetPacket
        }
        correction?.resetAfterCorrection()
        observedPacket(listener, packet)
    }

    @JvmStatic
    fun processBundledPacket(listener: ClientPacketListener, packet: Packet<*>, dispatch: Runnable) {
        if (session?.targetConnection === listener.connection) processPacket(listener, packet, dispatch)
        else dispatch.run()
    }

    private fun changesTargetWorld(packet: Packet<*>): Boolean = when (packet) {
        is ClientboundBundlePacket -> packet.subPackets().any(::changesTargetWorld)
        is ClientboundRespawnPacket, is ClientboundStartConfigurationPacket, is ClientboundLoginPacket -> true
        else -> false
    }

    private fun changesOriginalView(packet: Packet<*>): Boolean = when (packet) {
        is ClientboundBundlePacket -> packet.subPackets().any(::changesOriginalView)
        is ClientboundRespawnPacket, is ClientboundStartConfigurationPacket, is ClientboundPlayerCombatKillPacket,
        is ClientboundSetCameraPacket, is ClientboundOpenScreenPacket, is ClientboundMountScreenOpenPacket,
        is ClientboundOpenSignEditorPacket, is ClientboundShowDialogPacket -> true
        else -> false
    }

    private fun correctsPlayerPose(packet: Packet<*>): Boolean = when (packet) {
        is ClientboundBundlePacket -> packet.subPackets().any(::correctsPlayerPose)
        is ClientboundPlayerPositionPacket, is ClientboundPlayerRotationPacket -> true
        is ClientboundTeleportEntityPacket -> minecraft.player?.let {
            packet.id() == it.id || packet.id() == it.rootVehicle.id
        } == true
        is ClientboundSetPassengersPacket -> minecraft.player?.let {
            packet.vehicle == it.vehicle?.id || it.id in packet.passengers
        } == true
        is ClientboundRemoveEntitiesPacket -> minecraft.player?.vehicle?.id?.let(packet.entityIds::contains) == true
        else -> false
    }

    private fun observedPacket(listener: ClientPacketListener, packet: Packet<*>) {
        if (listener === session?.mirror?.listener || minecraft.connection !== listener) return
        if (packet is ClientboundResourcePackPushPacket || packet is ClientboundResourcePackPopPacket) return
        if (packet is ClientboundBundlePacket) {
            packet.subPackets().forEach { observedPacket(listener, it) }
            return
        }
        worldSnapshot.remember(packet)
        val current = session?.takeIf { it.targetLevel != null && listener === original } ?: return
        if (!canMirror(packet, modChannels)) return
        safely {
            when (packet) {
                is ClientboundCommandSuggestionsPacket -> Unit
                is ClientboundSystemChatPacket -> if (packet.overlay()) outgoing(current, packet, true) else Unit
                is ClientboundPlayerPositionPacket -> {
                    val player = checkNotNull(minecraft.player)
                    if (current.active) {
                        current.clearPendingMovement()
                        current.teleport = MirrorTeleport(packet.id(), System.nanoTime())
                    }
                    // The target resolves the server coordinates. Relative momentum belongs to the
                    // mirror, which simulates the player's movement and receives server impulses.
                    val relativeVelocity = packet.relatives().filterTo(EnumSet.noneOf(Relative::class.java)) {
                        it in Relative.DELTA || it == Relative.ROTATE_DELTA
                    }
                    val correction = PositionMoveRotation(player.position(), packet.change().deltaMovement(), player.yRot, player.xRot)
                    outgoing(current, ClientboundPlayerPositionPacket.of(packet.id(), correction, relativeVelocity), true)
                }
                is ClientboundPlayerRotationPacket -> {
                    val player = checkNotNull(minecraft.player)
                    outgoing(current, ClientboundPlayerRotationPacket(player.yRot, false, player.xRot, false), true)
                }
                is ClientboundBlockChangedAckPacket -> {
                    val acknowledged = current.predictions.filterKeys { it <= packet.sequence() }
                    acknowledged.values.lastOrNull()?.let { outgoing(current, ClientboundBlockChangedAckPacket(it), true) }
                    current.predictions.keys.removeAll(acknowledged.keys)
                }
                is ClientboundLevelChunkWithLightPacket -> {
                    current.pendingChunks.remove(ChunkPos(packet.x, packet.z))
                    outgoing(current, packet, true)
                }
                is ClientboundForgetLevelChunkPacket -> {
                    current.pendingChunks.remove(packet.pos())
                    outgoing(current, packet, true)
                }
                else -> outgoing(current, packet, true)
            }
        }
    }

    @JvmStatic
    fun observeResourcePack(connection: Connection, packet: Packet<*>): Boolean {
        val packs = serverPacks.getOrPut(connection) { LinkedHashMap() }
        val current = session
        var handled = false
        when (packet) {
            is ClientboundResourcePackPushPacket -> packs[packet.id()] = packet
            is ClientboundResourcePackPopPacket -> {
                val id = packet.id().orElse(null)
                if (id == null) {
                    if (current?.mirror?.original?.connection === connection) {
                        packs.keys.forEach(minecraft.downloadedPackSource::popPack)
                        handled = true
                    }
                    packs.clear()
                } else packs.remove(id)
            }
        }
        if (current?.targetConnection === connection && current.targetLevel != null) safely {
            outgoing(current, packet, true)
        }
        return handled
    }

    @JvmStatic
    fun isMirrorResourcePack(id: UUID): Boolean = MirrorResourcePacks.owns(id)

    @JvmStatic
    fun interceptOutgoing(connection: Connection, packet: Packet<*>): Boolean {
        if (packet is ServerboundResourcePackPacket && isMirrorResourcePack(packet.id())) return true
        if (replayingMining && minecraft.isSameThread && connection === original?.connection) return true
        val current = session ?: return false
        if (connection === current.mirror?.wire || connection === current.nextMirror?.wire) {
            val mirrorPingReply = packet is ServerboundPongPacket && current.mirror?.isServerPingReply(packet) == true
            val allowed = mirrorPingReply || if (current.awaitingRespawn) packet.isRespawnRequest()
                else current.networkPauseAt == null && canControl(packet, modChannels)
            if (current.active && packet !is ServerboundClientInformationPacket && allowed &&
                current.mirror?.isCorrectionReply(packet) != true) {
                minecraft.execute {
                    if (session === current && current.active && connection === current.mirror?.wire &&
                        (current.networkPauseAt == null || mirrorPingReply || packet.isRespawnRequest())) safely {
                        if (packet is ServerboundPlayerActionPacket) current.mining.update(packet)
                        val input = when (packet) {
                            is ServerboundChatPacket -> ServerboundChatPacket(packet.message(), packet.timeStamp(), 0L, null,
                                LastSeenMessages.Update(0, BitSet(), LastSeenMessages.Update.IGNORE_CHECKSUM))
                            is ServerboundChatCommandSignedPacket -> ServerboundChatCommandPacket(packet.command())
                            else -> packet
                        }
                        outgoing(current, input, false)
                    }
                }
            }
            return true
        }
        if (!minecraft.isSameThread || current.targetLevel == null || connection !== original?.connection || sendingRemote) return false
        return when (packet) {
            is ServerboundClientInformationPacket -> {
                val appearance = current.appearance ?: return false
                sendToTarget(checkNotNull(original), ServerboundClientInformationPacket(appearance.applyTo(packet.information())))
                true
            }
            is ServerboundPongPacket -> deferServerPing(current, packet)
            is ServerboundClientCommandPacket -> {
                current.awaitingRespawn && packet.isRespawnRequest() && !acceptRespawnRequest(current)
            }
            is ServerboundAcceptTeleportationPacket -> deferCorrection(current, packet)
            is ServerboundMovePlayerPacket, is ServerboundMoveVehiclePacket ->
                !dispatchingTargetPacket || deferCorrection(current, packet)
            is ServerboundClientTickEndPacket ->
                current.active && !current.awaitingRespawn && current.remoteTickEnds && current.teleport == null
            is ServerboundChatPacket, is ServerboundChatCommandPacket, is ServerboundChatCommandSignedPacket,
            is ServerboundCommandSuggestionPacket -> false
            else -> canControl(packet, modChannels)
        }
    }

    @JvmStatic
    fun isDelegatedCommand(): Boolean = delegatedCommand

    @JvmStatic
    fun relayChatLine(message: Component) {
        val current = session?.takeIf { it.active && it.targetLevel != null } ?: return
        safely { outgoing(current, ClientboundSystemChatPacket(message, false), true) }
    }

    @JvmStatic
    fun applyServerMiningProgress(listener: ClientPacketListener, packet: ClientboundBlockDestructionPacket) {
        val current = session?.takeIf { it.active } ?: return
        val mirror = current.mirror
        if (mirror != null && listener !== mirror.listener ||
            current.targetLevel != null && listener !== original) return
        val mining = current.mining
        if (mining.pos != packet.pos || mining.serverProgress) return
        mining.serverProgress = true
        val player = minecraft.player ?: return
        if (packet.id != player.id) minecraft.level?.destroyBlockProgress(player.id, packet.pos, -1)
    }

    @JvmStatic
    fun showPredictedMiningProgress(pos: BlockPos): Boolean {
        val current = session ?: return true
        if (!viewingMirror() && !targetLocked()) return true
        return current.mining.pos != pos || !current.mining.serverProgress
    }

    @JvmStatic
    fun targetLocked(): Boolean = session?.targetConnection != null

    @JvmStatic
    fun gameplayActionsLocked(): Boolean = targetLocked() || mirrorInputPaused()

    @JvmStatic
    fun viewingMirror(): Boolean = session?.let { current ->
        val mirror = current.nextMirror?.takeIf { it.isViewing } ?: current.mirror
        mirror?.isViewing == true && !mirror.usingOriginalView
    } == true

    @JvmStatic
    fun deferPredictedHit(entity: Entity, particle: ParticleOptions): Boolean {
        val mirror = session?.takeIf { it.active }?.mirror ?: return false
        if (!mirror.isViewing || mirror.usingOriginalView || entity.level() !== minecraft.level) return false
        mirror.predictHit(entity, particle)
        return true
    }

    @JvmStatic
    fun showServerHit(listener: ClientPacketListener, entity: Entity, particle: ParticleOptions): Boolean {
        val mirror = session?.mirror ?: return true
        return listener !== mirror.listener || mirror.showServerHit(entity, particle)
    }

    @JvmStatic
    fun serverFallFeedback(entity: Entity): Boolean {
        val current = session?.takeIf { it.active } ?: return false
        return entity === minecraft.player && (current.motion?.player === entity || viewingMirror())
    }

    @JvmStatic
    fun delegatesShulkerPush(entity: Entity): Boolean =
        session?.takeIf { it.active && !it.awaitingRespawn }?.motion?.player === entity

    @JvmStatic
    fun movementInputLocked(): Boolean = gameplayActionsLocked() || session?.mirror?.usingOriginalView == true

    @JvmStatic
    fun mirrorInputPaused(): Boolean = session?.takeIf { !it.active || it.networkPauseAt != null }?.let {
        val mirror = it.nextMirror?.takeIf(Mirror::isViewing) ?: it.mirror
        mirror?.isViewing == true && !mirror.usingOriginalView
    } == true

    @JvmStatic
    fun pauseMirrorPlayerTick(player: LocalPlayer): Boolean = session?.let {
        (!it.active || it.networkPauseAt != null) && (it.nextMirror ?: it.mirror)?.listener === player.connection
    } == true

    @JvmStatic
    fun followsRemoteBoat(boat: AbstractBoat): Boolean =
        session?.motion?.player?.controlledVehicle === boat

    @JvmStatic
    fun tickRemoteMotion(player: LocalPlayer) {
        session?.motion?.takeIf { it.player === player }?.tick()
    }

    @JvmStatic
    fun walkDistance(entity: Entity, x: Double, y: Double, z: Double): Double =
        session?.motion?.takeIf { it.player === entity && !entity.isPassenger }?.walkDistance()
            ?: Mth.length(x, y, z)

    @JvmStatic
    fun remoteSneaking(entity: Entity): Boolean? =
        session?.motion?.takeIf { it.player === entity }?.input?.shift()

    @JvmStatic
    fun mirrorModelPart(part: PlayerModelPart): Boolean? =
        minecraft.player?.takeIf { viewingMirror() }?.isModelPartShown(part)

    @JvmStatic
    fun mirrorMainArm(): HumanoidArm? = minecraft.player?.takeIf { viewingMirror() }?.mainArm

    @JvmStatic
    fun setMirrorModelPart(part: PlayerModelPart, enabled: Boolean): Boolean = changeMirrorAppearance {
        copy(layers = if (enabled) layers or part.mask else layers and part.mask.inv())
    }

    @JvmStatic
    fun setMirrorMainArm(arm: HumanoidArm) {
        changeMirrorAppearance { copy(arm = arm) }
    }

    private inline fun changeMirrorAppearance(change: PlayerAppearance.() -> PlayerAppearance): Boolean {
        val current = session?.takeIf { viewingMirror() } ?: return false
        val player = minecraft.player ?: return true
        if (current.active) safely {
            val appearance = PlayerAppearance(player).change()
            appearance.applyTo(player)
            outgoing(current, ServerboundClientInformationPacket(appearance.applyTo(minecraft.options.buildPlayerInformation())), false)
        }
        return true
    }

    @JvmStatic
    fun tickingOriginalWorld(): Boolean = session?.mirror?.usingOriginalView == true

    @JvmStatic
    fun keepWorldRunning(): Boolean = targetLocked() || session?.mirror?.isViewing == true

    @JvmStatic
    fun sampleRemotePose(entity: Entity, partialTicks: Float): RemotePose? =
        session?.motion?.takeIf { it.player === entity }?.sampleFrame(partialTicks, System.nanoTime())

    @JvmStatic
    fun renderedRemotePose(entity: Entity, partialTicks: Float): RemotePose? =
        session?.motion?.takeIf { it.player === entity }?.renderPose(partialTicks)

    @JvmStatic
    fun renderedRemoteHands(entity: Entity): RemoteHandPose? =
        session?.motion?.takeIf { it.player === entity && minecraft.cameraEntity === entity }?.renderedHands

    @JvmStatic
    fun leavingMinecraft() {
        val current = session
        if (current != null || pending?.incoming == true) {
            stop(EndReason.MINECRAFT_CLOSED, showWorld = false, source = "minecraft_disconnect")
        }
        if (authenticated) announceAvailability(false)
        current?.mirror?.original?.connection?.disconnect(Component.literal("Disconnected"))
    }

    @JvmStatic
    fun mirrorDisconnected(listener: Any, reason: Component): Boolean {
        if (listener !== session?.mirror?.listener) return false
        stop(EndReason.MIRROR_CLOSED, source = "mirror_disconnect", debugDetail = reason.string)
        return true
    }

    @JvmStatic
    fun mirrorCommand(listener: ClientPacketListener, command: String): Boolean {
        if (listener !== session?.mirror?.listener) return false
        when (command) {
            "control" -> openScreenRequested = true
            "control stop" -> stop(source = "stop_command")
            else -> return false
        }
        return true
    }

    @JvmStatic
    fun controlKey(window: Long, action: Int, event: KeyEvent): Boolean {
        if (action != GLFW.GLFW_PRESS || window != minecraft.window.handle() || !::stopKey.isInitialized) return false
        return controlInput(stopKey.matches(event), openKey.matches(event), minecraft.options.keyShift.matches(event))
    }

    @JvmStatic
    fun controlMouseButton(window: Long, action: Int, button: Int): Boolean {
        if (action != GLFW.GLFW_PRESS || window != minecraft.window.handle() || !::stopKey.isInitialized) return false
        val key = InputConstants.Type.MOUSE.getOrCreate(button)
        return controlInput(stopKey.matches(key), openKey.matches(key), minecraft.options.keyShift.matches(key))
    }

    private fun controlInput(stopPressed: Boolean, openPressed: Boolean, sneakPressed: Boolean): Boolean {
        if (minecraft.gui.screen() is KeyBindsScreen) return false
        if (stopPressed && (session != null || pending != null)) {
            stop(source = "stop_key")
            return true
        }
        if (openPressed && openControlScreen()) {
            return true
        }
        if (!sneakPressed || !targetLocked()) return false
        val now = System.nanoTime()
        if (sneakPresses == 0 || now - firstSneakPress > 1_200_000_000L) {
            firstSneakPress = now
            sneakPresses = 0
        }
        if (++sneakPresses < 3) return false
        stop(source = "triple_sneak")
        return true
    }

    private fun openControlScreen(): Boolean {
        val parent = minecraft.gui.screen()
        if (parent is ControlScreen || parent is RelayListScreen || parent is ControlSettingsScreen ||
            parent is LanRelayScreen || parent is RelayAdmissionScreen) return false
        minecraft.gui.setScreen(ControlScreen(parent))
        return true
    }

    internal fun screenState(): ControlScreenState {
        val current = session
        val request = pending
        val players = availablePlayers.values.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.name })
        val connection = relayConnectionStatus(activeRelay())
        val status = when {
            current?.networkPauseAt != null -> Component.translatable("control.session.network_paused")
            current?.active == true && current.motion != null -> Component.translatable("control.screen.controlled", current.peer)
            current?.active == true -> Component.translatable("control.screen.controlling", current.peer)
            current != null -> Component.translatable("control.screen.loading", current.peer)
            request?.incoming == true -> Component.translatable("control.screen.incoming", request.peer)
            request != null -> Component.translatable("control.screen.outgoing", request.peer)
            connection.phase != RelayConnectionPhase.CONNECTED -> connection.message
            relayNotice != null -> checkNotNull(relayNotice)
            sendingInvite -> Component.translatable("control.screen.sending")
            players.isEmpty() -> Component.translatable("control.screen.empty")
            else -> Component.translatable("control.screen.ready")
        }
        val sessionPing = current?.takeIf { it.active }?.sessionPing?.let {
            Component.translatable("control.screen.session_ping", pingLabel(it))
        }
        return ControlScreenState(status, sessionPing, players,
            authenticated && current == null && request == null && !sendingInvite,
            request?.incoming == true && !instantRelay, current != null || request?.incoming == false,
            connection.phase == RelayConnectionPhase.CONNECTING)
    }

    internal fun savedRelays() = config.relays

    internal fun activeRelay() = appliedConfig?.relayId

    internal fun relayConnectionStatus(id: String?): RelayConnectionStatus = when {
        config.error && lanRelay?.port == null -> RelayConnectionStatus(RelayConnectionPhase.FAILED,
            Component.translatable("control.config.invalid"))
        id == null -> RelayConnectionStatus(RelayConnectionPhase.IDLE,
            Component.translatable("control.relays.disconnected"))
        id != activeRelay() -> RelayConnectionStatus(RelayConnectionPhase.IDLE,
            Component.translatable("control.relays.ready_to_connect"))
        authenticated -> RelayConnectionStatus(RelayConnectionPhase.CONNECTED,
            relayPingMillis()?.let { Component.translatable("control.relays.connected_ping", it) }
                ?: Component.translatable("control.relays.connected"))
        admissionScreen != null -> RelayConnectionStatus(RelayConnectionPhase.CONFIRMATION,
            Component.translatable("control.relays.awaiting_confirmation"))
        admissionCancelled -> RelayConnectionStatus(RelayConnectionPhase.IDLE,
            Component.translatable("control.relays.connection_cancelled"))
        connectionFailure != null -> RelayConnectionStatus(RelayConnectionPhase.FAILED, checkNotNull(connectionFailure))
        discovery != null || socket != null -> RelayConnectionStatus(RelayConnectionPhase.CONNECTING,
            Component.translatable(if (rejectedRelayTokens.isEmpty()) "control.screen.connecting" else "control.relays.recovering_token"))
        else -> RelayConnectionStatus(RelayConnectionPhase.IDLE, Component.translatable("control.relays.ready_to_connect"))
    }

    internal fun relayPingMillis(): String? = socket?.pingNanos?.takeIf { authenticated }?.let(::pingLabel)

    private fun pingLabel(nanos: Long): String =
        if (nanos < 1_000_000L) "<1" else (nanos / 1_000_000L).toString()

    internal fun selectRelay(id: String): Boolean {
        if (!changeRelays {
                config.selectRelay(id, relayProfile)
                closeLanRelay()
            }) return false
        admissionCancelled = false
        connectionFailure = null
        rejectedRelayTokens.clear()
        if (socket == null) connect(System.nanoTime())
        return true
    }

    private fun relayFailureDetail(reason: String): Component {
        val detail = reason.removePrefix("Relay connection failed: ").removePrefix("Relay receive failed: ")
        if (detail.startsWith("HEAD returned HTTP ") || detail.startsWith("WebSocket upgrade returned HTTP ")) {
            return Component.translatable("control.relays.error.http", detail.substringAfterLast(' '))
        }
        val key = when (detail) {
            "connection timed out" -> "timeout"
            "TLS handshake failed" -> "tls"
            "unknown hostname" -> "hostname"
            "no route to host", "TCP connection failed" -> "unreachable"
            "missing or incompatible relay protocol header", "Control relay version or mode does not match" -> "protocol"
            "Relay heartbeat timed out" -> "heartbeat"
            "Invalid relay password." -> "password"
            RELAY_TOKEN_REJECTED -> "authentication"
            "This Minecraft profile already has a Control connection." -> "duplicate"
            else -> return Component.literal(reason)
        }
        return Component.translatable("control.relays.error.$key")
    }

    internal fun deleteRelay(id: String) = changeRelays { config.deleteRelay(id, relayProfile) }

    internal fun saveRelay(id: String?, name: String, host: String, port: Int?) =
        changeRelays { config.saveRelay(id, name, host, port, relayProfile) }

    internal fun localLanRelay(): LanRelay? = lanRelay

    internal fun startLanRelay(host: String, port: Int, instant: Boolean, password: String): Boolean {
        if (lanRelay?.live == true || !isLanRelayAddress(host) || port !in 0..65535 || !relayPasswordValid(password))
            return false
        closeLanRelay()
        lanRelay = LanRelay(host, port, instant, password, relayProfile, FabricLoader.getInstance().gameDir).also { it.start() }
        return true
    }

    private fun closeLanRelay() {
        lanRelay?.stop()
        lanRelay = null
    }

    internal fun stopLanRelay() {
        closeLanRelay()
        refreshConfig(System.nanoTime(), force = true)
    }

    private inline fun changeRelays(change: () -> Unit): Boolean = try {
        change()
        refreshConfig(System.nanoTime(), force = true)
        true
    } catch (_: Exception) {
        false
    }

    internal fun stopFromScreen() {
        val returnToGame = session?.motion != null
        stop(source = "stop_button")
        if (returnToGame) minecraft.gui.setScreen(null)
    }

    private fun stop(reason: EndReason = EndReason.STOPPED, showWorld: Boolean = true, detail: String? = null,
                     failure: Throwable? = null, source: String = "client", debugDetail: String? = detail) {
        val id = session?.id ?: pending?.id ?: return
        send("stop", "id" to id, "reason" to reason.wire)
        val message = reason.message()
        detail?.lineSequence()?.firstOrNull()?.take(160)?.takeIf(String::isNotBlank)?.let {
            message.append(" · ").append(it)
        }
        finish(message, LogoutCause(source, reason.wire, debugDetail, failure), showWorld)
    }

    private fun recordLogout(cause: LogoutCause) {
        val current = session
        val request = pending
        val id = current?.id ?: request?.id ?: return
        val path = logoutLog ?: return
        if (loggedLogoutId == id) return

        try {
            val secrets = listOfNotNull(appliedConfig?.token, appliedConfig?.password, relayLogin?.token, relayLogin?.password)
                .filter(String::isNotEmpty).distinct().sortedByDescending(String::length)
            fun redact(value: String): String = secrets.fold(value) { result, secret -> result.replace(secret, "<redacted>") }

            val phase = when {
                current == null -> "request"
                current.networkPauseAt != null -> "network_recovery"
                current.transitionAt != null -> "transition"
                current.awaitingRespawn -> "awaiting_respawn"
                current.active -> "active"
                else -> "loading"
            }
            val target = current?.targetConnection ?: current?.mirror?.original?.connection
            val mirror = (current?.nextMirror ?: current?.mirror)?.wire
            val entry = JsonObject().apply {
                addProperty("time", Instant.now().toString())
                addProperty("session", id.toString())
                addProperty("peer", current?.peer ?: request?.peer)
                addProperty("role", if (current?.targetConnection != null || request?.incoming == true) "target" else "controller")
                addProperty("phase", phase)
                addProperty("source", cause.source)
                addProperty("reason", redact(cause.reason))
                cause.detail?.let { addProperty("detail", redact(it)) }
                cause.failure?.let { addProperty("exception", redact(it.stackTraceToString())) }
                cause.closeStatus?.let { addProperty("webSocketStatus", it) }
                target?.let {
                    addProperty("minecraftConnected", it.isConnected)
                    it.disconnectionDetails?.reason()?.let { reason -> addProperty("minecraftDisconnect", redact(reason.string)) }
                }
                mirror?.let {
                    addProperty("mirrorConnected", it.isConnected)
                    it.disconnectionDetails?.reason()?.let { reason -> addProperty("mirrorDisconnect", redact(reason.string)) }
                }
                if (current != null) {
                    addProperty("snapshot", current.snapshot)
                    addProperty("sentFrames", current.tx)
                    addProperty("receivedFrames", current.rx)
                    addProperty("pendingChunks", current.pendingChunks.size)
                    addProperty("pendingMovementPackets", current.pendingMovement.size)
                    addProperty("pendingServerPings", current.serverPings.size)
                    current.teleport?.let { addProperty("teleportId", it.id) }
                    current.sessionPing?.let { addProperty("sessionPingMs", it / 1_000_000L) }
                }
                socket?.pingNanos?.let { addProperty("relayPingMs", it / 1_000_000L) }
            }
            Files.createDirectories(path.parent)
            Files.writeString(path, "$entry\n", CREATE, APPEND)
            loggedLogoutId = id
        } catch (error: Exception) {
            logger.warn("Could not append Control disconnect diagnostics to {}", path, error)
        }
    }

    private fun finish(reason: Component, cause: LogoutCause, showWorld: Boolean = true) {
        recordLogout(cause)
        val previous = session
        val hadRequest = pending != null
        session = null
        pending = null
        sendingInvite = false
        sneakPresses = 0
        val motion = previous?.motion
        if (motion != null) flushServerPingReplies(previous, motion.player.connection)
        if (previous != null) releaseTargetInput(previous)
        val next = previous?.nextMirror
        previous?.packs?.close()
        next?.close(showWorld && next.isViewing)
        previous?.mirror?.close(showWorld)
        if (previous != null || hadRequest) {
            val message = if (previous != null) Component.translatable("control.session.ended", reason) else reason
            minecraft.gui.hud.chat.addClientSystemMessage(Component.literal("[Control] ").append(message))
            if (minecraft.player == null || !showWorld) relayNotice = message
        }
    }

    private fun releaseTargetInput(current: Session) {
        val motion = current.motion ?: return
        if (minecraft.player === motion.player && minecraft.level === motion.level) {
            motion.snapToLatest()
            replayMining { minecraft.gameMode?.stopDestroyBlock() }
            val mining = current.mining
            val pos = mining.pos
            if (mining.isHeld && pos != null && motion.player.connection.connection.isConnected) {
                sendToTarget(motion.player.connection, ServerboundPlayerActionPacket(
                    ServerboundPlayerActionPacket.Action.ABORT_DESTROY_BLOCK, pos, mining.face))
            }
            if (motion.player.isSprinting) {
                motion.player.isSprinting = false
                if (motion.player.connection.connection.isConnected) {
                    sendToTarget(motion.player.connection, ServerboundPlayerCommandPacket(
                        motion.player, ServerboundPlayerCommandPacket.Action.STOP_SPRINTING))
                }
            }
            sendToTarget(motion.player.connection, ServerboundPlayerInputPacket(Input.EMPTY))
        }
    }

    private fun notify(text: String) {
        minecraft.gui.chatListener().handleSystemMessage(Component.literal("[Control] $text"), false)
    }
}
