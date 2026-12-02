use std::io::{self, BufRead, IsTerminal};
use std::net::SocketAddr;

use axum::serve::Listener;
use tokio::net::{TcpListener, TcpStream};
use tokio::sync::{mpsc, oneshot};

use crate::{MAX_PASSWORD_BYTES, Shared};

const HELP: &str = "help                  Show the available commands
status                Show the active address, mode, and connections
set password <value>  Require a password for new connections
unset password        Remove the password requirement
set port <number>     Move the TCP listener (0 selects a free port)
stop                  Stop the relay";

struct Rebind {
    listener: TcpListener,
    applied: oneshot::Sender<()>,
}

pub(super) struct ConsoleTcpListener {
    current: TcpListener,
    changes: mpsc::Receiver<Rebind>,
}

impl Listener for ConsoleTcpListener {
    type Io = TcpStream;
    type Addr = SocketAddr;

    async fn accept(&mut self) -> (Self::Io, Self::Addr) {
        loop {
            tokio::select! {
                biased;
                Some(change) = self.changes.recv() => {
                    self.current = change.listener;
                    let _ = change.applied.send(());
                }
                accepted = Listener::accept(&mut self.current) => return accepted,
            }
        }
    }

    fn local_addr(&self) -> io::Result<Self::Addr> {
        self.current.local_addr()
    }
}

pub(super) struct ConsoleEndpoint {
    address: String,
    tcp: Option<(SocketAddr, mpsc::Sender<Rebind>)>,
}

impl ConsoleEndpoint {
    pub(super) fn tcp(listener: TcpListener, address: SocketAddr) -> (Self, ConsoleTcpListener) {
        let (changes, updates) = mpsc::channel(1);
        (
            Self {
                address: address.to_string(),
                tcp: Some((address, changes)),
            },
            ConsoleTcpListener {
                current: listener,
                changes: updates,
            },
        )
    }

    #[cfg(unix)]
    pub(super) fn unix(address: String) -> Self {
        Self { address, tcp: None }
    }

    async fn set_port(&mut self, port: u16) -> io::Result<()> {
        let Some((address, changes)) = &mut self.tcp else {
            return Err(io::Error::other("This relay is using a Unix socket"));
        };
        if port != address.port() {
            let listener = TcpListener::bind(SocketAddr::new(address.ip(), port)).await?;
            let new_address = listener.local_addr()?;
            let (applied, completion) = oneshot::channel();
            changes
                .send(Rebind { listener, applied })
                .await
                .map_err(|_| io::Error::other("TCP listener stopped"))?;
            completion
                .await
                .map_err(|_| io::Error::other("TCP listener stopped"))?;
            *address = new_address;
            self.address = new_address.to_string();
        }
        println!("Control relay listening on {}", self.address);
        Ok(())
    }
}

pub(super) async fn commands(relay: Shared, mut endpoint: ConsoleEndpoint) {
    let (stdin, mut lines) = mpsc::channel::<String>(16);
    if io::stdin().is_terminal() {
        eprintln!("Type help for Control relay commands.");
    }
    std::thread::spawn(move || {
        for line in io::stdin().lock().lines().map_while(Result::ok) {
            if stdin.blocking_send(line).is_err() {
                break;
            }
        }
    });
    while let Some(line) = lines.recv().await {
        match line.trim() {
            "" => (),
            "help" => println!("{HELP}"),
            "status" => {
                let (mode, password, connected, sessions) = {
                    let relay = relay.lock().await;
                    (
                        if relay.instant {
                            "instant"
                        } else {
                            "confirmation"
                        },
                        if relay.password.is_some() {
                            "required"
                        } else {
                            "off"
                        },
                        relay.clients.len(),
                        relay.sessions.len(),
                    )
                };
                println!(
                    "{} | mode: {mode} | password: {password} | connected: {connected} | requests/sessions: {sessions}",
                    endpoint.address
                );
            }
            "stop" => {
                println!("Stopping Control relay.");
                return;
            }
            "unset password" => {
                relay.lock().await.password = None;
                println!("Password requirement removed.");
            }
            line => {
                let mut parts = line.splitn(2, char::is_whitespace);
                if parts.next() != Some("set") {
                    eprintln!("Unknown command. Type help.");
                    continue;
                }
                let (field, value) = parts
                    .next()
                    .unwrap_or("")
                    .trim_start()
                    .split_once(char::is_whitespace)
                    .unwrap_or(("", ""));
                let value = value.trim_start();
                match field {
                    "password" if !value.is_empty() && value.len() <= MAX_PASSWORD_BYTES => {
                        relay.lock().await.password = Some(value.to_owned());
                        println!("Password updated for new connections.");
                    }
                    "password" => eprintln!(
                        "Password must contain between 1 and {MAX_PASSWORD_BYTES} UTF-8 bytes."
                    ),
                    "port" => match value.parse::<u16>() {
                        Ok(port) => {
                            if let Err(error) = endpoint.set_port(port).await {
                                eprintln!("Could not change the TCP port: {error}");
                            }
                        }
                        Err(_) => eprintln!("Enter a port from 0 to 65535."),
                    },
                    _ => eprintln!("Usage: set password <value> or set port <number>."),
                }
            }
        }
    }
    // A service with redirected or closed stdin still serves network clients.
    std::future::pending::<()>().await;
}
