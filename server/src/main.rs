use std::borrow::Cow;
use std::collections::{BTreeSet, HashMap};
use std::env;
use std::io;
use std::net::SocketAddr;
use std::sync::Arc;
use std::time::{Duration, Instant};

use axum::extract::State;
use axum::extract::ws::{CloseFrame, Message, Utf8Bytes, WebSocket, WebSocketUpgrade, close_code};
use axum::response::Response;
use axum::serve::ListenerExt;
use axum::{Router, routing::get};
use futures_util::stream::{SplitSink, SplitStream};
use futures_util::{SinkExt, StreamExt};
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};
use subtle::ConstantTimeEq;
use tokio::sync::{Mutex, mpsc, oneshot, watch};
use tokio::time::{interval, timeout};
use uuid::Uuid;
mod accounts;
mod console;
mod transport;
use accounts::AccountStore;
use console::ConsoleEndpoint;
use transport::{MAX_PACKET, Outbox, Phase, Queued, ReaderRoute, Route, SessionPhase};

const MAX_CONTROL: usize = 4096;
const MAX_PASSWORD_BYTES: usize = 256;
const INVALID_PASSWORD: &str = "Invalid relay password.";
const INVALID_PASSWORD_CLOSE: u16 = 4001;
const PROTOCOL_VERSION: u32 = 2;
const RESPONSE_TIMEOUT: Duration = Duration::from_secs(5);
const CLIENT_IDLE_TIMEOUT: Duration = Duration::from_secs(30);
const WRITE_TIMEOUT: Duration = Duration::from_secs(15);
const MAX_BATCH_MESSAGES: usize = 64;
const MAX_BATCH_BYTES: usize = 512 * 1024;

#[derive(Deserialize, Serialize)]
struct Account {
    name: String,
    token: String,
}

#[derive(Deserialize)]
#[serde(tag = "type", rename_all = "snake_case")]
enum Command {
    Hello {
        version: u32,
        player: Uuid,
        token: String,
        name: Option<String>,
        password: Option<String>,
        #[serde(default)]
        instant: bool,
    },
    Presence {
        available: bool,
    },
    Invite {
        target: Uuid,
    },
    Answer {
        id: Uuid,
        accept: bool,
    },
    SnapshotProfile {
        id: Uuid,
        #[serde(default)]
        snapshot: u64,
        profile: Uuid,
        name: String,
        channels: Vec<String>,
    },
    SnapshotEnd {
        id: Uuid,
        #[serde(default)]
        snapshot: u64,
    },
    Ready {
        id: Uuid,
        #[serde(default)]
        snapshot: u64,
    },
    Stop {
        id: Uuid,
        reason: Option<String>,
    },
    Ping,
}

struct Client {
    generation: Uuid,
    available: Option<Utf8Bytes>,
    outbox: Arc<Outbox>,
    route: watch::Sender<Option<Arc<Route>>>,
}

struct Session {
    controller: Uuid,
    target: Uuid,
    phase: Arc<SessionPhase>,
    snapshot: u64,
    expires: Option<Instant>,
}

impl Session {
    fn contains(&self, player: Uuid) -> bool {
        player == self.controller || player == self.target
    }
}

struct Relay {
    instant: bool,
    password: Option<String>,
    account_store: AccountStore,
    accounts: HashMap<Uuid, Account>,
    clients: HashMap<Uuid, Client>,
    sessions: HashMap<Uuid, Session>,
    player_sessions: HashMap<Uuid, Uuid>,
    deadlines: BTreeSet<(Instant, Uuid)>,
}

impl Relay {
    fn authorize(
        &mut self,
        player: Uuid,
        token: &str,
        name: Option<&str>,
        password: Option<&str>,
    ) -> Result<(), &'static str> {
        if let Some(expected) = &self.password
            && !password
                .is_some_and(|password| bool::from(expected.as_bytes().ct_eq(password.as_bytes())))
        {
            return Err(INVALID_PASSWORD);
        }
        if let Some(account) = self.accounts.get(&player) {
            return bool::from(account.token.as_bytes().ct_eq(token.as_bytes()))
                .then_some(())
                .ok_or("Control authentication failed for this Minecraft profile.");
        }
        let name = name
            .filter(|name| {
                (1..=16).contains(&name.len())
                    && name.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'_')
            })
            .ok_or("Invalid Minecraft profile name.")?;
        if !(24..=256).contains(&token.len()) {
            return Err("Invalid account token.");
        }
        self.accounts.insert(
            player,
            Account {
                name: name.to_owned(),
                token: token.to_owned(),
            },
        );
        if let Err(error) = self.account_store.save(&self.accounts) {
            self.accounts.remove(&player);
            eprintln!("Could not save a Control account: {error}");
            return Err("The relay could not save the account.");
        }
        Ok(())
    }

    fn send(&self, player: Uuid, message: Message) -> bool {
        let Some(client) = self.clients.get(&player) else {
            return false;
        };
        client.outbox.send(message)
    }

    fn json(&self, player: Uuid, event: Value) -> bool {
        self.send(player, Message::Text(event.to_string().into()))
    }

    fn presence(&self, player: Uuid, available: bool) -> Utf8Bytes {
        json!({"type":"presence", "player":player, "name":self.accounts[&player].name, "available":available})
            .to_string().into()
    }

    fn announce_presence(&self, player: Uuid, event: Utf8Bytes) {
        for (&peer, client) in &self.clients {
            if peer != player {
                client.outbox.send(Message::Text(event.clone()));
            }
        }
    }

    fn end(&mut self, id: Uuid, reason: &str) {
        if let Some(session) = self.sessions.remove(&id) {
            session.phase.set(Phase::Dead);
            if let Some(deadline) = session.expires {
                self.deadlines.remove(&(deadline, id));
            }
            let event = Message::Text(
                json!({"type":"ended", "id":id, "reason":reason})
                    .to_string()
                    .into(),
            );
            for player in [session.controller, session.target] {
                self.player_sessions.remove(&player);
                if let Some(client) = self.clients.get(&player) {
                    client.route.send_replace(None);
                    if !client.outbox.send(event.clone()) {
                        client.outbox.disconnect();
                    }
                }
            }
            eprintln!("Control {id}: {reason}");
        }
    }

    fn leave(&mut self, player: Uuid, generation: Uuid, reason: &str) {
        if !self
            .clients
            .get(&player)
            .is_some_and(|client| client.generation == generation)
        {
            return;
        }
        let client = self.clients.remove(&player).unwrap();
        if client.available.is_some() {
            self.announce_presence(player, self.presence(player, false));
        }
        if let Some(id) = self.session_id(player) {
            self.end(id, &format!("Peer disconnected: {reason}"));
        }
    }

    fn session_id(&self, player: Uuid) -> Option<Uuid> {
        self.player_sessions.get(&player).copied()
    }

    fn set_deadline(&mut self, id: Uuid, timeout: Option<Duration>) {
        let session = self.sessions.get_mut(&id).unwrap();
        if let Some(deadline) = session.expires {
            self.deadlines.remove(&(deadline, id));
        }
        session.expires = timeout.map(|duration| Instant::now() + duration);
        if let Some(deadline) = session.expires {
            self.deadlines.insert((deadline, id));
        }
    }

    fn expire(&mut self) {
        let now = Instant::now();
        while let Some((deadline, id)) = self.deadlines.first().copied() {
            if deadline > now {
                break;
            }
            self.end(id, "Session timed out");
        }
    }

    fn prepare(&mut self, id: Uuid) {
        let session = &self.sessions[&id];
        session.phase.set(Phase::Preparing);
        let (controller, target) = (session.controller, session.target);
        self.set_deadline(id, Some(Duration::from_secs(40)));
        let viewer = self.json(controller, json!({"type":"starting", "id":id, "role":"controller", "peer":self.accounts[&target].name}));
        let controlled = self.json(target, json!({"type":"starting", "id":id, "role":"target", "peer":self.accounts[&controller].name, "peer_id":controller}));
        if !viewer || !controlled {
            self.end(id, "Peer queue is full");
        }
    }

    fn command(&mut self, player: Uuid, command: Command) -> Result<(), &'static str> {
        self.expire();
        match command {
            Command::Presence { available } => {
                if self.clients[&player].available.is_some() != available {
                    let event = self.presence(player, available);
                    self.clients.get_mut(&player).unwrap().available =
                        available.then(|| event.clone());
                    self.announce_presence(player, event);
                    if !available
                        && let Some(id) = self.session_id(player)
                        && self.sessions[&id].target == player
                    {
                        self.end(id, "The controlled player left their Minecraft world");
                    }
                }
            }
            Command::Invite { target } => {
                if player == target {
                    return Err("Choose another player to control");
                }
                if self.session_id(player).is_some() {
                    return Err("You already have a Control request or session. Use /control stop");
                }
                if self.session_id(target).is_some() {
                    return Err("That player is already in a Control request or session");
                }
                let Some(peer) = self.clients.get(&target) else {
                    return Err("Player is offline on Control");
                };
                if peer.available.is_none() {
                    return Err("The player is unavailable for control");
                }
                let id = Uuid::new_v4();
                let phase = Arc::new(SessionPhase::new());
                let controller = &self.clients[&player];
                for (source, destination, is_target) in
                    [(controller, peer, false), (peer, controller, true)]
                {
                    source.route.send_replace(Some(Arc::new(Route {
                        id: id.as_u128(),
                        phase: Arc::clone(&phase),
                        peer: Arc::clone(&destination.outbox),
                        target: is_target,
                    })));
                }
                let requested = self.json(
                    target,
                    json!({"type":"request", "id":id, "from": self.accounts[&player].name}),
                );
                let confirmed = self.json(
                    player,
                    json!({"type":"requested", "id":id, "target": self.accounts[&target].name}),
                );
                self.sessions.insert(
                    id,
                    Session {
                        snapshot: 0,
                        controller: player,
                        target,
                        phase,
                        expires: None,
                    },
                );
                self.player_sessions.insert(player, id);
                self.player_sessions.insert(target, id);
                if !requested || !confirmed {
                    self.end(id, "Peer queue is full");
                } else if self.instant {
                    self.prepare(id);
                } else {
                    self.set_deadline(id, Some(Duration::from_secs(30)));
                }
            }
            Command::Answer { id, accept } => {
                if !self.sessions.get(&id).is_some_and(|session| {
                    session.phase.is(Phase::Invited) && session.target == player
                }) {
                    return Err("No current incoming request");
                }
                if accept {
                    self.prepare(id);
                } else {
                    self.end(id, "Request declined");
                }
            }
            Command::SnapshotProfile {
                id,
                snapshot,
                profile,
                name,
                channels,
            } => {
                let session = self
                    .sessions
                    .get_mut(&id)
                    .filter(|session| session.target == player)
                    .ok_or("Mirror profile is not expected")?;
                if snapshot == 0 && session.phase.is(Phase::Preparing) {
                    session.phase.set(Phase::Snapshot);
                } else if snapshot > session.snapshot
                    && [
                        Phase::Snapshot,
                        Phase::Loading,
                        Phase::Active,
                        Phase::Resnapshot,
                        Phase::Reloading,
                    ]
                    .into_iter()
                    .any(|phase| session.phase.is(phase))
                {
                    session.phase.set(Phase::Resnapshot);
                } else {
                    return Err("Mirror profile is not expected");
                }
                session.snapshot = snapshot;
                let controller = session.controller;
                self.set_deadline(id, Some(Duration::from_secs(40)));
                if !self.json(controller, json!({"type":"snapshot_profile", "id":id, "snapshot":snapshot, "profile":profile, "name":name, "channels":channels})) {
                    self.end(id, "Peer queue is full");
                }
            }
            Command::SnapshotEnd { id, snapshot } => {
                let session = self
                    .sessions
                    .get_mut(&id)
                    .filter(|session| session.target == player && session.snapshot == snapshot)
                    .ok_or("Snapshot is not expected")?;
                if session.phase.is(Phase::Snapshot) {
                    session.phase.set(Phase::Loading);
                } else if session.phase.is(Phase::Resnapshot) {
                    session.phase.set(Phase::Reloading);
                } else {
                    return Err("Snapshot is not expected");
                }
                let controller = session.controller;
                if !self.json(
                    controller,
                    json!({"type":"snapshot_end", "id":id, "snapshot":snapshot}),
                ) {
                    self.end(id, "Peer queue is full");
                }
            }
            Command::Ready { id, snapshot } => {
                let session = self
                    .sessions
                    .get_mut(&id)
                    .filter(|session| session.controller == player)
                    .ok_or("Mirror is not loading")?;
                if snapshot < session.snapshot {
                    return Ok(());
                }
                if snapshot != session.snapshot
                    || !(session.phase.is(Phase::Loading) || session.phase.is(Phase::Reloading))
                {
                    return Err("Mirror is not loading");
                }
                session.phase.set(Phase::Active);
                let target = session.target;
                self.set_deadline(id, None);
                let event = Message::Text(
                    json!({"type":"started", "id":id, "snapshot":snapshot})
                        .to_string()
                        .into(),
                );
                let target_started = self.send(target, event.clone());
                let controller_started = self.send(player, event);
                if !target_started || !controller_started {
                    self.end(id, "Peer queue is full");
                } else {
                    eprintln!("Control {id}: active");
                }
            }
            Command::Stop { id, reason } => {
                if self
                    .sessions
                    .get(&id)
                    .is_some_and(|session| session.contains(player))
                {
                    // Forward recognized reasons only. Local exception details stay on the reporting client.
                    let reason = match reason.as_deref() {
                        Some(
                            reason @ ("Minecraft connection closed"
                            | "Mirror connection closed"
                            | "Minecraft connection changed"
                            | "Minecraft world loading timed out"
                            | "Teleport synchronization timed out"
                            | "The controlled player died"
                            | "The controlled player's world changed"
                            | "Control configuration changed"
                            | "Minecraft client error"
                            | "The original Minecraft world needs your attention"),
                        ) => reason,
                        _ => "Control stopped",
                    };
                    self.end(id, reason);
                }
            }
            Command::Ping => unreachable!("Ping is handled by the reader"),
            Command::Hello { .. } => return Err("Hello is only accepted on a new socket"),
        }
        Ok(())
    }
}

type Shared = Arc<Mutex<Relay>>;

async fn upgrade(State(relay): State<Shared>, ws: WebSocketUpgrade) -> Response {
    ws.max_frame_size(MAX_PACKET)
        .max_message_size(MAX_PACKET)
        .on_upgrade(move |socket| handle(socket, relay))
}

async fn relay_info(State(relay): State<Shared>) -> impl axum::response::IntoResponse {
    let relay = relay.lock().await;
    [
        ("cache-control", "no-store".to_owned()),
        ("x-control-protocol", PROTOCOL_VERSION.to_string()),
        ("x-control-instant", relay.instant.to_string()),
        ("x-control-password", relay.password.is_some().to_string()),
    ]
}

async fn handle(mut socket: WebSocket, relay: Shared) {
    let Ok(Some(Ok(Message::Text(hello)))) = timeout(RESPONSE_TIMEOUT, socket.recv()).await else {
        return;
    };
    if hello.len() > MAX_CONTROL {
        return;
    }
    let Ok(Command::Hello {
        version,
        player,
        token,
        name,
        password,
        instant,
    }) = serde_json::from_str(&hello)
    else {
        return;
    };
    let generation = Uuid::new_v4();
    let (outbox, inbox) = Outbox::new();
    let (route_updates, routes) = watch::channel(None);
    let rejection = {
        let mut relay = relay.lock().await;
        if version != PROTOCOL_VERSION {
            Some("Update Control on both clients and the relay.")
        } else if instant != relay.instant {
            Some("The configured relay mode does not match this endpoint.")
        } else if let Err(reason) =
            relay.authorize(player, &token, name.as_deref(), password.as_deref())
        {
            Some(reason)
        } else if relay.clients.contains_key(&player) {
            Some("This Minecraft profile already has a Control connection.")
        } else {
            relay.clients.insert(
                player,
                Client {
                    generation,
                    available: None,
                    outbox: Arc::clone(&outbox),
                    route: route_updates,
                },
            );
            relay.json(
                player,
                json!({"type":"hello", "version":PROTOCOL_VERSION, "instant":relay.instant}),
            );
            for client in relay.clients.values() {
                if let Some(event) = &client.available {
                    outbox.send(Message::Text(event.clone()));
                }
            }
            None
        }
    };
    if let Some(reason) = rejection {
        let error = Message::Text(json!({"type":"error", "message":reason}).to_string().into());
        let _ = timeout(RESPONSE_TIMEOUT, socket.send(error)).await;
        let close = Message::Close(Some(CloseFrame {
            code: if reason == INVALID_PASSWORD {
                INVALID_PASSWORD_CLOSE
            } else {
                close_code::POLICY
            },
            reason: reason.into(),
        }));
        let _ = timeout(RESPONSE_TIMEOUT, socket.send(close)).await;
        return;
    }
    let (writer, reader) = socket.split();
    let mut writing = tokio::spawn(write_socket(writer, inbox, Arc::clone(&outbox)));
    let reason = tokio::select! {
        reason = read_socket(reader, ReaderRoute::new(routes), &outbox, &relay, player) => {
            writing.abort();
            reason
        },
        _ = outbox.wait_for_disconnect() => {
            writing.abort();
            "outgoing queue is full".into()
        },
        result = &mut writing => result.unwrap_or(Cow::Borrowed("WebSocket writer stopped unexpectedly")),
    };
    relay.lock().await.leave(player, generation, &reason);
}

fn websocket_failure(operation: &str, error: &axum::Error) -> Cow<'static, str> {
    let detail: String = error
        .to_string()
        .chars()
        .filter(|character| !character.is_control())
        .take(512)
        .collect();
    format!("WebSocket {operation} failed: {detail}").into()
}

async fn read_socket(
    mut reader: SplitStream<WebSocket>,
    mut route: ReaderRoute,
    outbox: &Outbox,
    relay: &Shared,
    player: Uuid,
) -> Cow<'static, str> {
    let mut liveness = interval(Duration::from_secs(1));
    let mut last_activity = Instant::now();
    loop {
        tokio::select! {
            _ = liveness.tick() => {
                if last_activity.elapsed() > CLIENT_IDLE_TIMEOUT { return "relay heartbeat timed out".into(); }
            }
            message = reader.next() => {
                let result = match message {
                    Some(Ok(Message::Text(text))) if text.len() <= MAX_CONTROL => {
                        match serde_json::from_str::<Command>(&text) {
                            Ok(command) => {
                                if matches!(command, Command::Ping) {
                                    if !outbox.send(Message::Text(Utf8Bytes::from_static(r#"{"type":"pong"}"#))) {
                                        return "could not queue heartbeat response".into();
                                    }
                                    Ok(())
                                } else {
                                    relay.lock().await.command(player, command)
                                }
                            }
                            Err(_) => Err("Invalid Control message"),
                        }
                    }
                    Some(Ok(Message::Binary(data))) => match route.forward(data).await {
                        Ok(()) => Ok(()),
                        Err(rejected) => {
                            if let Some((id, reason)) = rejected.end {
                                relay.lock().await.end(id, reason);
                            }
                            Err(rejected.message)
                        }
                    },
                    Some(Ok(Message::Ping(_) | Message::Pong(_))) => Ok(()),
                    Some(Ok(Message::Close(Some(frame)))) => return format!("WebSocket closed (code {})", frame.code).into(),
                    Some(Ok(Message::Close(None))) => return "WebSocket closed without a status code".into(),
                    Some(Err(error)) => {
                        eprintln!("Control WebSocket read error for {player}: {error}");
                        return websocket_failure("read", &error);
                    }
                    None => return "WebSocket stream ended without a close frame".into(),
                    _ => return "invalid WebSocket message".into(),
                };
                match result {
                    Ok(()) => last_activity = Instant::now(),
                    Err(message) => {
                        if !outbox.send(Message::Text(json!({"type":"error", "message":message}).to_string().into())) {
                            return "could not queue relay response".into();
                        }
                    }
                }
            }
        }
    }
}

async fn write_socket(
    mut writer: SplitSink<WebSocket, Message>,
    mut inbox: mpsc::Receiver<Queued>,
    outbox: Arc<Outbox>,
) -> Cow<'static, str> {
    while let Some(first) = inbox.recv().await {
        let mut bytes = first.bytes;
        let sent = timeout(WRITE_TIMEOUT, async {
            writer.feed(first.message).await?;
            for _ in 1..MAX_BATCH_MESSAGES {
                if bytes >= MAX_BATCH_BYTES {
                    break;
                }
                let Ok(queued) = inbox.try_recv() else {
                    break;
                };
                bytes += queued.bytes;
                writer.feed(queued.message).await?;
            }
            writer.flush().await
        })
        .await;
        outbox.release(bytes);
        match sent {
            Ok(Ok(())) => (),
            Ok(Err(error)) => {
                eprintln!("Control WebSocket write error: {error}");
                return websocket_failure("write", &error);
            }
            Err(_) => return "WebSocket write timed out".into(),
        }
    }
    "outgoing queue closed".into()
}

fn lan_shutdown() -> oneshot::Receiver<()> {
    let (shutdown, stopped) = oneshot::channel();
    std::thread::spawn(move || {
        let _ = io::copy(&mut io::stdin().lock(), &mut io::sink());
        let _ = shutdown.send(());
    });
    stopped
}

fn enable_tcp_nodelay(stream: &mut tokio::net::TcpStream) {
    if let Err(error) = stream.set_nodelay(true) {
        eprintln!("Could not enable TCP_NODELAY: {error}");
    }
}

#[tokio::main]
async fn main() -> Result<(), Box<dyn std::error::Error>> {
    let credentials_file =
        env::var_os("CONTROL_ACCOUNTS").unwrap_or_else(|| "accounts.json".into());
    let account_store = AccountStore::new(credentials_file.into());
    let mut instant = false;
    let mut embedded = false;
    let args: Vec<_> = env::args()
        .skip(1)
        .filter(|option| match option.as_str() {
            "--instant" if !instant => {
                instant = true;
                false
            }
            "--embedded" if !embedded => {
                embedded = true;
                false
            }
            _ => true,
        })
        .collect();
    let lan_bind = match args.as_slice() {
        [] => None,
        [command, address] if command == "lan" => {
            let bind = address.parse::<std::net::SocketAddrV4>()?;
            let ip = bind.ip();
            if ip.is_unspecified() || ip.is_multicast() || ip.is_broadcast() || ip.octets()[0] == 0
            {
                return Err("Choose a specific LAN interface address".into());
            }
            Some(bind)
        }
        _ => return Err("Usage: backend [lan <IPv4:port>] [--instant]".into()),
    };
    if embedded && lan_bind.is_none() {
        return Err("--embedded requires a LAN address".into());
    }
    let password = match env::var("CONTROL_PASSWORD") {
        Ok(value) => (!value.is_empty()).then_some(value),
        Err(env::VarError::NotPresent) => None,
        Err(error) => return Err(error.into()),
    };
    if password
        .as_ref()
        .is_some_and(|value| value.len() > MAX_PASSWORD_BYTES)
    {
        return Err("CONTROL_PASSWORD exceeds 256 bytes".into());
    }
    let accounts = account_store.load()?;
    if accounts
        .values()
        .any(|account| account.token.len() < 24 || account.name.is_empty())
    {
        return Err("Accounts must have a name and a 24-character or longer secret".into());
    }
    let relay = Arc::new(Mutex::new(Relay {
        instant,
        password,
        account_store,
        accounts,
        clients: HashMap::new(),
        sessions: HashMap::new(),
        player_sessions: HashMap::new(),
        deadlines: BTreeSet::new(),
    }));
    let expiration = Arc::clone(&relay);
    tokio::spawn(async move {
        let mut clock = interval(Duration::from_secs(1));
        loop {
            clock.tick().await;
            expiration.lock().await.expire();
        }
    });
    let endpoint = if instant {
        "/control/instant"
    } else {
        "/control"
    };
    let app = Router::new()
        .route("/control", get(upgrade).head(relay_info))
        .route("/control/instant", get(upgrade).head(relay_info))
        .with_state(Arc::clone(&relay));
    let bind: SocketAddr = match lan_bind {
        Some(address) => address.into(),
        None => env::var("CONTROL_BIND")
            .unwrap_or_else(|_| "127.0.0.1:8765".into())
            .parse()?,
    };
    if lan_bind.is_none() && !bind.ip().is_loopback() {
        return Err("Bind Control to loopback and terminate TLS at a local reverse proxy".into());
    }
    #[cfg(unix)]
    if lan_bind.is_none()
        && let Some(path) = env::var_os("CONTROL_UNIX_SOCKET")
    {
        let listener = tokio::net::UnixListener::bind(&path)?;
        let address = std::path::Path::new(&path).display().to_string();
        eprintln!("Control relay listening on {address}");
        eprintln!("Control endpoint: {endpoint}");
        tokio::select! {
            result = async { axum::serve(listener, app).await } => result?,
            _ = console::commands(relay, ConsoleEndpoint::unix(address)) => (),
        }
        return Ok(());
    }
    let listener = tokio::net::TcpListener::bind(bind).await?;
    let address = listener.local_addr()?;
    eprintln!("Control relay listening on {address}");
    eprintln!("Control endpoint: {endpoint}");
    if embedded {
        let stopped = lan_shutdown();
        println!("READY {}", address.port());
        tokio::select! {
            result = async { axum::serve(listener.tap_io(enable_tcp_nodelay), app).await } => result?,
            _ = stopped => (),
        }
    } else {
        let (endpoint, listener) = ConsoleEndpoint::tcp(listener, address);
        tokio::select! {
            result = async { axum::serve(listener.tap_io(enable_tcp_nodelay), app).await } => result?,
            _ = console::commands(relay, endpoint) => (),
        }
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn websocket_failure_keeps_the_transport_reason() {
        let error = axum::Error::new(io::Error::new(
            io::ErrorKind::ConnectionReset,
            "Connection reset (os error 10054)",
        ));
        assert_eq!(
            websocket_failure("read", &error),
            "WebSocket read failed: Connection reset (os error 10054)"
        );
    }

    #[test]
    fn both_players_receive_the_stop_reason() {
        let id = Uuid::new_v4();
        let players = [Uuid::new_v4(), Uuid::new_v4()];
        let mut relay = Relay {
            instant: false,
            password: None,
            account_store: AccountStore::new("unused.json".into()),
            accounts: HashMap::new(),
            clients: HashMap::new(),
            sessions: HashMap::new(),
            player_sessions: HashMap::new(),
            deadlines: BTreeSet::new(),
        };
        let mut inboxes = players.map(|player| {
            let (outbox, inbox) = Outbox::new();
            relay.clients.insert(
                player,
                Client {
                    generation: Uuid::new_v4(),
                    available: None,
                    outbox,
                    route: watch::channel(None).0,
                },
            );
            inbox
        });
        for (reported, expected) in [
            (
                Some("Teleport synchronization timed out"),
                "Teleport synchronization timed out",
            ),
            (Some("private exception details"), "Control stopped"),
            (None, "Control stopped"),
        ] {
            let mut stop = json!({"type":"stop", "id":id});
            if let Some(reason) = reported {
                stop["reason"] = json!(reason);
            }
            relay.sessions.insert(
                id,
                Session {
                    controller: players[0],
                    target: players[1],
                    phase: Arc::new(SessionPhase::new()),
                    snapshot: 0,
                    expires: None,
                },
            );
            relay
                .command(players[1], serde_json::from_value(stop).unwrap())
                .unwrap();
            for inbox in &mut inboxes {
                let Message::Text(event) = inbox.try_recv().unwrap().message else {
                    panic!("Expected a Control end event");
                };
                assert_eq!(
                    serde_json::from_str::<Value>(&event).unwrap(),
                    json!({"type":"ended", "id":id, "reason":expected})
                );
            }
        }
    }
}
