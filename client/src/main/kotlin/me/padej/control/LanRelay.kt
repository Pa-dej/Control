package me.padej.control

import com.google.gson.JsonObject
import com.mojang.authlib.GameProfile
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.io.path.deleteIfExists
import org.slf4j.LoggerFactory

internal class LanRelay(
    val host: String,
    private val requestedPort: Int,
    val instant: Boolean,
    private val password: String,
    private val profile: GameProfile,
    private val gameDir: Path,
) {
    private val id = UUID.randomUUID().toString()
    private val token = UUID.randomUUID().toString() + UUID.randomUUID().toString()
    private val startedAt = System.nanoTime()
    private val closing = AtomicBoolean()
    @Volatile private var process: Process? = null
    @Volatile var port: Int? = null
        private set
    @Volatile var status = "control.lan.starting"
        private set
    val starting get() = status == "control.lan.starting"
    val live get() = !closing.get() && (starting || port != null)

    fun start() {
        Thread.startVirtualThread(::run)
    }

    fun settings(namespaces: Set<String>): RelayConfig? = port?.takeUnless { closing.get() }?.let {
        RelayConfig(id, URI("ws", null, host, it, STANDARD_RELAY_PATH, null, null), password,
            namespaces, profile.id(), token, instantApproved = instant)
    }

    fun checkStartup() {
        if (starting && System.nanoTime() - startedAt >= TimeUnit.SECONDS.toNanos(10)) {
            status = "control.lan.failed"
            stop()
        }
    }

    fun stop() {
        if (closing.compareAndSet(false, true)) process?.destroy()
    }

    private fun run() {
        var directory: Path? = null
        var child: Process? = null
        try {
            val (platform, name) = bundledRelayPlatform()
            val resource = javaClass.getResource("/control/relay/$platform/$name")
            if (resource == null) {
                status = "control.lan.unavailable"
                return
            }
            val work = Files.createTempDirectory(Files.createDirectories(gameDir.resolve("control-lan")), "relay-")
            directory = work
            val executable = work.resolve(name).toAbsolutePath()
            resource.openStream().use { Files.copy(it, executable) }
            if (name != "backend.exe") check(executable.toFile().setExecutable(true, true))
            val accounts = work.resolve("accounts.json").toAbsolutePath()
            val hostAccount = JsonObject().apply {
                addProperty("name", profile.name())
                addProperty("token", token)
            }
            Files.writeString(accounts, JsonObject().apply { add(profile.id().toString(), hostAccount) }.toString())
            val log = Files.createDirectories(gameDir.resolve("logs")).resolve("control-lan.log")
            if (closing.get()) return
            val args = listOf(executable.toString(), "lan", "$host:$requestedPort", "--embedded")
            val command = if (instant) args + "--instant" else args
            child = ProcessBuilder(command)
                .directory(work.toFile())
                .redirectError(log.toFile())
                .apply {
                    environment()["CONTROL_ACCOUNTS"] = accounts.toString()
                    environment()["CONTROL_PASSWORD"] = password
                }
                .start()
            process = child
            if (closing.get()) return
            child.inputReader(Charsets.UTF_8).useLines { lines ->
                for (line in lines) {
                    if (line.startsWith("READY ")) {
                        port = line.substringAfter(' ').toInt().also { require(it in 1..65535) }
                        status = "control.lan.running"
                    }
                }
            }
        } catch (error: Exception) {
            if (!closing.get()) {
                status = "control.lan.failed"
                logger.warn("Could not run the bundled LAN relay", error)
            }
        } finally {
            port = null
            if (!closing.get() && status != "control.lan.unavailable") status = "control.lan.failed"
            if (child != null) {
                child.destroy()
                if (!child.waitFor(2, TimeUnit.SECONDS)) child.destroyForcibly().waitFor(2, TimeUnit.SECONDS)
            }
            process = null
            directory?.let { work ->
                runCatching {
                    // The root is the private directory created for this child process.
                    Files.walk(work).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach { it.deleteIfExists() } }
                }
            }
        }
    }

    companion object {
        private val logger = LoggerFactory.getLogger("control.lan")
    }
}

internal data class LanInterface(val address: String, val name: String)

internal fun lanInterfaces(): List<LanInterface> {
    val interfaces = runCatching {
        NetworkInterface.networkInterfaces().use { stream ->
            stream.filter { nic -> runCatching { nic.isUp && !nic.isLoopback }.getOrDefault(false) }.flatMap { nic ->
                nic.inetAddresses().filter { it is Inet4Address && isLanRelayAddress(it.hostAddress) }
                    .map { LanInterface(it.hostAddress, nic.displayName ?: nic.name) }
            }.toList()
        }
    }.getOrDefault(emptyList())
    return interfaces.distinctBy { it.address } + LanInterface("127.0.0.1", "")
}

internal fun isLanRelayAddress(host: String): Boolean {
    val parts = host.split('.')
    if (parts.size != 4) return false
    val octets = parts.map {
        val value = it.toIntOrNull() ?: return false
        if (value !in 0..255 || value.toString() != it) return false
        value
    }
    return octets.first() in 1..223
}

private fun bundledRelayPlatform(): Pair<String, String> {
    val platform = System.getProperty("os.name").lowercase(Locale.ROOT).let {
        when {
            it.startsWith("windows") -> "windows"
            it.startsWith("linux") -> "linux"
            it.startsWith("mac") -> "macos"
            else -> error("Unsupported relay platform")
        }
    }
    val architecture = when (System.getProperty("os.arch")) {
        "amd64", "x86_64" -> "x86_64"
        "aarch64", "arm64" -> "aarch64"
        else -> error("Unsupported relay architecture")
    }
    return "$platform-$architecture" to if (platform == "windows") "backend.exe" else "backend"
}
