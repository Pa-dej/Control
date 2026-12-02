import java.io.File
import java.nio.channels.FileChannel
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.WRITE
import java.util.Properties
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

private data class TestPlayer(val name: String) {
    val uuid: UUID = UUID.nameUUIDFromBytes("OfflinePlayer:$name".toByteArray(Charsets.UTF_8))
    val token = "${UUID.randomUUID()}${UUID.randomUUID()}"
}

private data class TestProcess(val name: String, val process: Process, val log: File)

private fun updateTestRelay(config: File, player: TestPlayer, port: Int) {
    val properties = Properties()
    if (config.isFile) config.reader().use(properties::load)
    val ids = properties.getProperty("relay.ids", "default").split(',').map(String::trim).filter(String::isNotEmpty)
    fun key(id: String, property: String) = if (id == "default") property else "relay.$id.$property"

    val previousId = properties.getProperty("runtest.relay-id")
    val previousUrl = properties.getProperty("runtest.relay-url")
    val defaultUrl = properties.getProperty("url", "ws://127.0.0.1:8765/control")
    val relayId = when {
        previousId != null && previousId in ids && previousUrl != null &&
            properties.getProperty(key(previousId, "url")) == previousUrl -> previousId
        previousId == null && "default" in ids && defaultUrl.startsWith("ws://127.0.0.1:") -> "default"
        else -> UUID.randomUUID().toString()
    }

    val address = "ws://127.0.0.1:$port/control"
    properties.setProperty("relay.ids", (ids + relayId).distinct().joinToString(","))
    if (properties.getProperty("relay.active") == null) properties.setProperty("relay.active", relayId)
    properties.setProperty(key(relayId, "url"), address)
    properties.setProperty(key(relayId, "token.${player.uuid}"), player.token)
    properties.setProperty("relay.$relayId.credential-url", address)
    properties.setProperty("runtest.relay-id", relayId)
    properties.setProperty("runtest.relay-url", address)
    if (relayId == "default") properties.remove("token")

    val path = config.toPath()
    val temp = Files.createTempFile(path.parent, "control-runtest-", ".tmp")
    try {
        Files.newBufferedWriter(temp).use { properties.store(it, "Control") }
        try {
            Files.move(temp, path, ATOMIC_MOVE, REPLACE_EXISTING)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(temp, path, REPLACE_EXISTING)
        }
    } finally {
        Files.deleteIfExists(temp)
    }
}

private fun javaArgument(value: String): String =
    "\"${value.replace("\\", "\\\\").replace("\"", "\\\"")}\""

private fun awaitRelay(relay: TestProcess): Int {
    val ready = Regex("""Control relay listening on 127\.0\.0\.1:(\d+)""")
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
    while (relay.process.isAlive && System.nanoTime() < deadline) {
        val port = relay.log.useLines { lines ->
            lines.firstNotNullOfOrNull { ready.matchEntire(it)?.groupValues?.get(1)?.toInt() }
        }
        if (port != null) return port
        Thread.sleep(100)
    }
    throw GradleException("Control relay did not start. See ${relay.log.absolutePath}")
}

private fun stopTestProcesses(children: List<TestProcess>) {
    children.asReversed().forEach { it.process.destroy() }
    children.asReversed().forEach { child ->
        try {
            if (!child.process.waitFor(3, TimeUnit.SECONDS)) child.process.destroyForcibly()
        } catch (_: InterruptedException) {
            child.process.destroyForcibly()
            Thread.currentThread().interrupt()
        }
    }
}

val rustProject = layout.projectDirectory.dir("../server")
val cargoTarget = layout.buildDirectory.dir("control-test/cargo")
val testDirectory = layout.projectDirectory.dir("run-test")
val runOptions = layout.projectDirectory.file("run/options.txt").asFile
val testServer = providers.gradleProperty("controlTestServer").orNull
val runClient = tasks.named<JavaExec>("runClient")

val buildControlTestRelay by tasks.registering(Exec::class) {
    description = "Builds the Rust relay for the local Control test."
    workingDir(rustProject)
    commandLine("cargo", "build", "--locked", "--target-dir", cargoTarget.get().asFile.absolutePath)
}

tasks.register("runtest") {
    group = "fabric"
    description = "Runs Minecraft as Steve and Alex with a local Control relay."
    dependsOn("classes", "configureClientLaunch", buildControlTestRelay)
    notCompatibleWithConfigurationCache("Uses the Loom runClient configuration to launch and supervise local processes")

    doLast {
        val root = testDirectory.asFile.apply { mkdirs() }
        val lockFile = root.resolve("launcher.lock")
        FileChannel.open(lockFile.toPath(), CREATE, WRITE).use { channel ->
            val lock = channel.tryLock() ?: throw GradleException("A Control test is already running in $root")
            lock.use {
                val players = listOf(TestPlayer("Steve"), TestPlayer("Alex"))
                val accounts = root.resolve("accounts.json")
                accounts.writeText(players.joinToString(",\n", "{\n", "\n}\n") {
                    "  \"${it.uuid}\": {\"name\": \"${it.name}\", \"token\": \"${it.token}\"}"
                })

                val children = CopyOnWriteArrayList<TestProcess>()
                val shutdown = Thread({ stopTestProcesses(children) }, "control-test-shutdown")
                val runtime = Runtime.getRuntime()
                runtime.addShutdownHook(shutdown)
                fun start(name: String, builder: ProcessBuilder): TestProcess {
                    val log = root.resolve("$name.log")
                    val child = TestProcess(name, builder.redirectErrorStream(true).redirectOutput(log).start(), log)
                    children.add(child)
                    return child
                }

                try {
                    val suffix = if (System.getProperty("os.name").startsWith("Windows", ignoreCase = true)) ".exe" else ""
                    val backend = cargoTarget.get().file("debug/backend$suffix").asFile
                    val relayBuilder = ProcessBuilder(backend.absolutePath).directory(root)
                    relayBuilder.environment()["CONTROL_BIND"] = "127.0.0.1:0"
                    relayBuilder.environment()["CONTROL_ACCOUNTS"] = accounts.absolutePath
                    val relay = start("relay", relayBuilder)
                    val port = awaitRelay(relay)
                    logger.lifecycle("Control test relay listening on ws://127.0.0.1:$port/control")

                    val launch = runClient.get()
                    val java = launch.javaLauncher.get().executablePath.asFile.absolutePath
                    // Loom shortens its Windows classpath with an @file. The argument file below supplies it directly.
                    val launchArgs = launch.allJvmArgs.filterNot { it.startsWith("@") } +
                        listOf("-classpath", launch.classpath.asPath, launch.mainClass.get()) + launch.args.orEmpty()
                    val options = runOptions.takeIf { it.isFile }?.readBytes()
                    for (player in players) {
                        val gameDir = root.resolve(player.name.lowercase()).apply { mkdirs() }
                        if (options != null) gameDir.resolve("options.txt").writeBytes(options)
                        val config = gameDir.resolve("config").apply { mkdirs() }.resolve("control.properties")
                        updateTestRelay(config, player, port)
                        val args = launchArgs + listOf("--gameDir", gameDir.absolutePath,
                            "--username", player.name, "--uuid", player.uuid.toString()) +
                            (testServer?.let { listOf("--quickPlayMultiplayer", it) } ?: emptyList())
                        val argFile = root.resolve("${player.name.lowercase()}.args")
                        argFile.writeText(args.joinToString("\n", postfix = "\n", transform = ::javaArgument))
                        val client = start(player.name, ProcessBuilder(java, "@${argFile.absolutePath}").directory(gameDir))
                        logger.lifecycle("Started Minecraft as ${player.name}. Log: ${client.log.absolutePath}")
                    }

                    val exits = children.map { child -> child.process.onExit().thenApply { child } }
                    val ended = CompletableFuture.anyOf(*exits.toTypedArray()).get() as TestProcess
                    if (ended.process.exitValue() != 0 || ended === relay) {
                        throw GradleException("${ended.name} exited with code ${ended.process.exitValue()}. See ${ended.log.absolutePath}")
                    }
                    logger.lifecycle("${ended.name} closed Minecraft. Stopping the Control test.")
                } finally {
                    stopTestProcesses(children)
                    runtime.removeShutdownHook(shutdown)
                }
            }
        }
    }
}
