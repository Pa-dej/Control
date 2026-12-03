# Control MVP

Control lets two Minecraft 26.2 clients share control of a character through the same relay. Steve can invite Alex from the main menu with `F7` or from a world with `/control <username>`. Alex can accept in a single-player world or on a Minecraft server in Survival, Creative, Adventure, or Spectator mode. Steve then sees a mirror of Alex's world and controls Alex's character. If Steve already has a world open, his own character stays there and continues to follow that world's physics. Either player can end the session with `/control stop` or `F8`. Steve returns to his world or the main menu.

## Build

- In `client/`, run `.\gradlew.bat assemble` with JDK 25 and `cargo` on your `PATH`. The JAR in `client/build/libs/` includes a release build of the relay for the operating system and architecture used to build it.
- Install the same Control build for Minecraft 26.2 on both clients. The minimum versions in `client/build.gradle.kts` are Fabric Loader `0.19.0`, Fabric API `0.156.0+26.2`, and Fabric Language Kotlin `1.13.14+kotlin.2.4.20`.
- In `server/`, run `cargo build --release` to build the standalone relay. The executable is `backend` (`backend.exe` on Windows).

## Run two clients locally

In `client/`, run `.\gradlew.bat runtest` on Windows or `./gradlew runtest` on Linux. Gradle builds the Rust relay, starts it on a free local port, and launches Steve and Alex. You need JDK 25 and `cargo` on your `PATH`.

To set custom usernames, pass `runtest --args="--username1=PlayerOne --username2=PlayerTwo"`. If you supply one username, the other keeps its default.

To test on one computer, open a single-player world as Alex and leave Steve at the main menu. Press `F7` as Steve and select Alex. Then open Control with `F7` or `/control` as Alex and accept the request. To check that Steve's original world is preserved, repeat the test with Steve in a separate world.

You can also connect both clients to a Minecraft 26.2 test server with `online-mode=false`. Pass `-PcontrolTestServer=127.0.0.1:25565` to connect automatically to an already running server at that address.

Game directories and logs are in `client/run-test/`. Each launch copies `client/run/options.txt` to both test clients if the file exists. `runtest` updates the port and token for its local relay entry. Saved external relays, their tokens, and the selected entry are preserved between runs. Closing either client ends the test run.

## Disconnect diagnostics

In `client/`, run `.\gradlew.bat runclient --args="--debug"`. Control appends one JSON entry to `client/run/logs/logouts.log` whenever a session ends or a request is canceled. Each entry records the time, the source and reason for the disconnect, the session state, and a stack trace when available. With a custom game directory, look for the file in that directory's `logs/` folder.

## Set up a relay

1. Start `backend`. On its first run it creates `accounts.json`. Set `CONTROL_ACCOUNTS` to change the file path or `CONTROL_BIND` to change the listen address, which defaults to `127.0.0.1:8765`. On a VPS, configure a TLS reverse proxy to forward WebSocket and HEAD requests on `/control` to the relay's local port.
2. To require a shared password, set `CONTROL_PASSWORD` before starting the relay. Use `set "CONTROL_PASSWORD=your-password"` in Windows Command Prompt or `$env:CONTROL_PASSWORD = 'your-password'` in PowerShell. The relay registers each profile on its first successful connection. On subsequent connections it checks the shared password and that profile's token.
3. On each client, press `F7` and open **Saved relays**. Enter a relay name, address, and port. Select **Show address and port** to reveal those fields. You can paste a full URL into **IP or hostname** and leave **Port** blank. A public address without a scheme uses `wss` on port `443` by default. Localhost and private IPv4 addresses use `ws` on port `8765`. Select the entry and click **Connect**. The client prompts for a password if required. Select **Remember** to save it after a successful login.
4. The client creates `config/control.properties` and saves the token accepted by the relay for the Minecraft profile UUID. If a token is rejected, the client tries saved tokens for the same address and UUID and updates the selected entry after a successful login. If the working token is lost, restore it from a config backup or reset that profile's relay entry. The menu picks up config changes. Switching relays ends the current session.
5. Steve sends an invitation with `/control <username>` or from the Control screen. In standard mode, Alex accepts the invitation on the Control screen. Steve uses Alex's in-game permissions during the session. Alex can end it by pressing the sneak key three times quickly. Either player can use `/control stop` or the stop key, which defaults to `F8`.

### Relay console

Enter commands in the running `backend` process's console and press Enter.

| Command | Action |
| --- | --- |
| `help` | List available commands. |
| `status` | Show the listen address, mode, password requirement, and connection counts. |
| `set password <password>` | Change the shared password for new connections. |
| `unset password` | Allow connections without a shared password. |
| `set port <port>` | Move the TCP listener to a new port on the same address. Use `0` to let the OS choose. |
| `stop` | Stop the relay process. |

Changing the TCP port preserves existing WebSocket connections. If the new port is occupied, the relay keeps listening on the old one. Set `CONTROL_BIND` and `CONTROL_PASSWORD` to carry your settings over to future launches. If you change the port on a VPS, update the TLS proxy's upstream address.

### Instant control

For your own alternate accounts, run `cargo run --release -- --instant` or `./backend --instant` on the VPS. The `status` command shows `mode: instant`. Keep using the same address in Minecraft. On the first connection, clients show a warning with **Continue** and **Cancel**. The client stores approval for the selected relay and Minecraft profile independently of the password setting. Once the target has a world loaded, any connected player can start a session by sending a request.

For a headless client, set the full `url`, for example `ws://127.0.0.1:8765/control`. Use `relay.default.password` for the default relay's password. To explicitly approve instant mode for that relay, add `relay.default.instant-approved.<UUID>=ws://127.0.0.1:8765/control`, replacing `<UUID>` with the Minecraft profile UUID used to launch the client.

## In-game behavior

The mirror uses Alex's current game mode, a snapshot of Alex's abilities, and Alex's camera. Server-driven mode changes take effect during the session. Inventory clicks and item drops use standard client prediction. Minecraft packets update slots, the carried item, and other container state. The mirror loads chunks within the radius Alex receives from the server.

Alex must close any open container before accepting. If Alex changes dimensions or switches backend servers within the same Minecraft connection, the mirror loads the new world in the current session. When Alex dies, the session waits for either client to request a respawn. A brief network stall can pause the session while Control reloads the mirror. If the relay connection closes, the session ends.

During a session, changes to skin layers, the cape, or the main hand in the **Appearance** menu apply to Alex. Steve's own settings are preserved.

Both clients use the standard block-breaking cracks and particles. If the Minecraft server sends a crack stage for a block, that stage takes precedence over local prediction.

To relay Fabric gameplay channels, add `mirror-mod-namespaces=namespace1,namespace2` to `control.properties` on both clients, listing the namespaces of the mods you need. Use compatible versions of those mods on both clients and the Minecraft server. Mods with their own handshake or an external connection may need separate integration.

## Protocol and deployment

Control sends its own messages in WebSocket text frames. Before loading the world, the mirror receives Alex's synchronized registries and enabled feature flags through native Minecraft configuration packets. When Steve has a background world, his client and the mirror share the static Minecraft tags from that world. Gameplay `CustomPayload` data travels in binary Minecraft packets. The mod accepts `/control apply` only when entered directly.

On Unix, you can start the relay with `CONTROL_UNIX_SOCKET=/run/control/relay.sock` and point a local TLS proxy at the socket. The directory must already exist, and its permissions must allow the proxy to open the socket. On restart, use an unused socket path or remove the socket file left by the stopped process.

See the [relay benchmark report](server/bench/README.md) for load profiles and commands to repeat the measurements.

## Built-in LAN relay

1. On the host, open **F7 → Saved relays → Host a LAN relay**. Choose the Radmin VPN or local network adapter and click **Start**. Set the port to `0` to let the OS choose a free TCP port.
2. Enter a password to restrict access. For your own alternate accounts, you can select **Instant control**. Share the IPv4 address, port, selected mode, and password, if set, with guests.
3. On each guest, open **F7 → Saved relays → Add relay**, enter a name, and paste the URL from the host's **Copy address** button into **IP or hostname**. Leave **Port** blank when using the copied URL. With Radmin VPN, you can also enter `ws://26.x.x.x:<port>` manually. Save and select the entry, then click **Connect**. The client prompts for any configured password. The host connects automatically.
4. The host can leave the LAN screen with **Done**. Clicking **Stop relay**, switching to a saved relay, or closing Minecraft stops the hosted relay.

LAN mode uses an unencrypted WebSocket on the selected IPv4 address. Use a trusted LAN or VPN.

To start a LAN relay from a separate console, run `backend lan <adapter-IPv4>:3003`. On a Windows host using Radmin VPN, use the IPv4 address shown in the Radmin VPN window. The `status` command also works in this mode.

### Check the connection

| Connection | Minecraft relay entry | Check from a player's computer |
| --- | --- | --- |
| VPS through Caddy | Domain or IP address. If the TLS proxy uses a port other than `443`, include it in the address. | `curl.exe -I https://<domain-or-IP>/control` |
| LAN or Radmin VPN | A URL such as `ws://<host-IPv4>:<port>/control` from the LAN screen. | `curl.exe -I http://<host-IPv4>:3003/control` for port `3003`. |

A successful HEAD request returns `200` and the `x-control-protocol: 2`, `x-control-instant`, and `x-control-password` headers. On the VPS, check the upstream with `curl -I http://127.0.0.1:8765/control`, using the port shown by `status`. Caddy must forward both HEAD and WebSocket requests to that upstream. In Minecraft, select the relay and click **Connect**. When both distinct Minecraft profiles connect, `status` shows `connected: 2`. Alex needs a loaded world to receive an invitation.

If Minecraft reports that it could not load the relay settings, check the active entry's address, scheme, and port, then look for `Relay discovery failed` in that client's `logs/latest.log`. For errors after the WebSocket opens, look for `Relay connection failed`, `Relay receive failed`, or `Relay closed`. For the built-in LAN relay, also check `logs/control-lan.log` on the host.
