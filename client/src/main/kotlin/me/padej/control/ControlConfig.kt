package me.padej.control

import com.mojang.authlib.GameProfile
import java.io.StringReader
import java.io.StringWriter
import java.net.URI
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.Locale
import java.util.Properties
import java.util.UUID

internal const val STANDARD_RELAY_PATH = "/control"
internal const val INSTANT_RELAY_PATH = "/control/instant"
internal const val DEFAULT_RELAY = "default"
private const val MAX_PASSWORD_BYTES = 256

internal data class RelayEntry(val id: String, val name: String, val url: URI, val password: String) {
    val host: String get() = if (url.scheme == defaultRelayScheme(url.host)) url.host else "${url.scheme}://${url.host}"
    val port: Int get() = relayPort(url.scheme, url.port)
}

internal data class RelayConfig(
    val relayId: String,
    val url: URI,
    val password: String,
    val modNamespaces: Set<String>,
    val profileId: UUID?,
    val token: String?,
    val instantApproved: Boolean = false,
)

internal class ControlConfig(private val path: Path) {
    var settings: RelayConfig? = null
        private set
    var relays = emptyList<RelayEntry>()
        private set
    var modNamespaces = emptySet<String>()
        private set
    var error: Boolean = false
        private set

    private var lastRead: ByteArray? = null
    private var lastProfile: GameProfile? = null

    fun reload(profile: GameProfile?) {
        try {
            val bytes = read()
            if (bytes != null && !error && lastRead?.contentEquals(bytes) == true && profile == lastProfile) return
            load(parse(bytes), profile, bytes)
        } catch (_: Exception) {
            error = true
        }
    }

    fun saveRelay(id: String?, name: String, address: String, port: Int?, profile: GameProfile?) {
        val properties = parse(read())
        val ids = relayIds(properties)
        val relayId = id ?: UUID.randomUUID().toString()
        val previous = id?.let {
            require(it in ids)
            runCatching { entry(properties, it) }.getOrNull() ?: relays.firstOrNull { saved -> saved.id == it }
        }
        val cleanName = name.trim()
        require(cleanName.length <= 40 && (id != null || cleanName.isNotEmpty()))
        val url = relayAddress(address.trim(), port, previous)
        properties.setProperty(key(relayId, "url"), url.toString())
        properties.setProperty("relay.${relayId}.name", cleanName)
        properties.setProperty("relay.${relayId}.lan", (url.scheme == "ws" && !isLoopback(url.host)).toString())
        if (id == null) properties.setProperty("relay.ids", (ids + relayId).joinToString(","))
        load(properties, profile, null)
    }

    fun selectRelay(id: String, profile: GameProfile?) {
        val properties = parse(read())
        require(id in relayIds(properties))
        properties.setProperty("relay.active", id)
        load(properties, profile, null)
    }

    fun saveAdmission(
        expected: RelayConfig,
        profile: GameProfile,
        approveInstant: Boolean,
        password: String?,
        verifiedToken: String?,
    ): Boolean {
        val properties = parse(read())
        val id = activeId(properties)
        if (id != expected.relayId || id !in relayIds(properties)) return false
        val relay = entry(properties, id)
        if (settingsFrom(properties, relay, profile) != expected) return false
        val endpoint = credentialEndpoint(relay.url)
        var changed = false
        fun set(key: String, value: String) {
            if (properties.getProperty(key) != value) {
                properties.setProperty(key, value)
                changed = true
            }
        }
        if (approveInstant) set(instantApprovalKey(id, profile), endpoint)
        if (password != null) {
            set("relay.$id.password", password)
            set("relay.$id.password-url", endpoint)
        }
        if (verifiedToken != null) {
            val profileId = profile.id()
            set(key(id, "token.$profileId"), verifiedToken)
            set("relay.$id.verified-token.$profileId", verifiedToken)
            set("relay.$id.verified-url.$profileId", endpoint)
        }
        if (changed) load(properties, profile, null)
        return true
    }

    fun recoveryTokens(expected: RelayConfig): List<String> {
        val profile = lastProfile ?: return emptyList()
        val properties = parse(read())
        val id = activeId(properties)
        if (id != expected.relayId || id !in relayIds(properties)) return emptyList()
        val relay = entry(properties, id)
        if (settingsFrom(properties, relay, profile) != expected) return emptyList()
        return savedTokens(properties, credentialEndpoint(relay.url), profile.id(), id)
    }

    fun deleteRelay(id: String, profile: GameProfile?) {
        val properties = parse(read())
        val ids = relayIds(properties)
        require(id in ids)
        properties.setProperty("relay.ids", (ids - id).joinToString(","))
        if (activeId(properties) == id) properties.setProperty("relay.active", "")
        properties.keys.removeIf {
            val property = it.toString()
            property.startsWith("relay.${id}.") ||
                id == DEFAULT_RELAY && (property == "url" || property == "pairing-code" ||
                    property == "token" || property.startsWith("token."))
        }
        load(properties, profile, null)
    }

    private fun load(properties: Properties, profile: GameProfile?, unchangedBytes: ByteArray?) {
        val ids = relayIds(properties)
        val saved = ids.map { entry(properties, it) }
        val active = saved.firstOrNull { it.id == activeId(properties) }
        val changed = normalize(properties, profile, active)
        val selected = active?.let { settingsFrom(properties, it, profile) }
        lastRead = if (unchangedBytes == null || changed) write(properties) else unchangedBytes
        lastProfile = profile
        relays = saved
        modNamespaces = namespaces(properties)
        settings = selected
        error = false
    }

    private fun normalize(properties: Properties, profile: GameProfile?, active: RelayEntry?): Boolean {
        var changed = false
        fun set(key: String, value: String) {
            if (properties.getProperty(key) != value) {
                properties.setProperty(key, value)
                changed = true
            }
        }
        if (!properties.containsKey("relay.ids")) set("relay.ids", DEFAULT_RELAY)
        if (!properties.containsKey("relay.active")) set("relay.active", DEFAULT_RELAY)
        if (DEFAULT_RELAY in relayIds(properties)) {
            if (!properties.containsKey("url")) set("url", DEFAULT_URL)
        }
        for (id in relayIds(properties)) {
            if (properties.remove(key(id, "pairing-code")) != null) changed = true
        }
        if (active != null && active.password.isNotEmpty() &&
            !properties.containsKey("relay.${active.id}.password-url")) {
            set("relay.${active.id}.password-url", credentialEndpoint(active.url))
        }
        if (!properties.containsKey("mirror-mod-namespaces")) set("mirror-mod-namespaces", "")
        if (profile != null) {
                val profileId = profile.id().toString()
            if (active != null) {
                val prefix = key(active.id, "token.")
                val tokenKey = prefix + profileId
                val endpointKey = "relay.${active.id}.credential-url"
                val boundEndpoint = properties.getProperty(endpointKey)
                val endpoint = credentialEndpoint(active.url)
                if (boundEndpoint != null && !equivalentCredentialEndpoint(boundEndpoint, endpoint)) {
                    properties.keys.removeIf {
                        val field = it.toString()
                        field.startsWith(prefix) || field.startsWith("relay.${active.id}.verified-token.") ||
                            field.startsWith("relay.${active.id}.verified-url.") || active.id == DEFAULT_RELAY && field == "token"
                    }
                }
                set(endpointKey, endpoint)
                val legacy = properties.getProperty("token", "").takeIf {
                    active.id == DEFAULT_RELAY && it.length >= 24 && properties.getProperty("player-uuid", profileId) == profileId
                }
                if (legacy != null) {
                    set(tokenKey, legacy)
                    properties.remove("token")
                    changed = true
                } else if (properties.getProperty(tokenKey).isNullOrBlank()) {
                    val savedToken = savedTokens(properties, endpoint, profile.id(), active.id).firstOrNull()
                    set(tokenKey, savedToken ?: (UUID.randomUUID().toString() + UUID.randomUUID()).replace("-", ""))
                }
            }
            set("player-uuid", profileId)
            set("player-name", profile.name())
        }
        return changed
    }

    private fun savedTokens(properties: Properties, endpoint: String, profileId: UUID, active: String): List<String> {
        val ids = listOf(active) + relayIds(properties).filter { it != active }
        return buildList {
            for (id in ids) {
                if (equivalentCredentialEndpoint(properties.getProperty("relay.$id.verified-url.$profileId"), endpoint)) {
                    properties.getProperty("relay.$id.verified-token.$profileId")?.let(::add)
                }
            }
            for (id in ids) {
                if (id != active && equivalentCredentialEndpoint(properties.getProperty("relay.$id.credential-url"), endpoint)) {
                    properties.getProperty(key(id, "token.$profileId"))?.let(::add)
                }
            }
        }.filter { it.length in 24..256 }.distinct()
    }

    private fun relayIds(properties: Properties): List<String> =
        properties.getProperty("relay.ids", DEFAULT_RELAY).split(',')
            .map(String::trim).filter(String::isNotEmpty).distinct().onEach {
                require(it == DEFAULT_RELAY || UUID.fromString(it).toString() == it)
            }

    private fun activeId(properties: Properties) = properties.getProperty("relay.active", DEFAULT_RELAY)

    private fun entry(properties: Properties, id: String): RelayEntry {
        val uri = URI.create(properties.getProperty(key(id, "url"), DEFAULT_URL).trim())
        val lan = properties.getProperty("relay.${id}.lan") == "true"
        require(uri.host != null && uri.userInfo == null && uri.fragment == null && uri.port in -1..65535 && uri.port != 0)
        require(if (lan) uri.scheme == "ws" && isLanRelayAddress(uri.host)
            else uri.scheme == "wss" || uri.scheme == "ws" && isLoopback(uri.host))
        val endpoint = credentialEndpoint(uri)
        val passwordUrl = properties.getProperty("relay.${id}.password-url", endpoint)
        val password = properties.getProperty("relay.${id}.password", "").takeIf { passwordUrl == endpoint }.orEmpty()
        require(relayPasswordValid(password))
        return RelayEntry(id, properties.getProperty("relay.${id}.name", ""), uri, password)
    }

    private fun settingsFrom(properties: Properties, active: RelayEntry, profile: GameProfile?): RelayConfig {
        val token = profile?.let { properties.getProperty(key(active.id, "token.${it.id()}")) }
        require(token == null || token.length in 24..256)
        val approved = profile != null &&
            properties.getProperty(instantApprovalKey(active.id, profile)) == credentialEndpoint(active.url)
        return RelayConfig(active.id, active.url, active.password, namespaces(properties), profile?.id(), token, approved)
    }

    private fun instantApprovalKey(id: String, profile: GameProfile) = "relay.$id.instant-approved.${profile.id()}"

    private fun namespaces(properties: Properties) = properties.getProperty("mirror-mod-namespaces", "").split(',')
        .map(String::trim).filter(String::isNotEmpty).toSet()

    private fun key(id: String, field: String) = if (id == DEFAULT_RELAY) field else "relay.${id}.${field}"

    private fun read() = if (Files.exists(path)) Files.readAllBytes(path) else null

    private fun parse(bytes: ByteArray?): Properties = Properties().apply {
        bytes?.let { load(StringReader(it.toString(Charsets.UTF_8))) }
    }

    private fun write(properties: Properties): ByteArray {
        Files.createDirectories(path.parent)
        val bytes = StringWriter().also { properties.store(it, "Control") }.toString().toByteArray()
        val temp = Files.createTempFile(path.parent, "control-", ".tmp")
        try {
            Files.write(temp, bytes)
            try {
                Files.move(temp, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temp, path, StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            Files.deleteIfExists(temp)
        }
        return bytes
    }

    private companion object {
        const val DEFAULT_URL = "ws://127.0.0.1:8765/control"
    }
}

internal fun relayPasswordValid(password: String): Boolean = password.toByteArray(Charsets.UTF_8).size <= MAX_PASSWORD_BYTES

private fun relayAddress(address: String, requestedPort: Int?, previous: RelayEntry?): URI {
    val input = URI.create(when {
        "://" in address -> address
        address.count { it == ':' } > 1 && address.none { it in "[]/?#@" } -> "//[$address]"
        else -> "//$address"
    })
    val host = requireNotNull(input.host)
    require(input.userInfo == null && input.fragment == null && !input.rawAuthority.endsWith(':'))
    require(input.port == -1 || input.port in 1..65535)
    require(requestedPort == null || requestedPort in 1..65535)
    val scheme = input.scheme?.lowercase(Locale.ROOT) ?: defaultRelayScheme(host)
    require(scheme == "wss" || scheme == "ws" && (isLoopback(host) || isLanRelayAddress(host)))
    val port = requestedPort ?: if (input.scheme == null && input.port == -1 && scheme == "ws") 8765 else input.port
    val old = previous?.url?.takeIf { it.host.equals(host, ignoreCase = true) && it.scheme == scheme }
    val samePort = old != null && relayPort(scheme, old.port) == relayPort(scheme, port)
    if (old != null && samePort && input.rawPath.isNullOrEmpty() && input.rawQuery == null) return old
    val path = input.rawPath.takeUnless { it.isNullOrEmpty() } ?: old?.rawPath?.takeUnless(String::isEmpty)
        ?: STANDARD_RELAY_PATH
    val query = input.rawQuery ?: old?.rawQuery?.takeIf { input.rawPath.isNullOrEmpty() && samePort }
    val authority = if (port == -1) host else "$host:$port"
    return URI.create("$scheme://$authority$path${query?.let { "?$it" }.orEmpty()}")
}

private fun relayPort(scheme: String, port: Int): Int = if (port != -1) port else if (scheme == "wss") 443 else 80

private fun defaultRelayScheme(host: String): String {
    if (isLoopback(host)) return "ws"
    if (isLanRelayAddress(host)) {
        val octets = host.split('.')
        if (octets[0] == "10" || octets[0] == "192" && octets[1] == "168" ||
            octets[0] == "172" && octets[1].toInt() in 16..31) return "ws"
    }
    return "wss"
}

private fun isLoopback(host: String): Boolean = host.lowercase(Locale.ROOT).removeSurrounding("[", "]") in
    setOf("127.0.0.1", "localhost", "::1")

private fun credentialEndpoint(url: URI): String =
    (if (url.path == INSTANT_RELAY_PATH) url.resolve(STANDARD_RELAY_PATH) else url).toString()

private fun equivalentCredentialEndpoint(saved: String?, endpoint: String): Boolean {
    if (saved == null) return false
    if (saved == endpoint) return true
    val previous = runCatching { URI.create(saved) }.getOrNull() ?: return false
    val current = URI.create(endpoint)
    return previous.scheme == current.scheme && previous.host?.equals(current.host, ignoreCase = true) == true &&
        relayPort(previous.scheme, previous.port) == relayPort(current.scheme, current.port) &&
        previous.rawPath == current.rawPath && previous.rawQuery == current.rawQuery
}
