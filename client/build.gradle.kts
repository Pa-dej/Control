plugins {
    id("net.fabricmc.fabric-loom") version "1.17.21"
    kotlin("jvm") version "2.4.21"
}

group = "me.padej.control"
version = "0.1.0"

val minecraftVersion = "26.2"
val loaderVersion = "0.19.0"
val fabricKotlinVersion = "1.13.14+kotlin.2.4.20"
val fabricApiVersion = "0.156.0+26.2"

repositories {
    mavenCentral()
}

dependencies {
    // Minecraft 26.2 already uses Mojang's official names.
    minecraft("com.mojang:minecraft:$minecraftVersion")
    implementation("net.fabricmc:fabric-loader:$loaderVersion")
    implementation("net.fabricmc:fabric-language-kotlin:$fabricKotlinVersion")
    implementation("net.fabricmc.fabric-api:fabric-api:$fabricApiVersion")
}

kotlin {
    jvmToolchain(25)
}

loom {
    accessWidenerPath = file("src/main/resources/control.classtweaker")
}

val relayOs = System.getProperty("os.name").lowercase().let {
    when {
        it.startsWith("windows") -> "windows"
        it.startsWith("linux") -> "linux"
        it.startsWith("mac") -> "macos"
        else -> error("Unsupported relay build platform: $it")
    }
}
val relayArch = when (val arch = System.getProperty("os.arch")) {
    "amd64", "x86_64" -> "x86_64"
    "aarch64", "arm64" -> "aarch64"
    else -> error("Unsupported relay build architecture: $arch")
}
val bundledRelayName = if (relayOs == "windows") "backend.exe" else "backend"
val relayProject = layout.projectDirectory.dir("../server")
val relayTarget = layout.buildDirectory.dir("bundled-relay/cargo")
val relayBinary = relayTarget.map { it.file("release/$bundledRelayName") }
val buildBundledRelay by tasks.registering(Exec::class) {
    workingDir(relayProject)
    inputs.files(relayProject.file("Cargo.toml"), relayProject.file("Cargo.lock"), relayProject.dir("src"))
    outputs.file(relayBinary)
    commandLine("cargo", "build", "--release", "--locked", "--target-dir", relayTarget.get().asFile.absolutePath)
    if (gradle.startParameter.isOffline) args("--offline")
}

tasks.processResources {
    dependsOn(buildBundledRelay)
    from(relayBinary) { into("control/relay/$relayOs-$relayArch") }
    val metadata = mapOf(
        "version" to project.version.toString(),
        "minecraftVersion" to minecraftVersion,
        "loaderVersion" to loaderVersion,
        "fabricKotlinVersion" to fabricKotlinVersion,
        "fabricApiVersion" to fabricApiVersion,
    )
    inputs.properties(metadata)
    filesMatching("fabric.mod.json") {
        expand(metadata)
    }
}

apply(from = "gradle/control-test.gradle.kts")
