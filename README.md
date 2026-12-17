# Control

<div align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="assets/readme/origami-dark.svg">
    <source media="(prefers-color-scheme: light)" srcset="assets/readme/origami-light.svg">
    <img src="assets/readme/origami-light.svg" alt="Control lets two Minecraft players share control of one character" width="900">
  </picture>
</div>

Control is a client-side Fabric mod for Minecraft 26.2 that lets a friend take the controls of your character. Once you accept their request, they see your world through your camera and play with your in-game permissions.

[Relay setup](docs/README.md#set-up-a-relay) · [Local testing](docs/README.md#run-two-clients-locally) · [Troubleshooting](docs/README.md#check-the-connection)

## Features

- Send a request from the main menu or a world without leaving your current game.
- Play in single-player worlds or on servers in Survival, Creative, Adventure, and Spectator modes.
- Keep the session open across dimension changes and respawns.
- Host a relay inside Minecraft on a trusted LAN or VPN, or run a standalone relay.

## Quick Start

### Install on both clients

Use two distinct Minecraft profiles. Install the same Control JAR in each client's `mods/` directory with these dependencies for Minecraft `26.2`.

| Dependency | Minimum version |
| --- | --- |
| Fabric Loader | `0.19.0` |
| Fabric API | `0.156.0+26.2` |
| Fabric Language Kotlin | `1.13.14+kotlin.2.4.20` |

To build the JAR from source, install JDK 25 and Rust with Cargo on your `PATH`. From the repository root, run the command for your platform.

**Windows**

```powershell
.\client\gradlew.bat -p client assemble
```

**Linux**

```sh
./client/gradlew -p client assemble
```

The mod JAR in `client/build/libs/` includes the relay for the operating system and architecture that built it.

### Connect over a trusted LAN or VPN

LAN traffic is unencrypted. Leave **Instant control** off so each session requires approval.

1. **Alex** opens a world, presses `F7`, and chooses **Saved relays → Host a LAN relay**. Select the network adapter, leave the port at `0` for automatic selection, and click **Start**. The host connects automatically.
2. **Alex** clicks **Copy address** and shares the URL with Steve, along with the password if one was set.
3. **Steve** can stay at the main menu. Press `F7`, choose **Saved relays → Add relay**, enter a name, and paste the URL into **IP or hostname**. Leave **Port** blank. Save the entry, select it, and click **Connect**.

### Start and stop a session

1. **Steve** presses `F7` and selects Alex to request control. From a world, Steve can also run `/control Alex`.
2. **Alex** closes any open container, opens Control with `F7` or `/control`, and accepts. Steve now sees Alex's world and controls Alex's character.
3. **Either player** can press `F8` or run `/control stop`. Alex can also press the sneak key three times quickly. Steve returns to the main menu or the world that stayed open during the session.

## Documentation

- [Run Steve and Alex on one computer](docs/README.md#run-two-clients-locally)
- [Host a LAN relay or use Radmin VPN](docs/README.md#built-in-lan-relay)
- [Deploy a standalone relay behind a TLS proxy](docs/README.md#set-up-a-relay)
- [Manage passwords and ports in the relay console](docs/README.md#relay-console)
- [Check connectivity](docs/README.md#check-the-connection) and [diagnose disconnects](docs/README.md#disconnect-diagnostics)
- [Review relay benchmarks and reproduce the measurements](server/bench/README.md)

## Configuration

Use `F7` to manage saved relays. Switching relays ends the current session. Each client stores relay settings and profile tokens in `config/control.properties`.

**[Instant control](docs/README.md#instant-control)** lets any connected player take control without a new confirmation once the target profile has approved that relay and loaded a world. Use it only on a private relay for your own accounts.

To relay Fabric gameplay channels, add `mirror-mod-namespaces=namespace1,namespace2` to `control.properties` on both clients, listing the namespaces of the mods you need. Use compatible versions of those mods on both clients and the Minecraft server. Mods with their own handshake or an external connection may need separate integration.

## Architecture

Both clients connect to the same WebSocket relay. Steve's client creates a local mirror of Alex's world. If Steve already has a world open, his character stays there and remains subject to that world's physics.

The mirror uses Alex's current game mode, a snapshot of Alex's abilities, and Alex's camera. Server-driven mode changes take effect during the session. Inventory clicks and item drops use standard client prediction. Minecraft packets update slots, the carried item, and other container state. The mirror loads chunks within the radius Alex receives from the server.

Alex must close any open container before accepting. If Alex changes dimensions or switches backend servers within the same Minecraft connection, the mirror loads the new world in the current session. When Alex dies, the session waits for either client to request a respawn. A brief network stall can pause the session while Control reloads the mirror. If the relay connection closes, the session ends.

During a session, changes to skin layers, the cape, or the main hand in the **Appearance** menu apply to Alex. Steve's own settings are preserved.

Both clients use the standard block-breaking cracks and particles. If the Minecraft server sends a crack stage for a block, that stage takes precedence over local prediction.

See [Protocol and deployment](docs/README.md#protocol-and-deployment) for packet handling and Unix socket support.

## License

[GNU General Public License v2.0](LICENSE)
